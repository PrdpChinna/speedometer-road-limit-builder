package com.prdpchinna.speedometer.roadlimit.builder.pipeline

/**
 * Tiny zero-dependency deterministic JSON serializer and strict recursive-descent parser used
 * for `/v1/manifest.json` and per-extract/release audit JSON files.
 */
object JsonCodec {

    fun stringify(value: Any?, pretty: Boolean = true): String {
        val sb = StringBuilder(256)
        writeValue(sb, value, if (pretty) 0 else -1)
        if (pretty) sb.append('\n')
        return sb.toString()
    }

    fun parse(json: String): Any? {
        val parser = Parser(json)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.isEof()) {
            throw IllegalArgumentException("Unexpected trailing JSON character at index ${parser.pos}")
        }
        return value
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(json: String): Map<String, Any?> {
        val parsed = parse(json)
        require(parsed is Map<*, *>) { "Expected JSON object at root" }
        return parsed as Map<String, Any?>
    }

    private fun writeValue(sb: StringBuilder, value: Any?, indent: Int) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long -> sb.append(value.toString())
            is Double -> {
                require(value.isFinite()) { "Non-finite Double in JSON: $value" }
                sb.append(value.toString())
            }
            is Float -> {
                require(value.isFinite()) { "Non-finite Float in JSON: $value" }
                sb.append(value.toString())
            }
            is String -> writeEscapedString(sb, value)
            is Map<*, *> -> writeObject(sb, value, indent)
            is Iterable<*> -> writeArray(sb, value, indent)
            else -> throw IllegalArgumentException("Unsupported JSON value type: ${value::class.java.name}")
        }
    }

    private fun writeObject(sb: StringBuilder, map: Map<*, *>, indent: Int) {
        if (map.isEmpty()) {
            sb.append("{}")
            return
        }
        sb.append('{')
        var first = true
        val childIndent = if (indent >= 0) indent + 2 else -1
        for ((k, v) in map) {
            require(k is String) { "JSON object keys must be strings" }
            if (!first) sb.append(',')
            first = false
            if (childIndent >= 0) {
                sb.append('\n')
                appendSpaces(sb, childIndent)
            }
            writeEscapedString(sb, k)
            sb.append(if (childIndent >= 0) ": " else ":")
            writeValue(sb, v, childIndent)
        }
        if (indent >= 0) {
            sb.append('\n')
            appendSpaces(sb, indent)
        }
        sb.append('}')
    }

    private fun writeArray(sb: StringBuilder, list: Iterable<*>, indent: Int) {
        val items = list.toList()
        if (items.isEmpty()) {
            sb.append("[]")
            return
        }
        sb.append('[')
        val childIndent = if (indent >= 0) indent + 2 else -1
        for (i in items.indices) {
            if (i > 0) sb.append(',')
            if (childIndent >= 0) {
                sb.append('\n')
                appendSpaces(sb, childIndent)
            }
            writeValue(sb, items[i], childIndent)
        }
        if (indent >= 0) {
            sb.append('\n')
            appendSpaces(sb, indent)
        }
        sb.append(']')
    }

    private fun writeEscapedString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private fun appendSpaces(sb: StringBuilder, count: Int) {
        repeat(count) { sb.append(' ') }
    }

    private class Parser(private val src: String) {
        var pos: Int = 0

        fun isEof(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (isEof()) throw IllegalArgumentException("Unexpected EOF in JSON")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected JSON char '${src[pos]}' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (!isEof() && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (isEof() || src[pos] != '"') {
                    throw IllegalArgumentException("Expected JSON object key string at $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (isEof() || src[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' after key '$key' at $pos")
                }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (isEof()) throw IllegalArgumentException("Unterminated JSON object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (!isEof() && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWhitespace()
                if (isEof()) throw IllegalArgumentException("Unterminated JSON array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape in JSON string")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Truncated \\u escape")
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc' at $pos")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun expectLiteral(literal: String, result: Any?): Any? {
            if (!src.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at $pos")
            }
            pos += literal.length
            return result
        }
    }
}
