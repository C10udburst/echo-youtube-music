package dev.brahmkshatriya.echo.extension.ytm

import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal enum class SigOp {
    Reverse,
    Splice,
    Swap,
}

internal data class SigStep(
    val op: SigOp,
    val arg: Int = 0,
)

internal data class YtmBaseJsStringTable(
    val name: String,
    val values: List<String>,
)

internal data class YtmPlayerCipher(
    val jsUrl: String,
    val signatureTimestamp: Int,
    val steps: List<SigStep>,
    val nSolver: YtmCompiledNSolver? = null,
)

private val helperObjectRegex = Regex("""var\s+([a-zA-Z0-9_$]+)\s*=\s*\{(.*?)\}\s*;""", RegexOption.DOT_MATCHES_ALL)
private val helperMethodRegex = Regex("""([a-zA-Z0-9_$]+)\s*:\s*function\([^)]*\)\s*\{([^}]+)\}""")
private val classicDecipherFnRegex = Regex(
    """function\(([a-zA-Z0-9_$]+)\)\s*\{\s*\1=\1\.split\(""\);((?:[a-zA-Z0-9_$]+\.[a-zA-Z0-9_$]+\(\1,\d+\);)+)return\s+\1\.join\(""\)""",
)
private val classicCallRegex = Regex("""([a-zA-Z0-9_$]+)\.([a-zA-Z0-9_$]+)\([^,]+,(\d+)\)""")

internal fun extractSignatureTimestamp(js: String): Int? {
    val key = "signatureTimestamp:"
    val idx = js.indexOf(key)
    if (idx < 0) return null
    val start = idx + key.length
    var end = start
    while (end < js.length && js[end].isDigit()) end++
    return if (end > start) js.substring(start, end).toIntOrNull() else null
}

/**
 * Iteratively locates YouTube's top-level string table `z="...".split("{")` (or single-quoted)
 * without regex alternation backtracking, preventing Wasm call-stack exhaustion on long tables.
 */
internal fun extractBaseJsStringTable(js: String): YtmBaseJsStringTable? {
    val limit = minOf(js.length, 100_000)
    var search = 0
    while (search < limit) {
        val splitCall = js.indexOf(".split(", search)
        if (splitCall !in 0 until limit) return null
        search = splitCall + 7
        if (splitCall < 4) continue
        val quote = js[splitCall - 1]
        if (quote != '"' && quote != '\'') continue
        val sepStart = splitCall + 7
        if (sepStart + 2 >= js.length || js[sepStart] != quote) continue
        val sepClose = js.indexOf(quote, sepStart + 1)
        if (sepClose < 0 || sepClose + 1 >= js.length || js[sepClose + 1] != ')') continue
        val sep = js.substring(sepStart + 1, sepClose)
        if (sep.isEmpty()) continue

        // Walk backward to the opening quote of the string literal.
        var strOpen = splitCall - 2
        while (strOpen >= 0) {
            if (js[strOpen] == quote) {
                var backslashes = 0
                var k = strOpen - 1
                while (k >= 0 && js[k] == '\\') {
                    backslashes++
                    k--
                }
                if (backslashes % 2 == 0) break
            }
            strOpen--
        }
        if (strOpen <= 1) continue

        // Parse `<ident> =` immediately before the opening quote.
        var eqPos = strOpen - 1
        while (eqPos >= 0 && js[eqPos].isWhitespace()) eqPos--
        if (eqPos <= 0 || js[eqPos] != '=') continue
        var nameEnd = eqPos - 1
        while (nameEnd >= 0 && js[nameEnd].isWhitespace()) nameEnd--
        if (nameEnd < 0) continue
        var nameStart = nameEnd
        while (nameStart >= 0 && (js[nameStart].isLetterOrDigit() || js[nameStart] == '_' || js[nameStart] == '$')) {
            nameStart--
        }
        nameStart++
        if (nameStart > nameEnd) continue
        val tblName = js.substring(nameStart, nameEnd + 1)
        val raw = unescapeJsStringLiteral(js.substring(strOpen + 1, splitCall - 1))
        val values = raw.split(sep)
        if (values.size >= 10) {
            return YtmBaseJsStringTable(name = tblName, values = values)
        }
    }
    return null
}

private fun unescapeJsStringLiteral(raw: String): String {
    if ('\\' !in raw) return raw
    val sb = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i++]
        if (c == '\\' && i < raw.length) {
            when (val e = raw[i++]) {
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000C')
                '\\' -> sb.append('\\')
                '\'' -> sb.append('\'')
                '"' -> sb.append('"')
                '0' -> sb.append('\u0000')
                'x' -> {
                    val end = (i + 2).coerceAtMost(raw.length)
                    sb.append(raw.substring(i, end).toIntOrNull(16)?.toChar() ?: 'x')
                    i = end
                }
                'u' -> {
                    val end = (i + 4).coerceAtMost(raw.length)
                    sb.append(raw.substring(i, end).toIntOrNull(16)?.toChar() ?: 'u')
                    i = end
                }
                else -> sb.append(e)
            }
        } else {
            sb.append(c)
        }
    }
    return sb.toString()
}

/**
 * Extracts `signatureTimestamp`, the 3-operation (`reverse` / `splice` / `swap`) signature
 * decipher pipeline, and the pure-Kotlin `n`-challenge solver from YouTube's `base.js`.
 */
internal fun parsePlayerCipher(jsUrl: String, js: String): YtmPlayerCipher? {
    val sts = extractSignatureTimestamp(js) ?: return null
    val table = extractBaseJsStringTable(js)
    val steps = (if (table != null) parseTableXorCipherSteps(js, table) else null)
        ?: parseClassicCipherSteps(js)
        ?: emptyList()
    val nSolver = YtmCompiledNSolver.compile(js, table)
    if (steps.isEmpty() && nSolver == null) return null
    return YtmPlayerCipher(
        jsUrl = jsUrl,
        signatureTimestamp = sts,
        steps = steps,
        nSolver = nSolver,
    )
}

private fun parseTableXorCipherSteps(js: String, table: YtmBaseJsStringTable): List<SigStep>? {
    val tblName = table.name
    val tbl = table.values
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
    var seqMatch: MatchResult? = null
    var searchFrom = 0
    while (searchFrom < js.length) {
        val hit = js.indexOf(helperName, searchFrom)
        if (hit < 0) break
        searchFrom = hit + helperName.length
        val after = hit + helperName.length
        if (after >= js.length || (js[after] != '.' && js[after] != '[')) continue
        val wStart = (hit - 220).coerceAtLeast(0)
        val wEnd = (hit + 700).coerceAtMost(js.length)
        seqMatch = seqRegex.find(js.substring(wStart, wEnd))
        if (seqMatch != null) break
    }
    if (seqMatch == null) return null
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
    for ((op, arg) in steps) {
        if (chars.isEmpty()) break
        when (op) {
            SigOp.Reverse -> chars.reverse()
            SigOp.Splice -> {
                val drop = arg.coerceIn(0, chars.size)
                repeat(drop) { chars.removeAt(0) }
            }
            SigOp.Swap -> {
                val idx = ((arg % chars.size) + chars.size) % chars.size
                val tmp = chars[0]
                chars[0] = chars[idx]
                chars[idx] = tmp
            }
        }
    }
    return chars.joinToString("")
}

internal fun decodeQueryComponentSafe(raw: String): String = try {
    raw.decodeURLQueryComponent()
} catch (_: Exception) {
    urlDecode(raw) ?: raw
}

/**
 * Parses a raw `signatureCipher` / `cipher` query string (`s=...&sp=sig&url=...`) into a
 * [YtmCipherInput], returning `null` if `url` is missing.
 */
internal fun parseSignatureCipher(cipherQuery: String): YtmCipherInput? {
    if (cipherQuery.isBlank()) return null
    var rawUrl: String? = null
    var rawSig = ""
    var sigParam = "signature"
    for (pair in cipherQuery.split('&')) {
        val eq = pair.indexOf('=')
        if (eq <= 0) continue
        val key = pair.substring(0, eq)
        val decoded = decodeQueryComponentSafe(pair.substring(eq + 1))
        when (key) {
            "url" -> rawUrl = decoded
            "s" -> rawSig = decoded
            "sp" -> if (decoded.isNotBlank()) sigParam = decoded
        }
    }
    val baseUrl = rawUrl?.takeIf { it.isNotBlank() } ?: return null
    return YtmCipherInput(url = baseUrl, sp = sigParam, s = rawSig)
}

/**
 * Deciphers a `signatureCipher` / `cipher` query string (`s=...&sp=sig&url=...`) into a playable
 * stream URL using [steps]. Returns `null` if `url` or `s` is missing.
 */
internal fun decipherSignatureCipher(cipherQuery: String, steps: List<SigStep>): String? {
    if (steps.isEmpty()) return null
    val parsed = parseSignatureCipher(cipherQuery) ?: return null
    if (parsed.s.isBlank()) return null
    val deciphered = decipherSignature(parsed.s, steps)
    val sep = if ('?' in parsed.url) '&' else '?'
    return "${parsed.url}$sep${parsed.sp.encodeURLParameter()}=${deciphered.encodeURLParameter()}"
}

/**
 * Serializes a [YtmPlayerCipher] (including its ~12 KB extracted `n`-challenge snapshot) so
 * subsequent app launches restore the local solver in ~15 ms without re-downloading `base.js`.
 */
internal fun encodePlayerCipherCache(cipher: YtmPlayerCipher, json: Json): String {
    val obj = buildJsonObject {
        put("jsUrl", cipher.jsUrl)
        put("sts", cipher.signatureTimestamp)
        put("steps", buildJsonArray {
            for (step in cipher.steps) {
                add(
                    buildJsonObject {
                        put("op", step.op.name)
                        put("arg", step.arg)
                    },
                )
            }
        })
        cipher.nSolver?.snapshot?.let { snap ->
            put("nSnapshot", buildJsonObject {
                snap.tableName?.let { put("tableName", it) }
                put("tableValues", buildJsonArray { snap.tableValues.forEach { add(JsonPrimitive(it)) } })
                put("guardVars", buildJsonArray { snap.guardVars.forEach { add(JsonPrimitive(it)) } })
                put("entryName", snap.entryName)
                put("programSrc", snap.programSrc)
                snap.argA?.let { put("argA", it) }
                snap.argB?.let { put("argB", it) }
            })
        }
    }
    return json.encodeToString(JsonObject.serializer(), obj)
}

internal fun decodePlayerCipherCache(raw: String, json: Json): YtmPlayerCipher? {
    val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    val jsUrl = obj.str("jsUrl")?.takeIf { it.isNotBlank() } ?: return null
    val sts = obj.int("sts") ?: return null
    val steps = obj.arr("steps")?.mapNotNull { el ->
        val sObj = el.asObj() ?: return@mapNotNull null
        val opName = sObj.str("op") ?: return@mapNotNull null
        val op = SigOp.entries.firstOrNull { it.name == opName } ?: return@mapNotNull null
        SigStep(op, sObj.int("arg") ?: 0)
    }.orEmpty()
    val nSolver = obj.obj("nSnapshot")?.let { snapObj ->
        val entryName = snapObj.str("entryName")?.takeIf { it.isNotBlank() } ?: return@let null
        val programSrc = snapObj.str("programSrc")?.takeIf { it.isNotBlank() } ?: return@let null
        val tableValues = snapObj.arr("tableValues")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val guardVars = snapObj.arr("guardVars")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        YtmCompiledNSolver.restore(
            YtmNSolverSnapshot(
                tableName = snapObj.str("tableName"),
                tableValues = tableValues,
                guardVars = guardVars,
                entryName = entryName,
                programSrc = programSrc,
                argA = snapObj.int("argA"),
                argB = snapObj.int("argB"),
            ),
        )
    }
    if (steps.isEmpty() && nSolver == null) return null
    return YtmPlayerCipher(
        jsUrl = jsUrl,
        signatureTimestamp = sts,
        steps = steps,
        nSolver = nSolver,
    )
}
