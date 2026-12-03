package com.lastwave.app.data.zarz

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ZarzSessionTest {

    /** Same fixed inputs and expected values as Laya's test of Mornye's `protocol::signed_headers`. */
    @Test fun signsLikeMornye() {
        val headers = ZarzSession.signedHeaders(
            sessionId = "sess_abc",
            sessionSecret = "s3cret",
            appVersion = "tidal-web@1.2.5",
            method = "POST",
            path = "/v2/dl/tid",
            body = """{"id":"1"}""",
            nowMs = 1763600000123,
            nonce = "0123456789abcdef01234567",
        )
        assertEquals("2025-11-20T00:53:20.123Z", headers["X-Zarz-Timestamp"])
        assertEquals("5811967f540d300d249ab30ae681359a7815fdb5d3dc71a94be1d491006a6b27", headers["X-Zarz-Body-SHA256"])
        assertEquals("-Sc29Qr3jhQm3NKVc0iNBUBdh8cTtk6NkgQw9GLRd6I", headers["X-Zarz-Signature"])
        assertEquals("extension", headers["X-Zarz-Platform"])
    }

    /** A whole second has no fraction in Instant.toString(); the timestamp must still carry ".000". */
    @Test fun timestampKeepsMillisOnAWholeSecond() {
        val headers = ZarzSession.signedHeaders("s", "k", "v", "GET", "/v2/x", "", 1763600000000, "n")
        assertEquals("2025-11-20T00:53:20.000Z", headers["X-Zarz-Timestamp"])
    }

    @Test fun readsGrantFromCallbackOnly() {
        assertEquals("gr_4/56", ZarzSession.grantFrom("mornye://session-grant?cb_version=v2grant&state=n&grant=gr_4%2F56"))
        assertNull(ZarzSession.grantFrom("mornye://session-grant?state=n"))
        assertNull(ZarzSession.grantFrom("https://evil.example/?grant=x"))
    }

    /** The Order mode's turn running out must stop the call, not read as a miss and go on. */
    @Test fun aTurnThatRunsOutCancelsInsteadOfReadingAsAMiss() = runBlocking {
        var wentOn = false
        val result = withTimeoutOrNull(50) {
            ZarzSession.attempt { delay(1_000); 1 }.also { wentOn = true }
        }
        assertNull(result)
        assertFalse(wentOn)
    }

    @Test fun aFailureStaysAResult() = runBlocking {
        assertTrue(ZarzSession.attempt<Int> { error("broker down") }.isFailure)
    }
}
