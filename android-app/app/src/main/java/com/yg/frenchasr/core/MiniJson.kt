package com.yg.frenchasr.core

/**
 * 极简 JSON：解析 + 生成。刻意不依赖 org.json / kotlinx-serialization，
 * 这样同一份逻辑可以在 JVM 单元测试里直接跑（android.jar 的 org.json 是桩实现）。
 */
object MiniJson {

    fun parse(text: String): Any? {
        val p = P(text)
        val v = p.readValue()
        p.skipWs()
        return v
    }

    fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        return sb.toString()
    }

    fun stringify(v: Any?): String = when (v) {
        null -> "null"
        is String -> "\"" + escape(v) + "\""
        is Boolean -> v.toString()
        is Int, is Long -> v.toString()
        is Double -> if (v == Math.floor(v) && !v.isInfinite() && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()
        is Float -> stringify(v.toDouble())
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { stringify(it.key as? String ?: it.key.toString()) + ":" + stringify(it.value) }
        is List<*> -> v.joinToString(",", "[", "]") { stringify(it) }
        is Array<*> -> v.joinToString(",", "[", "]") { stringify(it) }
        else -> "\"" + escape(v.toString()) + "\""
    }

    /** 取 map 里的字符串值 */
    fun str(v: Any?): String? = when (v) {
        null -> null
        is String -> v
        is Double -> if (v == Math.floor(v)) v.toLong().toString() else v.toString()
        is Boolean -> v.toString()
        else -> null
    }

    /** 依次取 map 键，返回字符串 */
    fun path(root: Any?, vararg keys: String): String? {
        var cur: Any? = root
        for (k in keys) {
            cur = when (cur) {
                is Map<*, *> -> cur[k]
                is List<*> -> k.toIntOrNull()?.let { cur.getOrNull(it) }
                else -> null
            }
            if (cur == null) return null
        }
        return str(cur)
    }

    private class P(val s: String) {
        var i = 0
        fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun readValue(): Any? {
            skipWs()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> readNumber()
            }
        }

        fun expect(lit: String) {
            if (!s.startsWith(lit, i)) throw IllegalArgumentException("JSON 期望 $lit 于 $i")
            i += lit.length
        }

        fun readObject(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++ // {
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (i < s.length) {
                skipWs()
                val k = readString()
                skipWs()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("JSON 缺少 ':' 于 $i")
                i++
                m[k] = readValue()
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') { i++; break }
                if (i >= s.length) break
            }
            return m
        }

        fun readArray(): List<Any?> {
            val l = ArrayList<Any?>()
            i++ // [
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (i < s.length) {
                l.add(readValue())
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') { i++; break }
                if (i >= s.length) break
            }
            return l
        }

        fun readString(): String {
            if (i >= s.length || s[i] != '"') throw IllegalArgumentException("JSON 期望字符串于 $i")
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> { i++; return sb.toString() }
                    c == '\\' -> {
                        i++
                        if (i >= s.length) break
                        when (val e = s[i]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 < s.length) {
                                    sb.append(s.substring(i + 1, i + 5).toInt(16).toChar())
                                    i += 4
                                }
                            }
                            else -> sb.append(e)
                        }
                        i++
                    }
                    else -> { sb.append(c); i++ }
                }
            }
            throw IllegalArgumentException("JSON 字符串未闭合")
        }

        fun readNumber(): Double {
            val st = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '-' || s[i] == '+')) i++
            val t = s.substring(st, i)
            return t.toDoubleOrNull() ?: 0.0
        }
    }
}
