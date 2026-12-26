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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.elasticninja.trainer.R
import com.elasticninja.trainer.engine.TimerPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the UI observes: null when no timer is open. */
data class TimerState(val title: String, val plan: TimerPlan, val snapshot: TimerSnapshot)

/** Process-wide holder between [TimerService] and the UI (plans are not Parcelable). */
object TimerHub {
    private val mutable = MutableStateFlow<TimerState?>(null)
    val state: StateFlow<TimerState?> = mutable.asStateFlow()

    internal fun publish(value: TimerState?) { mutable.value = value }

    @Volatile internal var pending: Pair<String, TimerPlan>? = null
}

/**
 * Foreground service that keeps a [StepClock] ticking (~200 ms) with a partial wake lock while it
 * runs, so cues play with the screen locked. Time comes from elapsedRealtime, which counts deep sleep.
 */
class TimerService : Service() {

    companion object {
        const val ACTION_START = "com.elasticninja.trainer.timer.START"
        const val ACTION_TOGGLE = "com.elasticninja.trainer.timer.TOGGLE"
        const val ACTION_RESET = "com.elasticninja.trainer.timer.RESET"
        const val ACTION_CLOSE = "com.elasticninja.trainer.timer.CLOSE"
        /** Debuggable builds only: start a demo 4 × 30 sec timer. */
        const val EXTRA_DEMO = "demo"
        const val NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"

        private const val CHANNEL_ID = "timer"
        private const val NOTIFICATION_ID = 25
        private const val TICK_MS = 200L

        fun start(context: Context, title: String, plan: TimerPlan) {
            TimerHub.pending = title to plan
            ContextCompat.startForegroundService(context, intent(context, ACTION_START))
        }

        fun toggle(context: Context) = send(context, ACTION_TOGGLE)
        fun reset(context: Context) = send(context, ACTION_RESET)
        fun close(context: Context) = send(context, ACTION_CLOSE)

        /** True when the activity should request [NOTIFICATION_PERMISSION] (Android 13+). */
        fun needsNotificationPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, NOTIFICATION_PERMISSION) != PackageManager.PERMISSION_GRANTED

        private fun send(context: Context, action: String) {
            if (TimerHub.state.value != null) context.startService(intent(context, action))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, TimerService::class.java).setAction(action)
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var beeper: Beeper
    private var clock: StepClock? = null
    private var plan: TimerPlan? = null
    private var title = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private var shownKey: List<Any?>? = null

    private val ticker = object : Runnable {
        override fun run() {
            val c = clock ?: return
            c.tick(now()).forEach(beeper::play)
            if (c.isFinished) releaseWakeLock()
            render()
            if (c.isRunning) handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        beeper = Beeper(this)
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.timer_channel_name), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.timer_channel_description)
        channel.setSound(null, null)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val request = TimerHub.pending.also { TimerHub.pending = null }
                    ?: demoRequest(intent)
                if (request != null) {
                    handler.removeCallbacks(ticker)
                    title = request.first
                    plan = request.second
                    clock = StepClock(request.second)
                }
                // Always go foreground after startForegroundService, even to bail out.
                goForeground()
                if (clock == null) closeTimer() else resume()
            }
            ACTION_TOGGLE -> clock?.let { if (it.isRunning) pause() else resume() } ?: stopSelf()
            ACTION_RESET -> clock?.let { pause(); it.reset(); render() } ?: stopSelf()
            ACTION_CLOSE -> closeTimer()
            else -> if (clock == null) stopSelf()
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

    private fun demoRequest(intent: Intent): Pair<String, TimerPlan>? {
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return if (debuggable && intent.getBooleanExtra(EXTRA_DEMO, false)) "Demo: 4 × 30 sec" to setsPlan(4, 30) else null
    }

    private fun resume() {
        val c = clock ?: return
        c.start(now()).forEach(beeper::play)
        if (c.isRunning) acquireWakeLock(c.totalMs - c.elapsedMs(now()))
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun pause() {
        val c = clock ?: return
        handler.removeCallbacks(ticker)
        c.stop(now()).forEach(beeper::play)
        releaseWakeLock()
        render()
    }

    private fun closeTimer() {
        handler.removeCallbacks(ticker)
        releaseWakeLock()
        clock = null
        plan = null
        TimerHub.publish(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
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

    private fun goForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    /** Publishes state every tick; re-posts the notification only when its text changes (~1 Hz). */
    private fun render() {
        val c = clock ?: return
        val p = plan ?: return
        val s = c.snapshot(now())
        TimerHub.publish(TimerState(title, p, s))
        val key = listOf(s.stepIndex, s.stepSecondsLeft, s.countedSeconds.takeIf { p is TimerPlan.CountUp }, s.running, s.finished)
        if (key == shownKey) return
        shownKey = key
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val c = clock
        val s = c?.snapshot(now())
        val text = when {
            s == null -> ""
            plan is TimerPlan.CountUp ->
                if (s.finished) getString(R.string.timer_times_up) else stopped(getString(R.string.timer_counted, s.countedSeconds), s)
            s.finished -> getString(R.string.timer_done)
            else -> stopped(getString(R.string.timer_step_left, s.stepLabel.orEmpty(), clockText(s.stepSecondsLeft)), s)
        }
        val toggleLabel = when {
            s?.running == true -> R.string.timer_action_stop
            s?.finished == true -> R.string.timer_action_again
            else -> R.string.timer_action_start
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(toggleLabel), servicePending(ACTION_TOGGLE, 1))
            .addAction(0, getString(R.string.timer_action_close), servicePending(ACTION_CLOSE, 2))
            .build()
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
