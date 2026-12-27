package com.elasticninja.trainer.account

/**
 * The backend base URL and the Google Web OAuth client id, from BuildConfig (D30). The account features exist only
 * when both are set and the URL is allowed: https always, plain http only to the emulator host in a debug build.
 */
data class BackendConfig(val baseUrl: String, val webClientId: String) {
    val enabled: Boolean get() = baseUrl.isNotEmpty() && webClientId.isNotEmpty()

    companion object {
        val NONE = BackendConfig("", "")
        private val DEBUG_HTTP = Regex("http://10\\.0\\.2\\.2(:\\d{1,5})?")

        /** Blank, non-https (outside a debug emulator URL) or malformed values give [NONE]. */
        fun from(url: String, webClientId: String, debug: Boolean): BackendConfig {
            val base = url.trim().trimEnd('/')
            val id = webClientId.trim()
            if (base.isEmpty() || id.isEmpty()) return NONE
            val ok = (base.startsWith("https://") && base.length > "https://".length && !base.contains('?') && !base.contains('#')) ||
                (debug && DEBUG_HTTP.matches(base))
            return if (ok) BackendConfig(base, id) else NONE
        }
    }
}
