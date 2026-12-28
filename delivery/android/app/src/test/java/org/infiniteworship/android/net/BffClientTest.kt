package org.infiniteworship.android.net

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BffClientTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class MemoryCookieStore(var value: String? = null) : CookieStore {
        val writes = ArrayList<String>()
        val reads = AtomicInteger()
        override fun read(): String? {
            reads.incrementAndGet()
            return value
        }
        override fun write(uid: String) {
            writes.add(uid)
            value = uid
        }
    }

    private data class StubRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]?.firstOrNull()
        fun bodyText(): String = body.toString(Charsets.UTF_8)
    }

    private data class StubResponse(
        val code: Int,
        val body: ByteArray = ByteArray(0),
        val headers: List<Pair<String, String>> = emptyList(),
    )

    private class StubHttpServer : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val routes = ConcurrentHashMap<String, (StubRequest) -> StubResponse>()
        private val running = AtomicBoolean(true)
        private val thread = Thread({ acceptLoop() }, "iw-test-http").apply {
            isDaemon = true
            start()
        }

        val port: Int get() = socket.localPort

        fun createContext(path: String, handler: (StubRequest) -> StubResponse) {
            routes[path] = handler
        }

        private fun acceptLoop() {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    try {
                        client.use { handle(it) }
                    } catch (_: Exception) {
                        // Client disconnect or handler error; the test will observe the failed request.
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }

        private fun handle(client: Socket) {
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val headers = LinkedHashMap<String, MutableList<String>>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                headers.getOrPut(name) { ArrayList() }.add(value)
            }
            val contentLength = headers["content-length"]?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < body.size) {
                val read = input.read(body, offset, body.size - offset)
                if (read < 0) break
                offset += read
            }
            val request = StubRequest(
                method = parts[0],
                path = parts[1],
                headers = headers,
                body = if (offset == body.size) body else body.copyOf(offset),
            )
            val handler = routes.entries
                .filter { request.path == it.key || request.path.startsWith("${it.key}/") }
                .maxByOrNull { it.key.length }
                ?.value
            val response = handler?.invoke(request)
                ?: StubResponse(404, """{"error":"No route"}""".toByteArray(Charsets.UTF_8))
            writeResponse(client, response)
        }

        private fun writeResponse(client: Socket, response: StubResponse) {
            val output = client.getOutputStream()
            val reason = when (response.code) {
                200 -> "OK"
                202 -> "Accepted"
                404 -> "Not Found"
                500 -> "Internal Server Error"
                503 -> "Service Unavailable"
                else -> "Status"
            }
            val headers = response.headers.toMutableList()
            if (headers.none { it.first.equals("Content-Type", ignoreCase = true) }) {
                headers.add("Content-Type" to "application/json")
            }
            val head = buildString {
                append("HTTP/1.1 ${response.code} $reason\r\n")
                for ((name, value) in headers) append("$name: $value\r\n")
                append("Content-Length: ${response.body.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.write(response.body)
            output.flush()
        }

        private fun readLine(input: InputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value < 0) {
                    return if (bytes.size() == 0) null else bytes.toString(Charsets.ISO_8859_1.name())
                }
                if (value == '\n'.code) {
                    return bytes.toString(Charsets.ISO_8859_1.name()).trimEnd('\r')
                }
                bytes.write(value)
            }
        }

        override fun close() {
            running.set(false)
            try {
                socket.close()
            } catch (_: Exception) {
            }
            thread.join(1000)
        }
    }

    private lateinit var server: StubHttpServer
    private lateinit var baseUrl: String

    private fun json(
        code: Int,
        body: String,
        headers: List<Pair<String, String>> = emptyList(),
    ): StubResponse = StubResponse(
        code = code,
        body = body.toByteArray(Charsets.UTF_8),
        headers = headers + ("Content-Type" to "application/json"),
    )

    private fun text(code: Int, body: String): StubResponse = StubResponse(
        code = code,
        body = body.toByteArray(Charsets.UTF_8),
        headers = listOf("Content-Type" to "text/plain"),
    )

    private fun route(path: String, handler: (StubRequest) -> StubResponse) {
        server.createContext(path, handler)
    }

    @Before
    fun startServer() {
        server = StubHttpServer()
        baseUrl = "http://127.0.0.1:${server.port}"
    }

    @After
    fun stopServer() {
        server.close()
    }

    @Test
    fun capturesValidIwUidCookieAndSendsItOnLaterRequests() {
        val validUid = "u_0123456789abcdef0123456789abcdef"
        val store = MemoryCookieStore()
        val cookies = Collections.synchronizedList(ArrayList<String?>())
        val requests = AtomicInteger()

        route("/api/songs") { request ->
            cookies.add(request.header("Cookie"))
            val call = requests.incrementAndGet()
            val headers = ArrayList<Pair<String, String>>()
            if (call == 1) {
                headers.add("Set-Cookie" to "iw_uid=$validUid; Path=/; HttpOnly; SameSite=Lax")
            } else if (call == 2) {
                headers.add("Set-Cookie" to "iw_uid=u_NOT-VALID; Path=/")
            }
            json(200, """{"songs":[{"song_id":"imp_a","title":"A","status":"ready"}]}""", headers)
        }

        val client = BffClient(baseUrl, store)
        val first = client.fetchSongs()
        assertEquals("imp_a", first.single().songId)
        assertNull(cookies[0])
        assertEquals(validUid, store.value)
        assertEquals(listOf(validUid), store.writes)

        client.fetchSongs()
        assertEquals("iw_uid=$validUid", cookies[1])

        // Invalid Set-Cookie must not overwrite the captured cookie or be stored.
        client.fetchSongs()
        assertEquals("iw_uid=$validUid", cookies[2])
        assertEquals(listOf(validUid), store.writes)
    }

    @Test
    fun neverMintsCookieWhenServerDoesNotSetOne() {
        val store = MemoryCookieStore()
        val cookies = Collections.synchronizedList(ArrayList<String?>())
        route("/api/songs") { request ->
            cookies.add(request.header("Cookie"))
            json(200, """{"songs":[]}""")
        }

        BffClient(baseUrl, store).fetchSongs()
        assertNull(cookies.single())
        assertNull(store.value)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun fetchCatalogImportAndDeleteParsePayloadsAndEncodeId() {
        val catalogMethods = Collections.synchronizedList(ArrayList<String>())
        route("/api/catalog") { request ->
            catalogMethods.add(request.method)
            json(
                200,
                """
                {"enabled":true,"songs":[{
                  "song_id":"sow-1","title":"Song","title_pinyin":null,"composer":"Composer",
                  "lyricist":null,"album_name":null,"musical_key":"F","content_hash":"abc123",
                  "hash_prefix":"abc","tempo_bpm":78.5,"duration_seconds":210.5,
                  "imported_at":null,"lyrics_preview":"line"
                }]}
                """.trimIndent(),
            )
        }
        val importMethods = Collections.synchronizedList(ArrayList<String>())
        val importContentTypes = Collections.synchronizedList(ArrayList<String?>())
        val importBodies = Collections.synchronizedList(ArrayList<String>())
        route("/api/catalog/import") { request ->
            importMethods.add(request.method)
            importContentTypes.add(request.header("Content-Type"))
            val body = request.bodyText()
            importBodies.add(body)
            when (body) {
                """{"content_hash":"hash200"}""" -> json(200, """{"song_id":"imp_200","status":"ready"}""")
                else -> json(202, """{"song_id":"imp_202","status":"processing"}""")
            }
        }
        val deletePaths = Collections.synchronizedList(ArrayList<String?>())
        route("/api/songs") { request ->
            if (request.method == "DELETE") {
                deletePaths.add(request.path)
                when (request.path) {
                    "/api/songs/imp_abc" -> json(200, """{"song_id":"imp_abc","removed":true}""")
                    "/api/songs/removed-false" -> json(200, """{"song_id":"removed-false","removed":false}""")
                    "/api/songs/not-in-library" -> json(404, """{"error":"Not found"}""")
                    "/api/songs/imp_abc%2F..%2Fx%20y" -> json(200, """{"song_id":"imp_abc","removed":true}""")
                    else -> json(500, """{"error":"Database unavailable"}""")
                }
            } else {
                json(200, """{"songs":[]}""")
            }
        }

        val client = BffClient(baseUrl, MemoryCookieStore())
        val catalog = client.fetchCatalog()
        assertEquals(listOf("GET"), catalogMethods)
        assertTrue(catalog.enabled)
        assertEquals("Song", catalog.songs.single().title)
        assertEquals("abc123", catalog.songs.single().contentHash)

        val imported202 = client.importSong("hash202")
        assertEquals("imp_202", imported202.songId)
        assertEquals("processing", imported202.status.wire)
        val imported200 = client.importSong("hash200")
        assertEquals("imp_200", imported200.songId)
        assertEquals("ready", imported200.status.wire)
        assertEquals(listOf("POST", "POST"), importMethods)
        assertEquals(listOf("application/json; charset=utf-8", "application/json; charset=utf-8"), importContentTypes)
        assertEquals(
            listOf("""{"content_hash":"hash202"}""", """{"content_hash":"hash200"}"""),
            importBodies,
        )

        assertEquals(DeleteResult.Removed("imp_abc"), client.deleteSong("imp_abc"))
        assertEquals(DeleteResult.NotInLibrary("removed-false"), client.deleteSong("removed-false"))
        assertEquals(DeleteResult.NotInLibrary("not-in-library"), client.deleteSong("not-in-library"))
        assertEquals(DeleteResult.Removed("imp_abc"), client.deleteSong("imp_abc/../x y"))
        assertTrue(deletePaths.contains("/api/songs/imp_abc%2F..%2Fx%20y"))

        val failure = assertThrows(BffException::class.java) { client.deleteSong("boom") }
        assertEquals("Database unavailable", failure.message)
        assertEquals(500, failure.statusCode)
    }

    @Test
    fun surfacesServerErrorBodiesAndMalformedSuccessResponses() {
        route("/api/catalog") { json(500, """{"error":"Catalog disabled by admin"}""") }
        route("/api/songs") { text(503, "Service Unavailable") }
        route("/api/catalog/import") { json(200, "{not json") }

        val client = BffClient(baseUrl, MemoryCookieStore())
        val serverError = assertThrows(BffException::class.java) { client.fetchCatalog() }
        assertEquals("Catalog disabled by admin", serverError.message)
        assertEquals(500, serverError.statusCode)

        val fallback = assertThrows(BffException::class.java) { client.fetchSongs() }
        assertEquals("Request failed (HTTP 503)", fallback.message)
        assertEquals(503, fallback.statusCode)

        val malformed = assertThrows(BffException::class.java) { client.importSong("hash") }
        assertTrue(malformed.message!!.startsWith("Invalid server response:"))
        assertEquals(200, malformed.statusCode)
    }

    @Test
    fun connectionFailureRaisesNetworkBffException() {
        val port = ServerSocket(0).use { it.localPort }
        val client = BffClient("http://127.0.0.1:$port", MemoryCookieStore())
        val error = assertThrows(BffException::class.java) { client.fetchCatalog() }
        assertTrue(error.message!!.startsWith("Network error:"))
        assertEquals(0, error.statusCode)
    }

    @Test
    fun downloadsMediaBytesWithoutCookieOrJsonAcceptHeader() {
        val payload = ByteArray(96 * 1024) { (it % 251).toByte() }
        val mediaCookie = AtomicReference<String?>()
        val mediaAccept = AtomicReference<String?>()
        val store = MemoryCookieStore("u_0123456789abcdef0123456789abcdef")
        route("/media/ok") { request ->
            mediaCookie.set(request.header("Cookie"))
            mediaAccept.set(request.header("Accept"))
            StubResponse(200, payload, listOf("Content-Type" to "audio/mpeg"))
        }
        route("/media/fail") { json(404, """{"error":"Object not found"}""") }

        val client = BffClient(baseUrl, store)
        val target = File(temp.root, "nested/audio.bin")
        client.downloadMedia("$baseUrl/media/ok", target)
        assertArrayEquals(payload, target.readBytes())
        assertNull(mediaCookie.get())
        assertFalse(mediaAccept.get()?.contains("application/json", ignoreCase = true) == true)

        val failure = assertThrows(BffException::class.java) {
            client.downloadMedia("$baseUrl/media/fail", File(temp.root, "missing.bin"))
        }
        assertEquals("Object not found", failure.message)
        assertEquals(404, failure.statusCode)

        val unsupported = assertThrows(BffException::class.java) {
            client.downloadMedia("file:///tmp/x", File(temp.root, "x"))
        }
        assertEquals(0, unsupported.statusCode)
        assertFalse(File(temp.root, "missing.bin").exists())
    }

    @Test
    fun timeoutConstantsMatchContract() {
        assertEquals(15_000, BffClient.METADATA_CONNECT_TIMEOUT_MS)
        assertEquals(15_000, BffClient.METADATA_READ_TIMEOUT_MS)
        assertEquals(15_000, BffClient.MEDIA_CONNECT_TIMEOUT_MS)
        assertEquals(60_000, BffClient.MEDIA_READ_TIMEOUT_MS)
    }
}
