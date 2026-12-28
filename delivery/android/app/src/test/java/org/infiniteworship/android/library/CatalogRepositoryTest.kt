package org.infiniteworship.android.library

import org.infiniteworship.android.model.CatalogResponse
import org.infiniteworship.android.model.CatalogSong
import org.infiniteworship.android.model.ImportResponse
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.net.BffApi
import org.infiniteworship.android.net.BffException
import org.infiniteworship.android.net.DeleteResult
import org.infiniteworship.android.seed.SeedSongParser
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
import java.util.ArrayDeque
import java.util.concurrent.Executor

class CatalogRepositoryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class MemorySeedRemovedStore(var removedValue: Boolean = false) : SeedRemovedStore {
        override fun isRemoved(): Boolean = removedValue
        override fun setRemoved(removed: Boolean) {
            removedValue = removed
        }
    }

    private class FakeApi : BffApi {
        var catalogResponse: CatalogResponse = CatalogResponse(enabled = true, songs = emptyList())
        @Volatile var catalogError: Exception? = null
        var importResponse: ImportResponse = ImportResponse("imp_default", SongStatus.PENDING)
        @Volatile var importError: Exception? = null
        var songs: List<Song> = emptyList()
        @Volatile var fetchError: Exception? = null
        @Volatile var onFetch: (() -> Unit)? = null
        @Volatile var catalogCalls = 0
        @Volatile var fetchCalls = 0
        val importCalls = ArrayList<String>()

        override fun fetchCatalog(): CatalogResponse {
            catalogCalls += 1
            catalogError?.let { throw it }
            return catalogResponse
        }

        override fun importSong(contentHash: String): ImportResponse {
            importCalls.add(contentHash)
            importError?.let { throw it }
            return importResponse
        }

        override fun fetchSongs(): List<Song> {
            fetchCalls += 1
            onFetch?.invoke()
            fetchError?.let { throw it }
            return songs.toList()
        }

        override fun deleteSong(songId: String): DeleteResult =
            throw UnsupportedOperationException("not used")

        override fun downloadMedia(url: String, target: File) =
            throw UnsupportedOperationException("not used")
    }

    private class FakeScheduler : PollScheduler {
        inner class Task(val delayMs: Long, val task: () -> Unit) : Cancelable {
            var canceled = false
            var executed = false
            override fun cancel() {
                canceled = true
            }
        }

        private val lock = Any()
        private val tasks = ArrayList<Task>()

        override fun schedule(delayMs: Long, task: () -> Unit): Cancelable =
            synchronized(lock) {
                Task(delayMs, task).also { tasks.add(it) }
            }

        fun active(): List<Task> = synchronized(lock) {
            tasks.filter { !it.canceled && !it.executed }
        }

        fun all(): List<Task> = synchronized(lock) { tasks.toList() }

        fun runNext(): Task? {
            val target = synchronized(lock) {
                tasks.firstOrNull { !it.canceled && !it.executed }
            } ?: return null
            synchronized(lock) { target.executed = true }
            target.task()
            return target
        }
    }

    private fun hashOf(c: Char): String = c.toString().repeat(64)

    private fun seedSong(): Song {
        val dir = File(temp.root, SeedSongParser.SEED_DIR_NAME)
        dir.mkdirs()
        val audio = File(dir, "audio.mp3").apply { writeBytes("seed-audio".toByteArray()) }
        val analysis = File(dir, "analysis.json").apply { writeText("""{"segments":[]}""") }
        val lyrics = File(dir, "lyrics.lrc").apply { writeText("[00:01.00]one\n[00:02.00]two\n") }
        return Song(
            songId = SEED_SONG_ID,
            title = "安靜",
            duration = 287.27728,
            status = SongStatus.PENDING,
            audioUrl = audio.absolutePath,
            analysisUrl = analysis.absolutePath,
            lyricsUrl = lyrics.absolutePath,
            failureReason = null,
            source = "sow",
            sowRecordingId = SEED_CONTENT_HASH,
            sections = listOf(SongSection("verse", 30.32, 61.83)),
            createdAt = "2026-12-27T11:03:05.697Z",
            seedLocal = false,
            composer = "游智婷",
        )
    }

    private fun catalogSong(
        contentHash: String,
        title: String = "Catalog $contentHash",
        pinyin: String? = null,
        composer: String? = null,
        album: String? = null,
        preview: String? = "lyrics preview",
        key: String? = "G",
        bpm: Double? = 72.0,
        duration: Double? = 205.0,
    ): CatalogSong = CatalogSong(
        songId = "sow_${contentHash.take(8)}",
        title = title,
        titlePinyin = pinyin,
        composer = composer,
        lyricist = null,
        albumName = album,
        musicalKey = key,
        contentHash = contentHash,
        hashPrefix = contentHash.take(12),
        tempoBpm = bpm,
        durationSeconds = duration,
        importedAt = null,
        lyricsPreview = preview,
    )

    private fun serverSong(
        songId: String,
        status: SongStatus = SongStatus.READY,
        title: String = "Server $songId",
        failureReason: String? = null,
    ): Song = Song(
        songId = songId,
        title = title,
        duration = 180.0,
        status = status,
        audioUrl = "https://media.example/media/$songId",
        analysisUrl = "https://media.example/analysis/$songId.json",
        lyricsUrl = "https://media.example/media/$songId.lrc",
        failureReason = failureReason,
        source = "sow",
        sowRecordingId = songId.removePrefix(ImportPrefix),
        sections = null,
        createdAt = "2026-12-24T00:00:00.000Z",
        seedLocal = false,
        composer = null,
    )

    private fun library(
        api: FakeApi,
        store: MemorySeedRemovedStore = MemorySeedRemovedStore(),
    ): LibraryRepository {
        val repo = LibraryRepository(
            api = api,
            filesDir = temp.root,
            seedLoader = { seedSong() },
            seedRemovedStore = store,
            mainPost = { it() },
            executor = Executor { it.run() },
            log = { _, _ -> },
        )
        repo.initialize()
        return repo
    }

    private fun catalogRepository(
        api: FakeApi,
        library: LibraryRepository,
        scheduler: FakeScheduler,
        executor: Executor = Executor { it.run() },
    ): CatalogRepository = CatalogRepository(
        api = api,
        library = library,
        scheduler = scheduler,
        mainPost = { it() },
        executor = executor,
        log = { _, _ -> },
    )

    private fun drain(queue: ArrayDeque<Runnable>) {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }

    @Test
    fun loadsCatalogOnOpenFiltersByAllFieldsAndMapsEmptyState() {
        val hashA = hashOf('a')
        val hashB = hashOf('b')
        val songA = catalogSong(
            contentHash = hashA,
            title = "高舉雙手敬拜",
            pinyin = "gao_ju_shuang_shou_jing_bai",
            composer = "周雯心",
            album = "恢復敬拜",
        )
        val songB = catalogSong(
            contentHash = hashB,
            title = "Other Song",
            pinyin = "qi_ta_ge_qu",
            composer = "Other Composer",
            album = "Other Album",
        )
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA, songB))
        }
        val lib = library(api)
        val repo = catalogRepository(api, lib, FakeScheduler())
        assertEquals(0, api.catalogCalls)

        repo.onSheetOpened()
        assertEquals(1, api.catalogCalls)
        val loaded = repo.currentSnapshot()
        assertTrue(loaded.loaded)
        assertFalse(loaded.loading)
        assertNull(loaded.error)
        assertTrue(loaded.enabled)
        assertEquals(2, loaded.totalCount)
        assertEquals(listOf(hashA, hashB), loaded.rows.map { it.song.contentHash })

        repo.setQuery("高舉雙手")
        assertEquals(listOf(hashA), repo.currentSnapshot().rows.map { it.song.contentHash })
        repo.setQuery("GAO_JU")
        assertEquals(listOf(hashA), repo.currentSnapshot().rows.map { it.song.contentHash })
        repo.setQuery(" 周雯心 ")
        assertEquals(listOf(hashA), repo.currentSnapshot().rows.map { it.song.contentHash })
        repo.setQuery("恢復敬拜")
        assertEquals(listOf(hashA), repo.currentSnapshot().rows.map { it.song.contentHash })
        repo.setQuery("no-match")
        val noMatch = repo.currentSnapshot()
        assertTrue(noMatch.rows.isEmpty())
        assertEquals(2, noMatch.totalCount)
        assertEquals("no-match", noMatch.query)
        repo.setQuery("")
        assertEquals(2, repo.currentSnapshot().rows.size)

        // Empty catalog keeps the loaded-empty state distinct from a filtered zero-result state.
        api.catalogResponse = CatalogResponse(true, emptyList())
        repo.loadCatalog()
        val empty = repo.currentSnapshot()
        assertTrue(empty.loaded)
        assertTrue(empty.rows.isEmpty())
        assertEquals(0, empty.totalCount)
        repo.close()
        lib.close()
    }

    @Test
    fun preloadLearnsEnabledAndFailureShowsRetryStateBeforeRecovering() {
        val song = catalogSong(hashOf('a'), title = "Song")
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(false, listOf(song))
        }
        val lib = library(api)
        val repo = catalogRepository(api, lib, FakeScheduler())
        repo.preload()
        assertEquals(1, api.catalogCalls)
        val preloaded = repo.currentSnapshot()
        assertFalse(preloaded.enabled)
        assertTrue(preloaded.loaded)
        assertNull(preloaded.error)

        api.catalogError = BffException("Network error: offline")
        repo.onSheetOpened()
        assertEquals(2, api.catalogCalls)
        val offline = repo.currentSnapshot()
        assertTrue(offline.loaded)
        assertFalse(offline.loading)
        assertEquals("Network error: offline", offline.error)
        assertEquals(listOf(song.contentHash), offline.rows.map { it.song.contentHash })

        api.catalogError = BffException("Invalid server response: bad json")
        repo.loadCatalog()
        assertEquals("Invalid server response: bad json", repo.currentSnapshot().error)

        api.catalogError = null
        api.catalogResponse = CatalogResponse(true, listOf(song))
        repo.loadCatalog()
        val recovered = repo.currentSnapshot()
        assertTrue(recovered.loaded)
        assertTrue(recovered.enabled)
        assertNull(recovered.error)
        assertFalse(recovered.loading)
        assertEquals(listOf(song.contentHash), recovered.rows.map { it.song.contentHash })
        repo.close()
        lib.close()
    }

    @Test
    fun preloadFailureIsIgnoredUntilSheetOpens() {
        val api = FakeApi().apply { catalogError = BffException("offline") }
        val lib = library(api)
        val repo = catalogRepository(api, lib, FakeScheduler())
        repo.preload()
        val snap = repo.currentSnapshot()
        assertTrue(snap.enabled)
        assertFalse(snap.loaded)
        assertNull(snap.error)
        repo.close()
        lib.close()
    }

    @Test
    fun membershipMapsSeedAndServerLibraryStates() {
        val seedHash = SEED_CONTENT_HASH
        val readyHash = hashOf('a')
        val pendingHash = hashOf('b')
        val processingHash = hashOf('c')
        val failedHash = hashOf('d')
        val missingHash = hashOf('e')
        val catalogSongs = listOf(
            catalogSong(seedHash, title = "安靜"),
            catalogSong(readyHash),
            catalogSong(pendingHash),
            catalogSong(processingHash),
            catalogSong(failedHash),
            catalogSong(missingHash),
        )
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, catalogSongs)
            songs = listOf(
                serverSong("imp_$readyHash", SongStatus.READY),
                serverSong("imp_$pendingHash", SongStatus.PENDING),
                serverSong("imp_$processingHash", SongStatus.PROCESSING),
                serverSong("imp_$failedHash", SongStatus.FAILED, failureReason = "bad file"),
            )
        }
        val lib = library(api)
        lib.refreshLibrary()
        val repo = catalogRepository(api, lib, FakeScheduler())
        repo.onSheetOpened()

        val rows = repo.currentSnapshot().rows.associateBy { it.song.contentHash }
        assertEquals(6, rows.size)
        assertEquals(CatalogRowState.READY, rows.getValue(seedHash).state)
        assertTrue(rows.getValue(seedHash).librarySong!!.seedLocal)
        assertEquals(SEED_SONG_ID, rows.getValue(seedHash).songId)
        assertEquals(CatalogRowState.READY, rows.getValue(readyHash).state)
        assertNotNull(rows.getValue(readyHash).librarySong)
        assertEquals(CatalogRowState.ANALYZING, rows.getValue(pendingHash).state)
        assertEquals(CatalogRowState.ANALYZING, rows.getValue(processingHash).state)
        assertEquals(CatalogRowState.FAILED, rows.getValue(failedHash).state)
        assertEquals("bad file", rows.getValue(failedHash).failureReason)
        assertEquals(CatalogRowState.NOT_IMPORTED, rows.getValue(missingHash).state)
        assertNull(rows.getValue(missingHash).librarySong)

        val snapshotRows = repo.currentSnapshot().rows
        @Suppress("UNCHECKED_CAST")
        val mutable = snapshotRows as MutableList<CatalogRow>
        assertThrows(UnsupportedOperationException::class.java) { mutable.add(snapshotRows[0]) }
        repo.close()
        lib.close()
    }

    @Test
    fun importInFlightDisablesAddAndReadyReimportIsNoOp() {
        val hashA = hashOf('a')
        val hashB = hashOf('b')
        val songA = catalogSong(hashA)
        val songB = catalogSong(hashB)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA, songB))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val queue = ArrayDeque<Runnable>()
        val repo = catalogRepository(api, lib, scheduler, executor = Executor { queue.addLast(it) })
        repo.onSheetOpened()
        drain(queue)
        repo.onForegroundChanged(true)

        repo.importSong(songA)
        val inFlight = repo.currentSnapshot()
        assertEquals(hashA, inFlight.importingHash)
        assertEquals(
            CatalogRowState.IMPORTING,
            inFlight.rows.first { it.song.contentHash == hashA }.state,
        )
        assertTrue(api.importCalls.isEmpty())
        repo.importSong(songA)
        repo.importSong(songB)
        assertTrue(queue.isNotEmpty())

        val importTask = queue.removeFirst()
        importTask.run()
        assertEquals(listOf(hashA), api.importCalls)
        val pending = repo.currentSnapshot()
        assertNull(pending.importingHash)
        assertEquals(hashA, pending.pendingHash)
        assertEquals(
            CatalogRowState.ANALYZING,
            pending.rows.first { it.song.contentHash == hashA }.state,
        )
        assertEquals(1, scheduler.active().size)
        assertEquals(POLL_INTERVAL_MS, scheduler.active()[0].delayMs)
        drain(queue)
        assertEquals(hashA, repo.currentSnapshot().pendingHash)
        repo.importSong(songB)
        assertTrue(queue.isEmpty())
        assertEquals(listOf(hashA), api.importCalls)

        val catalogBeforeLibraryTerminal = api.catalogCalls
        api.songs = listOf(serverSong("imp_$hashA", SongStatus.READY))
        lib.refreshLibrary()
        drain(queue)
        assertEquals(catalogBeforeLibraryTerminal + 1, api.catalogCalls)
        val ready = repo.currentSnapshot()
        assertNull(ready.pendingHash)
        assertEquals(
            CatalogRowState.READY,
            ready.rows.first { it.song.contentHash == hashA }.state,
        )
        assertTrue(scheduler.active().isEmpty())

        val importCount = api.importCalls.size
        repo.importSong(songA)
        assertTrue(queue.isEmpty())
        assertEquals(importCount, api.importCalls.size)
        assertNull(repo.currentSnapshot().importingHash)
        repo.close()
        lib.close()
    }

    @Test
    fun importPostErrorShowsActionErrorAndReadyImportSchedulesNoPoll() {
        val hashA = hashOf('a')
        val hashB = hashOf('b')
        val songA = catalogSong(hashA)
        val songB = catalogSong(hashB)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA, songB))
            importError = BffException("Catalog unavailable", 503)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        val catalogBefore = api.catalogCalls
        val fetchBefore = api.fetchCalls

        repo.importSong(songA)
        val errored = repo.currentSnapshot()
        assertNull(errored.importingHash)
        val rowA = errored.rows.first { it.song.contentHash == hashA }
        assertEquals(CatalogRowState.NOT_IMPORTED, rowA.state)
        assertEquals("Catalog unavailable", rowA.actionError)
        assertTrue(scheduler.active().isEmpty())
        assertEquals(catalogBefore + 1, api.catalogCalls)
        assertEquals(fetchBefore + 1, api.fetchCalls)

        api.importError = null
        api.importResponse = ImportResponse("imp_$hashB", SongStatus.FAILED)
        api.songs = listOf(serverSong("imp_$hashB", SongStatus.FAILED, failureReason = "decode failed"))
        repo.importSong(songB)
        val failed = repo.currentSnapshot()
        assertNull(failed.importingHash)
        assertTrue(scheduler.active().isEmpty())
        val rowB = failed.rows.first { it.song.contentHash == hashB }
        assertEquals(CatalogRowState.FAILED, rowB.state)
        assertEquals("decode failed", rowB.failureReason)
        assertNull(rowB.actionError)
        assertEquals(catalogBefore + 2, api.catalogCalls)
        assertEquals(fetchBefore + 2, api.fetchCalls)

        api.importResponse = ImportResponse("imp_$hashA", SongStatus.READY)
        api.songs = listOf(
            serverSong("imp_$hashA", SongStatus.READY),
            serverSong("imp_$hashB", SongStatus.FAILED, failureReason = "decode failed"),
        )
        repo.importSong(songA)
        val ready = repo.currentSnapshot()
        assertNull(ready.importingHash)
        assertTrue(scheduler.active().isEmpty())
        val readyRowA = ready.rows.first { it.song.contentHash == hashA }
        assertEquals(CatalogRowState.READY, readyRowA.state)
        assertNotNull(readyRowA.librarySong)
        assertNull(readyRowA.actionError)
        repo.close()
        lib.close()
    }

    @Test
    fun pendingPollStopsOnReadyAndRefreshesCatalogAndLibrary() {
        val hashA = hashOf('a')
        val songA = catalogSong(hashA)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        repo.importSong(songA)
        assertEquals(1, scheduler.active().size)
        assertEquals(POLL_INTERVAL_MS, scheduler.active()[0].delayMs)
        val catalogAfterImport = api.catalogCalls
        val fetchAfterImport = api.fetchCalls

        api.songs = listOf(serverSong("imp_$hashA", SongStatus.PENDING))
        val first = scheduler.runNext()
        assertNotNull(first)
        assertEquals(POLL_INTERVAL_MS, first!!.delayMs)
        assertEquals(CatalogRowState.ANALYZING, repo.currentSnapshot().rows.single().state)
        assertEquals(1, scheduler.active().size)
        assertEquals(POLL_INTERVAL_MS, scheduler.active()[0].delayMs)
        assertEquals(fetchAfterImport + 1, api.fetchCalls)

        api.songs = listOf(serverSong("imp_$hashA", SongStatus.READY))
        scheduler.runNext()
        val done = repo.currentSnapshot()
        assertNull(done.pendingHash)
        assertEquals(CatalogRowState.READY, done.rows.single().state)
        assertTrue(scheduler.active().isEmpty())
        assertTrue(lib.currentSnapshot().songs.any { it.songId == "imp_$hashA" && it.status == SongStatus.READY })
        assertEquals(catalogAfterImport + 1, api.catalogCalls)
        assertEquals(fetchAfterImport + 2, api.fetchCalls)
        assertNull(scheduler.runNext())
        repo.close()
        lib.close()
    }

    @Test
    fun pendingPollStopsOnFailedTarget() {
        val hashA = hashOf('a')
        val songA = catalogSong(hashA)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        repo.importSong(songA)
        val catalogBefore = api.catalogCalls

        api.songs = listOf(serverSong("imp_$hashA", SongStatus.FAILED, failureReason = "bad audio"))
        scheduler.runNext()
        val failed = repo.currentSnapshot()
        assertNull(failed.pendingHash)
        assertEquals(CatalogRowState.FAILED, failed.rows.single().state)
        assertEquals("bad audio", failed.rows.single().failureReason)
        assertTrue(scheduler.active().isEmpty())
        assertEquals(catalogBefore + 1, api.catalogCalls)
        repo.close()
        lib.close()
    }

    @Test
    fun threeMissingPollsStopAndClearPending() {
        val hashA = hashOf('a')
        val songA = catalogSong(hashA)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        repo.importSong(songA)
        val catalogBefore = api.catalogCalls
        val fetchBefore = api.fetchCalls

        scheduler.runNext()
        assertEquals(1, scheduler.active().size)
        assertEquals(hashA, repo.currentSnapshot().pendingHash)
        scheduler.runNext()
        assertEquals(1, scheduler.active().size)
        assertEquals(hashA, repo.currentSnapshot().pendingHash)
        scheduler.runNext()
        val stopped = repo.currentSnapshot()
        assertNull(stopped.pendingHash)
        assertEquals(CatalogRowState.NOT_IMPORTED, stopped.rows.single().state)
        assertTrue(scheduler.active().isEmpty())
        assertNull(scheduler.runNext())
        assertEquals(fetchBefore + 3, api.fetchCalls)
        assertEquals(catalogBefore + 1, api.catalogCalls)
        repo.close()
        lib.close()
    }

    @Test
    fun threeFetchErrorsStopAndRefreshLibrary() {
        val hashA = hashOf('a')
        val songA = catalogSong(hashA)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        repo.importSong(songA)
        val catalogBefore = api.catalogCalls
        val fetchBefore = api.fetchCalls
        api.fetchError = BffException("Network error: offline")

        scheduler.runNext()
        assertEquals(1, scheduler.active().size)
        scheduler.runNext()
        assertEquals(1, scheduler.active().size)
        scheduler.runNext()
        val stopped = repo.currentSnapshot()
        assertNull(stopped.pendingHash)
        assertTrue(scheduler.active().isEmpty())
        assertNull(scheduler.runNext())
        assertEquals(fetchBefore + 4, api.fetchCalls) // 3 poll failures + terminal Library refresh
        assertEquals(catalogBefore + 1, api.catalogCalls)
        assertEquals("Network error: offline", lib.currentSnapshot().error)
        repo.close()
        lib.close()
    }

    @Test
    fun pollLifecycleStopsOnCloseAndBackgroundAndResumes() {
        val hashA = hashOf('a')
        val songA = catalogSong(hashA)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        repo.importSong(songA)
        val initialTasks = scheduler.all()
        assertEquals(1, initialTasks.size)
        assertEquals(1, scheduler.active().size)

        repo.onSheetClosed()
        assertTrue(initialTasks[0].canceled)
        assertTrue(scheduler.active().isEmpty())
        assertNull(scheduler.runNext())
        assertEquals(hashA, repo.currentSnapshot().pendingHash)

        repo.onSheetOpened()
        assertEquals(1, scheduler.active().size)
        assertEquals(POLL_INTERVAL_MS, scheduler.active()[0].delayMs)
        repo.onForegroundChanged(false)
        assertTrue(scheduler.active().isEmpty())
        assertNull(scheduler.runNext())
        assertEquals(hashA, repo.currentSnapshot().pendingHash)

        repo.onForegroundChanged(true)
        assertEquals(1, scheduler.active().size)
        api.songs = listOf(serverSong("imp_$hashA", SongStatus.READY))
        scheduler.runNext()
        assertNull(repo.currentSnapshot().pendingHash)
        assertTrue(scheduler.active().isEmpty())
        assertEquals(CatalogRowState.READY, repo.currentSnapshot().rows.single().state)
        repo.close()
        lib.close()
    }

    @Test
    fun inFlightPollResultIgnoredAfterSheetCloseAndBackground() {
        val hashA = hashOf('a')
        val songA = catalogSong(hashA)
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(songA))
            importResponse = ImportResponse("imp_$hashA", SongStatus.PENDING)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        var repoRef: CatalogRepository? = null
        val repo = catalogRepository(api, lib, scheduler).also { repoRef = it }
        repo.onSheetOpened()
        repo.onForegroundChanged(true)
        repo.importSong(songA)
        val fetchBefore = api.fetchCalls
        api.songs = listOf(serverSong("imp_$hashA", SongStatus.READY))

        api.onFetch = { repoRef!!.onSheetClosed() }
        scheduler.runNext()
        assertEquals(hashA, repo.currentSnapshot().pendingHash)
        assertFalse(lib.currentSnapshot().songs.any { it.songId == "imp_$hashA" })
        assertTrue(scheduler.active().isEmpty())
        assertEquals(fetchBefore + 1, api.fetchCalls)

        api.onFetch = null
        repo.onSheetOpened()
        assertEquals(1, scheduler.active().size)
        api.onFetch = { repoRef!!.onForegroundChanged(false) }
        scheduler.runNext()
        assertEquals(hashA, repo.currentSnapshot().pendingHash)
        assertFalse(lib.currentSnapshot().songs.any { it.songId == "imp_$hashA" })
        assertTrue(scheduler.active().isEmpty())
        assertEquals(fetchBefore + 2, api.fetchCalls)

        api.onFetch = null
        repo.onForegroundChanged(true)
        assertEquals(1, scheduler.active().size)
        repo.close()
        lib.close()
    }

    @Test
    fun seedRemovalAllowsReimportAndLocalizesSeedRow() {
        val seedHash = SEED_CONTENT_HASH
        val seedCatalogSong = catalogSong(seedHash, title = "安靜")
        val api = FakeApi().apply {
            catalogResponse = CatalogResponse(true, listOf(seedCatalogSong))
            importResponse = ImportResponse(SEED_SONG_ID, SongStatus.READY)
        }
        val lib = library(api)
        val scheduler = FakeScheduler()
        val repo = catalogRepository(api, lib, scheduler)
        repo.onSheetOpened()
        assertEquals(CatalogRowState.READY, repo.currentSnapshot().rows.single().state)
        assertTrue(repo.currentSnapshot().rows.single().librarySong!!.seedLocal)

        val seedRow = lib.currentSnapshot().songs.single { it.songId == SEED_SONG_ID }
        lib.removeSong(seedRow)
        assertEquals(CatalogRowState.NOT_IMPORTED, repo.currentSnapshot().rows.single().state)

        api.songs = listOf(
            serverSong(
                SEED_SONG_ID,
                SongStatus.READY,
                title = "Server Seed",
            ),
        )
        repo.onForegroundChanged(true)
        repo.importSong(seedCatalogSong)
        val reimported = repo.currentSnapshot().rows.single()
        assertEquals(CatalogRowState.READY, reimported.state)
        assertTrue(reimported.librarySong!!.seedLocal)
        assertEquals(
            File(File(temp.root, SeedSongParser.SEED_DIR_NAME), "audio.mp3").absolutePath,
            reimported.librarySong!!.audioUrl,
        )
        assertTrue(scheduler.active().isEmpty())
        repo.close()
        lib.close()
    }

    private companion object {
        const val POLL_INTERVAL_MS = 3_000L
        const val ImportPrefix = "imp_"
        const val SEED_CONTENT_HASH = "1862ddfb0e81ef72ee2086d74e0c6a45cba6f34a0248b15000a48c7b0cbd1b18"
        const val SEED_SONG_ID = "imp_$SEED_CONTENT_HASH"
    }
}
