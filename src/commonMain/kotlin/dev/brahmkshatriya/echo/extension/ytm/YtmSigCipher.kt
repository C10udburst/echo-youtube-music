package dev.brahmkshatriya.echo.extension.ytm

import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter

internal enum class SigOp {
    Reverse,
    Splice,
    Swap,
}

internal data class SigStep(
    val op: SigOp,
    val arg: Int = 0,
)

internal data class YtmPlayerCipher(
    val jsUrl: String,
    val signatureTimestamp: Int,
    val steps: List<SigStep>,
)

private val stsRegex = Regex("""signatureTimestamp:(\d+)""")
private val doubleQuotedTableRegex = Regex("""([a-zA-Z0-9_$]+)\s*=\s*"((?:[^"\\]|\\.)+)"\.split\("([^"]+)"\)""")
private val singleQuotedTableRegex = Regex("""([a-zA-Z0-9_$]+)\s*=\s*'((?:[^'\\]|\\.)+)'\.split\('([^']+)'\)""")
private val helperObjectRegex = Regex("""var\s+([a-zA-Z0-9_$]+)\s*=\s*\{(.*?)\}\s*;""", RegexOption.DOT_MATCHES_ALL)
private val helperMethodRegex = Regex("""([a-zA-Z0-9_$]+)\s*:\s*function\([^)]*\)\s*\{([^}]+)\}""")
private val classicDecipherFnRegex = Regex(
    """function\(([a-zA-Z0-9_$]+)\)\s*\{\s*\1=\1\.split\(""\);((?:[a-zA-Z0-9_$]+\.[a-zA-Z0-9_$]+\(\1,\d+\);)+)return\s+\1\.join\(""\)""",
)
private val classicCallRegex = Regex("""([a-zA-Z0-9_$]+)\.([a-zA-Z0-9_$]+)\([^,]+,(\d+)\)""")

internal fun extractSignatureTimestamp(js: String): Int? =
    stsRegex.find(js)?.groupValues?.get(1)?.toIntOrNull()

/**
 * Extracts `signatureTimestamp` and the 3-operation (`reverse` / `splice` / `swap`) signature
 * decipher pipeline from YouTube's `base.js`. Supports both modern string-table + XOR-indexed
 * players (2026/2027 `player_es6`) and classic direct-property players.
 */
internal fun parsePlayerCipher(jsUrl: String, js: String): YtmPlayerCipher? {
    val sts = extractSignatureTimestamp(js) ?: return null
    val steps = parseTableXorCipherSteps(js) ?: parseClassicCipherSteps(js) ?: return null
    if (steps.isEmpty()) return null
    return YtmPlayerCipher(
        jsUrl = jsUrl,
        signatureTimestamp = sts,
        steps = steps,
    )
}

private fun parseTableXorCipherSteps(js: String): List<SigStep>? {
    val head = js.substring(0, minOf(js.length, 100_000))
    val tblMatch = doubleQuotedTableRegex.find(head) ?: singleQuotedTableRegex.find(head) ?: return null
    val tblName = tblMatch.groupValues[1]
    val raw = tblMatch.groupValues[2]
    val sep = tblMatch.groupValues[3]
    val tbl = raw.split(sep)
    val splitIdx = tbl.indexOf("split")
    val joinIdx = tbl.indexOf("join")
    val revIdx = tbl.indexOf("reverse")
    val spliceIdx = tbl.indexOf("splice")
    if (splitIdx < 0 || joinIdx < 0 || revIdx < 0 || spliceIdx < 0) return null

    val revRef = "$tblName[$revIdx]"
    val spliceRef = "$tblName[$spliceIdx]"
    val helper = findHelperObject(js, revRef, spliceRef) ?: return null
    val helperName = helper.first
    val opsMap = helper.second

    val escTbl = Regex.escape(tblName)
    val escHelper = Regex.escape(helperName)
    val seqRegex = Regex(
        """([a-zA-Z0-9_$]+)=[a-zA-Z0-9_$]+\[$escTbl\[([^\]]+)\]\]\([^)]+\),""" +
            """((?:$escHelper(?:\.[a-zA-Z0-9_$]+|\[$escTbl\[[^\]]+\]\])\([^)]+\),)+)""" +
            """[a-zA-Z0-9_$]+=\1\[$escTbl\[([^\]]+)\]\]""",
        RegexOption.DOT_MATCHES_ALL,
    )
    val seqMatch = seqRegex.find(js) ?: return null
    val splitExpr = seqMatch.groupValues[2].trim()
    val callsText = seqMatch.groupValues[3]
    val joinExpr = seqMatch.groupValues[4].trim()

    val xorKey = solveXorKey(splitExpr, splitIdx)
    val resolvedJoin = evalIndexExpr(joinExpr, xorKey) ?: return null
    if (resolvedJoin != joinIdx) return null

    val callRegex = Regex(
        """$escHelper(?:\.([a-zA-Z0-9_$]+)|\[$escTbl\[([^\]]+)\]\])\([^,)]+(?:,\s*([^)]+))?\)""",
        RegexOption.DOT_MATCHES_ALL,
    )
    val steps = mutableListOf<SigStep>()
    for (call in callRegex.findAll(callsText)) {
        val methodName = call.groupValues[1].takeIf { it.isNotEmpty() }
            ?: run {
                val idx = evalIndexExpr(call.groupValues[2], xorKey) ?: return null
                tbl.getOrNull(idx) ?: return null
            }
        val op = opsMap[methodName] ?: return null
        val argExpr = call.groupValues[3].trim()
        val arg = if (op == SigOp.Reverse) {
            0
        } else {
            evalIndexExpr(argExpr, xorKey) ?: return null
        }
        steps += SigStep(op, arg)
    }
    return steps.takeIf { it.isNotEmpty() }
}

private fun findHelperObject(
    js: String,
    revRef: String,
    spliceRef: String,
): Pair<String, Map<String, SigOp>>? {
    var searchFrom = 0
    while (searchFrom < js.length) {
        val hit = js.indexOf(revRef, searchFrom)
        if (hit < 0) break
        searchFrom = hit + revRef.length
        val windowStart = (hit - 250).coerceAtLeast(0)
        val windowEnd = (hit + 350).coerceAtMost(js.length)
        val window = js.substring(windowStart, windowEnd)
        for (objMatch in helperObjectRegex.findAll(window)) {
            val body = objMatch.groupValues[2]
            if (revRef !in body && ".reverse(" !in body) continue
            if (spliceRef !in body && ".splice(" !in body) continue
            val ops = parseHelperMethods(body, revRef, spliceRef)
            if (ops.size >= 2) {
                return objMatch.groupValues[1] to ops
            }
        }
    }
    return null
}

private fun parseHelperMethods(
    body: String,
    revRef: String?,
    spliceRef: String?,
): Map<String, SigOp> {
    val ops = linkedMapOf<String, SigOp>()
    for (meth in helperMethodRegex.findAll(body)) {
        val name = meth.groupValues[1]
        val mBody = meth.groupValues[2]
        val op = when {
            (revRef != null && revRef in mBody) || ".reverse(" in mBody -> SigOp.Reverse
            (spliceRef != null && spliceRef in mBody) || ".splice(" in mBody -> SigOp.Splice
            "%" in mBody -> SigOp.Swap
            else -> null
        }
        if (op != null) ops[name] = op
    }
    return ops
}

private fun parseClassicCipherSteps(js: String): List<SigStep>? {
    val fnMatch = classicDecipherFnRegex.find(js) ?: return null
    val callsText = fnMatch.groupValues[2]
    val calls = classicCallRegex.findAll(callsText).toList()
    if (calls.isEmpty()) return null
    val helperName = calls.first().groupValues[1]
    val helperRegex = Regex(
        """var\s+${Regex.escape(helperName)}\s*=\s*\{(.*?)\}\s*;""",
        RegexOption.DOT_MATCHES_ALL,
    )
    val helperBody = helperRegex.find(js)?.groupValues?.get(1) ?: return null
    val ops = parseHelperMethods(helperBody, revRef = null, spliceRef = null)
    val steps = mutableListOf<SigStep>()
    for (call in calls) {
        if (call.groupValues[1] != helperName) return null
        val op = ops[call.groupValues[2]] ?: return null
        val arg = call.groupValues[3].toIntOrNull() ?: return null
        steps += SigStep(op, if (op == SigOp.Reverse) 0 else arg)
    }
    return steps.takeIf { it.isNotEmpty() }
}

private fun solveXorKey(expr: String, knownValue: Int): Int? {
    val trimmed = expr.trim()
    if (trimmed.toIntOrNull() == knownValue) return null
    if ('^' !in trimmed) return null
    for (part in trimmed.split('^')) {
        val num = part.trim().toIntOrNull()
        if (num != null) return num xor knownValue
    }
    return null
}

private fun evalIndexExpr(expr: String, xorKey: Int?): Int? {
    val trimmed = expr.trim()
    trimmed.toIntOrNull()?.let { return it }
    if ('^' in trimmed && xorKey != null) {
        for (part in trimmed.split('^')) {
            val num = part.trim().toIntOrNull()
            if (num != null) return num xor xorKey
        }
    }
    return null
}

internal fun decipherSignature(rawSignature: String, steps: List<SigStep>): String {
    if (rawSignature.isEmpty() || steps.isEmpty()) return rawSignature
    val chars = rawSignature.toMutableList()
    for (step in steps) {
        if (chars.isEmpty()) break
        when (step.op) {
            SigOp.Reverse -> chars.reverse()
            SigOp.Splice -> {
                val drop = step.arg.coerceIn(0, chars.size)
                repeat(drop) { chars.removeAt(0) }
            }
            SigOp.Swap -> {
                val idx = ((step.arg % chars.size) + chars.size) % chars.size
                val tmp = chars[0]
                chars[0] = chars[idx]
                chars[idx] = tmp
            }
        }
    }
    return chars.joinToString("")
}

/**
 * Deciphers a `signatureCipher` / `cipher` query string (`s=...&sp=sig&url=...`) into a playable
 * stream URL using [steps]. Returns `null` if `url` or `s` is missing.
 */
internal fun decipherSignatureCipher(cipherQuery: String, steps: List<SigStep>): String? {
    if (cipherQuery.isBlank() || steps.isEmpty()) return null
    var rawUrl: String? = null
    var rawSig: String? = null
    var sigParam = "signature"
    for (pair in cipherQuery.split('&')) {
        val eq = pair.indexOf('=')
        if (eq <= 0) continue
        val key = pair.substring(0, eq)
        val rawVal = pair.substring(eq + 1)
        val decoded = try {
            rawVal.decodeURLQueryComponent()
        } catch (_: Exception) {
            urlDecode(rawVal) ?: rawVal
        }
        when (key) {
            "url" -> rawUrl = decoded
            "s" -> rawSig = decoded
            "sp" -> if (decoded.isNotBlank()) sigParam = decoded
        }
    }
    val baseUrl = rawUrl?.takeIf { it.isNotBlank() } ?: return null
    val sig = rawSig?.takeIf { it.isNotBlank() } ?: return null
    val deciphered = decipherSignature(sig, steps)
    val sep = if ('?' in baseUrl) '&' else '?'
    return "$baseUrl$sep${sigParam.encodeURLParameter()}=${deciphered.encodeURLParameter()}"
}
