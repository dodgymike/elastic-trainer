package com.elasticninja.trainer.account

import org.junit.Assert.*
import org.junit.Test

class BackendConfigTest {
    private val id = "123-abc.apps.googleusercontent.com"

    @Test fun blankValuesHideTheAccountFeatures() {
        assertFalse(BackendConfig.from("", "", debug = true).enabled)
        assertFalse(BackendConfig.from("https://api.trainer-dev.elasticninja.com", "", debug = true).enabled)
        assertFalse(BackendConfig.from("", id, debug = true).enabled)
        assertFalse(BackendConfig.from("  ", "  ", debug = false).enabled)
    }

    @Test fun httpsWithBothValuesIsEnabled() {
        val c = BackendConfig.from("https://api.trainer-dev.elasticninja.com/", id, debug = false)
        assertTrue(c.enabled)
        assertEquals("https://api.trainer-dev.elasticninja.com", c.baseUrl)
        assertEquals(id, c.webClientId)
    }

    @Test fun plainHttpIsRefusedOutsideTheDebugEmulatorHost() {
        assertFalse(BackendConfig.from("http://10.0.2.2:8080", id, debug = false).enabled)
        assertFalse(BackendConfig.from("http://api.trainer-dev.elasticninja.com", id, debug = true).enabled)
        assertFalse(BackendConfig.from("http://10.0.2.2.example.com", id, debug = true).enabled)
        assertTrue(BackendConfig.from("http://10.0.2.2:8080", id, debug = true).enabled)
    }

    @Test fun malformedUrlsAreRefused() {
        assertFalse(BackendConfig.from("https://", id, debug = false).enabled)
        assertFalse(BackendConfig.from("https://x.example?y=1", id, debug = false).enabled)
        assertFalse(BackendConfig.from("ftp://x.example", id, debug = true).enabled)
    }
}
