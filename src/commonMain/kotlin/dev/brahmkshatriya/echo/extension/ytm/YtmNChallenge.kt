package dev.brahmkshatriya.echo.extension.ytm

internal data class YtmNSolverSnapshot(
    val tableName: String?,
    val tableValues: List<String>,
    val guardVars: List<String>,
    val entryName: String,
    val programSrc: String,
    val argA: Int?,
    val argB: Int?,
)

/**
 * Compiled, reusable pure-Kotlin solver for YouTube's `base.js` `n`-challenge.
 *
 * Extracted once per `base.js` URL into a ~12 KB isolated ES5 slice and pre-parsed into a
 * [JsVm], so transforming each track's `n` query parameter runs locally in ~1-2 ms without
 * spawning a WebView.
 */
internal class YtmCompiledNSolver private constructor(
    private val vm: JsVm,
    private val entryFn: JsVal,
    private val argA: Int?,
    private val argB: Int?,
    val snapshot: YtmNSolverSnapshot,
) {
    /** Transforms a raw `n` parameter into the accepted token, or returns `null` on failure. */
    fun transform(n: String): String? {
        if (n.isBlank()) return null
        return try {
            vm.resetSteps()
            val dateCtor = vm.globalEnv.get("Date")
            val args = if (argA != null && argB != null) {
                listOf(JsNum(argA.toDouble()), JsNum(argB.toDouble()), JsStr(n), dateCtor)
            } else {
                listOf(JsStr(n))
            }
            val result = vm.invokeFunction(entryFn, JsUndefined, args)
            val str = (result as? JsStr)?.value?.takeIf {
                it.isNotBlank() && it != n && !it.startsWith("enhanced_except")
            }
            str
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val identRegex = Regex("""\b([a-zA-Z_$][a-zA-Z0-9_$]*)\b""")
        private const val PROBE_N = "AbCdEfGh12345678"
        private const val MAX_CLOSURE_FUNCTIONS = 96

        private val JS_KEYWORDS_AND_BUILTINS = setOf(
            "var", "let", "const", "if", "else", "for", "while", "do", "switch", "case",
            "default", "break", "continue", "return", "try", "catch", "finally", "throw",
            "new", "typeof", "void", "delete", "in", "of", "instanceof", "function", "this",
            "null", "true", "false", "Date", "String", "Array", "Object", "Math", "Number",
            "Boolean", "RegExp", "Error", "encodeURIComponent", "decodeURIComponent",
            "parseInt", "parseFloat", "isNaN", "isFinite", "undefined", "Infinity", "NaN",
        )

        /**
         * Compiles a pure-Kotlin `n`-challenge solver from YouTube's `base.js`, supporting both
         * the modern string-table + XOR-indexed player (`player_es6`) and classic standalone
         * `enhanced_except_` functions.
         */
        fun compile(js: String, preExtractedTable: YtmBaseJsStringTable? = null): YtmCompiledNSolver? =
            compileTableXor(js, preExtractedTable) ?: compileClassic(js)

        /**
         * Rehydrates a previously extracted ~12 KB [YtmNSolverSnapshot] directly into a [JsVm]
         * without re-downloading `base.js` or re-probing `a in 0..255`.
         */
        fun restore(snapshot: YtmNSolverSnapshot): YtmCompiledNSolver? {
            val jsVm = buildVm(snapshot.tableName, snapshot.tableValues, snapshot.guardVars)
            if (!loadProgram(jsVm, snapshot.programSrc)) return null
            val fn = runCatching { jsVm.globalEnv.get(snapshot.entryName) }.getOrNull() ?: return null
            return YtmCompiledNSolver(jsVm, fn, snapshot.argA, snapshot.argB, snapshot)
        }

        private fun buildVm(
            tableName: String?,
            tableValues: List<String>,
            guardVars: Collection<String>,
        ): JsVm {
            val jsVm = JsVm()
            if (!tableName.isNullOrBlank()) {
                jsVm.globalEnv.declareVar(tableName, JsArr(tableValues.mapTo(mutableListOf()) { JsStr(it) }))
            }
            jsVm.globalEnv.declareVar("g", JsObj())
            for (gv in guardVars) {
                jsVm.globalEnv.declareVar(gv, JsNum(1.0))
            }
            return jsVm
        }

        private fun compileTableXor(
            js: String,
            preExtractedTable: YtmBaseJsStringTable?,
        ): YtmCompiledNSolver? {
            val table = preExtractedTable ?: extractBaseJsStringTable(js) ?: return null
            val splitIdx = table.values.indexOf("split")
            val emptyIdx = table.values.indexOf("")
            if (splitIdx < 0 || emptyIdx < 0) return null

            val escTbl = Regex.escape(table.name)
            val entryRegex = Regex(
                """([a-zA-Z0-9_$]+)=function\(([a-zA-Z0-9_$]+),([a-zA-Z0-9_$]+),([a-zA-Z0-9_$]+)(?:,[a-zA-Z0-9_$]+)?\)\{var\s+([a-zA-Z0-9_$]+)=\3\^\2;if\([^)]+\)[a-zA-Z0-9_$]+:\{var\s+[a-zA-Z0-9_$]+=\4\[$escTbl\[\5\^(\d+)\]\]\($escTbl\[\5\^(\d+)\]\)""",
            )
            // Anchor on rare `:{var ` labels so we avoid scanning a 2.5 MB base.js with regex.
            var match: MatchResult? = null
            var searchPos = 0
            while (searchPos < js.length) {
                val hit = js.indexOf(":{var ", searchPos)
                if (hit < 0) break
                searchPos = hit + 6
                val wStart = (hit - 220).coerceAtLeast(0)
                val wEnd = (hit + 160).coerceAtMost(js.length)
                match = entryRegex.find(js.substring(wStart, wEnd))
                if (match != null) break
            }
            val found = match ?: entryRegex.find(js) ?: return null
            val entryName = found.groupValues[1]
            val splitXor = found.groupValues[6].toIntOrNull() ?: return null
            val emptyXor = found.groupValues[7].toIntOrNull() ?: return null
            val eVal = splitXor xor splitIdx
            if ((emptyXor xor eVal) != emptyIdx) return null

            val collected = collectFunctionClosure(js, entryName, table.name)
            val entryBody = collected[entryName] ?: return null

            // Define anti-tamper `typeof Sentinel === z[...]` guards so the VM executes the body.
            val guardRegex = Regex("""typeof\s+([a-zA-Z0-9_$]+)\s*===\s*$escTbl\[""")
            val guardVars = guardRegex.findAll(entryBody).map { it.groupValues[1] }.distinct().toList()
            val programSrc = buildProgramSource(collected)

            val jsVm = buildVm(table.name, table.values, guardVars)
            if (!loadProgram(jsVm, programSrc)) return null

            val fn = runCatching { jsVm.globalEnv.get(entryName) }.getOrNull() ?: return null
            val dateCtor = jsVm.globalEnv.get("Date")
            for (a in 0..255) {
                val b = a xor eVal
                jsVm.resetSteps()
                val probe = try {
                    jsVm.invokeFunction(
                        fn,
                        JsUndefined,
                        listOf(JsNum(a.toDouble()), JsNum(b.toDouble()), JsStr(PROBE_N), dateCtor),
                    )
                } catch (_: Exception) {
                    continue
                }
                val s = (probe as? JsStr)?.value
                if (!s.isNullOrBlank() && s != PROBE_N && !s.startsWith("enhanced_except")) {
                    val snapshot = YtmNSolverSnapshot(
                        tableName = table.name,
                        tableValues = table.values,
                        guardVars = guardVars,
                        entryName = entryName,
                        programSrc = programSrc,
                        argA = a,
                        argB = b,
                    )
                    return YtmCompiledNSolver(jsVm, fn, a, b, snapshot)
                }
            }
            return null
        }

        private fun compileClassic(js: String): YtmCompiledNSolver? {
            val hit = js.indexOf("enhanced_except_")
            if (hit < 0) return null
            val windowStart = (hit - 12_000).coerceAtLeast(0)
            val before = js.substring(windowStart, hit)
            val fnMatches = Regex("""(?:var\s+|;|\n)([a-zA-Z0-9_$]+)=function\(([a-zA-Z0-9_$]+)\)\{""")
                .findAll(before)
                .toList()
            val candidate = fnMatches.lastOrNull() ?: return null
            val entryName = candidate.groupValues[1]
            val collected = collectFunctionClosure(js, entryName, skipName = null)
            if (entryName !in collected) return null

            val programSrc = buildProgramSource(collected)
            val jsVm = buildVm(tableName = null, tableValues = emptyList(), guardVars = emptyList())
            if (!loadProgram(jsVm, programSrc)) return null
            val fn = runCatching { jsVm.globalEnv.get(entryName) }.getOrNull() ?: return null
            val snapshot = YtmNSolverSnapshot(
                tableName = null,
                tableValues = emptyList(),
                guardVars = emptyList(),
                entryName = entryName,
                programSrc = programSrc,
                argA = null,
                argB = null,
            )
            val solver = YtmCompiledNSolver(jsVm, fn, argA = null, argB = null, snapshot = snapshot)
            return if (solver.transform(PROBE_N) != null) solver else null
        }

        private fun buildProgramSource(collected: Map<String, String>): String = buildString {
            for (body in collected.values) {
                append("var ")
                append(body)
                append(";\n")
            }
        }

        private fun loadProgram(jsVm: JsVm, programSrc: String): Boolean = try {
            val stmts = JsParser(programSrc).parseProgram()
            jsVm.resetSteps()
            jsVm.execute(stmts)
            true
        } catch (_: Exception) {
            false
        }

        private fun collectFunctionClosure(
            js: String,
            entryName: String,
            skipName: String?,
        ): LinkedHashMap<String, String> {
            val collected = linkedMapOf<String, String>()
            val queue = ArrayDeque<String>()
            val queued = HashSet<String>()
            queue.addLast(entryName)
            queued.add(entryName)

            while (queue.isNotEmpty() && collected.size < MAX_CLOSURE_FUNCTIONS) {
                val name = queue.removeFirst()
                if (name in collected || name in JS_KEYWORDS_AND_BUILTINS || name == skipName) continue
                val body = extractTopLevelFunction(js, name) ?: continue
                collected[name] = body
                for (m in identRegex.findAll(body)) {
                    val id = m.groupValues[1]
                    if (id.length < 2 || id in queued || id in JS_KEYWORDS_AND_BUILTINS || id == skipName) continue
                    // Skip property names after `.` (e.g. `g.wb`, `a.length`).
                    val start = m.range.first
                    if (start > 0 && body[start - 1] == '.') continue
                    queued.add(id)
                    queue.addLast(id)
                }
            }
            return collected
        }

        internal fun extractTopLevelFunction(js: String, name: String): String? {
            val needle = "$name=function("
            var search = 0
            while (search < js.length) {
                val hit = js.indexOf(needle, search)
                if (hit < 0) break
                search = hit + needle.length
                if (!isStatementBoundaryBefore(js, hit)) continue
                val closeParen = js.indexOf(')', hit + needle.length)
                if (closeParen < 0 || closeParen - hit > 256) continue
                var braceStart = closeParen + 1
                while (braceStart < js.length && js[braceStart].isWhitespace()) braceStart++
                if (braceStart >= js.length || js[braceStart] != '{') continue
                val endIdx = findMatchingBrace(js, braceStart) ?: continue
                return js.substring(hit, endIdx + 1)
            }
            return null
        }

        private fun isStatementBoundaryBefore(js: String, pos: Int): Boolean {
            if (pos == 0) return true
            val prev = js[pos - 1]
            if (prev == ';' || prev == '\n' || prev == '\r' || prev == '{' || prev == '}' || prev == ',') {
                return true
            }
            if (prev.isWhitespace()) {
                var i = pos - 1
                while (i >= 0 && js[i].isWhitespace()) i--
                if (i >= 2 && js[i] == 'r' && js[i - 1] == 'a' && js[i - 2] == 'v') {
                    val beforeVar = i - 3
                    if (beforeVar < 0 || !isJsIdentChar(js[beforeVar])) return true
                }
                if (i >= 0 && (js[i] == ';' || js[i] == ',' || js[i] == '{' || js[i] == '}')) return true
            }
            return false
        }

        private fun isJsIdentChar(c: Char): Boolean =
            c.isLetterOrDigit() || c == '_' || c == '$'

        private fun findMatchingBrace(js: String, braceStart: Int): Int? {
            var depth = 0
            var inStr: Char? = null
            var escaped = false
            for (i in braceStart until js.length) {
                val ch = js[i]
                if (inStr != null) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == inStr -> inStr = null
                    }
                    continue
                }
                when (ch) {
                    '"', '\'', '`' -> inStr = ch
                    '{' -> depth++
                    '}' -> if (--depth == 0) return i
                }
            }
            return null
        }
    }
}
