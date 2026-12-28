package org.infiniteworship.android.library

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.infiniteworship.android.model.CatalogResponse
import org.infiniteworship.android.model.CatalogSong
import org.infiniteworship.android.model.ImportResponse
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.net.BffApi
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** State of one Catalog row joined against the current Library. */
enum class CatalogRowState { NOT_IMPORTED, IMPORTING, ANALYZING, READY, FAILED }

data class CatalogRow(
    val song: CatalogSong,
    val songId: String,
    val state: CatalogRowState,
    val librarySong: Song?,
    val failureReason: String?,
    val actionError: String?,
)

/** Immutable main-thread view of the Catalog sheet. */
data class CatalogSnapshot(
    val enabled: Boolean = true,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val rows: List<CatalogRow> = emptyList(),
    val totalCount: Int = 0,
    val query: String = "",
    val error: String? = null,
    val importingHash: String? = null,
    val pendingHash: String? = null,
)

fun interface CatalogListener {
    fun onCatalogChanged(snapshot: CatalogSnapshot)
}

fun interface Cancelable {
    fun cancel()
}

fun interface PollScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): Cancelable
}

fun catalogSongId(contentHash: String): String = "imp_$contentHash"

/** Case-insensitive Catalog search across title, pinyin, composer, and album. */
fun filterCatalogRows(rows: List<CatalogRow>, query: String): List<CatalogRow> {
    val needle = query.trim()
    if (needle.isEmpty()) return rows
    val lower = needle.lowercase(Locale.ROOT)
    return rows.filter { row ->
        matchesCatalogQuery(row.song, lower)
    }
}

private fun matchesCatalogQuery(song: CatalogSong, lowerNeedle: String): Boolean =
    listOf(song.title, song.titlePinyin, song.composer, song.albumName).any { candidate ->
        !candidate.isNullOrBlank() && candidate.lowercase(Locale.ROOT).contains(lowerNeedle)
    }

/**
 * Join Catalog rows to Library membership by canonical `imp_<content_hash>`
 * (which also identifies the localized seed row), applying the specified
 * state precedence: importing → library ready → failed → library pending →
 * response pending → not imported.
 */
fun buildCatalogRows(
    songs: List<CatalogSong>,
    librarySongs: List<Song>,
    importingHash: String? = null,
    pendingHash: String? = null,
    actionErrors: Map<String, String> = emptyMap(),
): List<CatalogRow> {
    val byId = HashMap<String, Song>(librarySongs.size)
    for (song in librarySongs) byId[song.songId] = song
    return songs.map { song ->
        val songId = catalogSongId(song.contentHash)
        val librarySong = byId[songId]
        val state = when {
            song.contentHash == importingHash -> CatalogRowState.IMPORTING
            librarySong?.status == SongStatus.READY -> CatalogRowState.READY
            librarySong?.status == SongStatus.FAILED -> CatalogRowState.FAILED
            librarySong?.status == SongStatus.PENDING ||
                librarySong?.status == SongStatus.PROCESSING -> CatalogRowState.ANALYZING
            song.contentHash == pendingHash -> CatalogRowState.ANALYZING
            else -> CatalogRowState.NOT_IMPORTED
        }
        CatalogRow(
            song = song,
            songId = songId,
            state = state,
            librarySong = librarySong,
            failureReason = librarySong?.failureReason,
            actionError = actionErrors[song.contentHash],
        )
    }
}

/**
 * Catalog sheet controller (issue #95): loads `GET /api/catalog` on open,
 * filters client-side, imports via `POST /api/catalog/import`, polls
 * `GET /api/songs` every 3 s only while the sheet is open, the app is in the
 * foreground, and an import is pending, and maps Library membership onto rows.
 *
 * All public methods run on the main thread; BFF work runs on the serial
 * executor and posts results back through [mainPost]. Snapshots are immutable.
 */
class CatalogRepository(
    private val api: BffApi,
    private val library: LibraryRepository,
    private val scheduler: PollScheduler,
    private val mainPost: (() -> Unit) -> Unit = { it() },
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "iw-catalog").apply { isDaemon = true }
    },
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val listeners = CopyOnWriteArraySet<CatalogListener>()

    @Volatile
    private var closed = false

    private var enabled = true
    private var loading = false
    private var loaded = false
    private var songs: List<CatalogSong> = emptyList()
    private var librarySongs: List<Song> = emptyList()
    private var query = ""
    private var error: String? = null
    private var importingHash: String? = null
    private var pendingHash: String? = null
    private var pendingSongId: String? = null
    private var actionErrors: Map<String, String> = emptyMap()
    private var missedPolls = 0
    private var sheetOpen = false
    private var foreground = false
    private var pollCancelable: Cancelable? = null
    private var pollInFlight = false
    private var pollGeneration = 0

    private var snapshot = CatalogSnapshot()

    private val libraryListener = LibraryListener { librarySnapshot ->
        handleLibraryChanged(librarySnapshot)
    }

    init {
        library.addListener(libraryListener)
    }

    companion object {
        const val POLL_INTERVAL_MS = 3_000L
        const val MAX_MISSED_POLLS = 3
        const val IMPORT_PREFIX = "imp_"

        /** Production factory: Handler-backed main dispatch, scheduler, and Android logging. */
        fun create(
            context: Context,
            api: BffApi,
            library: LibraryRepository,
        ): CatalogRepository {
            val mainHandler = Handler(Looper.getMainLooper())
            val pollScheduler = PollScheduler { delayMs, task ->
                val runnable = Runnable { task() }
                mainHandler.postDelayed(runnable, delayMs)
                Cancelable { mainHandler.removeCallbacks(runnable) }
            }
            return CatalogRepository(
                api = api,
                library = library,
                scheduler = pollScheduler,
                mainPost = { action -> mainHandler.post(action) },
                log = { message, throwable ->
                    if (throwable != null) Log.w("IW", message, throwable) else Log.w("IW", message)
                },
            )
        }
    }

    fun currentSnapshot(): CatalogSnapshot = snapshot

    fun addListener(listener: CatalogListener) {
        if (closed) return
        listeners.add(listener)
        val current = currentSnapshot()
        mainPost {
            if (!closed && listeners.contains(listener)) {
                listener.onCatalogChanged(current)
            }
        }
    }

    fun removeListener(listener: CatalogListener) {
        listeners.remove(listener)
    }

    fun close() {
        if (closed) return
        closed = true
        cancelPoll()
        pollGeneration += 1
        pollInFlight = false
        library.removeListener(libraryListener)
        listeners.clear()
        (executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
    }

    /** Silent first-launch catalog fetch: learns `enabled` and warms rows; failures are ignored. */
    fun preload() {
        if (closed) return
        val task = Runnable {
            val result = try {
                Result.success(api.fetchCatalog())
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainPost { applyPreloadResult(result) }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            log("Catalog preload rejected", e)
        }
    }

    /** Load `GET /api/catalog` for the Catalog sheet or an outcome refresh. */
    fun loadCatalog() {
        if (closed) return
        loading = true
        error = null
        publish()
        val task = Runnable {
            val result = try {
                Result.success(api.fetchCatalog())
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainPost { applyCatalogLoadResult(result) }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            mainPost { applyCatalogLoadResult(Result.failure(e)) }
        }
    }

    fun setQuery(value: String) {
        if (closed || query == value) return
        query = value
        publish()
    }

    fun onSheetOpened() {
        if (closed) return
        sheetOpen = true
        loadCatalog()
        syncPoll()
    }

    fun onSheetClosed() {
        if (closed) return
        sheetOpen = false
        cancelPoll()
        pollGeneration += 1
        pollInFlight = false
    }

    fun onForegroundChanged(value: Boolean) {
        if (closed || foreground == value) return
        foreground = value
        if (value) {
            syncPoll()
        } else {
            cancelPoll()
            pollGeneration += 1
            pollInFlight = false
        }
    }

    /**
     * Import [song] via `POST /api/catalog/import`. No-op for rows that are
     * already importing/analyzing/ready/failed and while another import POST
     * is in flight.
     */
    fun importSong(song: CatalogSong) {
        if (closed) return
        if (importingHash != null || pendingHash != null) return
        val hash = song.contentHash
        val existing = buildCatalogRows(
            songs = songs,
            librarySongs = librarySongs,
            importingHash = importingHash,
            pendingHash = pendingHash,
            actionErrors = actionErrors,
        ).firstOrNull { it.song.contentHash == hash }
        if (existing != null && existing.state != CatalogRowState.NOT_IMPORTED) return
        importingHash = hash
        actionErrors = actionErrors - hash
        publish()

        val task = Runnable {
            val result = try {
                Result.success(api.importSong(hash))
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainPost { handleImportResult(hash, result) }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            mainPost { handleImportResult(hash, Result.failure(e)) }
        }
    }

    // ---------------------------------------------------------------------
    // Network result handlers (main thread)
    // ---------------------------------------------------------------------

    private fun applyPreloadResult(result: Result<CatalogResponse>) {
        if (closed) return
        result.onSuccess { response ->
            enabled = response.enabled
            songs = response.songs.toList()
            loaded = true
            publish()
        }
    }

    private fun applyCatalogLoadResult(result: Result<CatalogResponse>) {
        if (closed) return
        loading = false
        result.onSuccess { response ->
            enabled = response.enabled
            songs = response.songs.toList()
            loaded = true
            error = null
        }.onFailure { failure ->
            error = userMessage(failure)
        }
        publish()
    }

    private fun handleImportResult(hash: String, result: Result<ImportResponse>) {
        if (closed) return
        if (importingHash != hash) return
        importingHash = null
        result.onSuccess { response ->
            when (response.status) {
                SongStatus.PENDING, SongStatus.PROCESSING -> {
                    pendingHash = hash
                    pendingSongId = response.songId.takeIf { it.isNotBlank() } ?: catalogSongId(hash)
                    missedPolls = 0
                    cancelPoll()
                    pollGeneration += 1
                    pollInFlight = false
                }
                SongStatus.READY, SongStatus.FAILED -> {
                    if (pendingHash == hash) clearPending()
                }
            }
        }.onFailure { failure ->
            actionErrors = actionErrors + (hash to userMessage(failure))
        }
        publish()
        refreshAfterOutcome()
        syncPoll()
    }

    private fun handleLibraryChanged(librarySnapshot: LibrarySnapshot) {
        if (closed) return
        librarySongs = librarySnapshot.songs
        val targetId = pendingSongId
        var terminal = false
        if (targetId != null) {
            val target = librarySnapshot.songs.firstOrNull { it.songId == targetId }
            if (target?.status == SongStatus.READY || target?.status == SongStatus.FAILED) {
                clearPending()
                terminal = true
            }
        }
        publish()
        if (terminal) loadCatalog()
    }

    private fun handlePollResult(
        generation: Int,
        targetSongId: String,
        result: Result<List<Song>>,
    ) {
        if (closed) return
        if (generation != pollGeneration || !sheetOpen || !foreground) return
        if (pendingSongId != targetSongId) return
        pollInFlight = false
        var terminal = false
        var appliedFetched = false

        result.onSuccess { fetched ->
            library.applyServerSongs(fetched)
            appliedFetched = true
            if (pendingSongId != targetSongId) {
                // The Library listener already observed the terminal status
                // and refreshed Catalog; avoid refreshing twice.
                return
            }
            val target = fetched.firstOrNull { it.songId == targetSongId }
            when {
                target == null -> {
                    missedPolls += 1
                    if (missedPolls >= MAX_MISSED_POLLS) {
                        clearPending()
                        terminal = true
                    }
                }
                target.status == SongStatus.READY || target.status == SongStatus.FAILED -> {
                    clearPending()
                    terminal = true
                }
                else -> {
                    missedPolls = 0
                }
            }
        }.onFailure {
            missedPolls += 1
            if (missedPolls >= MAX_MISSED_POLLS) {
                clearPending()
                terminal = true
            }
        }

        publish()
        if (terminal) {
            loadCatalog()
            if (!appliedFetched) library.refreshLibrary()
        } else {
            syncPoll()
        }
    }

    // ---------------------------------------------------------------------
    // Import outcome refresh + polling lifecycle
    // ---------------------------------------------------------------------

    private fun refreshAfterOutcome() {
        loadCatalog()
        library.refreshLibrary()
    }

    private fun syncPoll() {
        if (closed) return
        if (!sheetOpen || !foreground || pendingSongId == null) {
            cancelPoll()
            return
        }
        if (pollInFlight || pollCancelable != null) return
        val generation = pollGeneration
        val cancelable = scheduler.schedule(POLL_INTERVAL_MS) {
            mainPost { runPollTimer(generation) }
        }
        if (!closed &&
            generation == pollGeneration &&
            sheetOpen &&
            foreground &&
            pendingSongId != null &&
            !pollInFlight &&
            pollCancelable == null
        ) {
            pollCancelable = cancelable
        } else {
            cancelable.cancel()
        }
    }

    private fun runPollTimer(generation: Int) {
        if (closed) return
        if (generation != pollGeneration || !sheetOpen || !foreground) return
        val targetSongId = pendingSongId ?: return
        if (pollInFlight) return
        pollCancelable = null
        pollInFlight = true
        val task = Runnable {
            val result = try {
                Result.success(api.fetchSongs())
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainPost { handlePollResult(generation, targetSongId, result) }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            mainPost { handlePollResult(generation, targetSongId, Result.failure(e)) }
        }
    }

    private fun cancelPoll() {
        pollCancelable?.cancel()
        pollCancelable = null
    }

    private fun clearPending() {
        pendingHash = null
        pendingSongId = null
        missedPolls = 0
        cancelPoll()
        pollGeneration += 1
        pollInFlight = false
    }

    private fun publish() {
        val next = buildSnapshot()
        snapshot = next
        val current = listeners.toList()
        if (current.isEmpty()) return
        mainPost {
            if (closed) return@mainPost
            for (listener in current) {
                if (listeners.contains(listener)) listener.onCatalogChanged(next)
            }
        }
    }

    private fun buildSnapshot(): CatalogSnapshot {
        val allRows = buildCatalogRows(
            songs = songs,
            librarySongs = librarySongs,
            importingHash = importingHash,
            pendingHash = pendingHash,
            actionErrors = actionErrors,
        )
        val visibleRows = Collections.unmodifiableList(ArrayList(filterCatalogRows(allRows, query)))
        return CatalogSnapshot(
            enabled = enabled,
            loading = loading,
            loaded = loaded,
            rows = visibleRows,
            totalCount = songs.size,
            query = query,
            error = error,
            importingHash = importingHash,
            pendingHash = pendingHash,
        )
    }

    private fun userMessage(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
}
