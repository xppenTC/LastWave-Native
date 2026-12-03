package com.lastwave.app.data.zarz

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZarzBrokerErrorsTest {
    private var calls = 0

    /** A session held in prefs, and a broker that answers every call with [code] / [body]. */
    private fun session(code: Int, body: String, retryAfter: String? = null): ZarzSession {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns
            """{"install_id":"i","session_id":"s","session_secret":"k","expires_at":"2099-01-01T00:00:00Z"}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .apply { retryAfter?.let { header("Retry-After", it) } }
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return ZarzSession("tidal-web@1.2.5", prefs, http)
    }

    private fun failureOf(s: ZarzSession): Throwable =
        runBlocking { runCatching { s.post("/tickets", buildJsonObject {}) }.exceptionOrNull()!! }

    @Test fun aBusyBrokerStopsTheSourceForTheTrack() {
        val error = failureOf(session(503, """{"error":"Temporarily unavailable"}"""))
        assertTrue(error is ZarzBusy)
        assertFalse(error is VerificationRequired)
        assertTrue(failureOf(session(429, """{"error":"Server busy"}""")) is ZarzBusy)
    }

    @Test fun aBlockIsWaitedOutWithoutAskingAgain() {
        val s = session(429, """{"error":"Temporarily blocked"}""", retryAfter = "3600")
        assertTrue(failureOf(s) is ZarzBusy)
        val again = failureOf(s)
        assertTrue(again is ZarzBusy)
        assertTrue(again.message!!.contains("no request sent"))
        assertEquals(1, calls)
    }

    @Test fun aShortWaitIsWaitedOutAndAskedOnceMore() {
        assertTrue(failureOf(session(429, """{"error":"Server busy, retry shortly"}""", retryAfter = "1")) is ZarzBusy)
        assertEquals(2, calls)
    }

    @Test fun aBadRequestIsNotBusy() {
        assertFalse(failureOf(session(404, """{"error":"Upstream request failed"}""")) is ZarzBusy)
    }

    @Test fun aRefusedSessionIsDroppedAndReportedOnce() {
        val s = session(428, """{"code":"VERIFY_REQUIRED"}""")
        var lost = 0
        s.onLost = { lost++ }
        assertTrue(failureOf(s) is VerificationRequired)
        assertTrue(failureOf(s) is VerificationRequired)
        assertFalse(s.verified.value)
        assertEquals(1, lost)
    }
}
