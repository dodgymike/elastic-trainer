package com.elasticninja.trainer.timer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.elasticninja.trainer.audio.FocusHolder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * Plays the designer's timer tones (sine + fast decay) and vibrations. Each tone takes a count on the
 * shared may-duck [FocusHolder] (one request across tones and speech) and gives it back when the tone ends.
 */
class Beeper(context: Context, private val focus: FocusHolder = FocusHolder.shared(context)) {
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    private val main = Handler(Looper.getMainLooper())
    // Navigation-guidance usage: not muted by the silent ringer, follows headphones, ducks music (D10).
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val vibrationAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val live = mutableListOf<AudioTrack>()

    // The designer's four tones, rendered once: last-3 beep, work start, rest start, end.
    private val beepPcm = pcm(660.0, 100)
    private val workPcm = pcm(880.0, 350)
    private val restPcm = pcm(523.0, 350)
    private val endPcm = pcm(1046.0, 700)

    fun play(cue: TimerCue) {
        when (cue) {
            is TimerCue.Beep -> tone(beepPcm)
            is TimerCue.StepChange -> {
                tone(if (cue.isWork) workPcm else restPcm)
                vibrate(longArrayOf(0, 150))
            }
            TimerCue.Finished -> {
                tone(endPcm)
                vibrate(longArrayOf(0, 200, 100, 200))
            }
            // The service's voice speaks these; no tone.
            is TimerCue.Rep, is TimerCue.Speak -> Unit
        }
    }

    private fun tone(pcm: ShortArray) {
        // The shared holder makes one request for overlapping cues; skip the tone if focus is refused (a call).
        if (!focus.acquire()) return
        val track = runCatching { buildTrack(pcm) }.getOrNull()
        if (track == null) {
            focus.release()
            return
        }
        live += track
        runCatching { track.play() }
        main.postDelayed({
            runCatching { track.release() }
            live -= track
            focus.release()
        }, pcm.size * 1000L / RATE + 80L)
    }

    private fun buildTrack(pcm: ShortArray): AudioTrack {
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track.write(pcm, 0, pcm.size)
        return track
    }

    private fun vibrate(pattern: LongArray) {
        val v = vibrator?.takeIf { it.hasVibrator() } ?: return
        val effect = VibrationEffect.createWaveform(pattern, -1)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(effect, vibrationAttributes)
            }
        }
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        repeat(live.size) { focus.release() }
        live.forEach { runCatching { it.release() } }
        live.clear()
    }

    private companion object {
        const val RATE = 44_100

        /** A sine tone with an exponential fade from 0.5 to ~0.001, like the web page's gain ramp. */
        fun pcm(hz: Double, ms: Int): ShortArray {
            val n = RATE * ms / 1000
            val k = ln(500.0) / n
            return ShortArray(n) { i -> (sin(2 * PI * hz * i / RATE) * 0.5 * exp(-k * i) * Short.MAX_VALUE).toInt().toShort() }
        }
    }
}
