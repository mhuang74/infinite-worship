package org.infiniteworship.android.library

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.infiniteworship.android.data.SongParser
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.net.BffApi
import org.infiniteworship.android.net.BffClient
import org.infiniteworship.android.net.DeleteResult
import org.infiniteworship.android.seed.SeedInstaller
import org.infiniteworship.android.seed.SeedSongParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Immutable main-thread view of the merged Library. */
data class LibrarySnapshot(
    val songs: List<Song>,
    val initialized: Boolean,
    val refreshing: Boolean,
    val error: String?,
)

fun interface LibraryListener {
    fun onLibraryChanged(snapshot: LibrarySnapshot)
}

interface SeedRemovedStore {
    fun isRemoved(): Boolean
    fun setRemoved(removed: Boolean)
}

private val SAFE_SONG_ID = Regex("^[A-Za-z0-9._-]+$")

/**
 * Per-install Library repository (v3 §2):
 *
 * - Seed-first canonical `imp_<hash>` row, hidden after removal via the
 *   persisted `seed_removed` flag; `filesDir/seed/` is never deleted.
 * - Online Refresh merges `GET /api/songs` (API order) with cached rows
 *   persisted to `filesDir/library.json`, all through one serialized executor.
 * - Direct R2 downloads use fixed local files, `.part` + atomic rename, and a
 *   URL-keyed `cache.json`.
 * - Snapshots are immutable and delivered to listeners on the main thread.
 */
class LibraryRepository(
    private val api: BffApi,
    private val filesDir: File,
    private val seedLoader: () -> Song?,
    private val seedRemovedStore: SeedRemovedStore,
    private val mainPost: (() -> Unit) -> Unit = { it() },
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "iw-library").apply { isDaemon = true }
    },
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<LibraryListener>()

    private var seedSong: Song? = null
    private var serverSongs: List<Song> = emptyList()
    private var seedRemoved = false
    private var localLoaded = false
    private var localError: String? = null
    private var refreshing = false
    private var error: String? = null
    private var snapshot = LibrarySnapshot(
        songs = Collections.unmodifiableList(ArrayList()),
        initialized = false,
        refreshing = false,
        error = null,
    )

    @Volatile
    private var closed = false

    companion object {
        const val PREFS_NAME = "iw_library"
        const val KEY_SEED_REMOVED = "seed_removed"
        const val LIBRARY_CACHE_FILE = "library.json"
        const val SONGS_DIR = "songs"

        private const val AUDIO_FILE = "audio.bin"
        private const val ANALYSIS_FILE = "analysis.json"
        private const val LYRICS_FILE = "lyrics.lrc"
        private const val ASSET_CACHE_FILE = "cache.json"
        private const val CACHE_KEY_AUDIO = "audio_url"
        private const val CACHE_KEY_ANALYSIS = "analysis_url"
        private const val CACHE_KEY_LYRICS = "lyrics_url"

        /** Production factory: wires the bundled seed installer, prefs, main looper, and BFF. */
        fun create(
            context: Context,
            api: BffApi = BffClient(context.applicationContext),
        ): LibraryRepository {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val removedStore = object : SeedRemovedStore {
                override fun isRemoved(): Boolean = prefs.getBoolean(KEY_SEED_REMOVED, false)
                override fun setRemoved(removed: Boolean) {
                    prefs.edit().putBoolean(KEY_SEED_REMOVED, removed).commit()
                }
            }
            val mainHandler = Handler(Looper.getMainLooper())
            return LibraryRepository(
                api = api,
                filesDir = app.filesDir,
                seedLoader = { SeedSongParser.parse(SeedInstaller.ensureInstalled(app)) },
                seedRemovedStore = removedStore,
                mainPost = { action -> mainHandler.post(action) },
                log = { message, throwable ->
                    if (throwable != null) Log.w("IW", message, throwable) else Log.w("IW", message)
                },
            )
        }
    }

    fun initialize() {
        synchronized(lock) {
            if (closed || localLoaded) return
        }
        try {
            executor.execute { ensureLocalLoaded() }
        } catch (e: RejectedExecutionException) {
            log("Library initialize rejected", e)
        }
    }

    fun refreshLibrary() {
        var publishStart: LibrarySnapshot? = null
        synchronized(lock) {
            if (closed || refreshing) return
            refreshing = true
            error = null
            if (localLoaded) {
                snapshot = buildSnapshotLocked()
                publishStart = snapshot
            }
        }
        publishStart?.let { dispatchListeners(it) }

        val task = Runnable {
            ensureLocalLoaded()
            var next: LibrarySnapshot? = null
            try {
                val fetched = api.fetchSongs().toList()
                try {
                    writeLibraryCache(fetched)
                } catch (e: Exception) {
                    log("Library cache write failed", e)
                }
                synchronized(lock) {
                    serverSongs = ArrayList(fetched)
                    refreshing = false
                    error = localError
                    snapshot = buildSnapshotLocked()
                    next = snapshot
                }
            } catch (e: Exception) {
                synchronized(lock) {
                    refreshing = false
                    error = localError ?: userMessage(e)
                    snapshot = buildSnapshotLocked()
                    next = snapshot
                }
            }
            next?.let { dispatchListeners(it) }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            val next = synchronized(lock) {
                refreshing = false
                error = localError ?: userMessage(e)
                snapshot = buildSnapshotLocked()
                snapshot
            }
            dispatchListeners(next)
        }
    }

    /**
     * Replace the server Library rows with an already-fetched `GET /api/songs`
     * response (used by Catalog polling): persists the cache, rebuilds the
     * seed-first snapshot, and dispatches listeners without issuing a network
     * request. Cache-write failures are logged but do not block the snapshot.
     */
    fun applyServerSongs(songs: List<Song>) {
        val fetched = songs.toList()
        val task = Runnable {
            if (closed) return@Runnable
            ensureLocalLoaded()
            if (closed) return@Runnable
            try {
                writeLibraryCache(fetched)
            } catch (e: Exception) {
                log("Library cache write failed", e)
            }
            val next = synchronized(lock) {
                if (closed) return@Runnable
                serverSongs = ArrayList(fetched)
                refreshing = false
                error = localError
                snapshot = buildSnapshotLocked()
                snapshot
            }
            dispatchListeners(next)
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            if (!closed) log("Library apply rejected", e)
        }
    }

    fun removeSong(song: Song, onResult: (Result<Unit>) -> Unit = {}) {
        val task = Runnable {
            ensureLocalLoaded()
            val result: Result<Unit> = try {
                removeSongInternal(song)
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainPost {
                if (!closed) onResult(result)
            }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            mainPost {
                if (!closed) onResult(Result.failure(e))
            }
        }
    }

    fun prepareSong(song: Song, onResult: (Result<Song>) -> Unit) {
        val task = Runnable {
            ensureLocalLoaded()
            val result: Result<Song> = try {
                Result.success(prepareSongInternal(song))
            } catch (e: Exception) {
                Result.failure(e)
            }
            mainPost {
                if (!closed) onResult(result)
            }
        }
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            mainPost {
                if (!closed) onResult(Result.failure(e))
            }
        }
    }

    fun currentSnapshot(): LibrarySnapshot = synchronized(lock) { snapshot }

    fun addListener(listener: LibraryListener) {
        if (closed) return
        listeners.add(listener)
        val current = currentSnapshot()
        mainPost {
            if (!closed && listeners.contains(listener)) {
                listener.onLibraryChanged(current)
            }
        }
    }

    fun removeListener(listener: LibraryListener) {
        listeners.remove(listener)
    }

    fun close() {
        synchronized(lock) { closed = true }
        listeners.clear()
        (executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
    }

    // ---------------------------------------------------------------------
    // Local seed + cached Library
    // ---------------------------------------------------------------------

    private fun ensureLocalLoaded() {
        synchronized(lock) {
            if (localLoaded) return
        }
        sweepOrphanParts()
        val removed = try {
            seedRemovedStore.isRemoved()
        } catch (e: Exception) {
            log("Seed removal flag read failed", e)
            false
        }
        var loaded: Song? = null
        var loadError: String? = null
        try {
            loaded = seedLoader()?.let { seed ->
                seed.copy(
                    songId = SeedSongParser.SEED_SONG_ID,
                    status = SongStatus.READY,
                    seedLocal = true,
                )
            }
        } catch (e: Exception) {
            loadError = "Bundled song unavailable: ${userMessage(e)}"
            log("Seed load failed", e)
        }
        val cached = readLibraryCache()
        val next = synchronized(lock) {
            if (localLoaded) return
            seedRemoved = removed
            seedSong = loaded
            serverSongs = ArrayList(cached)
            localError = loadError
            localLoaded = true
            error = loadError
            snapshot = buildSnapshotLocked()
            snapshot
        }
        dispatchListeners(next)
    }

    private fun sweepOrphanParts() {
        try {
            val songsDir = File(filesDir, SONGS_DIR)
            if (songsDir.isDirectory) deletePartFilesRecursively(songsDir)
            val topPart = File(filesDir, "$LIBRARY_CACHE_FILE.part")
            if (topPart.isFile) topPart.delete()
        } catch (e: Exception) {
            log("Library cache sweep failed", e)
        }
    }

    private fun deletePartFilesRecursively(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                deletePartFilesRecursively(child)
            } else if (child.name.endsWith(".part")) {
                child.delete()
            }
        }
    }

    private fun readLibraryCache(): List<Song> {
        val file = File(filesDir, LIBRARY_CACHE_FILE)
        if (!file.isFile) return emptyList()
        return try {
            SongParser.parseSongList(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            log("Cached library unreadable", e)
            emptyList()
        }
    }

    private fun writeLibraryCache(songs: List<Song>) {
        val root = JSONObject()
        val array = JSONArray()
        for (song in songs) array.put(songToJson(song))
        root.put("songs", array)
        atomicWriteText(filesDir, LIBRARY_CACHE_FILE, root.toString())
    }

    private fun songToJson(song: Song): JSONObject {
        val obj = JSONObject()
        obj.put("song_id", song.songId)
        obj.put("title", song.title)
        obj.put("duration", song.duration ?: JSONObject.NULL)
        obj.put("status", song.status.wire)
        obj.put("audio_url", song.audioUrl ?: JSONObject.NULL)
        obj.put("analysis_url", song.analysisUrl ?: JSONObject.NULL)
        obj.put("lyrics_url", song.lyricsUrl ?: JSONObject.NULL)
        obj.put("failure_reason", song.failureReason ?: JSONObject.NULL)
        obj.put("source", song.source)
        obj.put("sow_recording_id", song.sowRecordingId ?: JSONObject.NULL)
        obj.put(
            "sections",
            song.sections?.let { sections ->
                JSONArray().also { array ->
                    for (section in sections) {
                        array.put(
                            JSONObject()
                                .put("label", section.label)
                                .put("start", section.start)
                                .put("end", section.end),
                        )
                    }
                }
            } ?: JSONObject.NULL,
        )
        obj.put("created_at", song.createdAt ?: JSONObject.NULL)
        obj.put("composer", song.composer ?: JSONObject.NULL)
        return obj
    }

    private fun buildSnapshotLocked(): LibrarySnapshot = LibrarySnapshot(
        songs = Collections.unmodifiableList(ArrayList(mergeLibrary(seedSong, seedRemoved, serverSongs))),
        initialized = localLoaded,
        refreshing = refreshing,
        error = error,
    )

    /** Seed first (localized), then server rows in API order, deduplicating the seed id. */
    private fun mergeLibrary(seed: Song?, seedRemoved: Boolean, server: List<Song>): List<Song> {
        val localized = ArrayList<Song>(server.size)
        for (row in server) {
            if (seed != null && row.songId == SeedSongParser.SEED_SONG_ID) {
                localized.add(
                    row.copy(
                        audioUrl = seed.audioUrl,
                        analysisUrl = seed.analysisUrl,
                        lyricsUrl = seed.lyricsUrl,
                        composer = row.composer ?: seed.composer,
                        seedLocal = true,
                    ),
                )
            } else {
                localized.add(row)
            }
        }
        if (seed == null || seedRemoved) return localized
        val localizedSeed = localized.firstOrNull { it.songId == SeedSongParser.SEED_SONG_ID } ?: seed
        val result = ArrayList<Song>(localized.size + 1)
        result.add(localizedSeed)
        for (row in localized) {
            if (row.songId != SeedSongParser.SEED_SONG_ID) result.add(row)
        }
        return result
    }

    // ---------------------------------------------------------------------
    // Removal
    // ---------------------------------------------------------------------

    private fun removeSongInternal(song: Song) {
        val hasServerRow = synchronized(lock) { serverSongs.any { it.songId == song.songId } }
        if (hasServerRow) {
            when (api.deleteSong(song.songId)) {
                is DeleteResult.Removed, is DeleteResult.NotInLibrary -> Unit
            }
        }
        val usesSeedAssets = song.seedLocal || song.songId == SeedSongParser.SEED_SONG_ID
        if (usesSeedAssets) {
            seedRemovedStore.setRemoved(true)
            synchronized(lock) { seedRemoved = true }
        } else {
            safeSongDir(song.songId)?.let { deleteRecursively(it) }
        }
        val updatedServer: List<Song>
        val next: LibrarySnapshot
        synchronized(lock) {
            if (hasServerRow) {
                serverSongs = serverSongs.filterNot { it.songId == song.songId }
            }
            updatedServer = serverSongs.toList()
            next = buildSnapshotLocked()
            snapshot = next
        }
        if (hasServerRow) {
            try {
                writeLibraryCache(updatedServer)
            } catch (e: Exception) {
                log("Library cache write failed", e)
            }
        }
        dispatchListeners(next)
    }

    private fun deleteRecursively(file: File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { child -> deleteRecursively(child) }
        }
        if (file.exists()) file.delete()
    }

    // ---------------------------------------------------------------------
    // Prepare + direct R2 downloads
    // ---------------------------------------------------------------------

    private fun prepareSongInternal(song: Song): Song {
        val seed = synchronized(lock) { seedSong }
        if (song.seedLocal) {
            val audio = song.audioUrl?.let(::File)
            val analysis = song.analysisUrl?.let(::File)
            if (audio == null || analysis == null || !audio.isFile || !analysis.isFile) {
                throw IllegalStateException("Bundled seed audio is missing")
            }
            val lyrics = song.lyricsUrl?.let(::File)?.takeIf { it.isFile }
            return song.copy(lyricsUrl = lyrics?.absolutePath, seedLocal = true)
        }
        if (song.songId == SeedSongParser.SEED_SONG_ID && seed != null) {
            val audio = seed.audioUrl?.let(::File)
            val analysis = seed.analysisUrl?.let(::File)
            if (audio != null && analysis != null && audio.isFile && analysis.isFile) {
                val lyrics = seed.lyricsUrl?.let(::File)?.takeIf { it.isFile }
                return song.copy(
                    audioUrl = audio.absolutePath,
                    analysisUrl = analysis.absolutePath,
                    lyricsUrl = lyrics?.absolutePath,
                    seedLocal = true,
                )
            }
        }
        val audioUrl = song.audioUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing audio URL")
        val analysisUrl = song.analysisUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing analysis URL")
        val lyricsUrl = song.lyricsUrl?.takeIf { it.isNotBlank() }

        val songDir = songDir(song.songId)
        songDir.mkdirs()
        val cache = readAssetCache(songDir)
        val audioFile = File(songDir, AUDIO_FILE)
        val analysisFile = File(songDir, ANALYSIS_FILE)
        val lyricsFile = File(songDir, LYRICS_FILE)

        ensureAsset(songDir, audioFile, CACHE_KEY_AUDIO, audioUrl, cache)
        ensureAsset(songDir, analysisFile, CACHE_KEY_ANALYSIS, analysisUrl, cache)

        var resolvedLyrics: File? = null
        if (lyricsUrl != null) {
            try {
                ensureAsset(songDir, lyricsFile, CACHE_KEY_LYRICS, lyricsUrl, cache)
                resolvedLyrics = lyricsFile
            } catch (e: Exception) {
                log("Lyrics download failed song=${song.songId}", e)
                deleteFileIfExists(File(songDir, "$LYRICS_FILE.part"))
                deleteFileIfExists(lyricsFile)
                cache.remove(CACHE_KEY_LYRICS)
                writeAssetCache(songDir, cache)
                resolvedLyrics = null
            }
        } else {
            val hadFile = lyricsFile.exists()
            val hadKey = cache.remove(CACHE_KEY_LYRICS) != null
            if (hadFile) deleteFileIfExists(lyricsFile)
            if (hadFile || hadKey) writeAssetCache(songDir, cache)
        }

        return song.copy(
            audioUrl = audioFile.absolutePath,
            analysisUrl = analysisFile.absolutePath,
            lyricsUrl = resolvedLyrics?.absolutePath,
            seedLocal = false,
        )
    }

    private fun ensureAsset(
        songDir: File,
        target: File,
        cacheKey: String,
        url: String,
        cache: MutableMap<String, String>,
    ) {
        if (cache[cacheKey] == url && target.isFile && target.length() > 0L) return
        val part = File(songDir, "${target.name}.part")
        try {
            deleteFileIfExists(part)
            api.downloadMedia(url, part)
            if (!part.isFile || part.length() <= 0L) {
                throw IOException("Empty download for $url")
            }
            atomicMove(part, target)
            cache[cacheKey] = url
            writeAssetCache(songDir, cache)
        } catch (e: Exception) {
            deleteFileIfExists(part)
            throw e
        }
    }

    private fun readAssetCache(songDir: File): MutableMap<String, String> {
        val cache = LinkedHashMap<String, String>()
        val file = File(songDir, ASSET_CACHE_FILE)
        if (!file.isFile) return cache
        try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            for (key in listOf(CACHE_KEY_AUDIO, CACHE_KEY_ANALYSIS, CACHE_KEY_LYRICS)) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val value = obj.opt(key)
                    if (value is String && value.isNotBlank()) cache[key] = value
                }
            }
        } catch (e: Exception) {
            log("Asset cache unreadable dir=${songDir.absolutePath}", e)
            cache.clear()
        }
        return cache
    }

    private fun writeAssetCache(songDir: File, cache: Map<String, String>) {
        val obj = JSONObject()
        for ((key, value) in cache) obj.put(key, value)
        atomicWriteText(songDir, ASSET_CACHE_FILE, obj.toString())
    }

    private fun songDir(songId: String): File {
        if (!isSafeSongId(songId)) throw IllegalArgumentException("Invalid song id")
        return File(File(filesDir, SONGS_DIR), songId)
    }

    private fun safeSongDir(songId: String): File? =
        if (isSafeSongId(songId)) File(File(filesDir, SONGS_DIR), songId) else null

    private fun isSafeSongId(songId: String): Boolean =
        songId.isNotEmpty() && songId != "." && songId != ".." && SAFE_SONG_ID.matches(songId)

    private fun deleteFileIfExists(file: File) {
        if (file.exists()) file.delete()
    }

    private fun atomicWriteText(dir: File, name: String, text: String) {
        dir.mkdirs()
        val target = File(dir, name)
        val part = File(dir, "$name.part")
        FileOutputStream(part).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.flush()
        }
        atomicMove(part, target)
    }

    private fun atomicMove(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: Exception) {
            // Fall back to a non-atomic replace on filesystems without ATOMIC_MOVE.
        }
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (target.exists()) target.delete()
            if (!source.renameTo(target)) {
                throw IOException("Could not move ${source.name} to ${target.name}")
            }
        }
    }

    // ---------------------------------------------------------------------
    // Dispatch
    // ---------------------------------------------------------------------

    private fun dispatchListeners(snapshot: LibrarySnapshot) {
        val current = listeners.toList()
        if (current.isEmpty()) return
        mainPost {
            if (closed) return@mainPost
            for (listener in current) {
                if (listeners.contains(listener)) listener.onLibraryChanged(snapshot)
            }
        }
    }

    private fun userMessage(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
}
