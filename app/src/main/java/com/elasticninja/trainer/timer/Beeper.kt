package com.elasticninja.trainer.timer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * Plays the designer's timer tones (sine + fast decay) and vibrations. Each tone takes transient
 * may-duck focus, so music dips instead of stopping, and gives it back when the tone ends.
 */
class Beeper(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { }
        .build()
    private val live = mutableListOf<AudioTrack>()

    fun play(cue: TimerCue) {
        when (cue) {
            is TimerCue.Beep -> tone(660.0, 100)
            is TimerCue.StepChange -> {
                tone(if (cue.isWork) 880.0 else 523.0, 350)
                vibrate(longArrayOf(0, 150))
            }
            TimerCue.Finished -> {
                tone(1046.0, 700)
                vibrate(longArrayOf(0, 200, 100, 200))
            }
        }
    }

    private fun tone(hz: Double, ms: Int) {
        val track = runCatching { buildTrack(hz, ms) }.getOrNull() ?: return
        if (live.isEmpty()) audio?.requestAudioFocus(focus)
        live += track
        runCatching { track.play() }
        main.postDelayed({
            runCatching { track.release() }
            live -= track
            if (live.isEmpty()) audio?.abandonAudioFocusRequest(focus)
        }, ms + 80L)
    }

    private fun buildTrack(hz: Double, ms: Int): AudioTrack {
        val rate = 44_100
        val n = rate * ms / 1000
        // Exponential fade from 0.5 to ~0.001 over the tone, like the web page's gain ramp.
        val k = ln(500.0) / n
        val pcm = ShortArray(n) { i -> (sin(2 * PI * hz * i / rate) * 0.5 * exp(-k * i) * Short.MAX_VALUE).toInt().toShort() }
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(n * 2)
            .build()
        track.write(pcm, 0, n)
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
                v.vibrate(effect, attributes)
            }
        }
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        if (live.isNotEmpty()) audio?.abandonAudioFocusRequest(focus)
        live.forEach { runCatching { it.release() } }
        live.clear()
    }
}
