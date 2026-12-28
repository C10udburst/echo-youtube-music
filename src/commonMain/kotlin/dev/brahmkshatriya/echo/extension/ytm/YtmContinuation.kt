package dev.brahmkshatriya.echo.extension.ytm

/**
 * Continuation-token plumbing for InnerTube requests.
 *
 * B1: continuation requests carry the token in the query as `ctoken=<token>&continuation=<token>&type=next`
 * (the carrier Metrolist and limusic use and verify live); [continuationQuery] centralises that so
 * browse/search/next continuations are all built the same way. Tokens that arrive already
 * percent-encoded are passed through the single query-encoding pass untouched.
 *
 * B9: a playlist continuation token encodes the position of the page it points at
 * (limusic #536, crates/innertube/src/ctoken.rs), so the page at any position can be asked for
 * directly instead of walking one token at a time. Only the exact known protobuf shape is
 * rewritten; anything else yields null and the caller walks pages as before.
 *
 * Token shape (verified on WEB_REMIX, 2026-10-24, page 1 of a 492-track playlist):
 * ```text
 * 80226972 { 2: "VL<id>", 3: "<params>", 35: "<id>" }
 *   params = percent-encoded base64url of { 15: "PT:<pt>", 18: { 1: 570 }, 30: 0 }
 *   pt     = unpadded base64url of { 1: 103, 4: "07AAEEE4EA16ACC1" }
 * ```
 * `pt.1` is the position, counting rows YouTube doesn't hand back, and `pt.4` the anchor row.
 */
internal object YtmContinuation {
    private const val OUTER: Long = 80226972L

    /** `&ctoken=…&continuation=…&type=next` query suffix for a continuation request. */
    fun continuationQuery(token: String): String = buildString {
        append("&ctoken=")
        append(encodeQueryComponent(token))
        append("&continuation=")
        append(encodeQueryComponent(token))
        append("&type=next")
    }

    /** Where the page behind [token] starts, or null when the token is not the known shape. */
    fun position(token: String): Long? {
        val p = parts(token) ?: return null
        return parseFields(p.pt)?.firstOrNull { it.number == 1L && it.value is PbValue.Varint }
            ?.let { (it.value as PbValue.Varint).value }
    }

    /** [token] pointed at [position] instead, every other field kept as YouTube wrote it. */
    fun at(token: String, position: Long): String? {
        val p = parts(token) ?: return null
        // The anchor (pt.4) names the row the old position followed, so it goes: YouTube takes
        // the position on its own.
        val ptBytes = encodeFields(listOf(PbField(1L, PbValue.Varint(position))))
        val ptStr = "PT:" + base64UrlEncode(ptBytes, padded = false)
        val paramsFields = parseFields(p.params)?.map { field ->
            if (field.number == 15L) PbField(15L, PbValue.Bytes(ptStr.encodeToByteArray())) else field
        } ?: return null
        val params = wrap(encodeFields(paramsFields))
        val innerFields = parseFields(p.outer)?.map { field ->
            if (field.number == 3L) PbField(3L, PbValue.Bytes(params.encodeToByteArray())) else field
        } ?: return null
        return wrap(encodeFields(listOf(PbField(OUTER, PbValue.Bytes(encodeFields(innerFields))))))
    }

    // --- protobuf (varint + length-delimited only, which is all these tokens hold) ---

    private class Parts(val outer: ByteArray, val params: ByteArray, val pt: ByteArray)

    private fun parts(token: String): Parts? {
        val root = unwrap(token) ?: return null
        val top = parseFields(root) ?: return null
        if (top.size != 1 || top[0].number != OUTER) return null
        val outerBytes = (top[0].value as? PbValue.Bytes)?.value ?: return null
        val inner = parseFields(outerBytes) ?: return null
        if (!inner.all { it.number == 2L || it.number == 3L || it.number == 35L }) return null
        val paramsStr = stringField(inner, 3L) ?: return null
        val params = unwrap(paramsStr) ?: return null
        val p = parseFields(params) ?: return null
        if (!p.all { it.number == 15L || it.number == 18L || it.number == 30L }) return null
        val ptStr = stringField(p, 15L) ?: return null
        if (!ptStr.startsWith("PT:")) return null
        val pt = base64UrlDecode(ptStr.removePrefix("PT:")) ?: return null
        val f = parseFields(pt) ?: return null
        if (!f.all { it.number == 1L || it.number == 4L }) return null
        if (f.none { it.number == 1L && it.value is PbValue.Varint }) return null
        return Parts(outerBytes, params, pt)
    }

    private fun stringField(fields: List<PbField>, number: Long): String? {
        val bytes = (fields.firstOrNull { it.number == number }?.value as? PbValue.Bytes)?.value ?: return null
        return bytes.decodeToStringOrNull()
    }

    private fun varint(buf: ByteArray, cursor: IntArray): Long? {
        var n = 0L
        var shift = 0
        while (shift < 64) {
            val b = buf.getOrNull(cursor[0]) ?: return null
            cursor[0]++
            n = n or ((b.toLong() and 0x7F) shl shift)
            // Unsigned comparison: 0x80..0xFF arrive as negative Bytes.
            if (b.toInt() and 0xFF < 0x80) return n
            shift += 7
        }
        return null
    }

    internal fun parseFields(buf: ByteArray): List<PbField>? {
        val out = mutableListOf<PbField>()
        val cursor = intArrayOf(0)
        while (cursor[0] < buf.size) {
            val key = varint(buf, cursor) ?: return null
            when (key and 7L) {
                0L -> {
                    val v = varint(buf, cursor) ?: return null
                    out += PbField(key shr 3, PbValue.Varint(v))
                }
                2L -> {
                    val lenV = varint(buf, cursor) ?: return null
                    if (lenV < 0 || lenV > Int.MAX_VALUE) return null
                    val len = lenV.toInt()
                    val end = cursor[0] + len
                    if (end > buf.size || end < cursor[0]) return null
                    out += PbField(key shr 3, PbValue.Bytes(buf.copyOfRange(cursor[0], end)))
                    cursor[0] = end
                }
                else -> return null
            }
        }
        return out
    }

    private fun putVarint(out: MutableList<Byte>, nIn: Long) {
        var n = nIn
        while (n >= 0x80) {
            out.add(((n and 0x7F) or 0x80).toByte())
            n = n ushr 7
        }
        out.add(n.toByte())
    }

    internal fun encodeFields(fields: List<PbField>): ByteArray {
        val out = mutableListOf<Byte>()
        for (field in fields) {
            when (val value = field.value) {
                is PbValue.Varint -> {
                    putVarint(out, field.number shl 3)
                    putVarint(out, value.value)
                }
                is PbValue.Bytes -> {
                    putVarint(out, (field.number shl 3) or 2L)
                    putVarint(out, value.value.size.toLong())
                    value.value.forEach { out.add(it) }
                }
            }
        }
        return out.toByteArray()
    }

    // --- codecs ---

    /** Percent-encoded base64url, padded — as YouTube writes the token layers. */
    private fun wrap(bytes: ByteArray): String = encodeQueryComponent(base64UrlEncode(bytes, padded = true))

    /** Percent-encoded (or not) base64url, padded or not — as YouTube hands tokens back. */
    private fun unwrap(s: String): ByteArray? {
        val decoded = urlDecode(s) ?: return null
        return base64UrlDecode(decoded.trimEnd('='))
    }

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun base64UrlEncode(bytes: ByteArray, padded: Boolean): String = buildString {
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            append(B64[b0 shr 2])
            append(B64[((b0 and 0x03) shl 4) or (b1 shr 4)])
            if (i + 1 < bytes.size) append(B64[((b1 and 0x0F) shl 2) or (b2 shr 6)])
            if (i + 2 < bytes.size) append(B64[b2 and 0x3F])
            i += 3
        }
        if (padded) {
            val remainder = bytes.size % 3
            if (remainder == 1) append("==") else if (remainder == 2) append("=")
        }
    }

    private fun base64UrlDecode(input: String): ByteArray? {
        var buffer = 0
        var bits = 0
        val out = mutableListOf<Byte>()
        for (c in input) {
            val idx = B64.indexOf(c)
            if (idx < 0) return null
            buffer = (buffer shl 6) or idx
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

}

internal sealed class PbValue {
    data class Varint(val value: Long) : PbValue()
    data class Bytes(val value: ByteArray) : PbValue()
}

internal data class PbField(val number: Long, val value: PbValue)

/** Percent-encode for InnerTube query params (unreserved set passes through). */
internal fun encodeQueryComponent(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val c = byte.toInt() and 0xFF
        if (c in 'A'.code..'Z'.code ||
            c in 'a'.code..'z'.code ||
            c in '0'.code..'9'.code ||
            c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
        ) {
            append(c.toChar())
        } else {
            append('%')
            append("0123456789ABCDEF"[c ushr 4])
            append("0123456789ABCDEF"[c and 0x0F])
        }
    }
}

/** Percent-decode (%XX only, no '+' handling — InnerTube tokens never use form encoding). */
internal fun urlDecode(value: String): String? {
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%') {
            if (i + 2 >= value.length) return null
            val hi = "0123456789ABCDEF".indexOf(value.uppercase()[i + 1])
            val lo = "0123456789ABCDEF".indexOf(value.uppercase()[i + 2])
            if (hi < 0 || lo < 0) return null
            bytes.add(((hi shl 4) or lo).toByte())
            i += 3
        } else {
            val encoded = c.toString()
            if (encoded.encodeToByteArray().size == 1) {
                bytes.add(c.code.toByte())
            } else {
                // Multi-byte char: append its UTF-8 bytes.
                for (b in c.toString().encodeToByteArray()) bytes.add(b)
            }
            i++
        }
    }
    return bytes.toByteArray().decodeToStringOrNull()
}

private fun ByteArray.decodeToStringOrNull(): String? = decodeToString()