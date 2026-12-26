package com.elasticninja.trainer.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/** What the session runner needs from a voice; faked in tests. */
interface Voice {
    var muted: Boolean
    fun speak(text: String, flush: Boolean)
    /** Drops queued lines and stops the one playing (pause, reset, close). */
    fun stop() {}
    fun shutdown()
}

/**
 * TextToSpeech wrapper. Init is async: lines spoken before it is ready are queued
 * (a flush clears the queue). If TTS is missing or fails, it stays silent instead of crashing.
 * Like the timer's tones (D10), speech uses navigation-guidance audio and holds transient may-duck
 * focus only while lines are queued or playing, so music dips instead of stopping.
 */
class Speaker(context: Context) : Voice, TextToSpeech.OnInitListener {

    private val lock = Any()
    private val pending = ArrayDeque<Utterance>()
    private var ready = false
    private var unavailable = false
    private var nextId = 0
    // Utterance ids queued or playing; focus is given back when this empties.
    private val speaking = HashSet<String>()
    private var hasFocus = false

    private val audio: AudioManager? = context.applicationContext.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { }
        .build()

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) = finished(utteranceId)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId)
        override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId)
    }

    @Volatile override var muted: Boolean = false
        set(value) {
            field = value
            if (value) stop()
        }

    private val tts: TextToSpeech? = try {
        TextToSpeech(context.applicationContext, this)
    } catch (t: Throwable) {
        Log.w(TAG, "TextToSpeech unavailable", t)
        unavailable = true
        null
    }

    override fun onInit(status: Int) {
        val engine = tts
        synchronized(lock) {
            if (status != TextToSpeech.SUCCESS || engine == null) {
                unavailable = true
                pending.clear()
                return
            }
            chooseLanguage(engine)
            runCatching {
                engine.setAudioAttributes(attributes)
                engine.setOnUtteranceProgressListener(progress)
            }
            ready = true
            while (pending.isNotEmpty()) {
                val u = pending.removeFirst()
                say(engine, u.text, u.flush)
            }
        }
    }

    override fun speak(text: String, flush: Boolean) {
        if (muted || text.isBlank()) return
        synchronized(lock) {
            if (unavailable) return
            val engine = tts
            if (!ready || engine == null) {
                if (flush) pending.clear()
                pending.addLast(Utterance(text, flush))
                return
            }
            say(engine, text, flush)
        }
    }

    fun speak(utterance: Utterance) = speak(utterance.text, utterance.flush)

    override fun stop() {
        synchronized(lock) {
            pending.clear()
            speaking.clear()
        }
        runCatching { tts?.stop() }
        synchronized(lock) { releaseFocusIfIdle() }
    }

    override fun shutdown() {
        synchronized(lock) {
            pending.clear()
            ready = false
            unavailable = true
        }
        runCatching { tts?.stop(); tts?.shutdown() }
        synchronized(lock) {
            speaking.clear()
            releaseFocusIfIdle()
        }
    }

    /** Called with [lock] held. A line is skipped if focus is refused (e.g. during a call), like the tones. */
    private fun say(engine: TextToSpeech, text: String, flush: Boolean) {
        if (!hasFocus) {
            if (audio != null && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
            hasFocus = audio != null
        }
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        if (flush) speaking.clear()
        val id = "u${nextId++}"
        speaking += id
        val ok = runCatching { engine.speak(text, mode, null, id) == TextToSpeech.SUCCESS }
            .onFailure { Log.w(TAG, "speak failed", it) }
            .getOrDefault(false)
        if (!ok) {
            speaking -= id
            releaseFocusIfIdle()
        }
    }

    private fun finished(id: String?) {
        synchronized(lock) {
            if (id != null) speaking -= id
            releaseFocusIfIdle()
        }
    }

    private fun releaseFocusIfIdle() {
        if (hasFocus && speaking.isEmpty()) {
            audio?.abandonAudioFocusRequest(focus)
            hasFocus = false
        }
    }

    private fun chooseLanguage(engine: TextToSpeech) {
        runCatching {
            val result = engine.setLanguage(Locale.getDefault())
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.US)
            }
        }
    }

    private companion object { const val TAG = "Speaker" }
}
