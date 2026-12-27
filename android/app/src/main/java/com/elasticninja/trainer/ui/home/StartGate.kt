package com.elasticninja.trainer.ui.home

/** The two post-run routines a start choice can open (ET-69); [key] is the value handed to the post-run screen. */
enum class PostRunSession(val key: String) { FULL("full"), SHORT("short") }

/** Start-screen switches. [POST_RUN] hides the two post-run choices until ET-70's routine screen turns it on. */
object StartFeatures {
    val POST_RUN: Boolean = false
}

/** Whether the "What do you want to do?" chooser opens the app, kept free of Compose so it is unit-tested (D39). */
object StartGate {
    /**
     * [saved] is the decision kept in saved state (rememberSaveable; null on a fresh open: cold start or a destroyed activity), so
     * rotation and a return from the background keep the screen the user was on. A fresh open shows the chooser
     * unless a timer or "Run whole day" is open ([timerActive]), when the app goes straight back to it.
     */
    fun showChooser(saved: Boolean?, timerActive: Boolean): Boolean = saved ?: !timerActive
}
