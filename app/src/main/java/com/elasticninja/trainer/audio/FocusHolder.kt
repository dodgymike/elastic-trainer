package com.elasticninja.trainer.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/** The platform side of one focus request; faked in tests. */
interface FocusGate {
    /** True if focus was granted. */
    fun request(): Boolean
    fun abandon()
}

/**
 * Reference-counted holder so a tone and a spoken line at the same moment share one request.
 * The first [acquire] asks for focus (refused means the cue is skipped); the last [release] gives it back.
 */
class FocusHolder(private val gate: FocusGate) {
    private var count = 0

    @Synchronized fun acquire(): Boolean {
        if (count == 0 && !gate.request()) return false
        count++
        return true
    }

    @Synchronized fun release() {
        if (count == 0) {
            Log.w("FocusHolder", "release at count 0 ignored")
            return
        }
        if (--count == 0) gate.abandon()
    }

    companion object {
        @Volatile private var shared: FocusHolder? = null

        /** The process-wide holder used by Beeper and Speaker. */
        fun shared(context: Context): FocusHolder = shared ?: synchronized(this) {
            shared ?: FocusHolder(AndroidFocusGate(context.applicationContext)).also { shared = it }
        }
    }
}

/** One transient may-duck request with navigation-guidance attributes (D10): music dips, not stops. */
class AndroidFocusGate(context: Context) : FocusGate {
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setOnAudioFocusChangeListener { }
        .build()

    override fun request() = audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    override fun abandon() { audio?.abandonAudioFocusRequest(request) }
}

/** Runs a task later; the returned function cancels it. A seam so the linger is testable without a clock. */
fun interface DelayScheduler {
    fun postDelayed(delayMs: Long, task: () -> Unit): () -> Unit
}

class MainDelayScheduler : DelayScheduler {
    private val handler = Handler(Looper.getMainLooper())
    override fun postDelayed(delayMs: Long, task: () -> Unit): () -> Unit {
        val r = Runnable { task() }
        handler.postDelayed(r, delayMs)
        return { handler.removeCallbacks(r) }
    }
}

/**
 * Keeps one [FocusHolder] reference across a run of lines: [hold] cancels a pending release, [releaseSoon]
 * schedules it [lingerMs] later, [releaseNow] gives it back at once.
 */
class LingeringFocus(
    private val holder: FocusHolder,
    private val scheduler: DelayScheduler,
    private val lingerMs: Long = DEFAULT_LINGER_MS,
) {
    private var held = false
    private var generation = 0
    private var cancel: (() -> Unit)? = null

    /** False if focus was refused. */
    @Synchronized fun hold(): Boolean {
        cancelPending()
        if (!held) {
            if (!holder.acquire()) return false
            held = true
        }
        return true
    }

    @Synchronized fun releaseSoon() {
        if (!held) return
        cancelPending()
        val gen = generation
        cancel = scheduler.postDelayed(lingerMs) { releaseIf(gen) }
    }

    @Synchronized fun releaseNow() {
        cancelPending()
        release()
    }

    @Synchronized private fun releaseIf(gen: Int) { if (gen == generation) release() }

    private fun cancelPending() {
        generation++
        cancel?.invoke()
        cancel = null
    }

    private fun release() {
        if (held) {
            held = false
            holder.release()
        }
    }

    companion object { const val DEFAULT_LINGER_MS = 1_500L }
}
