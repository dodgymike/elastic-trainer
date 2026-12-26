package com.elasticninja.trainer.audio

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/** What the session runner needs from a voice; faked in tests. */
interface Voice {
    var muted: Boolean
    fun speak(text: String, flush: Boolean)
    fun shutdown()
}

/**
 * TextToSpeech wrapper. Init is async: lines spoken before it is ready are queued
 * (a flush clears the queue). If TTS is missing or fails, it stays silent instead of crashing.
 */
class Speaker(context: Context) : Voice, TextToSpeech.OnInitListener {

    private val lock = Any()
    private val pending = ArrayDeque<Utterance>()
    private var ready = false
    private var unavailable = false
    private var nextId = 0

    @Volatile override var muted: Boolean = false
        set(value) {
            field = value
            if (value) runCatching { tts?.stop() }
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

    override fun shutdown() {
        synchronized(lock) {
            pending.clear()
            ready = false
            unavailable = true
        }
        runCatching { tts?.stop(); tts?.shutdown() }
    }

    private fun say(engine: TextToSpeech, text: String, flush: Boolean) {
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        runCatching { engine.speak(text, mode, null, "u${nextId++}") }
            .onFailure { Log.w(TAG, "speak failed", it) }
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
