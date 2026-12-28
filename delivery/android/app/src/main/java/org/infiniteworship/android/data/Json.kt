package org.infiniteworship.android.data

/**
 * Minimal pure-Kotlin JSON reader (no Android/org.json dependency) so the
 * domain model and parsers stay JVM-testable (v3 §2: models and pure policy
 * classes contain no Android dependencies).
 *
 * Decodes to Kotlin values: `Map<String, Any?>` (insertion order), `List<Any?>`,
 * `String`, `Double`, `Boolean`, and `null`. Rejects malformed input with
 * [JsonException].
 */
object Json {

    class JsonException(message: String) : RuntimeException(message)

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) throw JsonException("Trailing characters at ${parser.pos}")
        return value
    }

    /** Parse a JSON object, or throw when the root is not an object. */
    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: throw JsonException("Expected JSON object")

    private class Parser(private val s: String) {
        var pos = 0

        fun atEnd(): Boolean = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw JsonException("Unexpected end of JSON")
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!s.startsWith(word, pos)) throw JsonException("Unexpected token at $pos")
            pos += word.length
            return value
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw JsonException("Expected string key at $pos")
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw JsonException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw JsonException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonException("Unterminated string")
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) throw JsonException("Unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonException("Bad unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw JsonException("Bad unicode escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonException("Bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): Double {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            if (start == pos) throw JsonException("Unexpected character at $start")
            return s.substring(start, pos).toDoubleOrNull()
                ?: throw JsonException("Invalid number at $start")
        }

        private fun peek(): Char? = if (pos < s.length) s[pos] else null

        private fun expect(c: Char) {
            if (peek() != c) throw JsonException("Expected '$c' at $pos")
            pos++
        }
    }

    // ---- Typed accessors used by parsers ----

    @Suppress("UNCHECKED_CAST")
    fun Any?.asObject(path: String): Map<String, Any?> =
        this as? Map<String, Any?> ?: throw JsonException("$path: expected object")

    fun Any?.asArray(path: String): List<Any?> =
        this as? List<Any?> ?: throw JsonException("$path: expected array")

    fun Any?.asString(path: String): String =
        this as? String ?: throw JsonException("$path: expected string")

    fun Any?.asNullableString(path: String): String? = when (this) {
        null -> null
        is String -> this
        else -> throw JsonException("$path: expected string or null")
    }

    fun Any?.asFiniteDouble(path: String): Double {
        val n = (this as? Number)?.toDouble() ?: throw JsonException("$path: expected number")
        if (!n.isFinite()) throw JsonException("$path: non-finite number")
        return n
    }

    fun Any?.asNullableFiniteDouble(path: String): Double? = when (this) {
        null -> null
        else -> asFiniteDouble(path)
    }

    /** Finite integral JSON number within [Int] range. */
    fun Any?.asFiniteInt(path: String): Int {
        val n = asFiniteDouble(path)
        if (n != Math.floor(n) || n < Int.MIN_VALUE || n > Int.MAX_VALUE) {
            throw JsonException("$path: expected integer")
        }
        return n.toInt()
    }

    fun Any?.asBoolean(path: String): Boolean =
        this as? Boolean ?: throw JsonException("$path: expected boolean")
}
