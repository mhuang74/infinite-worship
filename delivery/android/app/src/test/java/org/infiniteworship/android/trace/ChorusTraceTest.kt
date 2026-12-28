package org.infiniteworship.android.trace

import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.policy.parseLrc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM acceptance coverage for issue #87: chorus-only section selection,
 * timestamp windows, dedupe, Unicode tokenization, fallback chain, and
 * source labels. No Android framework imports.
 */
class ChorusTraceTest {

    private fun section(label: String, start: Double, end: Double): SongSection =
        SongSection(label = label, start = start, end = end)

    private fun line(time: Double, text: String): LyricLine =
        LyricLine(time = time, text = text)

    private fun charsText(trace: ChorusTrace): String =
        trace.chars.joinToString("") { String(Character.toChars(it)) }

    @Test
    fun selectsOnlyChorusSectionsInArrayOrder() {
        val sections = listOf(
            section("verse 1", 0.0, 10.0),
            section("Chorus", 10.0, 20.0),
            section("bridge", 20.0, 30.0),
            section("Chorus 1", 50.0, 60.0),
            section("chorus (2)", 30.0, 40.0),
        )
        val lyrics = listOf(
            line(1.0, "verse words"),
            line(10.5, "first chorus"),
            line(15.0, "second line"),
            line(30.5, "later chorus"),
            line(50.5, "array order chorus"),
        )

        val trace = ChorusTraceResolver.resolve("Title", sections, lyrics)

        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals(
            "first chorus\nsecond line\nlater chorus\narray order chorus",
            trace.text,
        )
        assertEquals(
            "firstchorussecondlinelaterchorusarrayorderchorus",
            charsText(trace),
        )
    }

    @Test
    fun excludesPreChorusRefrainHookAndNonEnglishLabels() {
        val sections = listOf(
            section("Pre-Chorus", 0.0, 10.0),
            section("prechorus", 10.0, 20.0),
            section("refrain", 20.0, 30.0),
            section("hook", 30.0, 40.0),
            section("副歌", 40.0, 50.0),
            section("Chorus", 60.0, 70.0),
        )
        val lyrics = listOf(
            line(1.0, "pre chorus"),
            line(11.0, "prechorus words"),
            line(21.0, "refrain words"),
            line(31.0, "hook words"),
            line(41.0, "non english"),
            line(61.0, "real chorus"),
        )

        val trace = ChorusTraceResolver.resolve("Refrain Song", sections, lyrics)

        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals("real chorus", trace.text)

        val noChorus = ChorusTraceResolver.resolve(
            "Refrain Song",
            sections.filter { it.label != "Chorus" },
            lyrics.dropLast(1),
        )
        assertEquals(ChorusTraceSource.TITLE, noChorus.source)
        assertEquals("Refrain Song", noChorus.text)
    }

    @Test
    fun usesLeadingToleranceAndExclusiveEndBoundaries() {
        val sections = listOf(
            section("chorus", 10.0, 20.0),
            section("Chorus 2", 0.2, 5.0),
        )
        val lyrics = listOf(
            line(9.4, "excluded at -0.6"),
            line(9.6, "included at -0.4"),
            line(10.4, "included at start"),
            line(19.999, "included before end"),
            line(20.0, "excluded at end"),
            line(0.0, "included from zero"),
            line(4.9, "included near end"),
        )

        val trace = ChorusTraceResolver.resolve("Title", sections, lyrics)

        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals(
            "included from zero\nincluded near end\nincluded at -0.4\nincluded at start\nincluded before end",
            trace.text,
        )

        val startOffset = ChorusTraceResolver.resolve(
            "Title",
            listOf(section("chorus", 5.0, 10.0)),
            listOf(line(4.4, "included at -0.6?")),
        )
        assertEquals(ChorusTraceSource.TITLE, startOffset.source)

        val leadingAt04 = ChorusTraceResolver.resolve(
            "Title",
            listOf(section("chorus", 5.0, 10.0)),
            listOf(line(4.6, "included at -0.4")),
        )
        assertEquals("included at -0.4", leadingAt04.text)

        val leadingAt06 = ChorusTraceResolver.resolve(
            "Title",
            listOf(section("chorus", 5.0, 10.0)),
            listOf(line(4.4, "excluded at -0.6")),
        )
        assertEquals(ChorusTraceSource.TITLE, leadingAt06.source)
        assertEquals("Title", leadingAt06.text)
    }

    @Test
    fun skipsGapPlaceholdersAndPunctuationOnlyLines() {
        val sections = listOf(section("Chorus", 10.0, 20.0))
        val lyrics = listOf(
            line(10.0, ""),
            line(11.0, "   "),
            line(12.0, "!!! ..."),
            line(13.0, "  real line  "),
        )

        val trace = ChorusTraceResolver.resolve("Title", sections, lyrics)

        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals("  real line  ", trace.text)
        assertTrue(trace.tokens.any { it.kind == ChorusTraceTokenKind.SPACE })
        assertTrue(trace.chars.isNotEmpty())
    }

    @Test
    fun deduplicatesIdenticalChorusesButKeepsDistinctChorus2() {
        val sections = listOf(
            section("Chorus", 10.0, 20.0),
            section("Chorus", 30.0, 40.0),
            section("Chorus 2", 50.0, 60.0),
            section("chorus (2)", 70.0, 80.0),
        )
        val lyrics = listOf(
            line(10.0, "First Chorus!"),
            line(15.0, "Same, line..."),
            line(30.0, "first chorus"),
            line(35.0, "same line"),
            line(50.0, "A different chorus"),
            line(70.0, "a-different chorus"),
        )

        val trace = ChorusTraceResolver.resolve("Title", sections, lyrics)

        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals("First Chorus!\nSame, line...\nA different chorus", trace.text)

        val distinctSecond = ChorusTraceResolver.resolve(
            "Title",
            listOf(
                section("Chorus", 10.0, 20.0),
                section("Chorus 2", 30.0, 40.0),
            ),
            listOf(
                line(10.0, "Praise the Lord"),
                line(30.0, "Lift Him higher"),
            ),
        )
        assertEquals("Praise the Lord\nLift Him higher", distinctSecond.text)
    }

    @Test
    fun fallsBackTitleThenLyricThenWorship() {
        val titleFallback = ChorusTraceResolver.resolve(
            "齊來讚美",
            listOf(section("verse", 0.0, 10.0)),
            listOf(line(1.0, "lyric words")),
        )
        assertEquals(ChorusTraceSource.TITLE, titleFallback.source)
        assertEquals("齊來讚美", titleFallback.text)
        assertEquals(4, titleFallback.chars.size)

        val lyricFallback = ChorusTraceResolver.resolve(
            "!!!",
            listOf(section("Chorus", 0.0, 10.0), section("refrain", 10.0, 20.0)),
            listOf(
                line(30.0, "later line"),
                line(25.0, "..."),
                line(20.0, "earliest traceable"),
                line(40.0, "last line"),
            ),
        )
        assertEquals(ChorusTraceSource.LYRIC_LINE, lyricFallback.source)
        assertEquals("earliest traceable", lyricFallback.text)

        val worshipFallback = ChorusTraceResolver.resolve(
            "   ",
            null,
            listOf(line(1.0, ""), line(2.0, "!!!"), line(3.0, "——")),
        )
        assertEquals(ChorusTraceSource.FALLBACK_WORSHIP, worshipFallback.source)
        assertEquals("Worship", worshipFallback.text)
        assertEquals(
            listOf('W'.code, 'o'.code, 'r'.code, 's'.code, 'h'.code, 'i'.code, 'p'.code),
            worshipFallback.chars,
        )
        assertEquals(7, worshipFallback.chars.size)
    }

    @Test
    fun refrainOnlyFallsBackToTitle() {
        val trace = ChorusTraceResolver.resolve(
            "Amazing Grace",
            listOf(section("Refrain", 0.0, 10.0), section("hook", 10.0, 20.0)),
            listOf(line(1.0, "refrain lyrics")),
        )
        assertEquals(ChorusTraceSource.TITLE, trace.source)
        assertEquals("Amazing Grace", trace.text)
        assertEquals(12, trace.chars.size)
    }

    @Test
    fun tokenizesCjkAsciiPunctuationSpacesAndAliases() {
        val text = "齊 a!\n\tB7 “x”—😀"
        val trace = ChorusTraceResolver.resolve(
            "Title",
            listOf(section("chorus", 0.0, 10.0)),
            listOf(line(0.0, text)),
        )
        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals(text, trace.text)
        assertEquals(
            listOf('齊'.code, 'a'.code, 'B'.code, '7'.code, 'x'.code),
            trace.chars,
        )
        assertEquals("齊aB7x", charsText(trace))

        val expectedKinds = listOf(
            ChorusTraceTokenKind.CHAR,
            ChorusTraceTokenKind.SPACE,
            ChorusTraceTokenKind.CHAR,
            ChorusTraceTokenKind.PUNCT,
            ChorusTraceTokenKind.SPACE,
            ChorusTraceTokenKind.SPACE,
            ChorusTraceTokenKind.CHAR,
            ChorusTraceTokenKind.CHAR,
            ChorusTraceTokenKind.SPACE,
            ChorusTraceTokenKind.PUNCT,
            ChorusTraceTokenKind.CHAR,
            ChorusTraceTokenKind.PUNCT,
            ChorusTraceTokenKind.PUNCT,
            ChorusTraceTokenKind.PUNCT,
        )
        assertEquals(expectedKinds, trace.tokens.map { it.kind })

        val charTokens = trace.tokens.filter { it.kind == ChorusTraceTokenKind.CHAR }
        assertEquals(trace.chars, charTokens.map { it.codePoint })
        assertEquals(listOf(0, 1, 2, 3, 4), charTokens.map { it.charIndex })
        assertTrue(trace.tokens.filter { it.kind != ChorusTraceTokenKind.CHAR }.all { it.charIndex == -1 })

        val spaces = trace.tokens.filter { it.kind == ChorusTraceTokenKind.SPACE }
        assertTrue(spaces.isNotEmpty())
        assertTrue(spaces.all { it.codePoint == ' '.code })

        val puncts = trace.tokens.filter { it.kind == ChorusTraceTokenKind.PUNCT }.map { it.codePoint }
        assertEquals(listOf('!'.code, '“'.code, '”'.code, '—'.code, 0x1F600), puncts)

        val aliases = ChorusTraceResolver.resolve(
            "Title",
            listOf(section("chorus", 0.0, 10.0)),
            listOf(line(0.0, "‘a’ “b” – c — d")),
        )
        assertEquals("‘a’ “b” – c — d", aliases.text)
        assertEquals(listOf('a'.code, 'b'.code, 'c'.code, 'd'.code), aliases.chars)
        assertEquals(
            listOf(
                ChorusTraceTokenKind.PUNCT,
                ChorusTraceTokenKind.CHAR,
                ChorusTraceTokenKind.PUNCT,
                ChorusTraceTokenKind.SPACE,
                ChorusTraceTokenKind.PUNCT,
                ChorusTraceTokenKind.CHAR,
                ChorusTraceTokenKind.PUNCT,
                ChorusTraceTokenKind.SPACE,
                ChorusTraceTokenKind.PUNCT,
                ChorusTraceTokenKind.SPACE,
                ChorusTraceTokenKind.CHAR,
                ChorusTraceTokenKind.SPACE,
                ChorusTraceTokenKind.PUNCT,
                ChorusTraceTokenKind.SPACE,
                ChorusTraceTokenKind.CHAR,
            ),
            aliases.tokens.map { it.kind },
        )
    }

    @Test
    fun worksWithParseLrcAndSeedStyleSections() {
        val lrc = parseLrc(
            """
            [00:29.72] verse line
            [00:56.17] 哈利路亞 我要唱
            [01:02.77] 哈利路亞 我要跳
            [01:24.25] 
            [02:11.57] 哈利路亞 我要唱
            [02:18.17] 哈利路亞 我要跳
            [02:37.97] distinct chorus
            """.trimIndent(),
        )
        assertNotNull(lrc)

        val sections = listOf(
            section("verse 1", 29.56, 56.29),
            section("chorus", 56.29, 105.19),
            section("verse 2", 105.19, 131.48),
            section("chorus", 131.48, 157.80),
            section("chorus", 157.80, 184.10),
        )

        val trace = ChorusTraceResolver.resolve("齊來讚美", sections, lrc)

        assertEquals(ChorusTraceSource.CHORUS_SECTIONS, trace.source)
        assertEquals(
            "哈利路亞 我要唱\n哈利路亞 我要跳\ndistinct chorus",
            trace.text,
        )
        assertEquals(28, trace.chars.size)
    }
}
