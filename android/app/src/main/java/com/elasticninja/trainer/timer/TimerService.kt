package com.elasticninja.trainer.timer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.elasticninja.trainer.R
import com.elasticninja.trainer.audio.FocusHolder
import com.elasticninja.trainer.audio.Speaker
import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

/** What the UI observes: null when no timer is open. [tag] is the starter's id for this run ("" when none). */
data class TimerState(val title: String, val snapshot: TimerSnapshot, val tag: String = "")

/** A finished run with wall-clock times, for ET-31/ET-34 to store as a SessionResult and tick the exercise. */
data class CompletedRun(
    val runId: String,
    val result: RunResult,
    val startedAtEpochMs: Long,
    val finishedAtEpochMs: Long,
    /** The programme selected when the run started; empty when unknown (then the save uses the selection). */
    val programmeId: String = "",
) {
    val groupId: String? get() = result.groupId

    companion object {
        /** A whole-day exercise's own start: its clock reading mapped to wall time; otherwise the run's start. */
        fun startEpochMs(result: RunResult, runStartEpochMs: Long, nowEpochMs: Long, nowClockMs: Long?): Long {
            val at = result.startedAtClockMs ?: return runStartEpochMs
            if (nowClockMs == null) return runStartEpochMs
            return nowEpochMs - (nowClockMs - at).coerceAtLeast(0)
        }
    }
}

/** What a run with `record = false` (the debug preview) keeps out of storage: its result and its pace/rest edits. */
internal object RecordGate {
    fun reportsRuns(record: Boolean): Boolean = record
    fun rest(record: Boolean, edit: RestEdit?, programmeId: String): RestEdit? = edit?.takeIf { record }?.copy(programmeId = programmeId)
    fun pace(record: Boolean, edit: PaceEdit?, programmeId: String): PaceEdit? = edit?.takeIf { record }?.copy(programmeId = programmeId)
}

/** Process-wide holder between [TimerService] and the UI (a core is not Parcelable). */
object TimerHub {
    private val mutable = MutableStateFlow<TimerState?>(null)
    val state: StateFlow<TimerState?> = mutable.asStateFlow()

    const val MAX_PENDING_RESULTS = 50

    private val results = MutableStateFlow<List<CompletedRun>>(emptyList())
    /**
     * Finished runs not yet stored. The consumer (ET-34) persists each, then calls [acknowledge] with its
     * runId; a run stays here until then, so nothing is lost while no one is collecting. In memory only:
     * process death before acknowledgement loses it. Capped at the last [MAX_PENDING_RESULTS] runs: when
     * more arrive unacknowledged, the oldest are dropped. Collect in an Application-scoped coroutine.
     */
    val pendingResults: StateFlow<List<CompletedRun>> = results.asStateFlow()

    private val restEdits = MutableStateFlow<Map<OverrideTarget, Int>>(emptyMap())
    /**
     * Rest choices to save as exercise overrides, exerciseId to seconds (only [RestEdit.persist] edits; the
     * latest per exercise wins). Same contract as [pendingResults]: save, then [acknowledgeRest].
     */
    val pendingRestOverrides: StateFlow<Map<OverrideTarget, Int>> = restEdits.asStateFlow()

    private val paceEdits = MutableStateFlow<Map<OverrideTarget, Double>>(emptyMap())
    /** Rep paces to save as exercise overrides, exerciseId to seconds. Same contract: save, then [acknowledgePace]. */
    val pendingPaceOverrides: StateFlow<Map<OverrideTarget, Double>> = paceEdits.asStateFlow()

    internal fun publish(value: TimerState?) { mutable.value = value }

    /** Removes a saved pace choice, unless a newer value for the exercise arrived meanwhile. */
    fun acknowledgePace(target: OverrideTarget, repSeconds: Double) =
        paceEdits.update { if (it[target] == repSeconds) it - target else it }

    internal fun paceEdited(edit: PaceEdit?) {
        if (edit != null) paceEdits.update { it + (OverrideTarget(edit.programmeId, edit.exerciseId) to edit.repSeconds) }
    }

    /** Removes a stored run. */
    fun acknowledge(runId: String) = results.update { list -> list.filterNot { it.runId == runId } }

    /** Removes a saved rest choice, unless a newer value for the exercise arrived meanwhile. */
    fun acknowledgeRest(target: OverrideTarget, restSeconds: Int) =
        restEdits.update { if (it[target] == restSeconds) it - target else it }

    /** Queues [core]'s result if its run just finished; a core gives it once per run. */
    internal fun reportIfFinished(
        core: TimerCore, startedAtEpochMs: Long, nowEpochMs: Long, programmeId: String = "", nowClockMs: Long? = null,
    ): CompletedRun? =
        core.takeResult()?.let {
            CompletedRun(UUID.randomUUID().toString(), it, CompletedRun.startEpochMs(it, startedAtEpochMs, nowEpochMs, nowClockMs), nowEpochMs, programmeId)
        }
            ?.also { run ->
                results.update { list ->
                    (list + run).also { all ->
                        if (all.size > MAX_PENDING_RESULTS) Log.w("ElasticTimer", "pending cap dropped run ${all.first().runId}")
                    }.takeLast(MAX_PENDING_RESULTS)
                }
            }

    internal fun restEdited(edit: RestEdit?) {
        if (edit?.persist == true) restEdits.update { it + (OverrideTarget(edit.programmeId, edit.exerciseId) to edit.restSeconds) }
    }

    /** What start() hands the service; one reference, so one write publishes all of it and one read takes it. */
    /** [record] false (the debug preview) keeps the run's result and pace/rest edits out of storage. */
    internal data class PendingStart(
        val title: String, val core: TimerCore, val programmeId: String = "", val tag: String = "", val record: Boolean = true,
    )
    @Volatile internal var pending: PendingStart? = null

    /** True once a timer is open or about to open, so a TOGGLE sent right after start() is kept. */
    internal fun acceptsCommands(): Boolean = state.value != null || pending != null
}

/**
 * Foreground service that keeps a [TimerCore] ticking under a partial wake lock while it runs, so
 * cues play with the screen locked. Time comes from elapsedRealtime, which counts deep sleep.
 */
class TimerService : Service() {

    companion object {
        const val ACTION_START = "com.elasticninja.trainer.timer.START"
        const val ACTION_TOGGLE = "com.elasticninja.trainer.timer.TOGGLE"
        const val ACTION_PAUSE = "com.elasticninja.trainer.timer.PAUSE"
        const val ACTION_RESET = "com.elasticninja.trainer.timer.RESET"
        const val ACTION_CLOSE = "com.elasticninja.trainer.timer.CLOSE"
        const val ACTION_SKIP = "com.elasticninja.trainer.timer.SKIP"
        const val ACTION_PREVIOUS = "com.elasticninja.trainer.timer.PREVIOUS"
        const val ACTION_ADJUST_REST = "com.elasticninja.trainer.timer.ADJUST_REST"
        const val EXTRA_REST_DELTA = "restDelta"
        const val ACTION_ADJUST_PACE = "com.elasticninja.trainer.timer.ADJUST_PACE"
        const val EXTRA_PACE_STEPS = "paceSteps"
        /** Debuggable builds only: `--ez demo true` starts a "4 × 30 sec" timer, `--es demo reps` a rep run. */
        const val EXTRA_DEMO = "demo"
        const val NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"

        private const val TAG = "ElasticTimer"
        private const val CHANNEL_ID = "workout_timer"
        private const val NOTIFICATION_ID = 25
        // Wake just after each whole-second boundary so the reading is past it.
        private const val TICK_SLACK_MS = 5L

        fun start(context: Context, title: String, core: TimerCore, programmeId: String = "", tag: String = "", record: Boolean = true) {
            TimerHub.pending = TimerHub.PendingStart(title, core, programmeId, tag, record)
            ContextCompat.startForegroundService(context, intent(context, ACTION_START))
        }

        fun start(context: Context, title: String, plan: TimerPlan, programmeId: String = "") =
            start(context, title, TimerCore.of(plan), programmeId)

        fun toggle(context: Context) = send(context, ACTION_TOGGLE)
        fun pause(context: Context) = send(context, ACTION_PAUSE)
        fun reset(context: Context) = send(context, ACTION_RESET)
        fun close(context: Context) = send(context, ACTION_CLOSE)
        fun skip(context: Context) = send(context, ACTION_SKIP)
        fun previous(context: Context) = send(context, ACTION_PREVIOUS)
        fun adjustRest(context: Context, deltaSeconds: Int) {
            if (TimerHub.acceptsCommands()) context.startService(intent(context, ACTION_ADJUST_REST).putExtra(EXTRA_REST_DELTA, deltaSeconds))
        }

        /** Moves the rep pace by [steps] x 0.5 s (TimerCore.stepPace). */
        fun adjustPace(context: Context, steps: Int) {
            if (TimerHub.acceptsCommands()) context.startService(intent(context, ACTION_ADJUST_PACE).putExtra(EXTRA_PACE_STEPS, steps))
        }

        /** True when the activity should request [NOTIFICATION_PERMISSION] (Android 13+). */
        fun needsNotificationPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, NOTIFICATION_PERMISSION) != PackageManager.PERMISSION_GRANTED

        private fun send(context: Context, action: String) {
            if (TimerHub.acceptsCommands()) context.startService(intent(context, action))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, TimerService::class.java).setAction(action)
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var beeper: Beeper
    // Created on the first spoken line, so beep-only timers never start TextToSpeech.
    private var speaker: Speaker? = null
    private var runStartedEpochMs = 0L
    private var core: TimerCore? = null
    private var title = ""
    private var programmeId = ""
    private var tag = ""
    private var record = true
    private var wakeLock: PowerManager.WakeLock? = null
    // The one FocusHolder count this service keeps across a rep-counted work step (FocusPlan).
    private var setFocusHeld = false
    private var shownKey: List<Any?>? = null
    // The day-run part (exercise index, get-ready or not) the wake lock was last taken for.
    private var chainPart: Pair<Int, Boolean>? = null
    private val debuggable by lazy { (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }

    private val ticker = object : Runnable {
        override fun run() {
            val c = core ?: return
            play(c.tick(now()))
            if (c.isFinished) releaseWakeLock()
            // A day run's lock is capped (MAX_WAKE_LOCK_MS), so it is re-taken at each exercise boundary.
            val part = c.snapshot(now()).chain?.let { it.index to it.transition }
            if (part != null && part != chainPart && !c.isFinished) holdWakeLock(c)
            chainPart = part
            render()
            c.msUntilNextCue(now())?.let { handler.postDelayed(this, it + TICK_SLACK_MS) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        beeper = Beeper(this)
        // DEFAULT, not LOW: Pixel hides "silent" (LOW) notifications from the lock screen. No sound or
        // vibration on the channel; the Beeper makes the cues.
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.timer_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = getString(R.string.timer_channel_description)
        channel.setSound(null, null)
        channel.enableVibration(false)
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(channel)
        notifications.deleteNotificationChannel("timer") // the pre-review LOW-importance channel id
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val request = TimerHub.pending.also { TimerHub.pending = null }
                    ?: demoRequest(intent)?.let { TimerHub.PendingStart(it.first, it.second) }
                if (request != null) {
                    handler.removeCallbacks(ticker)
                    title = request.title
                    programmeId = request.programmeId
                    tag = request.tag
                    record = request.record
                    core = request.core
                    shownKey = null
                }
                // Always go foreground after startForegroundService, even to bail out.
                if (!goForeground() || core == null) {
                    closeTimer(startId)
                } else {
                    debugLog("start")
                    resume()
                }
            }
            ACTION_TOGGLE -> core?.let { if (it.isRunning) pause() else resume() } ?: stopSelf(startId)
            ACTION_PAUSE -> core?.let { if (it.isRunning) pause() } ?: stopSelf(startId)
            ACTION_RESET -> core?.let { pause(); it.reset(); render() } ?: stopSelf(startId)
            ACTION_CLOSE -> closeTimer(startId)
            ACTION_SKIP -> core?.let { play(it.skip(now())); afterCommand(it) } ?: stopSelf(startId)
            ACTION_PREVIOUS -> core?.let { play(it.previous(now())); afterCommand(it) } ?: stopSelf(startId)
            ACTION_ADJUST_REST -> core?.let { c ->
                val raw = if (intent.hasExtra(EXTRA_REST_DELTA)) intent.getIntExtra(EXTRA_REST_DELTA, 0) else null
                val delta = TimerCore.restDelta(raw) ?: return@let // missing or zero: ignore
                val change = c.adjustRest(delta, now())
                debugLog("rest ${change.edit}")
                play(change.cues)
                TimerHub.restEdited(RecordGate.rest(record, change.edit, programmeId))
                afterCommand(c)
            } ?: stopSelf(startId)
            ACTION_ADJUST_PACE -> core?.let { c ->
                val raw = if (intent.hasExtra(EXTRA_PACE_STEPS)) intent.getIntExtra(EXTRA_PACE_STEPS, 0) else null
                val steps = TimerCore.paceSteps(raw) ?: return@let
                val change = c.adjustPace(steps, now())
                debugLog("pace ${change.edit}")
                play(change.cues)
                TimerHub.paceEdited(RecordGate.pace(record, change.edit, programmeId))
                afterCommand(c)
            } ?: stopSelf(startId)
            else -> if (core == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        releaseWakeLock()
        beeper.release()
        syncSetFocus(null)
        speaker?.shutdown() // stops (flushes) anything queued, then frees the engine
        speaker = null
        TimerHub.publish(null)
        super.onDestroy()
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun demoRequest(intent: Intent): Pair<String, TimerCore>? {
        if (!debuggable) return null
        if (runCatching { intent.extras?.getString(EXTRA_DEMO) }.getOrNull() == "reps") {
            // A generic demo exercise; 2 × 5 reps at 2 s (or `--ei repMs N`) with the default 20 s rest.
            val repMs = runCatching { intent.getIntExtra("repMs", 2000) }.getOrDefault(2000).coerceIn(500, 10_000)
            val demo = Exercise(id = "demo", name = "Demo reps", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = repMs / 1000.0)
            return "Demo: 2 × 5 reps" to TimerCore.of(TimerPlan.Reps(sets = 2, reps = 5, perSide = false), demo, groupId = "demo")
        }
        val demo = runCatching { intent.getBooleanExtra(EXTRA_DEMO, false) }.getOrDefault(false)
        val plan = if (demo) DosePlanner.plan("calfh", "4 × 30 sec") else null
        return plan?.let { "Demo: 4 × 30 sec" to TimerCore.of(it) }
    }

    private fun play(cues: List<TimerCue>) {
        cues.forEach {
            // Speech text can name an exercise, so only its kind and length are logged.
            debugLog(if (it is TimerCue.Speak) "Speak(length=${it.text.length}, flush=${it.flush})" else it.toString())
            when (it) {
                is TimerCue.Speak -> (speaker ?: Speaker(this).also { s -> speaker = s }).speak(it.text, it.flush)
                else -> beeper.play(it)
            }
        }
        core?.let { syncSetFocus(it) }
        if (RecordGate.reportsRuns(record)) core?.let { c ->
            // A whole-day run can hand over more than one finished exercise at once.
            while (true) {
                val run = TimerHub.reportIfFinished(c, runStartedEpochMs, System.currentTimeMillis(), programmeId, now()) ?: break
                debugLog("completed ${run.runId}")
            }
        }
    }

    /** Takes or gives back the set-long focus count so it is held at most once and released exactly once. */
    private fun syncSetFocus(c: TimerCore?) {
        val want = c != null && FocusPlan.shouldHold(c, now())
        if (want == setFocusHeld) return
        val holder = FocusHolder.shared(this)
        if (want) setFocusHeld = holder.acquire() else { setFocusHeld = false; holder.release() }
    }

    /** After skip/previous/rest edits: refresh the wake lock for the new time left and re-arm the ticker. */
    private fun afterCommand(c: TimerCore) {
        holdWakeLock(c)
        handler.removeCallbacks(ticker)
        render()
        c.msUntilNextCue(now())?.let { handler.postDelayed(ticker, it + TICK_SLACK_MS) }
    }

    /** Debug builds only: timestamps for checking cue timing on a device (`adb logcat -s ElasticTimer`). */
    private fun debugLog(what: String) {
        if (debuggable) Log.d(TAG, "$what elapsedRealtime=${now()}")
    }

    private fun resume() {
        val c = core ?: return
        if (c.isFinished || c.snapshot(now()).let { it.chain?.elapsedMs ?: it.elapsedMs } == 0L) runStartedEpochMs = System.currentTimeMillis()
        play(c.start(now()))
        holdWakeLock(c)
        handler.removeCallbacks(ticker)
        // Publish now, so a TOGGLE sent right after START finds the timer open.
        render()
        c.msUntilNextCue(now())?.let { handler.postDelayed(ticker, it + TICK_SLACK_MS) }
    }

    private fun pause() {
        val c = core ?: return
        handler.removeCallbacks(ticker)
        play(c.stop(now()))
        speaker?.stop()?.also { debugLog("speech flushed") }
        releaseWakeLock()
        render()
    }

    /** Stops only if no newer command (e.g. a fresh START) has arrived since [startId]. */
    private fun closeTimer(startId: Int) {
        debugLog("close")
        handler.removeCallbacks(ticker)
        releaseWakeLock()
        speaker?.stop()?.also { debugLog("speech flushed") }
        syncSetFocus(null)
        core = null
        TimerHub.publish(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    /** Holds the lock for the core's time left (+ margin) while it runs, else releases it. Call after any change. */
    private fun holdWakeLock(c: TimerCore) {
        val timeoutMs = TimerCore.wakeLockMsFor(c.snapshot(now()))
        if (timeoutMs == null) {
            releaseWakeLock()
            return
        }
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ElasticTrainer:timer")
            .also { it.setReferenceCounted(false); wakeLock = it }
        // Timeout is a safety net; pause, finish and close release it explicitly. Re-acquiring resets it.
        lock.acquire(timeoutMs)
        debugLog("wakelock ${timeoutMs}ms")
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
    }

    /** False if the system refused (e.g. ForegroundServiceStartNotAllowedException); the caller closes. */
    private fun goForeground(): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        true
    } catch (e: IllegalStateException) {
        Log.w(TAG, "foreground start refused", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "foreground start refused", e)
        false
    }

    /** Publishes and re-posts the notification only when the step, whole second or run state changes. */
    private fun render() {
        val c = core ?: return
        val s = c.snapshot(now())
        val key = listOf(s.stepIndex, s.stepSecondsLeft, s.countedSeconds.takeIf { s.countUp }, s.running, s.finished, s.rep, s.restSeconds, s.repSeconds)
        if (key == shownKey) return
        shownKey = key
        TimerHub.publish(TimerState(title, s, tag))
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val s = core?.snapshot(now())
        val text = NotificationText.privateLine(s, ::str)
        val toggleLabel = when {
            s?.running == true -> R.string.timer_action_stop
            s?.finished == true -> R.string.timer_action_again
            else -> R.string.timer_action_start
        }
        // The lock screen gets a generic title and a line built from the step kind and counts, never a label.
        val public = base(NotificationText.publicLine(s, ::str)).setContentTitle(getString(R.string.timer_channel_name)).build()
        return base(text)
            .setContentTitle(title)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(toggleLabel), servicePending(ACTION_TOGGLE, 1))
            .addAction(0, getString(R.string.timer_action_close), servicePending(ACTION_CLOSE, 2))
            .build()
    }

    private fun base(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_timer)
        .setContentText(text)
        .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

    private fun str(id: Int, args: Array<out Any>): String = getString(id, *args)

    private fun servicePending(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(this, requestCode, intent(this, action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun openAppIntent(): PendingIntent {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().setClassName(this, "com.elasticninja.trainer.MainActivity")
        return PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
