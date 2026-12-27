package org.infiniteworship.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure JVM coverage for issue #91's pure-Kotlin audio foundation: PcmSource
 * bounds, PcmMixer voices/epochs/envelopes/crossfades/clipping/blocks,
 * linear resampler, and the 32-bit playback-head wrap tracker.
 */
class PcmMixerTest {

    private val rate = 48000

    /** Synthetic 1 kHz stereo PCM source (left/right slightly different phase). */
    private fun sineSource(frames: Int, amplitude: Int = 8000): MemoryPcmSource {
        val samples = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / rate
            samples[i * 2] = (amplitude * sin(2 * PI * 1000.0 * t)).roundToInt().toShort()
            samples[i * 2 + 1] = (amplitude * sin(2 * PI * 1000.0 * t + 0.1)).roundToInt().toShort()
        }
        return MemoryPcmSource(rate, samples)
    }

    @Test
    fun memorySourceReadsOffsetLengthAndZeroFillsOutOfRange() {
        val source = MemoryPcmSource(rate, shortArrayOf(1, 11, 2, 22, 3, 33), frameCount = 3)
        val out = ShortArray(12) { -9 }
        val copied = source.readFrames(1, out, 2, 4)
        assertEquals(2, copied)
        // At sample offset 2, requested frames 1..2 are copied, missing frames are zeroed;
        // samples outside the requested range stay untouched.
        assertArrayEquals(shortArrayOf(-9, -9, 2, 22, 3, 33, 0, 0, 0, 0, -9, -9), out)

        val neg = ShortArray(6)
        val copiedNeg = source.readFrames(-1, neg, 0, 2)
        assertEquals(1, copiedNeg)
        assertArrayEquals(shortArrayOf(0, 0, 1, 11, 0, 0), neg)
    }

    @Test
    fun fileSourceReadsSameSlicesAsMemoryAndRejectsInvalidFiles() {
        val frames = 1200
        val samples = ShortArray(frames * 2) { (it * 7 - 5000).toShort() }
        val dir = java.nio.file.Files.createTempDirectory("iw-pcm-source-test").toFile()
        try {
            val file = java.io.File(dir, "test-48000.pcm")
            val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) bytes.putShort(s)
            file.writeBytes(bytes.array())
            FilePcmSource(file, rate).use { source ->
                assertEquals(48000, source.sampleRate)
                assertEquals(frames.toLong(), source.frameCount)
                val out = ShortArray(1100 * 2)
                assertEquals(1100, source.readFrames(50, out, 0, 1100))
                for (i in 0 until 1100 * 2) {
                    assertEquals(samples[50 * 2 + i], out[i])
                }
                val beyond = ShortArray(10)
                assertEquals(0, source.readFrames(5000, beyond, 0, 5))
                assertArrayEquals(ShortArray(10), beyond)
            }
            val bad = java.io.File(dir, "bad-48000.pcm")
            bad.writeBytes(byteArrayOf(1, 2, 3))
            try {
                FilePcmSource(bad, rate)
                throw AssertionError("expected IOException")
            } catch (_: java.io.IOException) {
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun normalVoiceHonorsSourceOffsetLengthAndTimelineOffset() {
        val source = MemoryPcmSource(rate, shortArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val mixer = PcmMixer(rate)
        mixer.scheduleVoice(
            source = source,
            sourceStartFrame = 1,
            frameLength = 2,
            timelineStartFrame = 2,
        )
        val out = ShortArray(10) { -1 }
        mixer.render(0, 5, out)
        assertArrayEquals(shortArrayOf(0, 0, 0, 0, 3, 4, 5, 6, 0, 0), out)
        assertEquals(0, mixer.voiceCount())
    }

    @Test
    fun newEpochAndFlushCancelQueuedVoices() {
        val source = MemoryPcmSource(rate, ShortArray(200) { 1000 })
        val mixer = PcmMixer(rate)
        mixer.scheduleVoice(source, 0, 200, 0)
        assertEquals(1, mixer.voiceCount())
        assertEquals(1L, mixer.currentEpoch)
        mixer.newEpoch()
        assertEquals(2L, mixer.currentEpoch)
        assertEquals(0, mixer.voiceCount())
        val out = ShortArray(20)
        mixer.render(0, 10, out)
        assertArrayEquals(ShortArray(20), out)

        mixer.scheduleVoice(source, 0, 200, 0)
        mixer.flush()
        assertEquals(0, mixer.voiceCount())
    }

    @Test
    fun exponentialEnvelopeMatchesWebAudioRamp() {
        val fadeOut = PcmMixer.ExponentialEnvelope(1.0, 0.0001, 0, 1000)
        assertEquals(1.0, fadeOut.gainAt(0), 1e-12)
        assertEquals(0.0001, fadeOut.gainAt(1000), 1e-12)
        assertEquals(Math.pow(0.0001, 0.5), fadeOut.gainAt(500), 1e-9)
        assertEquals(1.0, fadeOut.gainAt(-5), 0.0)
        assertEquals(0.0001, fadeOut.gainAt(5000), 0.0)

        val fadeIn = PcmMixer.ExponentialEnvelope(0.0001, 1.0, 100, 1100)
        assertEquals(0.0001, fadeIn.gainAt(100), 1e-12)
        assertEquals(0.01, fadeIn.gainAt(600), 1e-9)
        assertEquals(1.0, fadeIn.gainAt(1100), 1e-12)
    }

    @Test
    fun fadeOutVoiceMatchesExponentialShapeSampleBySample() {
        val constant = MemoryPcmSource(rate, ShortArray(200) { 10000 })
        val mixer = PcmMixer(rate)
        mixer.scheduleVoice(
            source = constant,
            sourceStartFrame = 0,
            frameLength = 100,
            timelineStartFrame = 0,
            envelope = PcmMixer.ExponentialEnvelope(1.0, 0.0001, 0, 100),
        )
        val out = ShortArray(200)
        mixer.render(0, 100, out)
        for (i in 0 until 100) {
            val expected = PcmMixer.ExponentialEnvelope(1.0, 0.0001, 0, 100).gainAt(i.toLong())
            val expectedSample = (10000 * expected).roundToInt().coerceIn(-32768, 32767).toShort()
            assertEquals("frame $i", expectedSample, out[i * 2])
        }
    }

    @Test
    fun fadeInVoiceMatchesExponentialShapeSampleBySample() {
        val constant = MemoryPcmSource(rate, ShortArray(200) { 10000 })
        val mixer = PcmMixer(rate)
        mixer.scheduleVoice(
            source = constant,
            sourceStartFrame = 0,
            frameLength = 100,
            timelineStartFrame = 0,
            envelope = PcmMixer.ExponentialEnvelope(0.0001, 1.0, 0, 100),
        )
        val out = ShortArray(200)
        mixer.render(0, 100, out)
        val envelope = PcmMixer.ExponentialEnvelope(0.0001, 1.0, 0, 100)
        for (i in 0 until 100) {
            val expected = (10000 * envelope.gainAt(i.toLong())).roundToInt().coerceIn(-32768, 32767).toShort()
            assertEquals("frame $i", expected, out[i * 2])
        }
        // The last envelope render frame is endFrame - 1 (gain ~= 0.912).
        assertEquals(
            (10000 * envelope.gainAt(99L)).roundToInt().toShort().toInt(),
            out[99 * 2].toInt(),
        )
    }

    @Test
    fun overlappingFadeOutAndFadeInVoicesSumWithTheirGroupEnvelopes() {
        val constant = MemoryPcmSource(rate, ShortArray(200) { 10000 })
        val mixer = PcmMixer(rate)
        val fadeOut = PcmMixer.ExponentialEnvelope(1.0, 0.0001, 0, 100)
        val fadeIn = PcmMixer.ExponentialEnvelope(0.0001, 1.0, 0, 50)
        // Two fade-out group voices and two fade-in group voices over the same span.
        mixer.scheduleVoice(constant, 0, 50, 0, fadeOut)
        mixer.scheduleVoice(constant, 0, 50, 50, fadeOut)
        mixer.scheduleVoice(constant, 0, 100, 0, fadeIn)
        mixer.scheduleVoice(constant, 0, 100, 0, fadeIn)
        val out = ShortArray(200)
        mixer.render(0, 100, out)
        for (i in 0 until 100) {
            val expected = (10000.0 * (fadeOut.gainAt(i.toLong()) + 2.0 * fadeIn.gainAt(i.toLong())))
                .roundToInt()
                .coerceIn(-32768, 32767)
                .toShort()
            assertEquals("frame $i", expected, out[i * 2])
        }
    }

    @Test
    fun overlappingCrossfadeSumsAndClippingSaturates() {
        val source = MemoryPcmSource(rate, shortArrayOf(20000, 20000, 20000, 20000, 20000, 20000))
        val mixer = PcmMixer(rate)
        mixer.scheduleVoice(
            source,
            sourceStartFrame = 0,
            frameLength = 3,
            timelineStartFrame = 0,
            envelope = PcmMixer.ExponentialEnvelope(1.0, 1.0, 0, 1),
        )
        mixer.scheduleVoice(
            source,
            sourceStartFrame = 0,
            frameLength = 3,
            timelineStartFrame = 0,
            envelope = PcmMixer.ExponentialEnvelope(1.0, 1.0, 0, 1),
        )
        val out = ShortArray(6)
        mixer.render(0, 3, out)
        assertArrayEquals(shortArrayOf(32767, 32767, 32767, 32767, 32767, 32767), out)

        val neg = MemoryPcmSource(rate, ShortArray(4) { (-30000).toShort() })
        val mixer2 = PcmMixer(rate)
        mixer2.scheduleVoice(neg, 0, 2, 0)
        mixer2.scheduleVoice(neg, 0, 2, 0)
        val out2 = ShortArray(4)
        mixer2.render(0, 2, out2)
        assertArrayEquals(shortArrayOf(-32768, -32768, -32768, -32768), out2)
    }

    @Test
    fun arbitraryRenderSizesAreContinuousAcross512FrameBlocks() {
        val source = sineSource(2000)
        val mixer = PcmMixer(rate)
        mixer.scheduleVoice(source, 0, 1500, 0)
        val continuous = ShortArray(1500 * 2)
        mixer.render(0, 1500, continuous)

        val mixer2 = PcmMixer(rate)
        mixer2.scheduleVoice(source, 0, 1500, 0)
        val chunked = ShortArray(1500 * 2)
        var frame = 0
        val sizes = intArrayOf(511, 1, 700, 288)
        for (size in sizes) {
            mixer2.render(frame.toLong(), size, chunked, frame * 2)
            frame += size
        }
        assertEquals(1500, frame)
        assertArrayEquals(continuous, chunked)
    }

    @Test
    fun pauseFlushSilencesAndResumeStartsAtChosenOffset() {
        val source = MemoryPcmSource(rate, shortArrayOf(10, 10, 20, 20, 30, 30, 40, 40))
        val mixer = PcmMixer(rate)
        val epoch1 = mixer.currentEpoch
        val voice = mixer.scheduleVoice(source, 1, 3, 0)
        assertEquals(epoch1, voice.epoch)
        val before = ShortArray(4)
        mixer.render(0, 2, before)
        assertArrayEquals(shortArrayOf(20, 20, 30, 30), before)

        // Pause flush cuts queued audio and opens a new epoch.
        mixer.flush()
        val paused = ShortArray(8)
        mixer.render(2, 4, paused)
        assertArrayEquals(ShortArray(8), paused)
        assertTrue(mixer.currentEpoch > epoch1)

        // Resume at frame 1 (the chosen audible beat offset).
        val resumed = mixer.scheduleVoice(source, 2, 2, 0)
        assertEquals(mixer.currentEpoch, resumed.epoch)
        val out = ShortArray(4)
        mixer.render(0, 2, out)
        assertArrayEquals(shortArrayOf(30, 30, 40, 40), out)
    }

    @Test
    fun scheduledVoicesQueryKeepsFutureAndDropsCompleted() {
        val source = MemoryPcmSource(rate, ShortArray(100) { 1 })
        val mixer = PcmMixer(rate)
        val early = mixer.scheduleVoice(source, 0, 10, 0)
        val future = mixer.scheduleVoice(source, 0, 10, 100)
        assertEquals(listOf(early.id, future.id), mixer.scheduledVoices().map { it.id })
        val out = ShortArray(20)
        mixer.render(0, 10, out)
        val remaining = mixer.scheduledVoices()
        assertEquals(1, remaining.size)
        assertEquals(future, remaining[0])
        assertNull(remaining.getOrNull(1))
        assertNotNull(mixer.scheduleVoice(source, 0, 0, 200))
        assertEquals(1, mixer.voiceCount())
    }

    @Test
    fun streamingLeadingSilenceOffsetMatchesSourcePrefix() {
        // 1 s of 48 kHz silence then a full-scale tone: delta is ~1.0 s.
        val rate = 48000
        val frames = rate * 2
        val samples = ShortArray(frames * 2)
        for (i in rate until frames) {
            samples[i * 2] = 20000
            samples[i * 2 + 1] = -20000
        }
        val source = MemoryPcmSource(rate, samples)
        val delta = estimateLeadingSilenceOffset(source)
        // The first 1024-sample frame overlapping the tone starts up to one
        // 512-sample hop (~10.7 ms at 48 kHz) before the true onset.
        assertTrue("delta=$delta", delta >= 0.97 && delta <= 1.01)

        // Exact-zero / all-silence sources short-circuit to 0.
        assertEquals(0.0, estimateLeadingSilenceOffset(MemoryPcmSource(rate, ShortArray(rate * 2))), 0.0)
    }

    @Test
    fun linearResampler44100To48000CountMidpointAndPassthrough() {
        // 100 input frames at 44.1k -> round(100 * 48000 / 44100) = 109 frames.
        val input = ShortArray(100 * 2)
        for (i in 0 until 100) {
            val l = (i * 100).toShort()
            val r = (-i * 50).toShort()
            input[i * 2] = l
            input[i * 2 + 1] = r
        }
        val resampler = LinearStereoResampler(44100, 48000)
        val outFrames = ArrayList<ShortArray>()
        val sink: (ShortArray, Int) -> Unit = { buf, frames ->
            outFrames.add(buf.copyOf(frames * 2))
        }
        // Feed in uneven chunks to exercise carry/drop.
        resampler.accept(input, 0, 10, sink)
        resampler.accept(input, 10 * 2, 45, sink)
        resampler.accept(input, 55 * 2, 45, sink)
        resampler.finish(sink)
        val all = outFrames.flatMap { it.toList() }.toShortArray()
        val frames = all.size / 2
        assertEquals(109, frames)
        assertEquals(109L, resampler.emittedFrames)
        assertEquals(0, all[0].toInt())
        // Output frame 1: src = 44100/48000 = 0.91875 -> interpolate 0 -> 100.
        assertEquals((0.91875 * 100).roundToInt(), all[2].toInt())
        // Midpoint frame 50: src = 50*0.91875 = 45.9375 -> between 45*100 and 46*100.
        assertEquals(round(4500.0 + 100.0 * 0.9375).toInt(), all[50 * 2].toInt())
        // Last frame holds the final input frame (99*100).
        assertEquals(9900, all[(frames - 1) * 2].toInt())

        val passthrough = LinearStereoResampler(48000, 48000)
        val directOut = ArrayList<ShortArray>()
        val directSink: (ShortArray, Int) -> Unit = { buf, n -> directOut.add(buf.copyOf(n * 2)) }
        passthrough.accept(input, 0, 100, directSink)
        passthrough.finish(directSink)
        val flat = directOut.flatMap { it.toList() }.toShortArray()
        assertArrayEquals(input, flat)
    }

    @Test
    fun playbackHeadTrackerHandlesUnsigned32BitWrap() {
        val tracker = PlaybackHeadTracker()
        assertEquals(10L, tracker.update(10L))
        assertEquals(0xFFFF_FF00L, tracker.update(0xFFFF_FF00L))
        // Wrap past 2^32: raw goes 0xFFFFFF00 -> 0x100, difference 0xFFFFFE00 > half.
        assertEquals(0x1_0000_0100L, tracker.update(0x100L))
        assertEquals(0x1_0000_0101L, tracker.update(0x101L))
        // Small backwards jitter (less than half the range) does not wrap.
        assertEquals(0x1_0000_0064L, tracker.update(100L))
        tracker.reset()
        assertEquals(5L, tracker.update(5L))
    }

    @Test
    fun monoDuplicationWritesBothChannels() {
        val mono = shortArrayOf(10, -20, 30)
        val out = ShortArray(6)
        PcmDecoder.convertMono16ToStereo(mono, 0, 3, out, 0)
        assertArrayEquals(shortArrayOf(10, 10, -20, -20, 30, 30), out)
    }
}
