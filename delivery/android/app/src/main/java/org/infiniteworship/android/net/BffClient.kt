package org.infiniteworship.android.net

import android.content.Context
import org.infiniteworship.android.BuildConfig
import org.infiniteworship.android.data.SongParser
import org.infiniteworship.android.model.CatalogResponse
import org.infiniteworship.android.model.ImportResponse
import org.infiniteworship.android.model.Song
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Transport seam for the BFF (and direct R2 media downloads); fakeable in JVM tests. */
interface BffApi {
    fun fetchCatalog(): CatalogResponse
    fun importSong(contentHash: String): ImportResponse
    fun fetchSongs(): List<Song>
    fun deleteSong(songId: String): DeleteResult
    fun downloadMedia(url: String, target: File)
}

sealed class DeleteResult {
    data class Removed(val songId: String) : DeleteResult()
    data class NotInLibrary(val songId: String) : DeleteResult()
}

class BffException(
    message: String,
    val statusCode: Int = 0,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Persistent source of the BFF's `iw_uid` cookie; the app never mints one itself. */
interface CookieStore {
    fun read(): String?
    fun write(uid: String)
}

private val USER_ID_PATTERN = Regex("^u_[0-9a-f]{32}$")

private fun isValidUserId(value: String): Boolean = USER_ID_PATTERN.matches(value)

class SharedPrefsCookieStore(context: Context) : CookieStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): String? = prefs.getString(KEY_IW_UID, null)?.takeIf(::isValidUserId)

    override fun write(uid: String) {
        if (!isValidUserId(uid)) return
        prefs.edit().putString(KEY_IW_UID, uid).commit()
    }

    companion object {
        const val PREFS_NAME = "iw_user"
        const val KEY_IW_UID = "iw_uid"
    }
}

/**
 * BFF client (v3 §2): `HttpURLConnection` + `org.json`, cookie-based User
 * identity (`iw_uid`), metadata requests with 15 s timeouts and direct R2
 * media streaming with a 60 s read timeout. Never mints a local cookie and
 * never sends SOW credentials.
 */
class BffClient(
    baseUrl: String = BuildConfig.BFF_BASE_URL,
    private val cookieStore: CookieStore,
) : BffApi {

    constructor(context: Context) : this(
        BuildConfig.BFF_BASE_URL,
        SharedPrefsCookieStore(context),
    )

    private val baseUrl = baseUrl.trimEnd('/')

    override fun fetchCatalog(): CatalogResponse {
        val response = execute("GET", "/api/catalog")
        ensureSuccess(response)
        return parseBody(response) { SongParser.parseCatalog(it) }
    }

    override fun importSong(contentHash: String): ImportResponse {
        val request = JSONObject().put("content_hash", contentHash).toString()
        val response = execute(
            method = "POST",
            path = "/api/catalog/import",
            contentType = "application/json; charset=utf-8",
            body = request,
        )
        ensureSuccess(response, setOf(200, 202))
        return parseBody(response) { SongParser.parseImportResponse(it) }
    }

    override fun fetchSongs(): List<Song> {
        val response = execute("GET", "/api/songs")
        ensureSuccess(response)
        return parseBody(response) { SongParser.parseSongList(it) }
    }

    override fun deleteSong(songId: String): DeleteResult {
        val encoded = URLEncoder.encode(songId, "UTF-8").replace("+", "%20")
        val response = execute("DELETE", "/api/songs/$encoded")
        if (response.code == 404) return DeleteResult.NotInLibrary(songId)
        ensureSuccess(response)
        val parsed = parseBody(response) { SongParser.parseDeleteResponse(it) }
        return if (parsed.removed) {
            DeleteResult.Removed(parsed.songId)
        } else {
            DeleteResult.NotInLibrary(parsed.songId)
        }
    }

    override fun downloadMedia(url: String, target: File) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw BffException("Media download failed: unsupported URL", 0)
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = MEDIA_CONNECT_TIMEOUT_MS
                readTimeout = MEDIA_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                useCaches = false
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val body = try {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (_: Exception) {
                    ""
                }
                throw BffException(errorMessage(code, body, "Media download failed"), code)
            }
            target.parentFile?.mkdirs()
            val input = connection.inputStream ?: throw IOException("Empty media response")
            input.use { stream ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_BYTES)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read > 0) output.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: BffException) {
            throw e
        } catch (e: IOException) {
            throw BffException("Media download failed: ${e.message ?: e.javaClass.simpleName}", 0, e)
        } finally {
            connection?.disconnect()
        }
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun execute(
        method: String,
        path: String,
        contentType: String? = null,
        body: String? = null,
    ): HttpResponse {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = METADATA_CONNECT_TIMEOUT_MS
                readTimeout = METADATA_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", "application/json")
                cookieStore.read()?.let { setRequestProperty("Cookie", "iw_uid=$it") }
                if (contentType != null) setRequestProperty("Content-Type", contentType)
            }
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            captureCookies(connection)
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return HttpResponse(code, responseBody)
        } catch (e: BffException) {
            throw e
        } catch (e: IOException) {
            throw BffException("Network error: ${e.message ?: e.javaClass.simpleName}", 0, e)
        } finally {
            connection?.disconnect()
        }
    }

    private fun captureCookies(connection: HttpURLConnection) {
        val fields = connection.headerFields ?: return
        for ((name, values) in fields) {
            if (name == null || !name.equals("Set-Cookie", ignoreCase = true)) continue
            for (value in values ?: continue) {
                val first = value.substringBefore(';').trim()
                if (!first.startsWith("iw_uid=")) continue
                val uid = first.substringAfter("iw_uid=").trim()
                if (isValidUserId(uid)) cookieStore.write(uid)
            }
        }
    }

    private fun ensureSuccess(response: HttpResponse, expected: Set<Int> = setOf(200)) {
        if (response.code !in expected) {
            throw BffException(errorMessage(response.code, response.body, "Request failed"), response.code)
        }
    }

    private inline fun <T> parseBody(response: HttpResponse, parse: (String) -> T): T =
        try {
            parse(response.body)
        } catch (e: Exception) {
            throw BffException(
                "Invalid server response: ${e.message ?: e.javaClass.simpleName}",
                response.code,
                e,
            )
        }

    private fun errorMessage(code: Int, body: String, fallbackPrefix: String): String {
        if (body.isNotBlank()) {
            try {
                val obj = JSONObject(body)
                if (obj.has("error") && !obj.isNull("error")) {
                    val error = obj.opt("error")
                    if (error is String && error.isNotBlank()) return error
                }
            } catch (_: Exception) {
                // Plain-text or malformed error bodies fall through to the status fallback.
            }
        }
        return "$fallbackPrefix (HTTP $code)"
    }

    companion object {
        const val METADATA_CONNECT_TIMEOUT_MS = 15_000
        const val METADATA_READ_TIMEOUT_MS = 15_000
        const val MEDIA_CONNECT_TIMEOUT_MS = 15_000
        const val MEDIA_READ_TIMEOUT_MS = 60_000
        private const val STREAM_BUFFER_BYTES = 16 * 1024
    }
}
