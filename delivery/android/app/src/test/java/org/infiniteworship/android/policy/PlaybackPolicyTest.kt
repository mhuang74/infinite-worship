package org.infiniteworship.android.policy

import org.infiniteworship.android.data.Json
import org.infiniteworship.android.model.Beat
import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.PlaybackSettings
import org.infiniteworship.android.model.PlaybackState
import org.infiniteworship.android.model.PlaybackStatus
import org.infiniteworship.android.model.SongSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Pure JVM coverage for issue #86's playback policies: defaults/clamping,
 * sections, LRC + lyric alignment, structural effective crossfade, jump
 * eligibility/weights/fatigue/stretch cap, and Hot Loop.
 */
class PlaybackPolicyTest {

    private class ScriptedRandom(vararg draws: Double) : Random() {
        private val queue = draws.toMutableList()
        var drawCount = 0
            private set

        override fun nextBits(bitCount: Int): Int = 0

        override fun nextDouble(): Double {
            drawCount++
            check(queue.isNotEmpty()) { "Unexpected random draw #$drawCount" }
            return queue.removeAt(0)
        }
    }

    private fun beat(
        id: Int,
        start: Double,
        duration: Double = 0.5,
        candidates: List<Int> = emptyList(),
    ): Beat = Beat(
        id = id,
        start = start,
        duration = duration,
        cluster = 0,
        segment = 0,
        jumpCandidates = candidates,
        quartile = 0,
    )

    private fun standardBeats(count: Int, duration: Double = 0.5): List<Beat> =
        List(count) { beat(it, it * duration, duration) }

    private fun withCandidates(
        beats: List<Beat>,
        index: Int,
        candidates: List<Int>,
    ): List<Beat> = beats.toMutableList().also {
        val b = it[index]
        it[index] = beat(b.id, b.start, b.duration, candidates)
    }

    private fun line(time: Double, text: String = "line"): LyricLine = LyricLine(time, text)

    private fun section(label: String, start: Double, end: Double): SongSection =
        SongSection(label, start, end)

    // ---- PlaybackSettings defaults/clamping --------------------------------

    @Test
    fun playbackSettingsDefaultsMatchWeb() {
        val s = PlaybackSettings.DEFAULT
        assertEquals(0.45, s.remixLevel, 0.0)
        assertEquals(2.0, s.shortestJumpBars, 0.0)
        assertEquals(5.0, s.crossfadeBars, 0.0)
        assertEquals(8.0, s.jumpBackZoneBars, 0.0)
        assertEquals(0.9, s.jumpBackZoneLevel, 0.0)
        assertEquals(3.0, s.escapeHotLoopAfterMinutes, 0.0)
        assertEquals(4, PlaybackSettings.BEATS_PER_BAR)
        assertEquals(s, clampPlaybackSettings(null))
        assertEquals(s, clampPlaybackSettings(s))
        assertEquals(s, org.infiniteworship.android.model.DEFAULT_PLAYBACK_SETTINGS)
    }

    @Test
    fun clampPlaybackSettingsClampsRoundsAndFallsBack() {
        val clamped = clampPlaybackSettings(
            PlaybackSettings(
                remixLevel = 9.0,
                shortestJumpBars = 0.0,
                crossfadeBars = 99.0,
                jumpBackZoneBars = 2.5,
                jumpBackZoneLevel = -1.0,
                escapeHotLoopAfterMinutes = 99.0,
            ),
        )
        assertEquals(0.85, clamped.remixLevel, 0.0)
        assertEquals(1.0, clamped.shortestJumpBars, 0.0)
        assertEquals(8.0, clamped.crossfadeBars, 0.0)
        assertEquals(3.0, clamped.jumpBackZoneBars, 0.0)
        assertEquals(0.0, clamped.jumpBackZoneLevel, 0.0)
        assertEquals(10.0, clamped.escapeHotLoopAfterMinutes, 0.0)

        val fallback = clampPlaybackSettings(
            PlaybackSettings(
                remixLevel = Double.NaN,
                shortestJumpBars = Double.POSITIVE_INFINITY,
                crossfadeBars = Double.NEGATIVE_INFINITY,
                jumpBackZoneBars = Double.NaN,
                jumpBackZoneLevel = Double.POSITIVE_INFINITY,
                escapeHotLoopAfterMinutes = Double.NaN,
            ),
        )
        assertEquals(PlaybackSettings.DEFAULT, fallback)

        assertEquals(
            1.0,
            clampPlaybackSettings(PlaybackSettings.DEFAULT.copy(shortestJumpBars = 0.49)).shortestJumpBars,
            0.0,
        )
        // Largest double below 0.5: JS Math.round returns 0 (floor(x + 0.5) would give 1).
        assertEquals(
            1.0,
            clampPlaybackSettings(
                PlaybackSettings.DEFAULT.copy(shortestJumpBars = Math.nextDown(0.5)),
            ).shortestJumpBars,
            0.0,
        )
        assertEquals(
            1.0,
            clampPlaybackSettings(
                PlaybackSettings.DEFAULT.copy(shortestJumpBars = Math.nextDown(1.5)),
            ).shortestJumpBars,
            0.0,
        )
        assertEquals(
            2.0,
            clampPlaybackSettings(PlaybackSettings.DEFAULT.copy(shortestJumpBars = 1.5)).shortestJumpBars,
            0.0,
        )
        assertEquals(
            0.2,
            clampPlaybackSettings(PlaybackSettings.DEFAULT.copy(remixLevel = 0.2)).remixLevel,
            0.0,
        )
    }

    // ---- Sections ----------------------------------------------------------

    @Test
    fun parseSongSectionsValidatesAndPreservesOrder() {
        assertNull(parseSongSections(null))
        assertNull(parseSongSections("not json"))
        assertNull(parseSongSections("[]"))
        assertNull(parseSongSections(emptyList<Any>()))
        assertNull(parseSongSections(mapOf("label" to "verse", "start" to 0, "end" to 1)))
        assertNull(parseSongSections(listOf(mapOf("label" to "", "start" to 0, "end" to 1))))
        assertNull(parseSongSections(listOf(mapOf("label" to "v", "start" to "0", "end" to 1))))
        assertNull(parseSongSections(listOf(mapOf("label" to "v", "start" to 0, "end" to null))))
        assertNull(parseSongSections(listOf(mapOf("label" to "v", "start" to Double.NaN, "end" to 1))))
        assertNull(parseSongSections(listOf(mapOf("label" to "v", "start" to 0, "end" to Double.POSITIVE_INFINITY))))
        assertNull(parseSongSections(listOf(null)))
        assertNull(parseSongSections(listOf(listOf("verse", 0, 1))))

        val raw = """
            [
              {"label":"Verse 1","start":10,"end":20,"extra":true},
              {"label":"Chorus","start":20,"end":30},
              {"label":"Overlap","start":25,"end":35}
            ]
        """.trimIndent()
        val expected = listOf(
            section("Verse 1", 10.0, 20.0),
            section("Chorus", 20.0, 30.0),
            section("Overlap", 25.0, 35.0),
        )
        assertEquals(expected, parseSongSections(raw))
        assertEquals(expected, parseSongSections(Json.parse(raw)))
    }

    @Test
    fun sectionAtUsesHalfOpenFirstMatchInArrayOrder() {
        val sections = listOf(
            section("Verse 1", 10.0, 20.0),
            section("Chorus", 20.0, 30.0),
            section("Overlap", 25.0, 35.0),
        )
        assertEquals("Verse 1", sectionAt(sections, 10.0)?.label)
        assertEquals("Verse 1", sectionAt(sections, 19.999)?.label)
        assertEquals("Chorus", sectionAt(sections, 20.0)?.label)
        assertEquals("Chorus", sectionAt(sections, 25.0)?.label)
        assertEquals("Overlap", sectionAt(sections, 30.0)?.label)
        assertNull(sectionAt(sections, 9.5))
        assertNull(sectionAt(sections, 35.0))
    }

    @Test
    fun sectionTypeFoldsUnicodeLettersNumbersAndTrailingDigits() {
        assertEquals("verse", sectionType("Verse 1"))
        assertEquals("verse", sectionType("verse1"))
        assertEquals("verse", sectionType("Verse 2"))
        assertEquals("verse", sectionType("verse2"))
        assertEquals("bridge", sectionType("bridge 1"))
        assertEquals("bridge", sectionType("bridge 2"))
        assertEquals("prechorus", sectionType("pre-chorus"))
        assertEquals("prechorus", sectionType("Pre Chorus"))
        assertEquals("prechorus", sectionType("pre_chorus"))
        assertEquals("chorus", sectionType("chorus"))
        assertEquals("chorus", sectionType("chorus (2)"))
        assertEquals("freeworship", sectionType("free worship"))
        assertEquals("freeworship", sectionType("free-worship"))
        assertEquals("1", sectionType("1"))
        assertEquals("讚美", sectionType("讚美 1"))
        assertEquals("édition", sectionType("ÉDITION 3"))
        assertEquals("中文chorus", sectionType("中文 chorus 1"))
        assertTrue(sectionType("pre-chorus") != sectionType("chorus"))
    }

    // ---- LRC ---------------------------------------------------------------

    @Test
    fun parseLrcExpandsTimestampsIgnoresMetadataAndKeepsUnknownBrackets() {
        val lrc = parseLrc(
            """
            [ti:Title]
            [ar:Artist]
            [00:01.00][00:04.00] hello
            [00:02.00] mid
            [00:03.00] [verse] lyric
            [00:05.00]
            plain text ignored
            """.trimIndent(),
        )!!
        assertEquals(
            listOf(
                line(1.0, "hello"),
                line(2.0, "mid"),
                line(3.0, "[verse] lyric"),
                line(4.0, "hello"),
                line(5.0, ""),
            ),
            lrc,
        )
    }

    @Test
    fun parseLrcValidityStableSortAndFlexibleTimestamps() {
        assertNull(parseLrc("[offset:100]\n[00:01.00] only"))
        assertNull(parseLrc("plain\ntext"))
        assertNull(parseLrc(""))
        assertNull(parseLrc("[00:01.00] only\nplain"))

        val sorted = parseLrc("[00:02.00] a\n[00:01.00] b\n[00:01.00] c")!!
        assertEquals(listOf("b", "c", "a"), sorted.map { it.text })
        assertEquals(listOf(1.0, 1.0, 2.0), sorted.map { it.time })

        val forms = parseLrc("[1:2.34] a\n[01:02.345] b\n[00:03] c")!!
        assertEquals(listOf(3.0, 62.34, 62.345), forms.map { it.time })
        assertEquals(listOf("c", "a", "b"), forms.map { it.text })

        val crlf = parseLrc("[00:01.00] a\r\n[00:02.00] b\r[00:03.00] c")!!
        assertEquals(listOf("a", "b", "c"), crlf.map { it.text })
    }

    @Test
    fun lyricLookupBinarySearchHandlesDuplicatesAndGaps() {
        val lines = listOf(
            line(0.2, "a"),
            line(0.7, ""),
            line(1.0, "c"),
            line(10.2, "d"),
        )
        assertEquals("a", lyricAt(lines, 0.5)?.text)
        assertEquals("", lyricAt(lines, 0.7)?.text)
        assertNull(lyricAt(lines, 0.1))
        assertEquals(
            "second",
            lyricAtBefore(
                listOf(line(0.2, "first"), line(0.2, "second"), line(1.0, "later")),
                0.5,
            )?.text,
        )
        assertNull(lyricAtBefore(lines, 0.2))
        assertEquals("a", lyricAtBefore(lines, 0.21)?.text)
        // Beat [0.5, 1.0) snaps the 0.7 gap line; [1.0, 1.5) picks the line at 1.0.
        assertEquals("", lyricAtBefore(lines, 1.0)?.text)
        assertEquals("c", lyricAtBefore(lines, 1.5)?.text)
        assertNull(lyricAt(emptyList(), 1.0))
        assertNull(lyricAtBefore(emptyList(), 1.0))
    }

    // ---- Alignment ---------------------------------------------------------

    @Test
    fun estimateLeadingSilenceOffsetHandlesSilenceAndKnownOffsets() {
        assertEquals(0.0, estimateLeadingSilenceOffset(FloatArray(44100), 44100), 0.0)
        assertEquals(0.0, estimateLeadingSilenceOffset(FloatArray(100) { 0.9f }, 44100), 0.0)

        val samples = FloatArray(44100 * 4)
        for (i in 44100 until samples.size) samples[i] = 0.9f
        // The first 1024-sample frame (hop 512) that overlaps sample 44100
        // starts at 43520; at 0.37 s (sample 16317) it starts at 15360.
        val d = estimateLeadingSilenceOffset(samples, 44100)
        assertEquals(43520.0 / 44100.0, d, 1e-12)
        val d37 = estimateLeadingSilenceOffset(samples.size, 44100) { i ->
            if (i >= (0.37 * 44100).toInt()) 0.9f else 0f
        }
        assertEquals(15360.0 / 44100.0, d37, 1e-12)
    }

    @Test
    fun buildLyricAlignmentComputesMedianGapCapAndBeatScaledEntry() {
        assertNull(buildLyricAlignment(null, standardBeats(10), 0.0))
        assertNull(buildLyricAlignment(listOf(line(1.0)), standardBeats(10), 0.0))

        val a = buildLyricAlignment(
            listOf(line(18.0), line(20.0), line(100.0)),
            standardBeats(100, 0.5),
            0.0,
        )!!
        // gaps [2, 80] -> median 41 -> cap 8; entry = max(0.5, median beat 0.5)
        assertEquals(8.0, a.lineExtent, 0.0)
        assertEquals(0.5, a.entryWindowSec, 0.0)
        assertEquals(0.5, a.exitWindowSec, 0.0)
        assertEquals(listOf(18.0, 20.0, 100.0), a.lineTimes)

        val sparse = buildLyricAlignment(listOf(line(20.0), line(100.0)), standardBeats(10), 0.0)!!
        assertEquals(8.0, sparse.lineExtent, 0.0)

        val slow = buildLyricAlignment(
            listOf(line(1.0), line(4.68), line(8.36)),
            standardBeats(100, 0.92),
            0.0,
        )!!
        assertEquals(0.92, slow.entryWindowSec, 1e-12)
        assertEquals(0.5, slow.exitWindowSec, 0.0)

        val noBeats = buildLyricAlignment(listOf(line(1.0), line(2.0)), emptyList(), 0.0)!!
        assertEquals(0.5, noBeats.entryWindowSec, 0.0)
    }

    @Test
    fun lyricAlignmentWindowsCoverageAndDeltaMatchWeb() {
        val a = buildLyricAlignment(
            listOf(line(18.0), line(20.0), line(100.0)),
            standardBeats(200, 0.5),
            0.0,
        )!!
        assertEquals(-1, lineIndexAtOrBefore(a, 17.999))
        assertEquals(0, lineIndexAtOrBefore(a, 18.0))
        assertEquals(1, lineIndexAtOrBefore(a, 20.0))
        assertEquals(2, lineIndexAtOrBefore(a, 100.0))

        // Covered spans [l-0.5, l+extent]: [17.5, 26], [19.5, 28], [99.5, 108].
        assertFalse(isLyricCovered(a, 17.49))
        assertTrue(isLyricCovered(a, 17.5))
        assertTrue(isLyricCovered(a, 26.0))
        assertTrue(isLyricCovered(a, 26.01)) // line 20's tail still covers this
        assertTrue(isLyricCovered(a, 28.0))
        assertFalse(isLyricCovered(a, 28.01))
        assertFalse(isLyricCovered(a, 30.5))

        assertTrue(isLyricEntryClean(a, 19.5))
        assertFalse(isLyricEntryClean(a, 19.0))
        assertTrue(isLyricEntryClean(a, 20.0))
        assertFalse(isLyricEntryClean(a, 20.5))
        assertTrue(isLyricEntryClean(a, 29.0))
        assertTrue(isLyricEntryClean(a, 17.0))

        assertTrue(isLyricExitClean(a, 19.5))
        assertTrue(isLyricExitClean(a, 20.0)) // just-started line 20 is within exitWindow
        assertTrue(isLyricExitClean(a, 20.5))
        assertFalse(isLyricExitClean(a, 19.0))
        assertFalse(isLyricExitClean(a, 21.0))
        assertFalse(isLyricExitClean(a, 27.5)) // deep in line 20's tail
        assertTrue(isLyricExitClean(a, 30.5)) // past every covered span

        val shifted = buildLyricAlignment(
            listOf(line(20.0), line(22.0), line(100.0)),
            standardBeats(200, 0.5),
            1.0,
        )!!
        // Moment 21.0 trimmed => 22.0 original, exactly line 22: entry clean.
        assertTrue(isLyricEntryClean(shifted, 21.0))
        // Moment 20.5 trimmed => 21.5 original: inside line 20's 8 s tail, 0.5 s
        // before line 22 (entryWindowSec is 0.5) => clean.
        assertTrue(isLyricEntryClean(shifted, 20.5))
        // Moment 20.0 trimmed => 21.0 original: outside entry to both line 20 and 22.
        assertFalse(isLyricEntryClean(shifted, 20.0))
        // Moment 19.6 trimmed => 20.6 original: inside line 20's tail, 0.6 before 22 => deep mid-line.
        assertFalse(isLyricEntryClean(shifted, 19.6))
    }

    @Test
    fun prepareAlignmentShortCircuitsAndMapsSectionsWithDelta() {
        val beats = standardBeats(200, 0.5)

        val none = prepareAlignment(null, null, beats, 0.7)
        assertNull(none.lyricAlignment)
        assertTrue(none.sections.isEmpty())
        assertTrue(none.sectionTypeKeys.isEmpty())
        assertTrue(none.beatSectionIndex.isEmpty())

        val absent = prepareAlignment(
            listOf(line(1.0)),
            listOf(section("bad", 5.0, 5.0), section("inverted", 10.0, 5.0)),
            beats,
            0.7,
        )
        assertNull(absent.lyricAlignment)
        assertTrue(absent.sections.isEmpty())

        val sectionsOnly = prepareAlignment(
            null,
            listOf(section("Verse 1", 0.0, 25.0), section("Chorus", 25.0, 40.0), section("bad", 2.0, 2.0)),
            beats,
            1.0,
        )
        assertNull(sectionsOnly.lyricAlignment)
        assertEquals(listOf("Verse 1", "Chorus"), sectionsOnly.sections.map { it.label })
        assertEquals(listOf("verse", "chorus"), sectionsOnly.sectionTypeKeys)
        assertEquals(0, sectionsOnly.beatSectionIndex[0]) // 0 + 1 = 1 in verse
        assertEquals(0, sectionsOnly.beatSectionIndex[20]) // 10 + 1 = 11 in verse
        assertEquals(0, sectionsOnly.beatSectionIndex[47]) // 23.5 + 1 = 24.5 in verse
        assertEquals(1, sectionsOnly.beatSectionIndex[48]) // 24 + 1 = 25 in chorus
        assertEquals(-1, sectionsOnly.beatSectionIndex[100]) // 50 + 1 outside sections
    }

    // ---- Jump gates, candidates, zone, crossfade ---------------------------

    @Test
    fun automaticAttemptGateShortCircuitsAndRespectsSpacingAndHotLoop() {
        val beats = withCandidates(standardBeats(100), 10, listOf(30))
        val rnd = ScriptedRandom(0.44, 0.46, 0.0)
        val policy = PlaybackPolicy(beats, random = rnd)

        assertTrue(policy.shouldAttemptAutomaticJump(10, 8, hot = false))
        assertFalse(policy.shouldAttemptAutomaticJump(10, 8, hot = false))
        // Outside zone: draw is consumed before the spacing gate, matching JS.
        assertFalse(policy.shouldAttemptAutomaticJump(10, 7, hot = false))
        assertEquals(3, rnd.drawCount)

        val noDraw = ScriptedRandom()
        val noCandidatePolicy = PlaybackPolicy(beats, random = noDraw)
        assertFalse(noCandidatePolicy.shouldAttemptAutomaticJump(9, 8, hot = false))
        assertFalse(noCandidatePolicy.shouldAttemptAutomaticJump(10, 8, hot = true))
        assertEquals(0, noDraw.drawCount)
    }

    @Test
    fun zoneGateUsesZoneLevelAndBypassesSpacing() {
        val beats = withCandidates(standardBeats(100), 68, listOf(20))
        val rnd = ScriptedRandom(0.89, 0.91, 0.0)
        val policy = PlaybackPolicy(beats, random = rnd)

        // No-lyrics effective crossfade falls back to one bar (4 beats), so the
        // default 8-bar zone is [68, 96).
        assertEquals(4, policy.effectiveCrossfadeBeats)
        assertTrue(policy.isJumpBackZone(68))
        assertFalse(policy.isJumpBackZone(67))
        assertTrue(policy.isJumpBackZone(84))
        assertFalse(policy.isJumpBackZone(96))

        assertTrue(policy.shouldAttemptAutomaticJump(68, 0, hot = false))
        assertFalse(policy.shouldAttemptAutomaticJump(68, 0, hot = false))
        assertTrue(policy.shouldAttemptAutomaticJump(68, 0, hot = false))
        assertEquals(3, rnd.drawCount)
    }

    @Test
    fun zoneLevelZeroMakesNoAutomaticAttempt() {
        val beats = withCandidates(standardBeats(100), 70, listOf(62))
        val policy = PlaybackPolicy(
            beats,
            settings = PlaybackSettings.DEFAULT.copy(jumpBackZoneLevel = 0.0),
            random = ScriptedRandom(),
        )
        assertFalse(policy.isJumpBackZone(67))
        assertTrue(policy.isJumpBackZone(70))
        assertFalse(policy.shouldAttemptAutomaticJump(70, 0, hot = false))
        assertFalse(policy.hasJumpOpportunityAt(70, 68))
    }

    @Test
    fun validCandidatesEnforceShortestDistanceZoneAndCrossfadeExclusion() {
        val beats = withCandidates(
            standardBeats(200),
            40,
            listOf(47, 48, 60, 100, 195, 196),
        )
        val policy = PlaybackPolicy(beats)
        assertFalse(policy.isJumpBackZone(40))
        // 47 is 7 beats away (<8); 196 is in the final 4-beat effective fade (196..199).
        assertEquals(listOf(48, 60, 100, 195), policy.validJumpCandidates(40, inJumpBackZone = false))
        assertEquals(8, policy.minJumpBeats)

        // Zone: later candidates rejected, earlier-only; shortest distance still applies.
        val zoneBeats = withCandidates(standardBeats(100), 70, listOf(77, 62, 78, 80))
        val zonePolicy = PlaybackPolicy(zoneBeats)
        assertTrue(zonePolicy.isJumpBackZone(70))
        assertEquals(listOf(62), zonePolicy.validJumpCandidates(70, inJumpBackZone = true))
    }

    @Test
    fun shortestJumpBarsClampsAndScalesBeatGate() {
        val beats = withCandidates(standardBeats(100), 10, listOf(21))
        fun candidatesFor(bars: Double): List<Int> =
            PlaybackPolicy(beats, settings = PlaybackSettings.DEFAULT.copy(shortestJumpBars = bars))
                .validJumpCandidates(10, false)

        assertTrue(21 !in candidatesFor(4.0)) // 4 bars = 16 beats > 11
        assertEquals(listOf(21), candidatesFor(1.0)) // 1 bar = 4 beats <= 11
        assertEquals(
            4,
            PlaybackPolicy(beats, settings = PlaybackSettings.DEFAULT.copy(shortestJumpBars = 0.0)).minJumpBeats,
        )
        assertEquals(
            16,
            PlaybackPolicy(beats, settings = PlaybackSettings.DEFAULT.copy(shortestJumpBars = 9.0)).minJumpBeats,
        )
    }

    @Test
    fun exitGateSuppressesBeforeRouletteAndZoneBypassesLyricGates() {
        val lines = listOf(line(10.0, ""), line(20.0))
        val beats = withCandidates(standardBeats(200), 21, listOf(40))
        val rnd = ScriptedRandom()
        val policy = PlaybackPolicy(beats, lyrics = lines, random = rnd)
        // Beat 21 exits 11.0: covered by line 10's 8s tail, outside 0.5s exit window.
        assertNull(policy.selectJumpCandidate(21, inJumpBackZone = false))
        assertEquals(0, rnd.drawCount)

        val zoneBeats = withCandidates(
            withCandidates(standardBeats(100), 67, listOf(21)),
            68,
            listOf(21),
        )
        val zoneRnd = ScriptedRandom(0.0)
        val zonePolicy = PlaybackPolicy(zoneBeats, lyrics = lines, random = zoneRnd)
        // Beat 67 landing on beat 21 is lyric-entry-unclean -> suppressed before roulette.
        assertNull(zonePolicy.selectJumpCandidate(67, inJumpBackZone = false))
        assertEquals(0, zoneRnd.drawCount)
        // Beat 68 at the Jump-Back Zone start bypasses lyric gates and draws roulette.
        assertNotNull(zonePolicy.selectJumpCandidate(68, inJumpBackZone = true))
        assertEquals(1, zoneRnd.drawCount)
    }

    @Test
    fun lyricLandingGatesControlCandidateValidity() {
        val lines = listOf(line(18.0), line(20.0), line(100.0))
        for ((candidateId, expected) in listOf(40 to true, 39 to true, 38 to false, 41 to false)) {
            val beats = withCandidates(standardBeats(200), 60, listOf(candidateId))
            val policy = PlaybackPolicy(beats, lyrics = lines, random = ScriptedRandom(0.0))
            assertEquals("candidate $candidateId", expected, policy.selectJumpCandidate(60, false) != null)
        }

        for ((attempt, expected) in listOf(39 to true, 38 to true, 40 to true, 37 to false, 41 to false)) {
            val beats = withCandidates(standardBeats(200), attempt, listOf(90))
            val policy = PlaybackPolicy(beats, lyrics = lines, random = ScriptedRandom(0.0))
            assertEquals("exit beat $attempt", expected, policy.selectJumpCandidate(attempt, false) != null)
        }

        // Coverage exemptions: intro, true outro, mid-song instrumental break.
        val introBeats = withCandidates(standardBeats(96), 10, listOf(30))
        assertNotNull(
            PlaybackPolicy(introBeats, lyrics = lines, random = ScriptedRandom(0.0))
                .selectJumpCandidate(10, false),
        )

        val outroLines = listOf(line(20.0), line(36.0))
        val outroBeats = withCandidates(standardBeats(160), 60, listOf(90))
        assertNotNull(
            PlaybackPolicy(outroBeats, lyrics = outroLines, random = ScriptedRandom(0.0))
                .selectJumpCandidate(60, false),
        )

        val breakBeats = withCandidates(standardBeats(96), 60, listOf(76))
        assertNotNull(
            PlaybackPolicy(breakBeats, lyrics = listOf(line(20.0), line(40.0)), random = ScriptedRandom(0.0))
                .selectJumpCandidate(60, false),
        )

        // Sparse LRC cap: lines [20,100] extent capped at 8 -> 30.5 uncovered.
        val sparseBeats = withCandidates(standardBeats(200), 60, listOf(90))
        assertNotNull(
            PlaybackPolicy(sparseBeats, lyrics = listOf(line(20.0), line(100.0)), random = ScriptedRandom(0.0))
                .selectJumpCandidate(60, false),
        )

        // Delta correction: beat 38 (19.0 s trimmed) lands 19.987 s original,
        // just before line 20 at 20.0 s; without delta 19.0 s is too early.
        val deltaBeats = withCandidates(standardBeats(200), 60, listOf(38))
        assertNotNull(
            PlaybackPolicy(
                deltaBeats,
                lyrics = lines,
                timelineOffsetSec = 0.987,
                random = ScriptedRandom(0.0),
            ).selectJumpCandidate(60, false),
        )
        val deltaControl = withCandidates(standardBeats(200), 60, listOf(37))
        assertNull(
            PlaybackPolicy(
                deltaControl,
                lyrics = lines,
                timelineOffsetSec = 0.987,
                random = ScriptedRandom(0.0),
            ).selectJumpCandidate(60, false),
        )
    }

    @Test
    fun slowSongWidensEntryWindowButExitStaysHalfSecond() {
        val lines = List(16) { line(0.7 + 3.68 * it) }
        val beats = withCandidates(standardBeats(96, 0.92), 60, listOf(44))
        assertNotNull(
            PlaybackPolicy(beats, lyrics = lines, random = ScriptedRandom(0.0))
                .selectJumpCandidate(60, false),
        )
        val earlier = withCandidates(standardBeats(96, 0.92), 60, listOf(43))
        assertNull(
            PlaybackPolicy(earlier, lyrics = lines, random = ScriptedRandom(0.0))
                .selectJumpCandidate(60, false),
        )

        val shifted = List(16) { line(1.1 + 3.68 * it) }
        val exitBeats = withCandidates(standardBeats(96, 0.92), 61, listOf(41))
        assertNull(
            PlaybackPolicy(exitBeats, lyrics = shifted, random = ScriptedRandom(0.0))
                .selectJumpCandidate(61, false),
        )
        val controlBeats = withCandidates(standardBeats(96, 0.92), 60, listOf(41))
        assertNotNull(
            PlaybackPolicy(controlBeats, lyrics = shifted, random = ScriptedRandom(0.0))
                .selectJumpCandidate(60, false),
        )
    }

    @Test
    fun stretchRepeatCapTracksConsecutiveIdenticalPlayedStretches() {
        val rnd = ScriptedRandom(*DoubleArray(8) { 0.0 })
        val policy = PlaybackPolicy(
            withCandidates(standardBeats(200), 8, listOf(0)),
            random = rnd,
        )
        assertEquals(1, policy.completedStretchPlaysAt(8))
        for (play in 1..7) {
            assertEquals(play, policy.completedStretchPlaysAt(8))
            assertEquals(listOf(0), policy.validJumpCandidates(8, false))
            assertEquals(0, policy.selectJumpCandidate(8, false)!!.beat.id)
            policy.recordStretchCompletion(8, 0)
        }
        // Eighth play completion is capped: beat 0 filtered, no roulette draw.
        assertEquals(8, policy.completedStretchPlaysAt(8))
        assertTrue(policy.validJumpCandidates(8, false).isEmpty())
        assertNull(policy.selectJumpCandidate(8, false))
        assertEquals(7, rnd.drawCount)

        val secondRnd = ScriptedRandom(*DoubleArray(8) { 0.0 })
        val withSecond = PlaybackPolicy(
            withCandidates(standardBeats(200), 8, listOf(0, 20)),
            random = secondRnd,
        )
        for (play in 1..7) {
            assertEquals(0, withSecond.selectJumpCandidate(8, false)!!.beat.id)
            withSecond.recordStretchCompletion(8, 0)
        }
        assertEquals(8, withSecond.completedStretchPlaysAt(8))
        assertEquals(listOf(20), withSecond.validJumpCandidates(8, false))
        assertEquals(20, withSecond.selectJumpCandidate(8, false)!!.beat.id)

        withSecond.resetStretchRepeats(0)
        assertEquals(1, withSecond.completedStretchPlaysAt(8))
        assertEquals(listOf(0, 20), withSecond.validJumpCandidates(8, false))

        // Alternating stretches differ by endpoints and reset the consecutive count.
        val alt = PlaybackPolicy(
            withCandidates(
                withCandidates(standardBeats(200), 8, listOf(16)),
                24,
                listOf(0),
            ),
            random = ScriptedRandom(),
        )
        alt.recordStretchCompletion(8, 16)
        assertEquals(1, alt.completedStretchPlaysAt(24))
        alt.recordStretchCompletion(24, 0)
        assertEquals(1, alt.completedStretchPlaysAt(8))
        alt.recordStretchCompletion(8, 0)
        assertEquals(1, alt.completedStretchPlaysAt(9))
    }

    @Test
    fun landingFatigueHalvesWeightsAndSoftCeilingKeepsCandidate() {
        val beats = withCandidates(
            withCandidates(standardBeats(200), 10, listOf(50, 70)),
            60,
            listOf(50, 70),
        )
        val policy = PlaybackPolicy(beats, random = ScriptedRandom(0.0, 0.5))
        val first = policy.selectJumpCandidate(10, false)!!
        assertEquals(50, first.beat.id)
        assertEquals(22500.0, first.weight, 0.0)
        policy.recordLanding(50)
        assertEquals(1, policy.landingFatigueCount(50))

        val second = policy.selectJumpCandidate(60, false)!!
        assertEquals(70, second.beat.id)
        assertEquals(16900.0, second.weight, 0.0)
        assertEquals(1.0, second.fatigueFactor, 0.0)
        val weights = policy.jumpCandidateWeights(60, false)
        val w50 = weights.first { it.beat.id == 50 }
        val w70 = weights.first { it.beat.id == 70 }
        assertEquals(11250.0, w50.weight, 0.0)
        assertEquals(0.5, w50.fatigueFactor, 0.0)
        assertEquals(16900.0, w70.weight, 0.0)
        assertEquals(1.0, w70.fatigueFactor, 0.0)

        repeat(6) { policy.recordLanding(50) }
        assertEquals(7, policy.landingFatigueCount(50))
        val seventh = policy.jumpCandidateWeights(60, false).first { it.beat.id == 50 }
        assertEquals(22500.0 / 128.0, seventh.weight, 1e-12)

        val softCeiling = PlaybackPolicy(beats, random = ScriptedRandom(0.0))
        repeat(7) { softCeiling.recordLanding(50) }
        assertEquals(50, softCeiling.selectJumpCandidate(60, false)!!.beat.id)
        softCeiling.clearLandingFatigue()
        assertEquals(0, softCeiling.landingFatigueCount(50))
    }

    // ---- Weights, sections, RNG -------------------------------------------

    @Test
    fun quadraticAndUniformWeightsUseRemainingBeatsSquared() {
        val beats = withCandidates(standardBeats(100), 8, listOf(20, 40))
        val quadraticRnd = ScriptedRandom(0.55)
        val quadratic = PlaybackPolicy(beats, random = quadraticRnd)
        assertEquals(20, quadratic.selectJumpCandidate(8, false)!!.beat.id)
        assertEquals(1, quadraticRnd.drawCount)

        val uniformRnd = ScriptedRandom(0.55)
        val uniform = PlaybackPolicy(
            beats,
            jumpPolicy = DEFAULT_JUMP_POLICY.copy(
                remainingWeight = RemainingWeight.UNIFORM,
                sameSectionWeight = 1.0,
                sameTypeWeight = 1.0,
            ),
            random = uniformRnd,
        )
        assertEquals(40, uniform.selectJumpCandidate(8, false)!!.beat.id)
        assertEquals(1, uniformRnd.drawCount)
    }

    @Test
    fun sectionWeightsPreferSameOccurrenceThenSameTypeThenOther() {
        val sections = listOf(
            section("Verse 1", 0.0, 15.0),
            section("Verse 2", 20.0, 35.0),
            section("Chorus", 40.0, 55.0),
        )
        val beats = withCandidates(standardBeats(200), 7, listOf(23, 47, 87))
        fun policy(draw: Double) = PlaybackPolicy(
            beats,
            rawSections = sections,
            random = ScriptedRandom(draw),
        )
        val byId = policy(0.5).jumpCandidateWeights(7, false).associateBy { it.beat.id }
        assertEquals(20.0, byId.getValue(23).sectionFactor, 0.0)
        assertEquals(5.0, byId.getValue(47).sectionFactor, 0.0)
        assertEquals(1.0, byId.getValue(87).sectionFactor, 0.0)
        assertEquals(177.0 * 177.0 * 20.0, byId.getValue(23).weight, 1e-9)
        assertEquals(153.0 * 153.0 * 5.0, byId.getValue(47).weight, 1e-9)
        assertEquals(113.0 * 113.0, byId.getValue(87).weight, 1e-9)
        assertEquals(23, policy(0.5).selectJumpCandidate(7, false)!!.beat.id)
        assertEquals(47, policy(0.85).selectJumpCandidate(7, false)!!.beat.id)
        assertEquals(87, policy(0.99).selectJumpCandidate(7, false)!!.beat.id)

        val chorusSections = listOf(section("chorus", 0.0, 15.0), section("chorus", 20.0, 35.0))
        val chorusBeats = withCandidates(standardBeats(200), 7, listOf(23, 47))
        val chorusById = PlaybackPolicy(chorusBeats, rawSections = chorusSections)
            .jumpCandidateWeights(7, false).associateBy { it.beat.id }
        assertEquals(20.0, chorusById.getValue(23).sectionFactor, 0.0)
        assertEquals(5.0, chorusById.getValue(47).sectionFactor, 0.0)
        assertEquals(
            23,
            PlaybackPolicy(chorusBeats, rawSections = chorusSections, random = ScriptedRandom(0.55))
                .selectJumpCandidate(7, false)!!.beat.id,
        )
        assertEquals(
            47,
            PlaybackPolicy(chorusBeats, rawSections = chorusSections, random = ScriptedRandom(0.9))
                .selectJumpCandidate(7, false)!!.beat.id,
        )

        val normalized = listOf(section("Verse 1", 0.0, 15.0), section("verse2", 20.0, 35.0))
        val normalizedById = PlaybackPolicy(beats, rawSections = normalized)
            .jumpCandidateWeights(7, false).associateBy { it.beat.id }
        assertEquals(5.0, normalizedById.getValue(47).sectionFactor, 0.0)
        assertEquals(
            47,
            PlaybackPolicy(beats, rawSections = normalized, random = ScriptedRandom(0.9))
                .selectJumpCandidate(7, false)!!.beat.id,
        )

        val distinct = listOf(section("chorus", 0.0, 15.0), section("pre-chorus", 20.0, 35.0))
        val distinctById = PlaybackPolicy(beats, rawSections = distinct)
            .jumpCandidateWeights(7, false).associateBy { it.beat.id }
        assertEquals(1.0, distinctById.getValue(47).sectionFactor, 0.0)
        assertEquals(
            23,
            PlaybackPolicy(beats, rawSections = distinct, random = ScriptedRandom(0.9))
                .selectJumpCandidate(7, false)!!.beat.id,
        )

        val outside = withCandidates(standardBeats(200), 7, listOf(30, 60))
        val outsidePolicy = PlaybackPolicy(
            outside,
            rawSections = listOf(section("verse", 10.0, 20.0)),
            random = ScriptedRandom(0.5),
        )
        assertEquals(listOf(1.0, 1.0), outsidePolicy.jumpCandidateWeights(7, false).map { it.sectionFactor })
        assertEquals(30, outsidePolicy.selectJumpCandidate(7, false)!!.beat.id)

        for (absent in listOf(null, emptyList(), listOf(section("bad", 5.0, 5.0)))) {
            val p = PlaybackPolicy(
                withCandidates(standardBeats(96), 20, listOf(40)),
                rawSections = absent,
                random = ScriptedRandom(0.0),
            )
            assertTrue(p.sections.isEmpty())
            assertEquals(1.0, p.jumpCandidateWeights(20, false).single().sectionFactor, 0.0)
        }

        val deltaBeats = withCandidates(standardBeats(200), 20, listOf(45, 49))
        val deltaPolicy = PlaybackPolicy(
            deltaBeats,
            rawSections = listOf(section("verse", 0.0, 25.0), section("chorus", 25.0, 40.0)),
            timelineOffsetSec = 1.0,
            random = ScriptedRandom(0.7),
        )
        assertEquals(0, deltaPolicy.beatSectionIndex[45])
        assertEquals(1, deltaPolicy.beatSectionIndex[49])
        val deltaById = deltaPolicy.jumpCandidateWeights(20, false).associateBy { it.beat.id }
        assertEquals(20.0, deltaById.getValue(45).sectionFactor, 0.0)
        assertEquals(1.0, deltaById.getValue(49).sectionFactor, 0.0)
        assertEquals(45, deltaPolicy.selectJumpCandidate(20, false)!!.beat.id)
    }

    @Test
    fun seededRandomReproducesDeterministicSelection() {
        val beats = withCandidates(standardBeats(100), 8, listOf(20, 40, 60))
        val weights = PlaybackPolicy(beats).jumpCandidateWeights(8, false)
        assertEquals(listOf(20, 40, 60), weights.map { it.beat.id })
        assertEquals(listOf(6400.0, 3600.0, 1600.0), weights.map { it.weight })

        fun run(seed: Int): List<Int> =
            List(10) {
                PlaybackPolicy(beats, random = Random(seed))
                    .selectJumpCandidate(8, false)!!.beat.id
            }
        assertEquals(run(42), run(42))
        val result = run(42)
        assertEquals(10, result.size)
        assertTrue(result.all { it in listOf(20, 40, 60) })
    }

    // ---- Effective crossfade ------------------------------------------------

    @Test
    fun effectiveCrossfadeShortensForJumpOpportunityAndAlignsToLyrics() {
        val baseBeats = standardBeats(100)

        // No jump opportunity, lyrics at 39/40 => jump boundary 80; earliest
        // aligned beat in [80,96] is 80 => effective 20.
        val noOppLyrics = PlaybackPolicy(
            baseBeats,
            lyrics = listOf(line(39.0), line(40.0)),
            random = ScriptedRandom(),
        )
        assertEquals(20, noOppLyrics.effectiveCrossfadeBeats)
        assertEquals(80, noOppLyrics.findEarliestLyricAlignedBeat(80, 96))

        // No lyrics: current web fallback is one bar (minCrossfade = 4).
        assertEquals(4, PlaybackPolicy(baseBeats).effectiveCrossfadeBeats)

        // Lyrics exist but no boundary in the suffix => one-bar fallback.
        val noAligned = PlaybackPolicy(baseBeats, lyrics = listOf(line(1.0), line(2.0)))
        assertEquals(4, noAligned.effectiveCrossfadeBeats)

        // Opportunity at beat 90 -> jump boundary 91; aligned line at beat 91
        // yields effective 9.
        val oppBeats = withCandidates(standardBeats(100), 90, listOf(20))
        val aligned = PlaybackPolicy(
            oppBeats,
            lyrics = listOf(line(45.6), line(45.7)),
        )
        assertEquals(9, aligned.effectiveCrossfadeBeats)
        assertEquals(91, aligned.findEarliestLyricAlignedBeat(90, 96))

        // Structural scan ignores close (< shortest) and later candidates.
        assertEquals(
            4,
            PlaybackPolicy(withCandidates(standardBeats(100), 90, listOf(85))).effectiveCrossfadeBeats,
        )
        assertEquals(
            4,
            PlaybackPolicy(withCandidates(standardBeats(100), 90, listOf(98))).effectiveCrossfadeBeats,
        )

        // Zone level 0 prevents shortening via zone attempts (lyric alignment
        // is absent so the fallback is still one bar).
        val zoneZero = PlaybackPolicy(
            withCandidates(standardBeats(100), 90, listOf(20)),
            settings = PlaybackSettings.DEFAULT.copy(jumpBackZoneLevel = 0.0),
        )
        assertEquals(4, zoneZero.effectiveCrossfadeBeats)

        // With shortest 1 bar, beat 90 -> 85 is a valid opportunity; lyric at
        // 45.5 aligns beat 91, giving effective 9.
        val shortPolicy = PlaybackPolicy(
            withCandidates(standardBeats(100), 90, listOf(85)),
            settings = PlaybackSettings.DEFAULT.copy(shortestJumpBars = 1.0),
            lyrics = listOf(line(45.6), line(45.7)),
        )
        assertEquals(9, shortPolicy.effectiveCrossfadeBeats)

        // Live settings update recomputes; without lyrics the fallback stays 4.
        val live = PlaybackPolicy(baseBeats)
        assertEquals(4, live.effectiveCrossfadeBeats)
        live.setPlaybackSettings(PlaybackSettings.DEFAULT.copy(crossfadeBars = 1.0))
        assertEquals(4, live.effectiveCrossfadeBeats)
        live.setPlaybackSettings(PlaybackSettings.DEFAULT.copy(crossfadeBars = 2.0))
        assertEquals(4, live.effectiveCrossfadeBeats)
    }

    @Test
    fun earliestLyricAlignedBeatChoosesEarlierOnHalfwayTieAndNearestPerLine() {
        val beats = standardBeats(20, 0.5)
        val tiePolicy = PlaybackPolicy(beats, lyrics = listOf(line(5.25), line(9.0)))
        // 5.25 lies exactly halfway between beats 10 (5.0) and 11 (5.5): earlier wins.
        assertEquals(10, tiePolicy.findEarliestLyricAlignedBeat(0, 19))
        // Line 9.0 still aligns beat 18 inside [15,19].
        assertEquals(18, tiePolicy.findEarliestLyricAlignedBeat(15, 19))
        assertNull(tiePolicy.findEarliestLyricAlignedBeat(5, 2))
        assertNull(tiePolicy.findEarliestLyricAlignedBeat(15, 16))

        val multi = PlaybackPolicy(beats, lyrics = listOf(line(8.0), line(5.0), line(6.0)))
        assertEquals(10, multi.findEarliestLyricAlignedBeat(0, 19))

        // Delta maps line times back to the trimmed timeline for nearest-beat lookup.
        val delta = PlaybackPolicy(
            beats,
            lyrics = listOf(line(5.987), line(9.987)),
            timelineOffsetSec = 0.987,
        )
        assertEquals(10, delta.findEarliestLyricAlignedBeat(0, 19))
    }

    @Test
    fun crossfadeExclusionAndZoneEarlierOnlyJumps() {
        // Aligned lyrics at beat 84 produce effective 16, excluding beats 84..99.
        val alignedBeats = withCandidates(standardBeats(100), 60, listOf(83, 84))
        val aligned = PlaybackPolicy(
            alignedBeats,
            lyrics = listOf(line(42.0), line(42.5)),
            random = ScriptedRandom(0.99),
        )
        assertEquals(16, aligned.effectiveCrossfadeBeats)
        assertEquals(listOf(83), aligned.validJumpCandidates(60, false))
        assertEquals(83, aligned.selectJumpCandidate(60, false)!!.beat.id)

        // Effective 9: 91..99 excluded; 85 and 90 remain.
        val nineBeats = withCandidates(standardBeats(100), 60, listOf(85, 90, 91))
        val nine = PlaybackPolicy(
            nineBeats,
            lyrics = listOf(line(0.0), line(45.5)),
            random = ScriptedRandom(0.99),
        )
        assertEquals(9, nine.effectiveCrossfadeBeats)
        assertEquals(listOf(85, 90), nine.validJumpCandidates(60, false))

        // Zone beat exposed by effective 9: zone is [68, 91), beat 90 targets earlier only.
        val exposedBeats = withCandidates(standardBeats(100), 90, listOf(20))
        val exposed = PlaybackPolicy(
            exposedBeats,
            lyrics = listOf(line(0.0), line(45.5)),
            random = ScriptedRandom(0.0),
        )
        assertEquals(9, exposed.effectiveCrossfadeBeats)
        assertTrue(exposed.isJumpBackZone(90))
        assertEquals(listOf(20), exposed.validJumpCandidates(90, inJumpBackZone = true))
        assertEquals(20, exposed.selectJumpCandidate(90, inJumpBackZone = true)!!.beat.id)
    }

    @Test
    fun zoneRejectsLaterHighWeightCandidateAndShortestDistanceRejectsClose() {
        val short = PlaybackPolicy(withCandidates(standardBeats(200), 10, listOf(17)))
        assertTrue(short.validJumpCandidates(10, false).isEmpty())
        val boundary = PlaybackPolicy(withCandidates(standardBeats(200), 10, listOf(18)))
        assertEquals(listOf(18), boundary.validJumpCandidates(10, false))

        val zonePolicy = PlaybackPolicy(
            withCandidates(standardBeats(100), 70, listOf(62, 78)),
            rawSections = listOf(section("verse", 34.0, 41.0)),
            random = ScriptedRandom(0.9),
        )
        assertEquals(listOf(62), zonePolicy.validJumpCandidates(70, true))
        assertEquals(62, zonePolicy.selectJumpCandidate(70, true)!!.beat.id)
    }

    @Test
    fun stretchCompletionsAndLiveSettingsUpdates() {
        val beats = standardBeats(100)
        val policy = PlaybackPolicy(beats)
        assertEquals(0, policy.currentStretchStartIndex)
        assertEquals(1, policy.completedStretchPlaysAt(8))
        policy.recordStretchCompletion(8, 16)
        assertEquals(16, policy.currentStretchStartIndex)
        policy.recordStretchCompletion(24, 0)
        assertEquals(1, policy.completedStretchPlaysAt(8))
        policy.recordStretchCompletion(8, 16)
        assertEquals(1, policy.completedStretchPlaysAt(24))

        policy.setPlaybackSettings(
            PlaybackSettings.DEFAULT.copy(
                shortestJumpBars = 4.0,
                jumpBackZoneBars = 16.0,
                escapeHotLoopAfterMinutes = 1.0,
            ),
        )
        assertEquals(16, policy.minJumpBeats)
        assertEquals(64, policy.jumpBackZoneBeats)
        assertEquals(4, policy.effectiveCrossfadeBeats) // no lyrics -> one-bar fallback
    }

    // ---- Hot loop ------------------------------------------------------------

    private fun concentrated(
        beatCount: Int,
        start: Int,
        width: Int,
        seconds: Double,
    ): List<AudibleSlice> {
        val count = maxOf(0, minOf(width, beatCount - start))
        if (count <= 0) return emptyList()
        val each = seconds / count
        return List(count) { AudibleSlice(start + it, each) }
    }

    private fun spread(beatCount: Int, seconds: Double): List<AudibleSlice> {
        val each = seconds / beatCount
        return List(beatCount) { AudibleSlice(it, each) }
    }

    private fun assertHot(
        expected: Boolean,
        slices: List<AudibleSlice>,
        beatCount: Int,
        window: Double,
    ) {
        assertEquals(
            "slices=$slices beatCount=$beatCount window=$window",
            expected,
            isHotLoopWindow(slices, beatCount, window),
        )
    }

    @Test
    fun hotLoopWindowCriterionMatchesWeb() {
        assertEquals(180.0, DEFAULT_HOT_LOOP_WINDOW_SECONDS, 0.0)
        assertEquals(0.25, HOT_LOOP_HALF_SPAN_FRACTION, 0.0)
        assertHot(false, concentrated(200, 0, 16, 179.0), 200, 180.0)
        assertHot(true, concentrated(200, 0, 16, 180.0), 200, 180.0)
        assertHot(false, spread(200, 180.0), 200, 180.0)
        assertHot(false, emptyList(), 200, 180.0)
        assertHot(false, emptyList(), 0, 180.0)
        assertHot(false, emptyList(), 200, 0.0)
        assertHot(false, emptyList(), 200, Double.NaN)
        assertHot(
            true,
            concentrated(200, 0, 16, 180.0) +
                AudibleSlice(-1, 100.0) +
                AudibleSlice(200, 100.0) +
                AudibleSlice(0, Double.NaN),
            200,
            180.0,
        )
        // Minimal half-span width 50/200 == 0.25 is not narrower; 49/200 is.
        assertHot(false, concentrated(200, 0, 100, 200.0), 200, 180.0)
        assertHot(true, concentrated(200, 0, 98, 196.0), 200, 180.0)
    }

    @Test
    fun hotLoopTrackerFollowsFifoWindowChangesAndReset() {
        val tracker = HotLoopTracker(200, 180.0)
        for (slice in concentrated(200, 0, 16, 180.0)) tracker.record(slice.beatIndex, slice.seconds)
        tracker.refresh()
        assertTrue(tracker.isHot)

        for (slice in spread(200, 180.0)) tracker.record(slice.beatIndex, slice.seconds)
        tracker.refresh()
        assertFalse(tracker.isHot)

        val t60 = HotLoopTracker(200, 60.0)
        for (slice in concentrated(200, 0, 16, 59.0)) t60.record(slice.beatIndex, slice.seconds)
        t60.refresh()
        assertFalse(t60.isHot)
        t60.record(0, 1.0)
        t60.refresh()
        assertTrue(t60.isHot)

        val shorten = HotLoopTracker(200, 180.0)
        for (slice in spread(200, 60.0)) shorten.record(slice.beatIndex, slice.seconds)
        for (slice in concentrated(200, 0, 16, 60.0)) shorten.record(slice.beatIndex, slice.seconds)
        shorten.refresh()
        assertFalse(shorten.isHot)
        shorten.setWindowSeconds(60.0)
        assertTrue(shorten.isHot)

        val partial = HotLoopTracker(200, 60.0)
        partial.record(0, 40.0)
        partial.record(100, 40.0)
        partial.refresh()
        assertTrue(partial.isHot)

        val longer = HotLoopTracker(200, 60.0)
        for (slice in concentrated(200, 0, 16, 60.0)) longer.record(slice.beatIndex, slice.seconds)
        longer.refresh()
        assertTrue(longer.isHot)
        longer.setWindowSeconds(120.0)
        assertFalse(longer.isHot)
        for (slice in concentrated(200, 0, 16, 60.0)) longer.record(slice.beatIndex, slice.seconds)
        longer.refresh()
        assertTrue(longer.isHot)

        longer.reset()
        assertFalse(longer.isHot)
        longer.setWindowSeconds(-1.0)
        longer.setWindowSeconds(Double.NaN)
        longer.record(-1, 10.0)
        longer.record(200, 10.0)
        longer.record(0, 0.0)
        longer.record(0, Double.NaN)
        longer.refresh()
        assertFalse(longer.isHot)
    }

    @Test
    fun hotLoopAudibleRecorderRefreshesAtOneSecondCadence() {
        val tracker = HotLoopTracker(200, 0.5)
        val recorder = HotLoopAudibleRecorder(tracker)
        // 0.9 s across 16 concentrated beats already exceeds the 0.5 s window,
        // but the one-second refresh cadence has not fired yet.
        for (slice in concentrated(200, 0, 16, 0.9)) recorder.record(slice.beatIndex, slice.seconds)
        assertFalse(recorder.isHot)
        // 0.95 s total still does not refresh.
        recorder.record(0, 0.05)
        assertFalse(recorder.isHot)
        // Crossing 1.0 s refreshes and detects the concentrated window.
        recorder.record(0, 0.05)
        assertTrue(recorder.isHot)

        recorder.reset()
        assertFalse(recorder.isHot)

        // Window change delegates and refreshes immediately.
        for (slice in concentrated(200, 0, 16, 1.0)) recorder.record(slice.beatIndex, slice.seconds)
        assertTrue(recorder.isHot)
        recorder.setWindowSeconds(2.0)
        assertFalse(recorder.isHot)

        // Invalid slices do not advance the refresh accumulator.
        recorder.record(-1, 5.0)
        recorder.record(200, 5.0)
        recorder.record(0, Double.NaN)
        recorder.record(0, 0.0)
        recorder.refresh()
        assertFalse(recorder.isHot)
    }

    @Test
    fun playbackStateHelpersReflectStatus() {
        val playing = PlaybackState(status = PlaybackStatus.PLAYING)
        assertTrue(playing.isPlaying)
        assertFalse(playing.isLoading)
        val loading = PlaybackState(status = PlaybackStatus.LOADING)
        assertTrue(loading.isLoading)
        assertFalse(loading.isPlaying)
        assertNull(loading.song)
        assertNull(loading.currentBeat)
        assertNull(loading.error)
    }
}
