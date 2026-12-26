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
import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.TimerPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the UI observes: null when no timer is open. */
data class TimerState(val title: String, val snapshot: TimerSnapshot)

/** Process-wide holder between [TimerService] and the UI (a core is not Parcelable). */
object TimerHub {
    private val mutable = MutableStateFlow<TimerState?>(null)
    val state: StateFlow<TimerState?> = mutable.asStateFlow()

    internal fun publish(value: TimerState?) { mutable.value = value }

    @Volatile internal var pending: Pair<String, TimerCore>? = null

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
        const val ACTION_RESET = "com.elasticninja.trainer.timer.RESET"
        const val ACTION_CLOSE = "com.elasticninja.trainer.timer.CLOSE"
        /** Debuggable builds only: start a demo "4 × 30 sec" timer. */
        const val EXTRA_DEMO = "demo"
        const val NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"

        private const val TAG = "ElasticTimer"
        private const val CHANNEL_ID = "workout_timer"
        private const val NOTIFICATION_ID = 25
        // Wake just after each whole-second boundary so the reading is past it.
        private const val TICK_SLACK_MS = 5L

        fun start(context: Context, title: String, core: TimerCore) {
            TimerHub.pending = title to core
            ContextCompat.startForegroundService(context, intent(context, ACTION_START))
        }

        fun start(context: Context, title: String, plan: TimerPlan) = start(context, title, TimerCore.of(plan))

        fun toggle(context: Context) = send(context, ACTION_TOGGLE)
        fun reset(context: Context) = send(context, ACTION_RESET)
        fun close(context: Context) = send(context, ACTION_CLOSE)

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
    private var core: TimerCore? = null
    private var title = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private var shownKey: List<Any?>? = null
    private val debuggable by lazy { (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }

    private val ticker = object : Runnable {
        override fun run() {
            val c = core ?: return
            play(c.tick(now()))
            if (c.isFinished) releaseWakeLock()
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
                val request = TimerHub.pending.also { TimerHub.pending = null } ?: demoRequest(intent)
                if (request != null) {
                    handler.removeCallbacks(ticker)
                    title = request.first
                    core = request.second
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
            ACTION_RESET -> core?.let { pause(); it.reset(); render() } ?: stopSelf(startId)
            ACTION_CLOSE -> closeTimer(startId)
            else -> if (core == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        releaseWakeLock()
        beeper.release()
        TimerHub.publish(null)
        super.onDestroy()
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun demoRequest(intent: Intent): Pair<String, TimerCore>? {
        val demo = debuggable && runCatching { intent.getBooleanExtra(EXTRA_DEMO, false) }.getOrDefault(false)
        val plan = if (demo) DosePlanner.plan("calfh", "4 × 30 sec") else null
        return plan?.let { "Demo: 4 × 30 sec" to TimerCore.of(it) }
    }

    private fun play(cues: List<TimerCue>) {
        cues.forEach {
            debugLog(it.toString())
            beeper.play(it)
        }
    }

    /** Debug builds only: timestamps for checking cue timing on a device (`adb logcat -s ElasticTimer`). */
    private fun debugLog(what: String) {
        if (debuggable) Log.d(TAG, "$what elapsedRealtime=${now()}")
    }

    private fun resume() {
        val c = core ?: return
        play(c.start(now()))
        if (c.isFinished) releaseWakeLock()
        if (c.isRunning) acquireWakeLock(c.snapshot(now()).let { it.totalMs - it.elapsedMs })
        handler.removeCallbacks(ticker)
        // Publish now, so a TOGGLE sent right after START finds the timer open.
        render()
        c.msUntilNextCue(now())?.let { handler.postDelayed(ticker, it + TICK_SLACK_MS) }
    }

    private fun pause() {
        val c = core ?: return
        handler.removeCallbacks(ticker)
        play(c.stop(now()))
        releaseWakeLock()
        render()
    }

    /** Stops only if no newer command (e.g. a fresh START) has arrived since [startId]. */
    private fun closeTimer(startId: Int) {
        debugLog("close")
        handler.removeCallbacks(ticker)
        releaseWakeLock()
        core = null
        TimerHub.publish(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun acquireWakeLock(remainingMs: Long) {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ElasticTrainer:timer")
            .also { it.setReferenceCounted(false); wakeLock = it }
        // Timeout is a safety net; pause, finish and close release it explicitly.
        lock.acquire(remainingMs.coerceAtLeast(0) + 60_000)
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
        val key = listOf(s.stepIndex, s.stepSecondsLeft, s.countedSeconds.takeIf { s.countUp }, s.running, s.finished)
        if (key == shownKey) return
        shownKey = key
        TimerHub.publish(TimerState(title, s))
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val s = core?.snapshot(now())
        val text = statusText(s)
        val toggleLabel = when {
            s?.running == true -> R.string.timer_action_stop
            s?.finished == true -> R.string.timer_action_again
            else -> R.string.timer_action_start
        }
        // The lock screen gets a generic title: the step label and time left only, no exercise name.
        val public = base(text).setContentTitle(getString(R.string.timer_channel_name)).build()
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

    private fun statusText(s: TimerSnapshot?): String = when {
        s == null -> ""
        s.countUp -> if (s.finished) getString(R.string.timer_times_up) else stopped(getString(R.string.timer_counted, s.countedSeconds), s)
        s.finished -> getString(R.string.timer_done)
        else -> stopped(getString(R.string.timer_step_left, s.stepLabel.orEmpty(), clockText(s.stepSecondsLeft)), s)
    }

    private fun stopped(text: String, s: TimerSnapshot) =
        if (s.running) text else getString(R.string.timer_stopped_suffix, text)

    private fun clockText(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)

    private fun servicePending(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(this, requestCode, intent(this, action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun openAppIntent(): PendingIntent {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().setClassName(this, "com.elasticninja.trainer.MainActivity")
        return PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
