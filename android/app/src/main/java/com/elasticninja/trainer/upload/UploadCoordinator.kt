package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.AccountEvents
import com.elasticninja.trainer.model.SessionResult
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** How a new run replaces one already scheduled. */
enum class ScheduleMode {
    /** Leave a scheduled or running job alone (its wait came from the server). */
    Keep,
    /** Replace whatever is scheduled. */
    Replace,
    /** From inside the running job: start after it ends. */
    AfterCurrent,
}

/** The background job (WorkManager in the app): one at a time, only with a network connection. */
interface UploadScheduler {
    fun schedule(delayMs: Long, mode: ScheduleMode)
    fun cancel()
}

/** What changed, for [UploadSchedule.forEvent]. */
enum class UploadEvent { AppStart, ResultQueued, SignedIn, SwitchedOn, SwitchedOff, SignedOut, AccountRemoved }

/** What this process knows is scheduled: nothing yet known (just started), nothing, or a run at a time. */
sealed interface Scheduled {
    data object Unknown : Scheduled
    data object Nothing : Scheduled
    data class At(val epochMs: Long) : Scheduled
}

sealed interface ScheduleAction {
    /** Leave the job as it is. */
    data object None : ScheduleAction
    data object Cancel : ScheduleAction
    data class Run(val atEpochMs: Long, val mode: ScheduleMode) : ScheduleAction
}

/** Pure scheduling rules for the upload job (D34). Time is passed in. */
object UploadSchedule {
    /** After a run that found no usable token (offline, server waking): try again no sooner than this. */
    const val NO_TOKEN_WAIT_MS = 5L * 60 * 1000

    /**
     * When [userId]'s next entry is due: null when the backend is off, nobody is signed in, uploads are off for them or
     * nothing is waiting except held entries, or its server storage is full. Never before [nowMs]; a wait longer than any rule sets is due now.
     */
    fun nextRunAt(state: OutboxState, userId: String?, consent: UploadSettings, backendOn: Boolean, nowMs: Long): Long? {
        if (!backendOn || userId.isNullOrBlank() || !consent.uploadEnabledFor(userId) || Outbox.storageFullFor(state, userId)) return null
        return Outbox.pendingFor(state, userId).filter { !it.held }.minOfOrNull {
            if (it.nextAttemptAtEpochMs - nowMs > Outbox.MAX_RETRY_AFTER_MS) nowMs else maxOf(it.nextAttemptAtEpochMs, nowMs)
        }
    }

    fun delayMs(atEpochMs: Long, nowMs: Long): Long = maxOf(0L, atEpochMs - nowMs)

    /**
     * Switching off, signing out and removing the account cancel the job. Otherwise, with something due at [due]: a
     * running job will look again when it ends; the run goes no sooner than [floor] (the last run's wait); a job
     * already scheduled at or before that time stays; with nothing known (a new process) a scheduled job is kept.
     */
    fun forEvent(event: UploadEvent, due: Long?, floor: Long?, scheduled: Scheduled, running: Boolean): ScheduleAction {
        if (event == UploadEvent.SwitchedOff || event == UploadEvent.SignedOut || event == UploadEvent.AccountRemoved) {
            return ScheduleAction.Cancel
        }
        if (due == null || running) return ScheduleAction.None
        val at = maxOf(due, floor ?: due)
        return when (scheduled) {
            Scheduled.Unknown -> ScheduleAction.Run(at, ScheduleMode.Keep)
            Scheduled.Nothing -> ScheduleAction.Run(at, ScheduleMode.Replace)
            is Scheduled.At -> if (scheduled.epochMs <= at) ScheduleAction.None else ScheduleAction.Run(at, ScheduleMode.Replace)
        }
    }

    /** The next run and the new floor after a run. */
    data class AfterRun(val atEpochMs: Long?, val floorEpochMs: Long?)

    /**
     * After a run that stopped with [stop] (null: nobody was signed in) and hinted [hint]: the next run is when
     * something is due ([due], read after the run, so results queued meanwhile count), never sooner than the wait the
     * stop implies. An answered run clears the floor.
     */
    fun afterRun(stop: UploadStop?, hint: Long?, due: Long?, nowMs: Long): AfterRun {
        val floor = when (stop) {
            null, UploadStop.Drained, UploadStop.NothingDue, UploadStop.NotAllowed, UploadStop.SignedOut, UploadStop.AccountGone,
            UploadStop.StorageFull -> null
            UploadStop.NoToken -> nowMs + NO_TOKEN_WAIT_MS
            else -> hint ?: (nowMs + Outbox.BASE_BACKOFF_MS)
        }
        return AfterRun(due?.let { maxOf(it, floor ?: it) }, floor)
    }
}

/**
 * What the Settings switch shows: on for the signed-in account, how many of its results can still be sent
 * ([waiting]) and how many are held and never retried by themselves ([held]: refused by the server, too large, or no
 * longer stored) and how many are kept because the server's storage is full ([storageFull], D36).
 */
data class UploadStatus(
    val enabled: Boolean = false, val waiting: Int = 0, val held: Int = 0, val storageFull: Int = 0,
    /** Uploads are on under the old text: the one-time "Uploads now include your after-run sessions" notice shows (D42). */
    val askAfterRun: Boolean = false,
    /** The switch's text names after-run sessions ([UploadFeatures.SEND_ACTIVITY]). */
    val includesAfterRun: Boolean = false,
    /** Uploads are on but days done are not agreed: the one-time days-done notice shows (D46). */
    val askDaysDone: Boolean = false,
    /** The switch's text names days done ([UploadFeatures.SEND_DAYS_DONE]). */
    val includesDaysDone: Boolean = false,
)

/** The "Upload my results" switch as the screen sees it. */
interface UploadSwitch {
    val status: StateFlow<UploadStatus>
    fun setUploads(on: Boolean)
    fun refresh()
    /** The after-run notice's answer: [keep] "Keep uploads on", else "Turn uploads off". */
    fun answerAfterRun(keep: Boolean) {}
    /** The days-done notice's answer: [keep] "Keep uploads on", else "Turn uploads off". */
    fun answerDaysDone(keep: Boolean) {}
}

/**
 * Ties the outbox, the upload switch, the account and the job together (D29, D31, D34). No Android imports: the
 * job, the signed-in account and the clock are injected. Account events, saved results, switch changes and refreshes
 * run one at a time, in order, on [scope]; [runNow] is called by the job. [endSession] signs the phone out when the
 * upload itself is told the account is gone.
 */
class UploadCoordinator(
    private val outbox: OutboxStore,
    private val settings: UploadSettingsStore,
    private val signedInUser: suspend () -> String?,
    private val runner: UploadRunner,
    private val scheduler: UploadScheduler,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val backendOn: Boolean = true,
    private val endSession: suspend (userId: String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val sendActivity: Boolean = UploadFeatures.SEND_ACTIVITY,
    private val sendDaysDone: Boolean = UploadFeatures.SEND_DAYS_DONE,
) : AccountEvents, UploadSwitch {
    private val _status = MutableStateFlow(UploadStatus())
    override val status: StateFlow<UploadStatus> = _status

    private val lock = Mutex()
    private var scheduled: Scheduled = Scheduled.Unknown
    private var floor: Long? = null
    @Volatile private var running = false
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (task in queue) guarded("task") { task() }
        }
    }

    /**
     * Queues [resultId] when someone is signed in with uploads on (only results saved from then on, D34). Runs in
     * order with account events, so a sign-out is never overtaken; waits for it, at most [QUEUE_WAIT_MS].
     */
    suspend fun onResultSaved(resultId: String) {
        if (!backendOn) return
        val done = CompletableDeferred<Unit>()
        post {
            try {
                queueResult(resultId)
            } finally {
                done.complete(Unit)
            }
        }
        if (withTimeoutOrNull(QUEUE_WAIT_MS) { done.await() } == null) log("upload: queueing a result timed out")
    }

    private suspend fun queueResult(resultId: String) {
        val userId = signedInUser() ?: return
        val consent = settings.get()
        if (!consent.uploadEnabledFor(userId)) return
        if (outbox.enqueue(resultId, userId, consent)) decide(UploadEvent.ResultQueued) else log("upload: could not queue a result")
        refreshStatus()
    }

    /**
     * A post-run session record is final (finished, or ended early and left; D44): queues [resultId] once, ever,
     * when [sendActivity] is on and the signed-in account has uploads on and has agreed to after-run sessions. Saves
     * made as the session goes never call this. Ordered and waited for like [onResultSaved].
     */
    suspend fun onPostRunFinal(resultId: String) {
        if (!backendOn || !sendActivity) return
        val done = CompletableDeferred<Unit>()
        post {
            try {
                val userId = signedInUser()
                val consent = settings.get()
                if (userId != null && consent.afterRunEnabledFor(userId)) {
                    if (outbox.enqueueOnce(resultId, userId, consent)) decide(UploadEvent.ResultQueued)
                    else log("upload: could not queue a result")
                    refreshStatus()
                } else if (!outbox.markDecided(resultId)) {
                    log("upload: could not record a final session")
                }
            } finally {
                done.complete(Unit)
            }
        }
        if (withTimeoutOrNull(QUEUE_WAIT_MS) { done.await() } == null) log("upload: queueing a result timed out")
    }

    /**
     * At app start: after-run sessions saved but never made final (the app was closed on the screen) are final once
     * their last save is [STALE_POST_RUN_MS] old. Queued once each, under the same rules as [onPostRunFinal], and only
     * sessions started since the account agreed, so nothing from before the agreement uploads (D44).
     */
    suspend fun finaliseStalePostRuns(records: List<SessionResult>) {
        if (!backendOn || !sendActivity) return
        val done = CompletableDeferred<Unit>()
        post {
            try {
                queueStale(records)
            } finally {
                done.complete(Unit)
            }
        }
        if (withTimeoutOrNull(QUEUE_WAIT_MS) { done.await() } == null) log("upload: queueing a result timed out")
    }

    private suspend fun queueStale(records: List<SessionResult>) {
        val userId = signedInUser() ?: return
        val consent = settings.get()
        if (!consent.afterRunEnabledFor(userId)) return
        val state = outbox.state()
        val since = maxOf(consent.afterRunSinceEpochMs ?: return, state.resetAtEpochMs ?: 0L)
        val cutoff = nowMs() - STALE_POST_RUN_MS
        val decided = state.queuedOnce.toSet()
        val stale = records.filter { it.finishedAtEpochMs <= cutoff && it.startedAtEpochMs >= since && it.id !in decided }
        if (stale.isEmpty()) return
        if (stale.all { outbox.enqueueOnce(it.id, userId, consent) }) decide(UploadEvent.ResultQueued) else log("upload: could not queue a result")
        refreshStatus()
    }

    /**
     * A post-run record's first save: when it could not be queued right now (flag off, signed out, uploads off, not
     * agreed), it is marked decided at once, so no later sweep can take it, whoever signs in (D44).
     */
    suspend fun onPostRunStarted(resultId: String) {
        if (!backendOn) return
        val done = CompletableDeferred<Unit>()
        post {
            try {
                val userId = signedInUser()
                if (!sendActivity || userId == null || !settings.get().afterRunEnabledFor(userId)) {
                    if (!outbox.markDecided(resultId)) log("upload: could not record a session")
                }
            } finally {
                done.complete(Unit)
            }
        }
        if (withTimeoutOrNull(QUEUE_WAIT_MS) { done.await() } == null) log("upload: recording a session timed out")
    }

    /** After Clear all: the start-up sweep takes nothing started before now (D44). */
    fun clearedAll() = post { settings.restartAfterRunWindow(); refreshStatus() }

    /** At process start (UI or upload job): purge accounts signed out for 30 days, then schedule if something is due. */
    suspend fun start() {
        if (!backendOn) return
        outbox.purgeExpired()
        decide(UploadEvent.AppStart)
        refreshStatus()
    }

    /** The job: one [UploadRunner.runOnce] for the signed-in account, then it schedules itself from the hint. */
    suspend fun runNow() {
        if (!backendOn) return
        lock.withLock { running = true }
        try {
            outbox.purgeExpired()
            val userId = signedInUser()
            var stop: UploadStop? = null
            var hint: Long? = null
            if (userId != null) {
                try {
                    val r = runner.runOnce(outbox.state(), userId) { settings.get() }
                    stop = r.stop
                    hint = r.nextRunAtEpochMs
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("upload: run failed (${e.javaClass.simpleName})")
                    stop = UploadStop.SaveFailed
                    hint = nowMs() + Outbox.BASE_BACKOFF_MS
                }
                // The server said the account is gone: the runner purged it; the switch goes off and the session ends.
                if (stop == UploadStop.AccountGone) {
                    settings.onAccountRemoved(userId)
                    endSession(userId)
                }
            }
            lock.withLock {
                running = false
                val now = nowMs()
                val plan = UploadSchedule.afterRun(stop, hint, due(now), now)
                floor = plan.floorEpochMs
                val at = plan.atEpochMs
                if (at != null) {
                    scheduler.schedule(UploadSchedule.delayMs(at, now), ScheduleMode.AfterCurrent)
                    scheduled = Scheduled.At(at)
                } else {
                    scheduled = Scheduled.Nothing
                }
            }
        } finally {
            running = false
        }
        refreshStatus()
    }

    override fun setUploads(on: Boolean) = post {
        val userId = signedInUser()
        if (userId != null) {
            if (on) {
                if (settings.enable(userId, afterRun = sendActivity)) decide(UploadEvent.SwitchedOn)
            } else if (settings.disable()) {
                decide(UploadEvent.SwitchedOff)
            }
        }
        refreshStatus()
    }

    override fun refresh() = post { refreshStatus() }

    /** The after-run notice (D42): keep records the agreement; turning off is the switch going off. */
    override fun answerAfterRun(keep: Boolean) = post {
        val userId = signedInUser()
        if (userId != null) {
            if (keep) {
                if (!settings.acceptAfterRun(userId)) log("upload: could not save the after-run answer")
            } else if (settings.disable()) {
                decide(UploadEvent.SwitchedOff)
            }
        }
        refreshStatus()
    }

    /** The days-done notice (D46): keep records the agreement; turning off is the switch going off. */
    override fun answerDaysDone(keep: Boolean) = post {
        val userId = signedInUser()
        // Never record an agreement for a notice that cannot show (flag off).
        if (userId != null && (sendDaysDone || !keep)) {
            if (keep) {
                if (!settings.acceptDaysDone(userId)) log("upload: could not save the days-done answer")
            } else if (settings.disable()) {
                decide(UploadEvent.SwitchedOff)
            }
        }
        refreshStatus()
    }

    /**
     * The user opened the app (MainActivity only, not the upload job's cold start): storage-full results may try once
     * more (D36). Skipped while a run is in flight, so it never clears a mark that run just set.
     */
    fun appOpened() = post {
        if (!backendOn) return@post
        lock.withLock { if (!running) outbox.releaseStorageFull() }
        decide(UploadEvent.AppStart)
        refreshStatus()
    }

    override fun signedIn(userId: String) = post {
        settings.restartAfterRunWindow() // sessions from before this sign-in are never swept (D44)
        outbox.signIn(userId)
        decide(UploadEvent.SignedIn)
        refreshStatus()
    }

    override fun signedOut(userId: String) = post {
        settings.restartAfterRunWindow()
        outbox.signOut(userId)
        decide(UploadEvent.SignedOut)
        refreshStatus()
    }

    override fun accountDeleted(userId: String) = post { removed(userId) { outbox.accountDeleted(it) } }

    override fun accountGone(userId: String) = post { removed(userId) { outbox.accountGone(it) } }

    /** Waits until every event and switch change posted so far has run (tests, and after Clear all). */
    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        post { done.complete(Unit) }
        done.await()
    }

    private suspend fun removed(userId: String, purge: suspend (String) -> Boolean) {
        if (!purge(userId)) log("upload: could not purge a removed account")
        settings.onAccountRemoved(userId)
        decide(UploadEvent.AccountRemoved)
        refreshStatus()
    }

    private suspend fun decide(event: UploadEvent) = lock.withLock {
        when (val a = UploadSchedule.forEvent(event, due(nowMs()), floor, scheduled, running)) {
            ScheduleAction.None -> Unit
            ScheduleAction.Cancel -> {
                scheduler.cancel()
                scheduled = Scheduled.Nothing
            }
            is ScheduleAction.Run -> {
                scheduler.schedule(UploadSchedule.delayMs(a.atEpochMs, nowMs()), a.mode)
                // Keep may leave an older job in place, so what is scheduled stays unknown.
                scheduled = if (a.mode == ScheduleMode.Keep) Scheduled.Unknown else Scheduled.At(a.atEpochMs)
            }
        }
    }

    private suspend fun due(now: Long): Long? =
        UploadSchedule.nextRunAt(outbox.state(), signedInUser(), settings.get(), backendOn, now)

    private suspend fun refreshStatus() {
        val userId = signedInUser()
        val consent = settings.get()
        val enabled = consent.uploadEnabledFor(userId)
        val pending = userId?.let { outbox.pendingFor(it) }.orEmpty()
        _status.value = UploadStatus(
            enabled, pending.count { !it.held && !it.storageFull }, pending.count { it.held }, pending.count { it.storageFull },
            askAfterRun = sendActivity && consent.afterRunAskFor(userId), includesAfterRun = sendActivity,
            askDaysDone = sendDaysDone && consent.daysDoneAskFor(userId), includesDaysDone = sendDaysDone,
        )
    }

    companion object {
        const val QUEUE_WAIT_MS = 10_000L
        /** An after-run session last saved this long ago, never left, counts as final at app start (D44). */
        const val STALE_POST_RUN_MS = 12L * 60 * 60 * 1000
    }

    private fun post(task: suspend () -> Unit) {
        queue.trySend(task)
    }

    private suspend fun guarded(what: String, block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("upload: $what failed (${e.javaClass.simpleName})")
    }
}
