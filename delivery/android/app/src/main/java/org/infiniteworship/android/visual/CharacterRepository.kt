package org.infiniteworship.android.visual

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Builds one character off the main thread; null means unsupported/skipped. */
fun interface CharacterBuilder {
    fun build(char: Char): FourierCharacter?
}

/**
 * Default Android builder: CJK characters rasterize from the resolved system
 * CJK typeface into an outline character; Latin characters use the authored
 * calligraphy table. Reuses the math/detection pipeline from #88.
 */
class AndroidCharacterBuilder(
    private val rasterizer: GlyphRasterizer = GlyphRasterizer(),
) : CharacterBuilder, AutoCloseable {

    override fun build(char: Char): FourierCharacter? {
        return if (GlyphRasterizer.isCjk(char)) {
            val mask = rasterizer.rasterize(char) ?: return null
            val path = FourierMath.buildMaskPath(mask, GlyphRasterizer.SIZE, GlyphRasterizer.SIZE)
                ?: return null
            FourierMath.buildCharacter(path, FourierStyle.OUTLINE)
        } else {
            val path = LatinGlyphs.buildPath(char) ?: return null
            FourierMath.buildCharacter(path, FourierStyle.CALLIGRAPHY)
        }
    }

    override fun close() {
        rasterizer.close()
    }
}

/**
 * Background character build repository (v3 §4). All building (rasterization,
 * contour trace, smoothing, resampling, O(N²) DFT, sort, jump map) runs on
 * one single-thread executor. Callbacks are posted to the main thread and
 * dropped unless their generation is still current; stale builds may still
 * populate the LRU cache (bounded at [CACHE_CAPACITY], including null entries
 * for unsupported characters). The cache survives Song switches.
 */
class CharacterRepository(
    context: Context? = null,
    private val builder: CharacterBuilder = AndroidCharacterBuilder(GlyphRasterizer(context)),
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "iw-character-build").apply { isDaemon = true }
    },
    private val mainPost: (Runnable) -> Unit = { runnable ->
        Handler(Looper.getMainLooper()).post(runnable)
    },
    cacheCapacity: Int = CACHE_CAPACITY,
) : AutoCloseable {

    private val lock = Any()
    private val cache = object : LinkedHashMap<Char, FourierCharacter?>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Char, FourierCharacter?>?,
        ): Boolean = size > cacheCapacity
    }
    private var currentGeneration = Int.MIN_VALUE
    private var closed = false

    /**
     * Request [char] for [generation]. [onReady] always runs on the main
     * thread, and only when [generation] is still the repository's current
     * generation at delivery. Cache hits skip the background executor.
     */
    fun request(char: Char, generation: Int, onReady: (FourierCharacter?) -> Unit) {
        var cachedHit = false
        var cachedValue: FourierCharacter? = null
        synchronized(lock) {
            if (closed || generation < currentGeneration) return
            currentGeneration = generation
            if (cache.containsKey(char)) {
                cachedHit = true
                cachedValue = cache[char]
            }
        }
        if (cachedHit) {
            postReady(generation, cachedValue, onReady)
            return
        }
        executor.execute {
            val value = buildFor(char)
            postReady(generation, value, onReady)
        }
    }

    /** Warm [char] in the cache on the background executor without a callback. */
    fun prefetch(char: Char) {
        synchronized(lock) {
            if (closed) return
            if (cache.containsKey(char)) {
                // Touch the entry so LRU keeps current/next characters.
                cache[char]
                return
            }
        }
        executor.execute { buildFor(char) }
    }

    private fun buildFor(char: Char): FourierCharacter? {
        synchronized(lock) {
            if (cache.containsKey(char)) return cache[char]
        }
        val value = try {
            builder.build(char)?.takeIf { it.isWellFormed() }
        } catch (e: Exception) {
            null
        }
        synchronized(lock) {
            cache[char] = value
        }
        return value
    }

    private fun postReady(
        generation: Int,
        value: FourierCharacter?,
        onReady: (FourierCharacter?) -> Unit,
    ) {
        mainPost {
            val deliver = synchronized(lock) { generation == currentGeneration }
            if (deliver) onReady(value)
        }
    }

    override fun close() {
        val shouldClose = synchronized(lock) {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (!shouldClose) return
        (executor as? ExecutorService)?.shutdownNow()
        (builder as? AutoCloseable)?.close()
    }

    companion object {
        const val CACHE_CAPACITY: Int = 64
    }
}
