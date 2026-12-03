package com.lastwave.app.data.zarz

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lastwave.app.data.addon.AddonEndpoint
import com.lastwave.app.data.addon.AddonStream
import com.lastwave.app.data.addon.AddonTrack
import com.lastwave.app.data.zarz.ZarzSession.Companion.attempt
import com.lastwave.app.data.zarz.ZarzSession.Companion.awaitText
import com.lastwave.app.data.zarz.ZarzSession.Companion.str
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Tidal and Qobuz as built-in lossless sources: catalogue search against each service's public
 * web API, streams through the broker Mornye's extensions use ([ZarzSession]). Ported from
 * Mornye's `tidal-web` / `qobuz-web` extensions as Laya does it (LGPL-3.0).
 *
 * They live in the addon list as `zarz://tidal` / `zarz://qobuz`, so the Order / Race mode, the
 * reorder arrows and the enable switch work for them exactly as for an HTTP addon.
 */
object Zarz {
    const val SCHEME = "zarz://"

    @Volatile private var providers: Map<String, ZarzProvider> = emptyMap()

    fun init(context: Context) {
        if (providers.isNotEmpty()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
        providers = listOf(TidalProvider(prefs, http), QobuzProvider(prefs, http)).associateBy { it.url }
        val main = Handler(Looper.getMainLooper())
        val app = context.applicationContext
        providers.values.forEach { p ->
            p.session.onLost = {
                main.post { Toast.makeText(app, "${p.label}: verify again in Provider Modules for lossless", Toast.LENGTH_LONG).show() }
            }
        }
    }

    fun isZarz(url: String) = url.trim().startsWith(SCHEME, ignoreCase = true)

    fun provider(url: String): ZarzProvider? = providers[url.trim().lowercase()]

    val all: List<ZarzProvider> get() = providers.values.toList()

    /** Session store; excluded from cloud backup in `backup_rules.xml` / `data_extraction_rules.xml`. */
    const val PREFS = "zarz_sessions"
}

sealed class ZarzProvider(
    val id: String,
    val label: String,
    appVersion: String,
    prefs: SharedPreferences,
    protected val http: OkHttpClient,
) : AddonEndpoint {
    val url = Zarz.SCHEME + id
    val session = ZarzSession(appVersion, prefs, http)

    /** One-use ticket the broker wants before a stream call, bound to the track asked for. */
    protected suspend fun ticket(provider: String, resource: String): String {
        val payload = session.post(
            "/tickets",
            buildJsonObject {
                put("capability", "download_ticket")
                put("provider", provider)
                put("resource_hash", ZarzSession.sha256Hex("$provider:track:${resource.lowercase()}"))
            },
        )
        return payload.str("ticket_id").ifBlank { payload.str("ticket") }.ifBlank { throw ZarzException("Ticket response held no ticket") }
    }

    /** A plain (unsigned) catalogue call: the HTTP code and the JSON answer, if any. */
    protected suspend fun fetch(request: Request.Builder): Pair<Int, JsonObject?> {
        val (code, text) = http.newCall(
            request.header("Accept", "application/json").header("User-Agent", ZarzSession.USER_AGENT).build(),
        ).awaitText()
        return code to if (code in 200..299) runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() else null
    }

    protected fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject
    protected fun JsonObject.arr(name: String): JsonArray? = this[name] as? JsonArray
    protected fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.intOrNull
    protected fun JsonObject.num(name: String): Double? = (this[name] as? JsonPrimitive)?.doubleOrNull
    protected fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

private class TidalProvider(prefs: SharedPreferences, http: OkHttpClient) :
    ZarzProvider("tidal", "Tidal", "tidal-web@1.2.5", prefs, http) {

    private val tokenLock = Mutex()
    private var token = ""
    private var tokenExpiresAtMs = 0L

    /** Tidal's signed-out web client: its search answers nothing else since 2026-11-20. */
    private suspend fun accessToken(): String = tokenLock.withLock {
        if (token.isNotBlank() && System.currentTimeMillis() < tokenExpiresAtMs) return token
        val form = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("client_secret", CLIENT_KEY)
            .add("grant_type", "client_credentials")
            .build()
        val (code, body) = fetch(Request.Builder().url("https://auth.tidal.com/v1/oauth2/token").post(form))
        token = body?.str("access_token")?.ifBlank { null } ?: throw ZarzException("Tidal token request failed (HTTP $code)")
        tokenExpiresAtMs = System.currentTimeMillis() + ((body.int("expires_in") ?: 3600) - 60).coerceAtLeast(60) * 1000L
        token
    }

    override suspend fun search(query: String, quality: String, atmos: Boolean, warmTarget: String?): Result<List<AddonTrack>> = attempt {
        val url = "$API/search/tracks?query=${enc(query)}&limit=$LIMIT&offset=0&countryCode=US&locale=en_US&deviceType=BROWSER"
        val (code, body) = fetch(Request.Builder().url(url).header("Authorization", "Bearer ${accessToken()}"))
        if (code == 401) tokenLock.withLock { token = "" }
        val items = body?.arr("items") ?: throw ZarzException("Tidal search failed (HTTP $code)")
        items.mapNotNull { element ->
            val track = element as? JsonObject ?: return@mapNotNull null
            if (track.str("streamReady") == "false") return@mapNotNull null
            val version = track.str("version")
            val tags = track.obj("mediaMetadata")?.arr("tags")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            AddonTrack(
                id = track.str("id").ifBlank { return@mapNotNull null },
                title = track.str("title") + if (version.isNotBlank()) " ($version)" else "",
                artist = track.arr("artists")?.mapNotNull { (it as? JsonObject)?.str("name") }?.joinToString(", ")?.ifBlank { null }
                    ?: track.obj("artist")?.str("name").orEmpty(),
                album = track.obj("album")?.str("title").orEmpty(),
                duration = track.num("duration") ?: 0.0,
                audioQuality = if ("HIRES_LOSSLESS" in tags) "HI_RES_LOSSLESS" else track.str("audioQuality"),
                artworkURL = track.obj("album")?.str("cover")?.takeIf { it.isNotBlank() }
                    ?.let { "https://resources.tidal.com/images/${it.replace('-', '/')}/640x640.jpg" },
            )
        }
    }

    // The broker answers with a base64 manifest: a JSON list of FLAC URLs or, more often now,
    // a DASH manifest of FLAC segments, which the player opens like an addon's manifestXml.
    override suspend fun stream(trackId: String, quality: String, atmos: Boolean, isDownload: Boolean): Result<AddonStream> = attempt {
        val tier = when {
            atmos -> throw ZarzException("Tidal via the broker: no Dolby Atmos")
            quality == "hi_res" -> "HI_RES_LOSSLESS"
            quality == "lossless" -> "LOSSLESS"
            else -> throw ZarzException("Tidal via the broker: lossless only (asked $quality)")
        }
        val ticket = ticket("tid", trackId)
        val payload = session.post(
            "/dl/tid",
            buildJsonObject {
                put("id", trackId)
                put("quality", tier)
            },
            mapOf("X-Zarz-Ticket" to ticket),
        )
        val data = payload.obj("data") ?: throw ZarzException("Tidal answer held no data")
        if (data.str("assetPresentation").equals("PREVIEW", ignoreCase = true)) throw ZarzException("Tidal gave a preview only")
        val manifest = data.str("manifest").decodeBase64()?.utf8() ?: throw ZarzException("Tidal answer held no manifest")
        val depth = data["bitDepth"]
        val rate = data["sampleRate"]
        if (manifest.trimStart().startsWith("{")) {
            val bts = json.parseToJsonElement(manifest).jsonObject
            val url = bts.arr("urls")?.firstOrNull()?.jsonPrimitive?.contentOrNull ?: throw ZarzException("Tidal manifest held no URL")
            AddonStream(url = url, format = "flac", codec = "flac", audioQuality = data.str("audioQuality"), rawBitDepth = depth, rawSampleRate = rate)
        } else {
            AddonStream(manifestXml = manifest, format = "dash", codec = "flac", audioQuality = data.str("audioQuality"), rawBitDepth = depth, rawSampleRate = rate)
        }
    }

    private companion object {
        const val API = "https://tidal.com/v1"
        const val LIMIT = 20
        // Tidal's own public web-player client, as Mornye's tidal-web extension uses it.
        const val CLIENT_ID = "txNoH4kkV41MfH25"
        const val CLIENT_KEY = "dQjy0MinCEvxi1O4UmxvxWnDjt4cgHBPw8ll6nYBk98="
    }
}

private class QobuzProvider(prefs: SharedPreferences, http: OkHttpClient) :
    ZarzProvider("qobuz", "Qobuz", "qobuz-web@1.2.21", prefs, http) {

    /** The broker's signed catalogue first, as qobuz-web does; Qobuz's own public API only if that fails. */
    override suspend fun search(query: String, quality: String, atmos: Boolean, warmTarget: String?): Result<List<AddonTrack>> = attempt {
        val params = "query=${enc(query)}&limit=$LIMIT&offset=0"
        val body = attempt { session.get("/qbz/track/search?$params&app_id=$APP_ID") }
            .onFailure { if (it is VerificationRequired) throw it }
            .getOrNull()
            ?: fetch(Request.Builder().url("https://www.qobuz.com/api.json/0.2/track/search?$params").header("X-App-Id", WIDGET_APP_ID)).second
        val items = body?.obj("tracks")?.arr("items") ?: throw ZarzException("Qobuz search returned no track list")
        items.mapNotNull { element ->
            val track = element as? JsonObject ?: return@mapNotNull null
            if (track.str("streamable") == "false") return@mapNotNull null
            val version = track.str("version")
            val album = track.obj("album")
            val depth = track.int("maximum_bit_depth")
            AddonTrack(
                id = track.str("id").ifBlank { return@mapNotNull null },
                title = track.str("title") + if (version.isNotBlank()) " ($version)" else "",
                artist = track.obj("performer")?.str("name")?.ifBlank { null } ?: album?.obj("artist")?.str("name").orEmpty(),
                album = album?.str("title").orEmpty(),
                duration = track.num("duration") ?: 0.0,
                audioQuality = if ((depth ?: 0) > 16) "HI_RES_LOSSLESS" else "LOSSLESS",
                rawBitDepth = depth?.let { JsonPrimitive(it) },
                artworkURL = album?.obj("image")?.str("large")?.ifBlank { null },
            )
        }
    }

    override suspend fun stream(trackId: String, quality: String, atmos: Boolean, isDownload: Boolean): Result<AddonStream> = attempt {
        val tier = when {
            atmos -> throw ZarzException("Qobuz has no Dolby Atmos")
            quality == "hi_res" -> "hi-res-max"
            quality == "lossless" -> "cd"
            else -> throw ZarzException("Qobuz via the broker: lossless only (asked $quality)")
        }
        val trackUrl = "https://open.qobuz.com/track/$trackId"
        // The broker hashes the ticket on `url`, not the id (qobuz-web's fetchProviderDownloadInfo).
        val ticket = ticket("qbz", trackUrl)
        val payload = session.post(
            "/dl/qbz",
            buildJsonObject {
                put("quality", tier)
                put("upload_to_r2", false)
                put("id", trackId)
                put("type", "track")
                put("url", trackUrl)
            },
            mapOf("X-Zarz-Ticket" to ticket),
        )
        val nested = payload.obj("data")
        val url = listOfNotNull(payload, nested).firstNotNullOfOrNull { o ->
            listOf("download_url", "url", "link").map { o.str(it) }.firstOrNull { it.isNotBlank() }
        } ?: throw ZarzException("Qobuz answer held no URL")
        // Qobuz states the rate in kHz (44.1); the resolver reads either.
        val rate = (payload["sampling_rate"] ?: nested?.get("sampling_rate"))
        AddonStream(
            url = url,
            format = "flac",
            codec = "flac",
            rawBitDepth = payload["bit_depth"] ?: nested?.get("bit_depth"),
            rawSampleRate = rate,
        )
    }

    private companion object {
        const val LIMIT = 20
        const val APP_ID = "798273057"
        const val WIDGET_APP_ID = "735532640"
    }
}
