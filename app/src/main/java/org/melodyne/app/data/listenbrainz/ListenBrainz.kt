package org.melodyne.app.data.listenbrainz

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.melodyne.app.BuildConfig
import java.io.IOException

/**
 * Scrobbling to ListenBrainz: free, open source, and it needs no API key, only the user token from your profile.
 * (Last.fm now requires a paid Pro subscription for anyone who holds an API key.) Plays go into a small queue that is
 * kept on the phone, so nothing is lost when you are offline; the queue is sent the next time a song qualifies.
 */
class ListenBrainz(private val http: OkHttpClient, private val prefs: SharedPreferences) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val queue: MutableList<JsonObject> = load()

    val token: String get() = prefs.getString("lb_token", "").orEmpty()
    val user: String? get() = prefs.getString("lb_user", null)
    val configured: Boolean get() = token.isNotBlank()

    private fun load(): MutableList<JsonObject> = runCatching {
        Json.parseToJsonElement(prefs.getString("lb_queue", "[]") ?: "[]").jsonArray.map { it.jsonObject }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun persist() { prefs.edit().putString("lb_queue", JsonArray(queue).toString()).apply() }

    /** Checks the token with ListenBrainz and, if it is good, keeps it. Returns the user name. */
    suspend fun connect(raw: String): Result<String> = runCatching {
        val t = raw.trim()
        require(t.isNotBlank()) { "Paste your ListenBrainz user token first." }
        val name = withContext(Dispatchers.IO) {
            val req = Request.Builder().url("$BASE/1/validate-token").header("Authorization", "Token $t").header("User-Agent", AGENT).build()
            http.newCall(req).execute().use { r ->
                val o = runCatching { json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }.getOrNull()
                if (o?.get("valid")?.jsonPrimitive?.booleanOrNull == true) o["user_name"]?.jsonPrimitive?.contentOrNull else null
            }
        } ?: error("ListenBrainz did not accept that token. Copy it again from listenbrainz.org/settings.")
        prefs.edit().putString("lb_token", t).putString("lb_user", name).apply()
        name
    }

    fun disconnect() {
        queue.clear()
        prefs.edit().remove("lb_token").remove("lb_user").remove("lb_queue").apply()
    }

    /** "Now playing": shown on your profile while the song plays. Not queued; if it fails, nothing is lost. */
    suspend fun playingNow(artist: String, title: String, album: String?, durationSec: Int) {
        if (!configured || artist.isBlank() || title.isBlank()) return
        runCatching { post(submission("playing_now", listOf(listen(artist, title, album, durationSec, null)))) }
    }

    /** Records a finished listen. It is queued first, so it survives being offline. */
    suspend fun scrobble(artist: String, title: String, album: String?, listenedAtSec: Long, durationSec: Int) {
        if (!configured || artist.isBlank() || title.isBlank()) return
        mutex.withLock {
            queue.add(listen(artist, title, album, durationSec, listenedAtSec))
            while (queue.size > 500) queue.removeAt(0)
            persist()
            flush()
        }
    }

    private suspend fun flush() {
        while (queue.isNotEmpty()) {
            val batch = queue.take(50)
            val code = try { post(submission(if (batch.size == 1) "single" else "import", batch)) } catch (e: IOException) { return }
            when {
                code in 200..299 -> { repeat(batch.size) { queue.removeAt(0) }; persist() }
                code == 429 || code >= 500 || code == 401 -> return       // busy, down, or the token went bad: keep them and try later
                else -> { repeat(batch.size) { queue.removeAt(0) }; persist() }   // listens ListenBrainz will never accept are dropped
            }
        }
    }

    private suspend fun post(body: JsonObject): Int = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$BASE/1/submit-listens").header("Authorization", "Token $token").header("User-Agent", AGENT)
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { it.code }
    }

    companion object {
        private const val BASE = "https://api.listenbrainz.org"
        private val AGENT = "Vina/${BuildConfig.VERSION_NAME} (free music player for Android)"

        /** One listen in ListenBrainz's format. [listenedAtSec] is null for "now playing". */
        fun listen(artist: String, title: String, album: String?, durationSec: Int, listenedAtSec: Long?): JsonObject = buildJsonObject {
            if (listenedAtSec != null) put("listened_at", listenedAtSec)
            putJsonObject("track_metadata") {
                put("artist_name", artist)
                put("track_name", title)
                if (!album.isNullOrBlank()) put("release_name", album)
                putJsonObject("additional_info") {
                    put("media_player", "Vina")
                    put("submission_client", "Vina")
                    put("submission_client_version", BuildConfig.VERSION_NAME)
                    if (durationSec > 0) put("duration_ms", durationSec * 1000)
                }
            }
        }

        /** The request body: a type ("single", "import" or "playing_now") and its listens. */
        fun submission(type: String, listens: List<JsonObject>): JsonObject = buildJsonObject {
            put("listen_type", type)
            putJsonArray("payload") { listens.forEach { add(it) } }
        }
    }
}
