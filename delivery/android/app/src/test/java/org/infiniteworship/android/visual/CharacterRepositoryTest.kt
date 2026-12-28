package org.infiniteworship.android.visual

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Acceptance tests for issue #89: Android CJK mask extraction, primitive-only
 * character representation, and background character repository behavior.
 * Pure JVM: Android graphics calls are not exercised here (device smoke check).
 */
class CharacterRepositoryTest {

    private fun waitFor(latch: CountDownLatch, timeoutSeconds: Long = 5) {
        assertTrue("timed out waiting for background work", latch.await(timeoutSeconds, TimeUnit.SECONDS))
    }

    private fun character(): FourierCharacter {
        val path = LatinGlyphs.buildPath('A')
        assertNotNull(path)
        return FourierMath.buildCharacter(path!!, FourierStyle.CALLIGRAPHY)
    }

    @Test
    fun rasterizerConstantsAndCjkPatternMatchSpec() {
        assertEquals(384, GlyphRasterizer.SIZE)
        assertEquals(307f, GlyphRasterizer.TEXT_SIZE, 0f)
        assertEquals(384f * 0.02f, GlyphRasterizer.Y_OFFSET, 0f)
        assertEquals(96, GlyphRasterizer.ALPHA_THRESHOLD)
        assertEquals(40, GlyphRasterizer.MIN_INK)
        assertTrue(GlyphRasterizer.isCjk('齊'))
        assertTrue(GlyphRasterizer.isCjk('來'))
        assertTrue(GlyphRasterizer.isCjk('讚'))
        assertTrue(GlyphRasterizer.isCjk('美'))
        assertFalse(GlyphRasterizer.isCjk('A'))
        assertFalse(GlyphRasterizer.isCjk(' '))
        assertFalse(GlyphRasterizer.isCjk(','))
    }

    @Test
    fun emptyAndUnderInkMasksReturnNull() {
        val size = GlyphRasterizer.SIZE
        val empty = IntArray(size * size)
        assertNull(GlyphRasterizer.extractMask(empty, size))

        // Alpha threshold is strict (> 96): alpha 96 is not ink.
        val atThreshold = IntArray(100) { 96 shl 24 }
        assertNull(GlyphRasterizer.extractMask(atThreshold, 10, minInk = 1))

        val aboveThreshold = IntArray(100) { 97 shl 24 }
        val mask = GlyphRasterizer.extractMask(aboveThreshold, 10, minInk = 1)
        assertNotNull(mask)
        assertEquals(100, mask!!.count { it })

        val thirtyNine = IntArray(size * size).also { pixels ->
            for (i in 0 until 39) pixels[i] = (255 shl 24) or 0xFFFFFF
        }
        assertNull(GlyphRasterizer.extractMask(thirtyNine, size))

        val forty = IntArray(size * size).also { pixels ->
            for (i in 0 until 40) pixels[i] = (255 shl 24) or 0xFFFFFF
        }
        val fortyMask = GlyphRasterizer.extractMask(forty, size)
        assertNotNull(fortyMask)
        assertEquals(40, fortyMask!!.count { it })

        // Short pixel buffers and empty masks yield null.
        assertNull(GlyphRasterizer.extractMask(IntArray(10), size))
        assertNull(FourierMath.buildMaskPath(BooleanArray(size * size), size, size))
    }

    @Test
    fun fourierCharacterHoldsOnlyPrimitiveArrays() {
        val built = character()
        assertEquals(1024, built.pathSize)
        assertEquals(1024, built.coefficientCount)
        assertEquals(FourierStyle.CALLIGRAPHY, built.style)

        val fields = FourierCharacter::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
        assertTrue("expected backing fields", fields.isNotEmpty())
        for (field in fields) {
            val type = field.type
            val allowed = type == FourierStyle::class.java ||
                (type.isArray && type.componentType!!.isPrimitive)
            assertTrue(
                "FourierCharacter retains non-primitive field ${field.name}: $type",
                allowed,
            )
            assertTrue(
                "unexpected array field type ${field.name}: $type",
                !type.isArray || type.componentType in setOf(
                    Double::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Byte::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ),
            )
            assertFalse("bitmap field", type.name.contains("Bitmap"))
            assertFalse("mask field", type == BooleanArray::class.java)
            assertFalse("list field", List::class.java.isAssignableFrom(type))
        }
        assertEquals(1024, built.pathX.size)
        assertEquals(1024, built.pathY.size)
        assertEquals(1024, built.jumpMap.size)
        assertEquals(1024, built.coefficientK.size)
        assertEquals(1024, built.coefficientReal.size)
        assertEquals(1024, built.coefficientImaginary.size)
        assertEquals(1024, built.coefficientRadius.size)
        assertEquals(1024, built.coefficientPhase.size)
    }

    @Test
    fun buildRunsOffCallerThreadOnOneSerialExecutorThread() {
        val threads = ConcurrentLinkedQueue<String>()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val built = CountDownLatch(2)
        val builder = CharacterBuilder { ch ->
            threads.add(Thread.currentThread().name)
            val running = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(running, Math::max)
            try {
                built.countDown()
                if (ch == 'A') CountDownLatch(1).await(100, TimeUnit.MILLISECONDS)
                character()
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val repo = CharacterRepository(builder = builder, mainPost = { it.run() })
        try {
            repo.prefetch('A')
            repo.prefetch('B')
            waitFor(built)
        } finally {
            repo.close()
        }
        assertEquals(2, threads.size)
        val caller = Thread.currentThread().name
        for (name in threads) {
            assertTrue("build must not run on caller thread", name != caller)
        }
        assertEquals("all builds share one executor thread", 1, threads.toSet().size)
        assertEquals("builds are serialized", 1, maxInFlight.get())
    }

    @Test
    fun staleGenerationBuildPopulatesCacheButDropsCallback() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val counts = java.util.concurrent.ConcurrentHashMap<Char, AtomicInteger>()
        val builder = CharacterBuilder { ch ->
            counts.computeIfAbsent(ch) { AtomicInteger() }.incrementAndGet()
            if (ch == 'A') {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            character()
        }
        val mainQueue = ConcurrentLinkedQueue<Runnable>()
        val repo = CharacterRepository(
            builder = builder,
            mainPost = { mainQueue.add(it) },
        )
        try {
            val deliveredGen1 = ArrayList<FourierCharacter?>()
            val deliveredGen2 = ArrayList<FourierCharacter?>()
            repo.request('A', 1) { deliveredGen1.add(it) }
            waitFor(firstStarted)
            repo.request('B', 2) { deliveredGen2.add(it) }
            releaseFirst.countDown()
            // Wait until both background tasks have posted their main callbacks.
            val deadline = System.currentTimeMillis() + 5000
            while (mainQueue.size < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(2, mainQueue.size)
            while (true) {
                val task = mainQueue.poll() ?: break
                task.run()
            }
            assertTrue("stale generation callback must be dropped", deliveredGen1.isEmpty())
            assertEquals(1, deliveredGen2.size)
            assertNotNull(deliveredGen2[0])

            // Stale build 'A' did populate the cache: a current-generation
            // request hits without rebuilding.
            val deliveredHit = ArrayList<FourierCharacter?>()
            repo.request('A', 2) { deliveredHit.add(it) }
            assertEquals(1, mainQueue.size)
            mainQueue.poll()!!.run()
            assertEquals(1, deliveredHit.size)
            assertNotNull(deliveredHit[0])
            assertEquals(1, counts['A']!!.get())
        } finally {
            releaseFirst.countDown()
            repo.close()
        }
    }

    @Test
    fun prefetchWarmsUpcomingCharacterWithoutCallback() {
        val buildCount = AtomicInteger(0)
        val built = CountDownLatch(1)
        val builder = CharacterBuilder { _ ->
            buildCount.incrementAndGet()
            built.countDown()
            character()
        }
        val mainQueue = ConcurrentLinkedQueue<Runnable>()
        val repo = CharacterRepository(
            builder = builder,
            mainPost = { mainQueue.add(it) },
        )
        try {
            repo.prefetch('C')
            waitFor(built)
            val deadline = System.currentTimeMillis() + 5000
            while (mainQueue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertTrue("prefetch must not post a callback", mainQueue.isEmpty())

            val delivered = ArrayList<FourierCharacter?>()
            repo.request('C', 1) { delivered.add(it) }
            assertEquals(1, mainQueue.size)
            mainQueue.poll()!!.run()
            assertEquals(1, delivered.size)
            assertNotNull(delivered[0])
            assertEquals(1, buildCount.get())
        } finally {
            repo.close()
        }
    }

    @Test
    fun unsupportedNullResultIsCachedAndSkippable() {
        val buildCount = AtomicInteger(4)
        val builds = AtomicInteger(0)
        val builder = CharacterBuilder {
            builds.incrementAndGet()
            null
        }
        val mainQueue = ConcurrentLinkedQueue<Runnable>()
        val repo = CharacterRepository(
            builder = builder,
            mainPost = { mainQueue.add(it) },
        )
        try {
            val first = ArrayList<FourierCharacter?>()
            repo.request('!', 1) { first.add(it) }
            val deadline = System.currentTimeMillis() + 5000
            while (mainQueue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            mainQueue.poll()!!.run()
            assertEquals(1, first.size)
            assertNull(first[0])

            val second = ArrayList<FourierCharacter?>()
            repo.request('!', 2) { second.add(it) }
            assertEquals(1, mainQueue.size)
            mainQueue.poll()!!.run()
            assertEquals(1, second.size)
            assertNull(second[0])
            assertEquals("null entry must be a cache hit", 1, builds.get())

            repo.prefetch('!')
            assertEquals("prefetch of cached null must be a hit", 1, builds.get())
        } finally {
            repo.close()
        }
    }

    @Test
    fun lruIsBoundedAndCountsNullEntries() {
        val builds = java.util.concurrent.ConcurrentHashMap<Char, AtomicInteger>()
        val builder = CharacterBuilder { ch ->
            builds.computeIfAbsent(ch) { AtomicInteger() }.incrementAndGet()
            if (ch == '!') null else character()
        }
        val repo = CharacterRepository(
            builder = builder,
            executor = Executor { it.run() },
            mainPost = { it.run() },
            cacheCapacity = 2,
        )
        try {
            repo.prefetch('A')
            repo.prefetch('B')
            // Touch A so B becomes eldest, then add C -> B evicted.
            repo.prefetch('A')
            repo.prefetch('C')
            assertEquals(1, builds['C']!!.get())
            // B was evicted and must rebuild; A stays cached.
            repo.prefetch('B')
            assertEquals(2, builds['B']!!.get())
            assertEquals(1, builds['A']!!.get())
            assertEquals(1, builds['C']!!.get())

            // Null results occupy LRU slots too: '!' + 'D' fill capacity 2.
            repo.prefetch('!')
            repo.prefetch('D')
            assertEquals(1, builds['!']!!.get())
            assertEquals(1, builds['D']!!.get())
            repo.prefetch('!') // touch null entry
            repo.prefetch('E')
            assertEquals(1, builds['E']!!.get())
            repo.prefetch('!') // still cached, no rebuild
            assertEquals(1, builds['!']!!.get())
            repo.prefetch('D') // evicted, rebuilds
            assertEquals(2, builds['D']!!.get())
        } finally {
            repo.close()
        }
        assertEquals(64, CharacterRepository.CACHE_CAPACITY)
    }

    @Test
    fun cacheSurvivesGenerationChanges() {
        val builds = AtomicInteger(0)
        val mainQueue = ConcurrentLinkedQueue<Runnable>()
        val builder = CharacterBuilder {
            builds.incrementAndGet()
            character()
        }
        val repo = CharacterRepository(builder = builder, mainPost = { mainQueue.add(it) })
        try {
            repo.request('A', 1) {}
            val deadline = System.currentTimeMillis() + 5000
            while (mainQueue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            mainQueue.poll()!!.run()
            val delivered = ArrayList<FourierCharacter?>()
            repo.request('A', 2) { delivered.add(it) }
            assertEquals(1, mainQueue.size)
            mainQueue.poll()!!.run()
            assertEquals(1, delivered.size)
            assertNotNull(delivered[0])
            assertEquals(1, builds.get())
        } finally {
            repo.close()
        }
    }

    @Test
    fun builderOutputMustBeWellFormedAndMalformedBecomesNull() {
        val valid = character()
        assertTrue(valid.isWellFormed())

        val emptyPath = FourierCharacter(
            pathX = DoubleArray(0),
            pathY = DoubleArray(0),
            jumpMap = ByteArray(0),
            coefficientK = intArrayOf(0),
            coefficientReal = doubleArrayOf(0.0),
            coefficientImaginary = doubleArrayOf(0.0),
            coefficientRadius = doubleArrayOf(0.0),
            coefficientPhase = doubleArrayOf(0.0),
            style = FourierStyle.CALLIGRAPHY,
        )
        assertFalse(emptyPath.isWellFormed())

        val mismatched = FourierCharacter(
            pathX = valid.pathX,
            pathY = valid.pathY.copyOf(valid.pathY.size - 1),
            jumpMap = valid.jumpMap,
            coefficientK = valid.coefficientK,
            coefficientReal = valid.coefficientReal,
            coefficientImaginary = valid.coefficientImaginary,
            coefficientRadius = valid.coefficientRadius,
            coefficientPhase = valid.coefficientPhase,
            style = valid.style,
        )
        assertFalse(mismatched.isWellFormed())

        val nonFinite = FourierCharacter(
            pathX = doubleArrayOf(Double.NaN),
            pathY = doubleArrayOf(0.0),
            jumpMap = byteArrayOf(0),
            coefficientK = intArrayOf(0),
            coefficientReal = doubleArrayOf(0.0),
            coefficientImaginary = doubleArrayOf(0.0),
            coefficientRadius = doubleArrayOf(0.0),
            coefficientPhase = doubleArrayOf(0.0),
            style = FourierStyle.CALLIGRAPHY,
        )
        assertFalse(nonFinite.isWellFormed())

        val negativeRadius = FourierCharacter(
            pathX = doubleArrayOf(0.0),
            pathY = doubleArrayOf(0.0),
            jumpMap = byteArrayOf(0),
            coefficientK = intArrayOf(0),
            coefficientReal = doubleArrayOf(0.0),
            coefficientImaginary = doubleArrayOf(0.0),
            coefficientRadius = doubleArrayOf(-1.0),
            coefficientPhase = doubleArrayOf(0.0),
            style = FourierStyle.CALLIGRAPHY,
        )
        assertFalse(negativeRadius.isWellFormed())

        val delivered = ArrayList<FourierCharacter?>()
        val repo = CharacterRepository(
            builder = CharacterBuilder { mismatched },
            executor = Executor { it.run() },
            mainPost = { it.run() },
        )
        try {
            repo.request('A', 1) { delivered.add(it) }
        } finally {
            repo.close()
        }
        assertEquals(1, delivered.size)
        assertNull(delivered[0])
    }

    @Test
    fun defaultLatinBuilderBuildsOffMainThread() {
        val mainQueue = ConcurrentLinkedQueue<Runnable>()
        val repo = CharacterRepository(mainPost = { mainQueue.add(it) })
        try {
            val delivered = ArrayList<FourierCharacter?>()
            repo.request('A', 1) { delivered.add(it) }
            val deadline = System.currentTimeMillis() + 5000
            while (mainQueue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            mainQueue.poll()!!.run()
            assertEquals(1, delivered.size)
            assertNotNull(delivered[0])
            assertEquals(FourierStyle.CALLIGRAPHY, delivered[0]!!.style)
        } finally {
            repo.close()
        }
    }

}
