package com.elasticninja.trainer.upload

/** Upload features waiting on the backend (D44). On since the server accepts it (BE-13); tests pass the flag in explicitly. */
object UploadFeatures {
    /**
     * Sends `activity` with each result and queues finished after-run sessions (ET-71). False: uploads are exactly as
     * before (no `activity` field, after-run sessions never queued, no re-ask notice, the old switch text).
     */
    const val SEND_ACTIVITY = true

    /**
     * Queues and sends which programme days are done, and shows the one-time days-done notice (D46). On since the
     * owner approved the notice wording and the server accepts it (ET-80).
     */
    const val SEND_DAYS_DONE = true
}
