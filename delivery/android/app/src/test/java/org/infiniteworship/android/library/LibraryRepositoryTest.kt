package org.infiniteworship.android.library

import org.infiniteworship.android.data.SongParser
import org.infiniteworship.android.model.CatalogResponse
import org.infiniteworship.android.model.ImportResponse
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.net.BffApi
import org.infiniteworship.android.net.BffException
import org.infiniteworship.android.net.DeleteResult
import org.infiniteworship.android.seed.SeedSongParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LibraryRepositoryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class MemorySeedRemovedStore(var removedValue: Boolean = false) : SeedRemovedStore {
        var writes = 0
        override fun isRemoved(): Boolean = removedValue
        override fun setRemoved(removed: Boolean) {
            writes += 1
            removedValue = removed
        }
    }

    private class FakeApi : BffApi {
        var songs: List<Song> = emptyList()
        @Volatile var fetchError: Exception? = null
        @Volatile var deleteError: Exception? = null
        @Volatile var deleteResult: DeleteResult? = null
        @Volatile var onFetch: (() -> Unit)? = null
        @Volatile var onDelete: (() -> Unit)? = null
        @Volatile var downloadErrorFor: (String) -> Exception? = { null }
        @Volatile var partialBeforeError: (String) -> Boolean = { false }
        @Volatile var downloadBytes: (String) -> ByteArray = { url -> "bytes:$url".toByteArray() }
        @Volatile var fetchCalls: Int = 0
        val deletedIds = ArrayList<String>()
        val downloadedUrls = ArrayList<String>()
        private val lock = Any()
        private var activeCalls = 0
        var maxActiveCalls = 0
            private set

        private fun enter() {
            synchronized(lock) {
                activeCalls += 1
                if (activeCalls > maxActiveCalls) maxActiveCalls = activeCalls
            }
        }

        private fun exit() {
            synchronized(lock) { activeCalls -= 1 }
        }

        override fun fetchCatalog(): CatalogResponse = throw UnsupportedOperationException("not used")

        override fun importSong(contentHash: String): ImportResponse = throw UnsupportedOperationException("not used")

        override fun fetchSongs(): List<Song> {
            fetchCalls += 1
            enter()
            try {
                onFetch?.invoke()
                fetchError?.let { throw it }
                return songs.toList()
            } finally {
                exit()
            }
        }

        override fun deleteSong(songId: String): DeleteResult {
            enter()
            try {
                synchronized(lock) { deletedIds.add(songId) }
                onDelete?.invoke()
                deleteError?.let { throw it }
                return deleteResult ?: DeleteResult.Removed(songId)
            } finally {
                exit()
            }
        }

        override fun downloadMedia(url: String, target: File) {
            synchronized(lock) { downloadedUrls.add(url) }
            val error = downloadErrorFor(url)
            if (error != null) {
                if (partialBeforeError(url)) {
                    target.parentFile?.mkdirs()
                    target.writeText("partial")
                }
                throw error
            }
            target.parentFile?.mkdirs()
            target.writeBytes(downloadBytes(url))
        }
    }

    private fun seedSong(
        songId: String = SEED_SONG_ID,
        title: String = "安靜",
        contentHash: String = SEED_CONTENT_HASH,
    ): Song {
        val dir = File(temp.root, "seed")
        dir.mkdirs()
        val audio = File(dir, "audio.mp3").apply { writeBytes("seed-audio".toByteArray()) }
        val analysis = File(dir, "analysis.json").apply { writeText("""{"segments":[]}""") }
        val lyrics = File(dir, "lyrics.lrc").apply { writeText("[00:01.00]one\n[00:02.00]two\n") }
        return Song(
            songId = songId,
            title = title,
            duration = 287.27728,
            status = SongStatus.PENDING,
            audioUrl = audio.absolutePath,
            analysisUrl = analysis.absolutePath,
            lyricsUrl = lyrics.absolutePath,
            failureReason = null,
            source = "sow",
            sowRecordingId = contentHash,
            sections = listOf(SongSection("chorus", 10.0, 20.0)),
            createdAt = "2026-12-27T11:03:05.697Z",
            seedLocal = false,
            composer = "游智婷",
        )
    }

    private fun serverSong(
        songId: String = "imp_server",
        title: String = "Server Song",
        status: SongStatus = SongStatus.READY,
        audioUrl: String? = "https://media.example/media/$songId",
        analysisUrl: String? = "https://media.example/analysis/$songId.json",
        lyricsUrl: String? = "https://media.example/media/$songId.lrc",
        composer: String? = null,
        duration: Double? = 180.0,
        failureReason: String? = null,
        sections: List<SongSection>? = null,
    ): Song = Song(
        songId = songId,
        title = title,
        duration = duration,
        status = status,
        audioUrl = audioUrl,
        analysisUrl = analysisUrl,
        lyricsUrl = lyricsUrl,
        failureReason = failureReason,
        source = "sow",
        sowRecordingId = songId,
        sections = sections,
        createdAt = "2026-12-24T00:00:00.000Z",
        seedLocal = false,
        composer = composer,
    )

    private fun repository(
        api: FakeApi,
        store: MemorySeedRemovedStore = MemorySeedRemovedStore(),
        seedLoader: () -> Song? = { seedSong() },
        mainPost: (() -> Unit) -> Unit = { it() },
        executor: Executor = Executor { it.run() },
    ): LibraryRepository = LibraryRepository(
        api = api,
        filesDir = temp.root,
        seedLoader = seedLoader,
        seedRemovedStore = store,
        mainPost = mainPost,
        executor = executor,
    )

    private fun seedDir(): File = File(temp.root, SeedSongParser.SEED_DIR_NAME)

    private fun songDir(songId: String): File = File(File(temp.root, LibraryRepository.SONGS_DIR), songId)

    private fun drain(queue: ArrayDeque<() -> Unit>) {
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
    }

    @Test
    fun seedIsVisibleFirstOfflineAndRefreshFailureKeepsIt() {
        val api = FakeApi().apply { fetchError = BffException("Offline") }
        val store = MemorySeedRemovedStore()
        val repo = repository(api, store)
        repo.initialize()
        val initial = repo.currentSnapshot()
        assertTrue(initial.initialized)
        assertFalse(initial.refreshing)
        assertNull(initial.error)
        val seed = initial.songs.single()
        assertEquals(SEED_SONG_ID, seed.songId)
        assertEquals(SongStatus.READY, seed.status)
        assertTrue(seed.seedLocal)
        assertEquals("游智婷", seed.composer)
        assertEquals(File(seedDir(), "audio.mp3").absolutePath, seed.audioUrl)

        repo.refreshLibrary()
        val failed = repo.currentSnapshot()
        assertEquals("Offline", failed.error)
        assertFalse(failed.refreshing)
        assertEquals(listOf(SEED_SONG_ID), failed.songs.map { it.songId })
        assertEquals(1, api.fetchCalls)
        repo.close()
    }

    @Test
    fun refreshMergesSeedFirstLocalizesMetadataAndPersistsCache() {
        val api = FakeApi()
        val serverSeed = SEED_SONG_ID
        api.songs = listOf(
            serverSong(
                songId = serverSeed,
                title = "Server Seed Title",
                duration = 200.0,
                lyricsUrl = "https://media.example/remote-seed.lrc",
                composer = null,
                sections = listOf(SongSection("verse", 0.0, 5.0)),
            ),
            serverSong(songId = "imp_two", title = "Second", composer = "Server Composer"),
            serverSong(songId = "imp_three", title = "Third"),
        )
        val repo = repository(api)
        repo.initialize()
        repo.refreshLibrary()
        val snapshot = repo.currentSnapshot()
        assertNull(snapshot.error)
        assertFalse(snapshot.refreshing)
        assertEquals(listOf(serverSeed, "imp_two", "imp_three"), snapshot.songs.map { it.songId })
        val mergedSeed = snapshot.songs[0]
        assertEquals("Server Seed Title", mergedSeed.title)
        assertEquals(200.0, mergedSeed.duration!!, 0.0)
        assertEquals("游智婷", mergedSeed.composer)
        assertTrue(mergedSeed.seedLocal)
        assertEquals(File(seedDir(), "audio.mp3").absolutePath, mergedSeed.audioUrl)
        assertEquals(File(seedDir(), "analysis.json").absolutePath, mergedSeed.analysisUrl)
        assertEquals(File(seedDir(), "lyrics.lrc").absolutePath, mergedSeed.lyricsUrl)
        assertEquals(listOf("verse"), mergedSeed.sections!!.map { it.label })

        val cacheFile = File(temp.root, LibraryRepository.LIBRARY_CACHE_FILE)
        assertTrue(cacheFile.isFile)
        val cachedRaw = SongParser.parseSongList(cacheFile.readText())
        assertEquals(listOf(serverSeed, "imp_two", "imp_three"), cachedRaw.map { it.songId })
        assertEquals("Server Composer", cachedRaw[1].composer)

        val offlineApi = FakeApi().apply { fetchError = BffException("offline") }
        val reloadedRepo = repository(offlineApi)
        reloadedRepo.initialize()
        val cachedSnapshot = reloadedRepo.currentSnapshot()
        assertEquals(3, cachedSnapshot.songs.size)
        assertEquals(serverSeed, cachedSnapshot.songs[0].songId)
        assertEquals("Second", cachedSnapshot.songs[1].title)
        reloadedRepo.refreshLibrary()
        assertEquals("offline", reloadedRepo.currentSnapshot().error)
        assertEquals(listOf(serverSeed, "imp_two", "imp_three"), reloadedRepo.currentSnapshot().songs.map { it.songId })

        // A subsequent successful Refresh clears the error.
        offlineApi.fetchError = null
        offlineApi.songs = listOf(serverSong("imp_four"))
        reloadedRepo.refreshLibrary()
        val recovered = reloadedRepo.currentSnapshot()
        assertNull(recovered.error)
        assertEquals(listOf(serverSeed, "imp_four"), recovered.songs.map { it.songId })
        repo.close()
        reloadedRepo.close()
    }

    @Test
    fun listenerSnapshotsAreImmutableAndDeliveredThroughMainPost() {
        val queue = ArrayDeque<() -> Unit>()
        val api = FakeApi().apply { fetchError = BffException("offline") }
        val repo = repository(api, mainPost = { queue.addLast(it) })
        val snapshots = ArrayList<LibrarySnapshot>()
        repo.addListener { snapshots.add(it) }
        assertEquals(1, queue.size)
        assertTrue(snapshots.isEmpty())
        drain(queue)
        assertEquals(1, snapshots.size)
        assertFalse(snapshots[0].initialized)

        repo.initialize()
        assertEquals(1, queue.size)
        assertEquals(1, snapshots.size)
        drain(queue)
        assertEquals(2, snapshots.size)
        val initialized = snapshots.last()
        assertTrue(initialized.initialized)
        assertEquals(listOf(SEED_SONG_ID), initialized.songs.map { it.songId })
        @Suppress("UNCHECKED_CAST")
        val mutable = initialized.songs as MutableList<Song>
        assertThrows(UnsupportedOperationException::class.java) {
            mutable.add(initialized.songs[0])
        }
        repo.close()
    }

    @Test
    fun seedLoadFailureKeepsServerRowsAndReportsLocalError() {
        val api = FakeApi().apply { songs = listOf(serverSong("imp_server")) }
        val repo = repository(api, seedLoader = { throw IllegalStateException("missing assets") })
        repo.initialize()
        val initial = repo.currentSnapshot()
        assertTrue(initial.initialized)
        assertTrue(initial.songs.isEmpty())
        assertTrue(initial.error!!.startsWith("Bundled song unavailable: missing assets"))

        repo.refreshLibrary()
        val afterRefresh = repo.currentSnapshot()
        assertEquals(listOf("imp_server"), afterRefresh.songs.map { it.songId })
        assertEquals(initial.error, afterRefresh.error)
        repo.close()
    }

    @Test
    fun serializesBffOperationsAndCoalescesDuplicateRefresh() {
        val fetchStarted = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val events = Collections.synchronizedList(ArrayList<String>())
        val api = FakeApi().apply {
            songs = listOf(serverSong("imp_server"))
            onFetch = {
                events.add("fetch-start")
                fetchStarted.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                events.add("fetch-end")
            }
            onDelete = {
                events.add("delete-start")
                deleteStarted.countDown()
                releaseDelete.await(5, TimeUnit.SECONDS)
                events.add("delete-end")
            }
        }
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "iw-library-test").apply { isDaemon = true }
        }
        val repo = repository(api, executor = executor)
        repo.initialize()
        repo.refreshLibrary()
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
        repo.refreshLibrary() // coalesced while refreshing

        val removeDone = CountDownLatch(1)
        var removeResult: Result<Unit>? = null
        repo.removeSong(serverSong("imp_server")) {
            removeResult = it
            removeDone.countDown()
        }
        assertFalse(removeDone.await(100, TimeUnit.MILLISECONDS))
        releaseFetch.countDown()
        assertTrue(deleteStarted.await(5, TimeUnit.SECONDS))
        assertFalse(removeDone.await(100, TimeUnit.MILLISECONDS))
        releaseDelete.countDown()
        assertTrue(removeDone.await(5, TimeUnit.SECONDS))

        assertEquals(1, api.fetchCalls)
        assertEquals(1, api.maxActiveCalls)
        assertEquals(listOf("fetch-start", "fetch-end", "delete-start", "delete-end"), events)
        assertTrue(removeResult!!.isSuccess)
        assertEquals(listOf(SEED_SONG_ID), repo.currentSnapshot().songs.map { it.songId })
        repo.close()
    }

    @Test
    fun removingSeedMarksRemovedPersistsAndKeepsSeedAssets() {
        val api = FakeApi()
        val store = MemorySeedRemovedStore()
        val repo = repository(api, store)
        repo.initialize()
        val seed = repo.currentSnapshot().songs.single()
        var result: Result<Unit>? = null
        repo.removeSong(seed) { result = it }
        assertTrue(result!!.isSuccess)
        assertTrue(store.removedValue)
        assertEquals(1, store.writes)
        assertTrue(repo.currentSnapshot().songs.isEmpty())
        assertTrue(api.deletedIds.isEmpty())
        assertTrue(File(seedDir(), "audio.mp3").isFile)
        assertTrue(File(seedDir(), "analysis.json").isFile)
        assertTrue(File(seedDir(), "lyrics.lrc").isFile)
        repo.close()

        val reopened = repository(FakeApi(), store)
        reopened.initialize()
        assertTrue(reopened.currentSnapshot().songs.isEmpty())
        assertTrue(File(seedDir(), "audio.mp3").isFile)
        reopened.close()
    }

    @Test
    fun removingServerSideSeedCallsDeleteAndKeepsSeedCacheFolder() {
        val api = FakeApi().apply {
            songs = listOf(serverSong(songId = SEED_SONG_ID, title = "Server Seed"))
        }
        val store = MemorySeedRemovedStore()
        val repo = repository(api, store)
        repo.initialize()
        repo.refreshLibrary()
        val seedRow = repo.currentSnapshot().songs.single()
        assertTrue(seedRow.seedLocal)
        val seedCacheFolder = songDir(SEED_SONG_ID).apply { mkdirs() }
        val keepFile = File(seedCacheFolder, "keep.bin").apply { writeText("keep") }

        var result: Result<Unit>? = null
        repo.removeSong(seedRow) { result = it }
        assertTrue(result!!.isSuccess)
        assertEquals(listOf(SEED_SONG_ID), api.deletedIds)
        assertTrue(store.removedValue)
        assertTrue(repo.currentSnapshot().songs.isEmpty())
        assertTrue(File(seedDir(), "audio.mp3").isFile)
        assertTrue(keepFile.isFile)
        repo.close()
    }

    @Test
    fun removingServerSongDeletesCacheAndTreats404AsSuccess() {
        val api = FakeApi().apply {
            songs = listOf(serverSong("imp_one"), serverSong("imp_two"))
        }
        val repo = repository(api)
        repo.initialize()
        repo.refreshLibrary()
        val dirOne = songDir("imp_one").apply { mkdirs() }
        File(dirOne, "audio.bin").writeText("audio")
        File(dirOne, "audio.bin.part").writeText("partial")
        File(dirOne, "cache.json").writeText("{}")
        val dirTwo = songDir("imp_two").apply { mkdirs() }
        File(dirTwo, "audio.bin").writeText("audio")

        val rowOne = repo.currentSnapshot().songs.first { it.songId == "imp_one" }
        var result: Result<Unit>? = null
        repo.removeSong(rowOne) { result = it }
        assertTrue(result!!.isSuccess)
        assertEquals(listOf("imp_one"), api.deletedIds)
        assertFalse(dirOne.exists())
        assertTrue(File(seedDir(), "audio.mp3").isFile)
        assertEquals(
            listOf(SEED_SONG_ID, "imp_two"),
            repo.currentSnapshot().songs.map { it.songId },
        )

        api.deleteResult = DeleteResult.NotInLibrary("imp_two")
        val rowTwo = repo.currentSnapshot().songs.first { it.songId == "imp_two" }
        repo.removeSong(rowTwo) { result = it }
        assertTrue(result!!.isSuccess)
        assertEquals(listOf("imp_one", "imp_two"), api.deletedIds)
        assertFalse(dirTwo.exists())
        assertEquals(listOf(SEED_SONG_ID), repo.currentSnapshot().songs.map { it.songId })
        assertEquals(
            emptyList<String>(),
            SongParser.parseSongList(File(temp.root, LibraryRepository.LIBRARY_CACHE_FILE).readText())
                .map { it.songId },
        )
        repo.close()
    }

    @Test
    fun removingSongDeleteFailureKeepsRowAndDirectory() {
        val api = FakeApi().apply { songs = listOf(serverSong("imp_server")) }
        val repo = repository(api)
        repo.initialize()
        repo.refreshLibrary()
        val dir = songDir("imp_server").apply { mkdirs() }
        File(dir, "audio.bin").writeText("audio")
        api.deleteError = BffException("Delete denied", 500)

        val row = repo.currentSnapshot().songs.first { it.songId == "imp_server" }
        var result: Result<Unit>? = null
        repo.removeSong(row) { result = it }
        assertFalse(result!!.isSuccess)
        assertEquals("Delete denied", result!!.exceptionOrNull()!!.message)
        assertEquals(listOf("imp_server"), api.deletedIds)
        assertEquals(
            listOf(SEED_SONG_ID, "imp_server"),
            repo.currentSnapshot().songs.map { it.songId },
        )
        assertTrue(dir.isDirectory)
        assertEquals(
            listOf("imp_server"),
            SongParser.parseSongList(File(temp.root, LibraryRepository.LIBRARY_CACHE_FILE).readText())
                .map { it.songId },
        )
        repo.close()
    }

    @Test
    fun prepareServerSongDownloadsCachesAndReusesUrls() {
        val api = FakeApi()
        val repo = repository(api)
        repo.initialize()
        val song = serverSong(
            songId = "imp_a",
            audioUrl = "https://cdn.example/audio1",
            analysisUrl = "https://cdn.example/analysis1",
            lyricsUrl = "https://cdn.example/lyrics1",
        )
        var prepared: Result<Song>? = null
        repo.prepareSong(song) { prepared = it }
        val first = prepared!!.getOrThrow()
        val dir = songDir("imp_a")
        assertEquals(File(dir, "audio.bin").absolutePath, first.audioUrl)
        assertEquals(File(dir, "analysis.json").absolutePath, first.analysisUrl)
        assertEquals(File(dir, "lyrics.lrc").absolutePath, first.lyricsUrl)
        assertFalse(first.seedLocal)
        assertEquals("bytes:https://cdn.example/audio1", File(dir, "audio.bin").readText())
        assertEquals("bytes:https://cdn.example/analysis1", File(dir, "analysis.json").readText())
        assertEquals("bytes:https://cdn.example/lyrics1", File(dir, "lyrics.lrc").readText())
        assertFalse(File(dir, "audio.bin.part").exists())
        val cache = JSONObject(File(dir, "cache.json").readText())
        assertEquals("https://cdn.example/audio1", cache.getString("audio_url"))
        assertEquals("https://cdn.example/analysis1", cache.getString("analysis_url"))
        assertEquals("https://cdn.example/lyrics1", cache.getString("lyrics_url"))
        assertEquals(
            listOf(
                "https://cdn.example/audio1",
                "https://cdn.example/analysis1",
                "https://cdn.example/lyrics1",
            ),
            api.downloadedUrls,
        )

        repo.prepareSong(song) { prepared = it }
        assertTrue(prepared!!.isSuccess)
        assertEquals(3, api.downloadedUrls.size)

        val changed = song.copy(audioUrl = "https://cdn.example/audio2")
        repo.prepareSong(changed) { prepared = it }
        val updated = prepared!!.getOrThrow()
        assertEquals(4, api.downloadedUrls.size)
        assertEquals("https://cdn.example/audio2", api.downloadedUrls.last())
        assertEquals("bytes:https://cdn.example/audio2", File(updated.audioUrl!!).readText())
        val updatedCache = JSONObject(File(dir, "cache.json").readText())
        assertEquals("https://cdn.example/audio2", updatedCache.getString("audio_url"))
        repo.close()
    }

    @Test
    fun prepareLyricsFailureDegradesToNullAndCleansParts() {
        val api = FakeApi()
        val repo = repository(api)
        repo.initialize()
        val lyricsUrl = "https://cdn.example/bad-lyrics"
        api.downloadErrorFor = { url -> if (url == lyricsUrl) IOException("lyrics unavailable") else null }
        api.partialBeforeError = { url -> url == lyricsUrl }
        val song = serverSong(
            songId = "imp_lyrics",
            audioUrl = "https://cdn.example/audio",
            analysisUrl = "https://cdn.example/analysis",
            lyricsUrl = lyricsUrl,
        )
        var prepared: Result<Song>? = null
        repo.prepareSong(song) { prepared = it }
        val result = prepared!!.getOrThrow()
        val dir = songDir("imp_lyrics")
        assertNotNull(result.audioUrl)
        assertNotNull(result.analysisUrl)
        assertNull(result.lyricsUrl)
        assertTrue(File(dir, "audio.bin").isFile)
        assertTrue(File(dir, "analysis.json").isFile)
        assertFalse(File(dir, "lyrics.lrc").exists())
        assertFalse(File(dir, "lyrics.lrc.part").exists())
        val cache = JSONObject(File(dir, "cache.json").readText())
        assertEquals("https://cdn.example/audio", cache.getString("audio_url"))
        assertEquals("https://cdn.example/analysis", cache.getString("analysis_url"))
        assertFalse(cache.has("lyrics_url"))
        repo.close()
    }

    @Test
    fun nullLyricsUrlRemovesStaleLyricsFileAndCacheKey() {
        val api = FakeApi()
        val repo = repository(api)
        repo.initialize()
        val song = serverSong(
            songId = "imp_null_lyrics",
            audioUrl = "https://cdn.example/audio",
            analysisUrl = "https://cdn.example/analysis",
            lyricsUrl = "https://cdn.example/lyrics",
        )
        var prepared: Result<Song>? = null
        repo.prepareSong(song) { prepared = it }
        assertTrue(prepared!!.isSuccess)
        val dir = songDir("imp_null_lyrics")
        assertTrue(File(dir, "lyrics.lrc").isFile)
        val downloadCount = api.downloadedUrls.size

        repo.prepareSong(song.copy(lyricsUrl = null)) { prepared = it }
        val result = prepared!!.getOrThrow()
        assertNull(result.lyricsUrl)
        assertFalse(File(dir, "lyrics.lrc").exists())
        assertFalse(File(dir, "lyrics.lrc.part").exists())
        val cache = JSONObject(File(dir, "cache.json").readText())
        assertFalse(cache.has("lyrics_url"))
        assertEquals(downloadCount, api.downloadedUrls.size)
        repo.close()
    }

    @Test
    fun prepareAudioOrAnalysisFailureFailsLoad() {
        val api = FakeApi()
        val repo = repository(api)
        repo.initialize()
        api.downloadErrorFor = { url -> if (url == "https://cdn.example/bad-audio") IOException("audio failed") else null }
        val audioFail = serverSong(
            songId = "imp_audio_fail",
            audioUrl = "https://cdn.example/bad-audio",
            analysisUrl = "https://cdn.example/audiofail-analysis",
            lyricsUrl = null,
        )
        var prepared: Result<Song>? = null
        repo.prepareSong(audioFail) { prepared = it }
        assertFalse(prepared!!.isSuccess)
        assertEquals("audio failed", prepared!!.exceptionOrNull()!!.message)
        val audioFailDir = songDir("imp_audio_fail")
        assertFalse(File(audioFailDir, "audio.bin").exists())
        assertFalse(File(audioFailDir, "audio.bin.part").exists())
        assertFalse(File(audioFailDir, "analysis.json").exists())

        api.downloadedUrls.clear()
        api.downloadErrorFor = { url ->
            if (url == "https://cdn.example/bad-analysis") IOException("analysis failed") else null
        }
        val analysisFail = serverSong(
            songId = "imp_analysis_fail",
            audioUrl = "https://cdn.example/good-audio",
            analysisUrl = "https://cdn.example/bad-analysis",
            lyricsUrl = null,
        )
        repo.prepareSong(analysisFail) { prepared = it }
        assertFalse(prepared!!.isSuccess)
        assertEquals("analysis failed", prepared!!.exceptionOrNull()!!.message)
        val analysisFailDir = songDir("imp_analysis_fail")
        assertEquals("bytes:https://cdn.example/good-audio", File(analysisFailDir, "audio.bin").readText())
        assertFalse(File(analysisFailDir, "analysis.json").exists())
        assertFalse(File(analysisFailDir, "analysis.json.part").exists())
        val cache = JSONObject(File(analysisFailDir, "cache.json").readText())
        assertEquals("https://cdn.example/good-audio", cache.getString("audio_url"))
        repo.close()
    }

    @Test
    fun prepareSeedAndServerSeedRowNeverUseNetwork() {
        val api = FakeApi()
        api.downloadErrorFor = { throw AssertionError("network used") }
        val repo = repository(api)
        repo.initialize()
        val seedRow = repo.currentSnapshot().songs.single()
        var prepared: Result<Song>? = null
        repo.prepareSong(seedRow) { prepared = it }
        val result = prepared!!.getOrThrow()
        assertTrue(result.seedLocal)
        assertEquals(File(seedDir(), "audio.mp3").absolutePath, result.audioUrl)
        assertEquals(File(seedDir(), "analysis.json").absolutePath, result.analysisUrl)
        assertEquals(File(seedDir(), "lyrics.lrc").absolutePath, result.lyricsUrl)
        assertTrue(api.downloadedUrls.isEmpty())

        val remoteSeedRow = serverSong(
            songId = SEED_SONG_ID,
            audioUrl = "https://cdn.example/remote-audio",
            analysisUrl = "https://cdn.example/remote-analysis",
            lyricsUrl = "https://cdn.example/remote-lyrics",
        )
        api.downloadErrorFor = { null }
        repo.prepareSong(remoteSeedRow) { prepared = it }
        val reimported = prepared!!.getOrThrow()
        assertTrue(reimported.seedLocal)
        assertEquals(File(seedDir(), "audio.mp3").absolutePath, reimported.audioUrl)
        assertEquals(File(seedDir(), "analysis.json").absolutePath, reimported.analysisUrl)
        assertEquals(File(seedDir(), "lyrics.lrc").absolutePath, reimported.lyricsUrl)
        assertTrue(api.downloadedUrls.isEmpty())
        repo.close()
    }

    @Test
    fun orphanPartSweepDeletesSongsAndTopLevelPartsButNotSeed() {
        val api = FakeApi()
        val repo = repository(api)
        val existingDir = songDir("imp_existing").apply { mkdirs() }
        val regularFile = File(existingDir, "audio.bin").apply { writeText("audio") }
        val audioPart = File(existingDir, "audio.bin.part").apply { writeText("partial") }
        val cachePart = File(existingDir, "cache.json.part").apply { writeText("partial") }
        val topPart = File(temp.root, "${LibraryRepository.LIBRARY_CACHE_FILE}.part").apply { writeText("partial") }
        val seedKeepPart = File(seedDir().apply { mkdirs() }, "keep.part").apply { writeText("keep") }

        repo.initialize()
        assertFalse(audioPart.exists())
        assertFalse(cachePart.exists())
        assertFalse(topPart.exists())
        assertTrue(regularFile.isFile)
        assertTrue(seedKeepPart.isFile)
        repo.close()
    }

    @Test
    fun invalidSongIdAndMissingUrlsFailPrepare() {
        val api = FakeApi()
        val repo = repository(api)
        repo.initialize()
        var prepared: Result<Song>? = null

        repo.prepareSong(serverSong(songId = "../escape")) { prepared = it }
        assertFalse(prepared!!.isSuccess)
        assertTrue(prepared!!.exceptionOrNull() is IllegalArgumentException)
        assertEquals("Invalid song id", prepared!!.exceptionOrNull()!!.message)

        repo.prepareSong(serverSong(songId = "imp_missing_audio", audioUrl = null)) { prepared = it }
        assertFalse(prepared!!.isSuccess)

        repo.prepareSong(serverSong(songId = "imp_missing_analysis", analysisUrl = null)) { prepared = it }
        assertFalse(prepared!!.isSuccess)
        assertTrue(api.downloadedUrls.isEmpty())
        repo.close()
    }

    @Test
    fun applyServerSongsReplacesRowsPersistsCacheAndNeverFetches() {
        val api = FakeApi()
        val repo = repository(api)
        repo.initialize()
        val snapshots = ArrayList<LibrarySnapshot>()
        repo.addListener { snapshots.add(it) }
        val before = snapshots.size

        repo.applyServerSongs(listOf(serverSong("imp_a"), serverSong("imp_b")))
        assertEquals(0, api.fetchCalls)
        assertTrue(snapshots.size > before)
        val snapshot = snapshots.last()
        assertEquals(
            listOf(SEED_SONG_ID, "imp_a", "imp_b"),
            snapshot.songs.map { it.songId },
        )
        assertFalse(snapshot.refreshing)
        assertNull(snapshot.error)
        @Suppress("UNCHECKED_CAST")
        val mutable = snapshot.songs as MutableList<Song>
        assertThrows(UnsupportedOperationException::class.java) { mutable.add(snapshot.songs[0]) }
        val cached = SongParser.parseSongList(
            File(temp.root, LibraryRepository.LIBRARY_CACHE_FILE).readText(),
        )
        assertEquals(listOf("imp_a", "imp_b"), cached.map { it.songId })

        api.fetchError = BffException("offline")
        repo.refreshLibrary()
        assertEquals("offline", repo.currentSnapshot().error)
        assertEquals(1, api.fetchCalls)
        api.fetchError = null
        repo.applyServerSongs(listOf(serverSong("imp_c")))
        assertEquals(1, api.fetchCalls)
        val recovered = repo.currentSnapshot()
        assertNull(recovered.error)
        assertEquals(
            listOf(SEED_SONG_ID, "imp_c"),
            recovered.songs.map { it.songId },
        )
        repo.close()
    }

    @Test
    fun existingInstalledSeedKeepsItsOldIdentityAndLocalAssets() {
        val api = FakeApi().apply {
            songs = listOf(serverSong(songId = OLD_SEED_SONG_ID, title = "Server Old Seed"))
            downloadErrorFor = { throw AssertionError("network used") }
        }
        val store = MemorySeedRemovedStore()
        val repo = repository(
            api,
            store,
            seedLoader = { seedSong(OLD_SEED_SONG_ID, "齊來讚美", OLD_SEED_CONTENT_HASH) },
        )
        repo.initialize()
        val initial = repo.currentSnapshot().songs.single()
        assertEquals(OLD_SEED_SONG_ID, initial.songId)
        assertEquals("齊來讚美", initial.title)
        assertFalse(initial.songId == SEED_SONG_ID)

        repo.refreshLibrary()
        val merged = repo.currentSnapshot().songs.single()
        assertEquals(OLD_SEED_SONG_ID, merged.songId)
        assertTrue(merged.seedLocal)
        assertEquals(File(seedDir(), "audio.mp3").absolutePath, merged.audioUrl)
        assertEquals(File(seedDir(), "analysis.json").absolutePath, merged.analysisUrl)
        assertTrue(api.downloadedUrls.isEmpty())

        repo.removeSong(merged)
        assertEquals(listOf(OLD_SEED_SONG_ID), api.deletedIds)
        assertTrue(store.removedValue)
        assertTrue(repo.currentSnapshot().songs.isEmpty())
        assertTrue(File(seedDir(), "audio.mp3").isFile)
        repo.close()
    }

    private companion object {
        const val SEED_CONTENT_HASH = "1862ddfb0e81ef72ee2086d74e0c6a45cba6f34a0248b15000a48c7b0cbd1b18"
        const val SEED_SONG_ID = "imp_$SEED_CONTENT_HASH"
        const val OLD_SEED_CONTENT_HASH = "3e495368abcf8207f55272b96b26a66a3e22359b3e4f2a9621248fd40dc46364"
        const val OLD_SEED_SONG_ID = "imp_$OLD_SEED_CONTENT_HASH"
    }
}
