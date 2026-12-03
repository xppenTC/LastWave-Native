package com.lastwave.app.data.zarz

import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The broker can't serve this track now (busy, down, or wants its captcha again): the resolver
 * stops asking this source for the track instead of minting ticket after ticket.
 */
open class ZarzBusy(message: String) : Exception(message)

/** The broker wants its one-time captcha again before it answers. */
class VerificationRequired : ZarzBusy("Verification required")

class ZarzException(message: String) : Exception(message)

/**
 * A signed session with the `api.zarz.moe` broker that Mornye's Tidal and Qobuz extensions
 * stream through (protocol from github.com/mornyeapp/Mornye `signed_session/`, LGPL-3.0, as
 * ported by Laya).
 *
 * `/bootstrap` hands back a session or a captcha URL; the captcha redirects to [CALLBACK] with a
 * `grant` that `/session/exchange` trades for a session id and secret. Every later call is
 * HMAC-signed with a key that rolls every [WINDOW_SECONDS]. The broker scopes a session to
 * [appVersion], so each provider holds its own.
 */
class ZarzSession(
    private val appVersion: String,
    private val prefs: SharedPreferences,
    private val http: OkHttpClient,
) {
    private data class Record(
        val installId: String = randomHex(16),
        val id: String = "",
        val secret: String = "",
        val expiresAt: String = "",
    ) {
        fun expiry(): Instant? = expiresAt.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        fun usable(now: Instant = Instant.now()) = id.isNotBlank() && secret.isNotBlank() && (expiry()?.let { now < it } ?: true)
        fun cleared() = copy(id = "", secret = "", expiresAt = "")
    }

    private val key = "session_" + appVersion.substringBefore('@')
    private val mutex = Mutex()
    private var record = load()
    private val _verified = MutableStateFlow(record.usable())

    /** A usable session is held; the provider is silent until it is. */
    val verified: StateFlow<Boolean> get() = _verified

    private fun load(): Record = prefs.getString(key, null)
        ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        ?.let { Record(it.str("install_id").ifBlank { randomHex(16) }, it.str("session_id"), it.str("session_secret"), it.str("expires_at")) }
        ?: Record()

    private fun save(next: Record) {
        record = next
        prefs.edit().putString(
            key,
            buildJsonObject {
                put("install_id", next.installId)
                put("session_id", next.id)
                put("session_secret", next.secret)
                put("expires_at", next.expiresAt)
            }.toString(),
        ).apply()
        _verified.value = next.usable()
    }

    /** Drops the session (the source was removed, or the broker refused it). */
    fun forget() = save(record.cleared())

    /** Called once when a held session ends or is refused, so the listener learns why lossless stopped. */
    @Volatile var onLost: () -> Unit = {}

    /**
     * The broker blocks a client (by IP) with a Retry-After that can run to hours; each request
     * during it only extends the block. As Mornye's tidal-web does, nothing is sent until it ends.
     */
    @Volatile private var blockedUntil = 0L

    private suspend fun lose(stale: Record) {
        val lost = mutex.withLock { (record == stale && stale.id.isNotBlank()).also { if (it) forget() } }
        if (lost) onLost()
    }

    /** Re-reads expiry: a session that ran out while the app slept reads as unverified. */
    fun check() {
        _verified.value = record.usable()
    }

    /** The captcha page to open, or "" when the broker granted a session outright. */
    suspend fun verificationUrl(): String = mutex.withLock {
        val (code, body) = send("GET", "$BASE/bootstrap?app_version=${enc(appVersion)}&install_id=${record.installId}", null, emptyMap())
        if (code !in 200..299 || body == null) throw ZarzException("Verification service returned HTTP $code")
        if (body.str("session_id").isNotBlank() && body.str("session_secret").isNotBlank()) {
            save(record.copy(id = body.str("session_id"), secret = body.str("session_secret"), expiresAt = body.str("expires_at")))
            return ""
        }
        body.str("auth_url").ifBlank { body.str("challenge_url") }.ifBlank {
            body.str("challenge_id").takeIf { it.isNotBlank() }
                ?.let { "$BASE/challenge?id=${enc(it)}&cb=${enc("$CALLBACK?cb_version=v2grant")}" }
                ?: throw ZarzException("Verification service returned neither a session nor a challenge")
        }
    }

    /** Trades the grant from the captcha callback for a session. */
    suspend fun completeGrant(grant: String) = mutex.withLock {
        val text = buildJsonObject {
            put("grant", grant)
            put("install_id", record.installId)
            put("app_version", appVersion)
            put("platform", PLATFORM)
        }.toString()
        val (code, body) = send("POST", "$BASE/session/exchange", text, emptyMap())
        if (code !in 200..299 || body == null) throw ZarzException("Verification was not accepted (HTTP $code)")
        if (body.str("session_id").isBlank() || body.str("session_secret").isBlank()) throw ZarzException("Verification response held no session")
        save(record.copy(id = body.str("session_id"), secret = body.str("session_secret"), expiresAt = body.str("expires_at")))
        Log.i(TAG, "$appVersion: verified until ${record.expiresAt.ifBlank { "?" }}")
    }

    suspend fun post(path: String, body: JsonObject, headers: Map<String, String> = emptyMap()): JsonObject =
        call("POST", path, body.toString(), headers)

    /** [path] may carry a query, which (as in Mornye) is not part of the signature. */
    suspend fun get(path: String): JsonObject = call("GET", path, null, emptyMap())

    private suspend fun call(method: String, path: String, text: String?, headers: Map<String, String>): JsonObject {
        refreshIfDue()
        var providerRetries = 0
        var waited = false
        while (true) {
            val current = record
            if (!current.usable()) {
                lose(current)
                throw VerificationRequired()
            }
            val wait = blockedUntil - System.currentTimeMillis()
            if (wait > 0) throw ZarzBusy("Broker asked to wait, next try in ${wait / 1000 + 1}s (no request sent)")
            val signed = signedHeaders(
                current.id, current.secret, appVersion, method, "/v2" + path.substringBefore('?'),
                text.orEmpty(), System.currentTimeMillis(), randomHex(12),
            )
            val (code, body, retryAfter) = send(method, BASE + path, text, signed + headers)
            val error = body?.str("code")?.uppercase().orEmpty()
            when {
                code in 200..299 && body != null -> return body
                code == 503 && error == "PROVIDER_UNAVAILABLE" && body?.str("origin")?.lowercase() == "provider" && providerRetries < 2 -> {
                    providerRetries++
                    delay(PROVIDER_RETRY_MS)
                }
                (code == 401 && error == "SESSION_INVALID") || (code == 428 && error == "VERIFY_REQUIRED") -> {
                    lose(current)
                    throw VerificationRequired()
                }
                // Mornye waits a short Retry-After and asks again; only a long one blocks the client.
                (code == 429 || code >= 500) && retryAfter in 1..SHORT_WAIT_S && !waited -> {
                    waited = true
                    delay(retryAfter * 1000)
                }
                else -> {
                    val message = "HTTP $code for $path" + body?.str("error")?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                    // "Server busy" / "Temporarily unavailable": every retry for the next candidate or tier
                    // would mint another ticket (a 503 storm of ~30 calls a second was measured).
                    if (code != 429 && code < 500) throw ZarzException(message)
                    if (retryAfter > 0) blockedUntil = System.currentTimeMillis() + minOf(retryAfter, MAX_WAIT_S) * 1000
                    throw ZarzBusy(message)
                }
            }
        }
    }

    /** Mornye renews in a session's last hour, without a captcha; a failure keeps the old one. */
    private suspend fun refreshIfDue() = mutex.withLock {
        val expiry = record.expiry() ?: return@withLock
        if (!record.usable() || Duration.between(Instant.now(), expiry) > Duration.ofHours(1)) return@withLock
        val text = buildJsonObject { put("install_id", record.installId) }.toString()
        runCatching {
            val signed = signedHeaders(record.id, record.secret, appVersion, "POST", "/v2/session/refresh", text, System.currentTimeMillis(), randomHex(12))
            val (code, body) = send("POST", "$BASE/session/refresh", text, signed)
            if (code in 200..299 && body != null) {
                save(
                    record.copy(
                        id = body.str("session_id").ifBlank { record.id },
                        secret = body.str("session_secret").ifBlank { record.secret },
                        expiresAt = body.str("expires_at").ifBlank { record.expiresAt },
                    ),
                )
            } else {
                Log.w(TAG, "$appVersion: session refresh returned HTTP $code")
            }
        }.onFailure { Log.w(TAG, "$appVersion: session refresh failed: ${it.message}") }
    }

    /** Code, JSON answer (error bodies too), and the seconds the broker asked to wait (0 if none). */
    private suspend fun send(method: String, url: String, body: String?, headers: Map<String, String>): Triple<Int, JsonObject?, Long> {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .method(method, body?.toRequestBody(JSON_TYPE))
            .build()
        val started = System.nanoTime()
        val call = "$appVersion $method ${url.substringAfter(BASE).substringBefore('?')}"
        fun ms() = (System.nanoTime() - started) / 1_000_000
        val (code, text, retryHeader) = try {
            http.newCall(request).awaitText()
        } catch (e: CancellationException) {
            Log.i(TAG, "$call cancelled after ${ms()}ms")
            throw e
        }
        val parsed = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
        val retryAfter = retryHeader?.trim()?.toLongOrNull() ?: parsed?.str("retry_after_seconds")?.toLongOrNull() ?: 0L
        // The broker is the slow part of a Tidal / Qobuz play; this is how to see it.
        val said = if (code in 200..299 || parsed == null) "" else listOf("code", "origin", "action").map { parsed.str(it) }.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.joinToString(" ", " [", "]").orEmpty()
        Log.i(TAG, "$call -> HTTP $code$said${if (retryAfter > 0) " retry-after=${retryAfter}s" else ""} in ${ms()}ms")
        return Triple(code, parsed, retryAfter)
    }

    companion object {
        private const val TAG = "LastWaveZarz"
        const val BASE = "https://api.zarz.moe/v2"

        /** Where the captcha page sends its grant. Never opened by the OS: the WebView catches it. */
        const val CALLBACK = "mornye://session-grant"

        /**
         * The broker answers Mornye's clients; Laya sends the same.
         * shortcut: pinned to Mornye 5.4.0, bump it if the broker starts refusing older versions.
         */
        const val USER_AGENT = "Mornye/5.4.0"
        private const val SCHEME = "ZARZ-HMAC-V1"
        private const val PLATFORM = "extension"
        private const val WINDOW_SECONDS = 300L
        private const val PROVIDER_RETRY_MS = 1_500L

        /** Mornye's cap: a client that moved to another network recovers without waiting hours. */
        private const val MAX_WAIT_S = 15 * 60L
        private const val SHORT_WAIT_S = 2L
        private val JSON_TYPE = "application/json".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        internal fun JsonObject.str(name: String): String = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()

        /**
         * Code, body (error bodies included: they carry the broker's error code) and Retry-After. Cancelling the
         * caller cancels the call: a blocking execute kept an Order-mode turn waiting for the broker
         * long after its time was up.
         */
        internal suspend fun Call.awaitText(): Triple<Int, String, String?> = suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use { Triple(it.code, it.body?.string().orEmpty(), it.header("Retry-After")) } }
                    result.fold(continuation::resume, continuation::resumeWithException)
                }
            })
        }

        /**
         * [block]'s result, its failure as a Result; a cancellation of this coroutine (the Order
         * mode's turn ran out) still cancels instead of reading as a miss.
         */
        internal suspend inline fun <T> attempt(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (e: Exception) {
            if (e is CancellationException) currentCoroutineContext().ensureActive()
            Result.failure(e)
        }

        private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

        /** The `grant` on a captcha callback, or null when [url] is not one. */
        fun grantFrom(url: String): String? {
            if (!url.startsWith(CALLBACK)) return null
            return url.substringAfter('?', "").split('&')
                .firstOrNull { it.startsWith("grant=") }
                ?.removePrefix("grant=")
                ?.let { URLDecoder.decode(it, "UTF-8") }
                ?.takeIf { it.isNotBlank() }
        }

        /** Hex SHA-256, as the broker hashes ticket resources and bodies. */
        fun sha256Hex(text: String): String = text.encodeUtf8().sha256().hex()

        /** Mornye's `protocol::signed_headers`; pure so it can be checked against fixed inputs. */
        fun signedHeaders(
            sessionId: String,
            sessionSecret: String,
            appVersion: String,
            method: String,
            path: String,
            body: String,
            nowMs: Long,
            nonce: String,
        ): Map<String, String> {
            val timestamp = Instant.ofEpochMilli(nowMs).toString().substringBefore('.').removeSuffix("Z") +
                "." + (nowMs % 1000).toString().padStart(3, '0') + "Z"
            val hash = sha256Hex(body)
            val rolling = hmac(sessionSecret, "${(nowMs / 1000) / WINDOW_SECONDS}:$sessionId")
            val signing = listOf(SCHEME, method, path, "", hash, timestamp, nonce, sessionId, appVersion, PLATFORM).joinToString("\n")
            return mapOf(
                "Session" to sessionId,
                "Timestamp" to timestamp,
                "Nonce" to nonce,
                "Body-SHA256" to hash,
                "Signature" to hmac(rolling, signing),
                "App-Version" to appVersion,
                "Platform" to PLATFORM,
            ).mapKeys { "X-Zarz-" + it.key }
        }

        private fun hmac(key: String, message: String): String =
            message.encodeUtf8().hmacSha256(key.encodeUtf8()).base64Url().trimEnd('=')

        private fun randomHex(bytes: Int): String =
            (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(bytes * 2)
    }
}
