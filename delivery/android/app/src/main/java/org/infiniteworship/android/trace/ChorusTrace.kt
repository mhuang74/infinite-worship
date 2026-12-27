package org.infiniteworship.android.trace

import org.infiniteworship.android.model.LyricLine
import org.infiniteworship.android.model.SongSection
import org.infiniteworship.android.policy.sectionType
import org.infiniteworship.android.visual.LatinGlyphs
import java.util.Locale

/** Where a resolved Chorus Trace's text came from (UI selects the matching label). */
enum class ChorusTraceSource {
    CHORUS_SECTIONS,
    TITLE,
    LYRIC_LINE,
    FALLBACK_WORSHIP,
}

/** Kind of one Chorus Trace strip token: traceable char, space, or muted punctuation. */
enum class ChorusTraceTokenKind {
    SPACE,
    CHAR,
    PUNCT,
}

/**
 * One strip token. [codePoint] is the original Unicode code point, except
 * whitespace collapses to U+0020. [charIndex] indexes [ChorusTrace.chars] for
 * `CHAR` tokens and is -1 for separators.
 */
data class ChorusTraceToken(
    val kind: ChorusTraceTokenKind,
    val codePoint: Int,
    val charIndex: Int = -1,
) {
    val text: String get() = String(Character.toChars(codePoint))
}

/**
 * Resolved Chorus Trace: [text] preserves the source lines for the read-only
 * lyrics box, [tokens] preserves spaces/punctuation for the strip, and [chars]
 * is the ordered list of traceable Unicode code points.
 */
data class ChorusTrace(
    val source: ChorusTraceSource,
    val text: String,
    val tokens: List<ChorusTraceToken>,
    val chars: List<Int>,
)

/**
 * Pure-Kotlin Chorus Trace resolver (v3 §3). Uses only a Song title, Song
 * Sections, and parsed LRC lines: no Android APIs, backend, SOW access, audio
 * analysis, or repetition detection.
 */
object ChorusTraceResolver {

    private const val LEADING_TOLERANCE_SECONDS = 0.5
    private const val FALLBACK_WORSHIP_TEXT = "Worship"

    fun resolve(
        title: String,
        sections: List<SongSection>?,
        lyrics: List<LyricLine>?,
    ): ChorusTrace {
        val sortedLyrics = lyrics.orEmpty().sortedBy { it.time }
        val chorusText = collectChorusText(sections.orEmpty(), sortedLyrics)

        if (chorusText.isNotEmpty()) {
            val tokenized = tokenize(chorusText)
            if (tokenized.chars.isNotEmpty()) {
                return ChorusTrace(
                    source = ChorusTraceSource.CHORUS_SECTIONS,
                    text = chorusText,
                    tokens = tokenized.tokens,
                    chars = tokenized.chars,
                )
            }
        }

        val titleTokenized = tokenize(title)
        if (titleTokenized.chars.isNotEmpty()) {
            return ChorusTrace(
                source = ChorusTraceSource.TITLE,
                text = title,
                tokens = titleTokenized.tokens,
                chars = titleTokenized.chars,
            )
        }

        for (line in sortedLyrics) {
            val tokenized = tokenize(line.text)
            if (tokenized.chars.isNotEmpty()) {
                return ChorusTrace(
                    source = ChorusTraceSource.LYRIC_LINE,
                    text = line.text,
                    tokens = tokenized.tokens,
                    chars = tokenized.chars,
                )
            }
        }

        val fallback = tokenize(FALLBACK_WORSHIP_TEXT)
        return ChorusTrace(
            source = ChorusTraceSource.FALLBACK_WORSHIP,
            text = FALLBACK_WORSHIP_TEXT,
            tokens = fallback.tokens,
            chars = fallback.chars,
        )
    }

    private data class Occurrence(
        val sectionStart: Double,
        val sectionIndex: Int,
        val lines: List<LyricLine>,
    )

    private fun collectChorusText(
        sections: List<SongSection>,
        sortedLyrics: List<LyricLine>,
    ): String {
        val seen = HashSet<List<String>>()
        val kept = ArrayList<Occurrence>()
        for ((index, section) in sections.withIndex()) {
            if (sectionType(section.label) != "chorus") continue
            val lowerBound = maxOf(0.0, section.start - LEADING_TOLERANCE_SECONDS)
            val selected = ArrayList<LyricLine>()
            for (line in sortedLyrics) {
                if (line.time < lowerBound || line.time >= section.end) continue
                if (line.text.isBlank()) continue
                if (normalizeLine(line.text).isEmpty()) continue
                selected.add(line)
            }
            if (selected.isEmpty()) continue
            val key = selected.map { normalizeLine(it.text) }
            if (seen.add(key)) {
                kept.add(Occurrence(section.start, index, selected))
            }
        }
        kept.sortWith(compareBy<Occurrence> { it.sectionStart }.thenBy { it.sectionIndex })
        return kept.joinToString("\n") { occurrence ->
            occurrence.lines.joinToString("\n") { it.text }
        }
    }

    /** Remove whitespace/punctuation/symbols and lowercase for occurrence dedupe. */
    private fun normalizeLine(text: String): String {
        val folded = StringBuilder(text.length)
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            if (Character.isLetterOrDigit(codePoint)) {
                folded.appendCodePoint(codePoint)
            }
            offset += Character.charCount(codePoint)
        }
        return folded.toString().lowercase(Locale.ROOT)
    }

    private data class Tokenized(
        val tokens: List<ChorusTraceToken>,
        val chars: List<Int>,
    )

    private fun tokenize(text: String): Tokenized {
        val tokens = ArrayList<ChorusTraceToken>()
        val chars = ArrayList<Int>()
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            offset += Character.charCount(codePoint)
            when {
                isWhitespace(codePoint) -> {
                    tokens.add(ChorusTraceToken(ChorusTraceTokenKind.SPACE, ' '.code))
                }
                isCjk(codePoint) -> {
                    val index = chars.size
                    chars.add(codePoint)
                    tokens.add(ChorusTraceToken(ChorusTraceTokenKind.CHAR, codePoint, index))
                }
                isTraceableLatin(codePoint) -> {
                    val index = chars.size
                    chars.add(codePoint)
                    tokens.add(ChorusTraceToken(ChorusTraceTokenKind.CHAR, codePoint, index))
                }
                else -> {
                    tokens.add(ChorusTraceToken(ChorusTraceTokenKind.PUNCT, codePoint))
                }
            }
        }
        return Tokenized(tokens, chars)
    }

    private fun isWhitespace(codePoint: Int): Boolean =
        Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)

    private fun isCjk(codePoint: Int): Boolean =
        codePoint in 0x3400..0x4DBF ||
            codePoint in 0x4E00..0x9FFF ||
            codePoint in 0xF900..0xFAFF

    private fun isTraceableLatin(codePoint: Int): Boolean {
        val isAsciiLetterOrDigit = codePoint in 'A'.code..'Z'.code ||
            codePoint in 'a'.code..'z'.code ||
            codePoint in '0'.code..'9'.code
        if (!isAsciiLetterOrDigit) return false
        val raw = codePoint.toChar()
        val alias = LatinGlyphs.CHAR_ALIASES[raw] ?: raw
        val upper = alias.uppercase(Locale.ROOT)
        return upper.length == 1 && LatinGlyphs.glyph(upper[0]) != null
    }
}
