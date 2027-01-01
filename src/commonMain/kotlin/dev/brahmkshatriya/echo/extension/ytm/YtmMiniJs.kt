package dev.brahmkshatriya.echo.extension.ytm

import io.ktor.http.encodeURLParameter
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.truncate
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

// ---------------------------------------------------------------------------
// Minimal ES5 JavaScript Lexer, Parser, and Tree-Walk Evaluator (Pure Kotlin)
//
// Designed specifically to execute YouTube's extracted ~12 KB `n`-challenge
// closure inside Wasm in ~1-2 ms without spawning a WebView or JS runtime.
// ---------------------------------------------------------------------------

internal sealed class JsVal

internal data object JsUndefined : JsVal()
internal data object JsNull : JsVal()
internal class JsBool(val value: Boolean) : JsVal()
internal class JsNum(val value: Double) : JsVal()
internal class JsStr(val value: String) : JsVal()
internal class JsDate(val epochMs: Double) : JsVal()
internal class JsRegex(val pattern: String, val flags: String) : JsVal()

// Reference types intentionally use identity equality (===), avoiding infinite recursion on
// cyclic arrays such as YouTube's `h[49] = h` self-reference in the n-challenge VM.
internal class JsArr(val items: MutableList<JsVal> = mutableListOf()) : JsVal()
internal class JsObj(val props: MutableMap<String, JsVal> = linkedMapOf()) : JsVal()

internal class JsUserFn(
    val params: List<JsParam>,
    val body: List<JsStmt>,
    val closure: JsEnv,
) : JsVal()

internal data class JsParam(
    val name: String,
    val defaultExpr: JsExpr? = null,
    val isRest: Boolean = false,
)

internal class JsNativeFn(
    val call: (vm: JsVm, thisArg: JsVal, args: List<JsVal>) -> JsVal,
) : JsVal()

internal class JsEnv(
    val parent: JsEnv?,
    val isFunctionScope: Boolean = false,
) {
    val vars: MutableMap<String, JsVal> = linkedMapOf()

    fun functionScope(): JsEnv {
        var cur: JsEnv = this
        while (!cur.isFunctionScope && cur.parent != null) {
            cur = cur.parent
        }
        return cur
    }

    fun declareVar(name: String, value: JsVal = JsUndefined) {
        functionScope().vars[name] = value
    }

    fun declareLexical(name: String, value: JsVal = JsUndefined) {
        vars[name] = value
    }

    fun has(name: String): Boolean {
        var cur: JsEnv? = this
        while (cur != null) {
            if (name in cur.vars) return true
            cur = cur.parent
        }
        return false
    }

    fun get(name: String): JsVal {
        var cur: JsEnv? = this
        while (cur != null) {
            cur.vars[name]?.let { return it }
            cur = cur.parent
        }
        throw JsThrown(JsStr("ReferenceError: $name is not defined"))
    }

    fun set(name: String, value: JsVal) {
        var cur: JsEnv? = this
        while (cur != null) {
            if (name in cur.vars) {
                cur.vars[name] = value
                return
            }
            cur = cur.parent
        }
        functionScope().vars[name] = value
    }
}

internal class JsThrown(val thrown: JsVal) : RuntimeException()
internal class JsLimitExceeded : RuntimeException("JS step limit exceeded")

// --- Lexer ---

private enum class TokKind {
    EOF, IDENT, NUM, STR, REGEX, TEMPLATE_FULL, TEMPLATE_HEAD, TEMPLATE_MID, TEMPLATE_TAIL,
    LPAREN, RPAREN, LBRACE, RBRACE, LBRACK, RBRACK,
    DOT, ELLIPSIS, COMMA, SEMI, COLON, QUESTION,
    PLUS, MINUS, STAR, SLASH, PERCENT,
    PLUS_PLUS, MINUS_MINUS,
    BANG, TILDE,
    LT, GT, LE, GE,
    EQ_EQ, BANG_EQ, EQ_EQ_EQ, BANG_EQ_EQ,
    SHL, SHR, USHR,
    AMP, PIPE, CARET, AMP_AMP, PIPE_PIPE,
    EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ, CARET_EQ, AMP_EQ, PIPE_EQ,
    ARROW,
}

private class Tok(
    val kind: TokKind,
    val text: String,
    val lineBreakBefore: Boolean,
    val extra: String = "",
)

private class JsLexer(private val src: String) {
    private var pos = 0
    private val len = src.length
    private var canStartRegex = true
    private var hadLineBreak = false
    private val templateBraceDepth = mutableListOf<Int>()

    fun tokenize(): List<Tok> {
        val out = mutableListOf<Tok>()
        while (true) {
            val tok = nextToken()
            out += tok
            if (tok.kind == TokKind.EOF) break
        }
        return out
    }

    private fun skipWhitespaceAndComments() {
        hadLineBreak = false
        while (pos < len) {
            val ch = src[pos]
            when {
                ch == '\n' || ch == '\r' -> {
                    hadLineBreak = true
                    pos++
                }
                ch == ' ' || ch == '\t' || ch == '\u000C' || ch == '\u000B' -> pos++
                ch == '/' && pos + 1 < len && src[pos + 1] == '/' -> {
                    pos += 2
                    while (pos < len && src[pos] != '\n' && src[pos] != '\r') pos++
                }
                ch == '/' && pos + 1 < len && src[pos + 1] == '*' -> {
                    pos += 2
                    while (pos + 1 < len && !(src[pos] == '*' && src[pos + 1] == '/')) {
                        if (src[pos] == '\n' || src[pos] == '\r') hadLineBreak = true
                        pos++
                    }
                    pos = (pos + 2).coerceAtMost(len)
                }
                else -> return
            }
        }
    }

    private fun nextToken(): Tok {
        skipWhitespaceAndComments()
        val lb = hadLineBreak
        if (pos >= len) return Tok(TokKind.EOF, "", lb)
        val ch = src[pos]

        // Resume template literal after closing `}` of `${...}`
        if (ch == '}' && templateBraceDepth.isNotEmpty() && templateBraceDepth.last() == 0) {
            templateBraceDepth.removeAt(templateBraceDepth.lastIndex)
            pos++
            return readTemplateChunk(lb, isHead = false)
        }

        if (ch == '`') {
            pos++
            return readTemplateChunk(lb, isHead = true)
        }
        if (ch == '"' || ch == '\'') {
            canStartRegex = false
            return Tok(TokKind.STR, readString(ch), lb)
        }
        if (ch == '/' && canStartRegex) {
            val regexLit = readRegex()
            canStartRegex = false
            return Tok(TokKind.REGEX, regexLit.first, lb, regexLit.second)
        }
        if (ch.isDigit() || (ch == '.' && pos + 1 < len && src[pos + 1].isDigit())) {
            canStartRegex = false
            return Tok(TokKind.NUM, readNumber(), lb)
        }
        if (isIdentStart(ch)) {
            val id = readIdent()
            canStartRegex = id in REGEX_PREFIX_KEYWORDS
            return Tok(TokKind.IDENT, id, lb)
        }

        val tok = readPunct(lb)
        if (tok.kind == TokKind.LBRACE && templateBraceDepth.isNotEmpty()) {
            templateBraceDepth[templateBraceDepth.lastIndex] = templateBraceDepth.last() + 1
        } else if (tok.kind == TokKind.RBRACE && templateBraceDepth.isNotEmpty()) {
            templateBraceDepth[templateBraceDepth.lastIndex] = templateBraceDepth.last() - 1
        }
        canStartRegex = tok.kind !in NO_REGEX_AFTER
        return tok
    }

    private fun readTemplateChunk(lb: Boolean, isHead: Boolean): Tok {
        val sb = StringBuilder()
        while (pos < len) {
            val c = src[pos]
            if (c == '`') {
                pos++
                canStartRegex = false
                return Tok(if (isHead) TokKind.TEMPLATE_FULL else TokKind.TEMPLATE_TAIL, sb.toString(), lb)
            }
            if (c == '$' && pos + 1 < len && src[pos + 1] == '{') {
                pos += 2
                templateBraceDepth += 0
                canStartRegex = true
                return Tok(if (isHead) TokKind.TEMPLATE_HEAD else TokKind.TEMPLATE_MID, sb.toString(), lb)
            }
            if (c == '\\' && pos + 1 < len) {
                pos++
                sb.append(readEscape())
            } else {
                sb.append(c)
                pos++
            }
        }
        canStartRegex = false
        return Tok(if (isHead) TokKind.TEMPLATE_FULL else TokKind.TEMPLATE_TAIL, sb.toString(), lb)
    }

    private fun readString(quote: Char): String {
        pos++
        val sb = StringBuilder()
        while (pos < len) {
            val c = src[pos]
            if (c == quote) {
                pos++
                break
            }
            if (c == '\\' && pos + 1 < len) {
                pos++
                sb.append(readEscape())
            } else {
                sb.append(c)
                pos++
            }
        }
        return sb.toString()
    }

    private fun readEscape(): Char {
        val e = src[pos++]
        return when (e) {
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'b' -> '\b'
            'f' -> '\u000C'
            '\\' -> '\\'
            '\'' -> '\''
            '"' -> '"'
            '`' -> '`'
            '0' -> '\u0000'
            'x' -> {
                val hex = src.substring(pos, (pos + 2).coerceAtMost(len))
                pos = (pos + 2).coerceAtMost(len)
                hex.toIntOrNull(16)?.toChar() ?: 'x'
            }
            'u' -> {
                val hex = src.substring(pos, (pos + 4).coerceAtMost(len))
                pos = (pos + 4).coerceAtMost(len)
                hex.toIntOrNull(16)?.toChar() ?: 'u'
            }
            else -> e
        }
    }

    private fun readRegex(): Pair<String, String> {
        pos++ // skip opening /
        val sb = StringBuilder()
        var inClass = false
        while (pos < len) {
            val c = src[pos++]
            if (c == '\\' && pos < len) {
                sb.append(c)
                sb.append(src[pos++])
            } else if (c == '[') {
                inClass = true
                sb.append(c)
            } else if (c == ']') {
                inClass = false
                sb.append(c)
            } else if (c == '/' && !inClass) {
                break
            } else {
                sb.append(c)
            }
        }
        val flagsStart = pos
        while (pos < len && src[pos].isLetter()) pos++
        return sb.toString() to src.substring(flagsStart, pos)
    }

    private fun readNumber(): String {
        val start = pos
        if (src[pos] == '0' && pos + 1 < len && (src[pos + 1] == 'x' || src[pos + 1] == 'X')) {
            pos += 2
            while (pos < len && (src[pos].isDigit() || src[pos] in 'a'..'f' || src[pos] in 'A'..'F')) pos++
            return src.substring(start, pos)
        }
        while (pos < len && src[pos].isDigit()) pos++
        if (pos < len && src[pos] == '.') {
            pos++
            while (pos < len && src[pos].isDigit()) pos++
        }
        if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
            pos++
            if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
            while (pos < len && src[pos].isDigit()) pos++
        }
        return src.substring(start, pos)
    }

    private fun readIdent(): String {
        val start = pos
        while (pos < len && isIdentPart(src[pos])) pos++
        return src.substring(start, pos)
    }

    private fun readPunct(lb: Boolean): Tok {
        val c = src[pos]
        val c2 = if (pos + 1 < len) src[pos + 1] else '\u0000'
        val c3 = if (pos + 2 < len) src[pos + 2] else '\u0000'
        val three = "$c$c2$c3"
        when (three) {
            "===" -> { pos += 3; return Tok(TokKind.EQ_EQ_EQ, three, lb) }
            "!==" -> { pos += 3; return Tok(TokKind.BANG_EQ_EQ, three, lb) }
            ">>>" -> { pos += 3; return Tok(TokKind.USHR, three, lb) }
            "..." -> { pos += 3; return Tok(TokKind.ELLIPSIS, three, lb) }
        }
        val two = "$c$c2"
        when (two) {
            "==" -> { pos += 2; return Tok(TokKind.EQ_EQ, two, lb) }
            "!=" -> { pos += 2; return Tok(TokKind.BANG_EQ, two, lb) }
            "<=" -> { pos += 2; return Tok(TokKind.LE, two, lb) }
            ">=" -> { pos += 2; return Tok(TokKind.GE, two, lb) }
            "<<" -> { pos += 2; return Tok(TokKind.SHL, two, lb) }
            ">>" -> { pos += 2; return Tok(TokKind.SHR, two, lb) }
            "&&" -> { pos += 2; return Tok(TokKind.AMP_AMP, two, lb) }
            "||" -> { pos += 2; return Tok(TokKind.PIPE_PIPE, two, lb) }
            "++" -> { pos += 2; return Tok(TokKind.PLUS_PLUS, two, lb) }
            "--" -> { pos += 2; return Tok(TokKind.MINUS_MINUS, two, lb) }
            "+=" -> { pos += 2; return Tok(TokKind.PLUS_EQ, two, lb) }
            "-=" -> { pos += 2; return Tok(TokKind.MINUS_EQ, two, lb) }
            "*=" -> { pos += 2; return Tok(TokKind.STAR_EQ, two, lb) }
            "/=" -> { pos += 2; return Tok(TokKind.SLASH_EQ, two, lb) }
            "%=" -> { pos += 2; return Tok(TokKind.PERCENT_EQ, two, lb) }
            "^=" -> { pos += 2; return Tok(TokKind.CARET_EQ, two, lb) }
            "&=" -> { pos += 2; return Tok(TokKind.AMP_EQ, two, lb) }
            "|=" -> { pos += 2; return Tok(TokKind.PIPE_EQ, two, lb) }
            "=>" -> { pos += 2; return Tok(TokKind.ARROW, two, lb) }
        }
        pos++
        val kind = when (c) {
            '(' -> TokKind.LPAREN
            ')' -> TokKind.RPAREN
            '{' -> TokKind.LBRACE
            '}' -> TokKind.RBRACE
            '[' -> TokKind.LBRACK
            ']' -> TokKind.RBRACK
            '.' -> TokKind.DOT
            ',' -> TokKind.COMMA
            ';' -> TokKind.SEMI
            ':' -> TokKind.COLON
            '?' -> TokKind.QUESTION
            '+' -> TokKind.PLUS
            '-' -> TokKind.MINUS
            '*' -> TokKind.STAR
            '/' -> TokKind.SLASH
            '%' -> TokKind.PERCENT
            '!' -> TokKind.BANG
            '~' -> TokKind.TILDE
            '<' -> TokKind.LT
            '>' -> TokKind.GT
            '&' -> TokKind.AMP
            '|' -> TokKind.PIPE
            '^' -> TokKind.CARET
            '=' -> TokKind.EQ
            else -> throw IllegalArgumentException("Unexpected JS character: '$c' at $pos")
        }
        return Tok(kind, c.toString(), lb)
    }

    companion object {
        private fun isIdentStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '$'
        private fun isIdentPart(c: Char): Boolean = isIdentStart(c) || c.isDigit()
        private val REGEX_PREFIX_KEYWORDS = setOf(
            "return", "throw", "case", "typeof", "void", "in", "new", "delete", "else", "do",
        )
        private val NO_REGEX_AFTER = setOf(
            TokKind.RPAREN, TokKind.RBRACK, TokKind.PLUS_PLUS, TokKind.MINUS_MINUS,
        )
    }
}

// --- AST ---

internal sealed class JsStmt {
    class Block(val stmts: List<JsStmt>) : JsStmt()
    class Labeled(val label: String, val stmt: JsStmt) : JsStmt()
    class VarDecl(val isLexical: Boolean, val decls: List<Pair<String, JsExpr?>>) : JsStmt()
    class ExprStmt(val expr: JsExpr) : JsStmt()
    class If(val cond: JsExpr, val thenBranch: JsStmt, val elseBranch: JsStmt?) : JsStmt()
    class For(val init: JsStmt?, val cond: JsExpr?, val update: JsExpr?, val body: JsStmt) : JsStmt()
    class While(val cond: JsExpr, val body: JsStmt) : JsStmt()
    class DoWhile(val body: JsStmt, val cond: JsExpr) : JsStmt()
    class Switch(val disc: JsExpr, val cases: List<Pair<JsExpr?, List<JsStmt>>>) : JsStmt()
    class TryCatch(
        val tryBlock: List<JsStmt>,
        val catchParam: String?,
        val catchBlock: List<JsStmt>?,
        val finallyBlock: List<JsStmt>?,
    ) : JsStmt()
    class Return(val value: JsExpr?) : JsStmt()
    class Throw(val value: JsExpr) : JsStmt()
    class Break(val label: String?) : JsStmt()
    class Continue(val label: String?) : JsStmt()
    class FnDecl(val name: String, val params: List<JsParam>, val body: List<JsStmt>) : JsStmt()
    data object Empty : JsStmt()
}

internal sealed class JsExpr {
    class Lit(val value: JsVal) : JsExpr()
    class Ident(val name: String) : JsExpr()
    data object This : JsExpr()
    class ArrayLit(val elems: List<JsExpr?>) : JsExpr()
    class ObjectLit(val entries: List<Pair<JsExpr, JsExpr>>) : JsExpr()
    class FnExpr(val name: String?, val params: List<JsParam>, val body: List<JsStmt>) : JsExpr()
    class Member(val target: JsExpr, val prop: String) : JsExpr()
    class Index(val target: JsExpr, val key: JsExpr) : JsExpr()
    class Call(val callee: JsExpr, val args: List<JsExpr>) : JsExpr()
    class NewExpr(val callee: JsExpr, val args: List<JsExpr>) : JsExpr()
    class Unary(val op: String, val arg: JsExpr) : JsExpr()
    class Update(val op: String, val prefix: Boolean, val target: JsExpr) : JsExpr()
    class Binary(val op: String, val left: JsExpr, val right: JsExpr) : JsExpr()
    class Logical(val op: String, val left: JsExpr, val right: JsExpr) : JsExpr()
    class Cond(val cond: JsExpr, val thenExpr: JsExpr, val elseExpr: JsExpr) : JsExpr()
    class Assign(val op: String, val target: JsExpr, val value: JsExpr) : JsExpr()
    class Spread(val expr: JsExpr) : JsExpr()
    class Seq(val exprs: List<JsExpr>) : JsExpr()
}

// --- Parser ---

internal class JsParser(src: String) {
    private val tokens = JsLexer(src).tokenize()
    private var idx = 0

    private fun peek(offset: Int = 0): Tok =
        tokens.getOrElse(idx + offset) { tokens.last() }

    private fun advance(): Tok = tokens[idx++]

    private fun match(kind: TokKind): Boolean {
        if (peek().kind == kind) {
            idx++
            return true
        }
        return false
    }

    private fun matchKeyword(kw: String): Boolean {
        val t = peek()
        if (t.kind == TokKind.IDENT && t.text == kw) {
            idx++
            return true
        }
        return false
    }

    private fun isKeyword(kw: String): Boolean {
        val t = peek()
        return t.kind == TokKind.IDENT && t.text == kw
    }

    private fun expect(kind: TokKind): Tok {
        val t = peek()
        if (t.kind != kind) {
            throw IllegalArgumentException("Expected $kind but got ${t.kind} ('${t.text}') at token $idx")
        }
        return advance()
    }

    private fun consumeSemicolon() {
        match(TokKind.SEMI)
    }

    fun parseProgram(): List<JsStmt> {
        val stmts = mutableListOf<JsStmt>()
        while (peek().kind != TokKind.EOF) {
            stmts += parseStmt()
        }
        return stmts
    }

    private fun parseBlockStmts(): List<JsStmt> {
        expect(TokKind.LBRACE)
        val stmts = mutableListOf<JsStmt>()
        while (peek().kind != TokKind.RBRACE && peek().kind != TokKind.EOF) {
            stmts += parseStmt()
        }
        expect(TokKind.RBRACE)
        return stmts
    }

    private fun parseStmt(): JsStmt {
        val t = peek()
        if (t.kind == TokKind.SEMI) {
            advance()
            return JsStmt.Empty
        }
        if (t.kind == TokKind.LBRACE) {
            return JsStmt.Block(parseBlockStmts())
        }
        if (t.kind == TokKind.IDENT && peek(1).kind == TokKind.COLON) {
            val label = advance().text
            advance() // :
            return JsStmt.Labeled(label, parseStmt())
        }
        if (t.kind == TokKind.IDENT) {
            when (t.text) {
                "var" -> {
                    advance()
                    val decls = parseVarDeclarators()
                    consumeSemicolon()
                    return JsStmt.VarDecl(isLexical = false, decls = decls)
                }
                "let", "const" -> {
                    advance()
                    val decls = parseVarDeclarators()
                    consumeSemicolon()
                    return JsStmt.VarDecl(isLexical = true, decls = decls)
                }
                "if" -> return parseIf()
                "for" -> return parseFor()
                "while" -> return parseWhile()
                "do" -> return parseDoWhile()
                "switch" -> return parseSwitch()
                "try" -> return parseTry()
                "return" -> {
                    advance()
                    val v = if (peek().kind == TokKind.SEMI || peek().kind == TokKind.RBRACE ||
                        peek().kind == TokKind.EOF || peek().lineBreakBefore
                    ) {
                        null
                    } else {
                        parseExpr()
                    }
                    consumeSemicolon()
                    return JsStmt.Return(v)
                }
                "throw" -> {
                    advance()
                    val v = parseExpr()
                    consumeSemicolon()
                    return JsStmt.Throw(v)
                }
                "break" -> {
                    advance()
                    val label = if (!peek().lineBreakBefore && peek().kind == TokKind.IDENT) advance().text else null
                    consumeSemicolon()
                    return JsStmt.Break(label)
                }
                "continue" -> {
                    advance()
                    val label = if (!peek().lineBreakBefore && peek().kind == TokKind.IDENT) advance().text else null
                    consumeSemicolon()
                    return JsStmt.Continue(label)
                }
                "function" -> return parseFnDecl()
            }
        }
        val expr = parseExpr()
        consumeSemicolon()
        return JsStmt.ExprStmt(expr)
    }

    private fun parseVarDeclarators(): List<Pair<String, JsExpr?>> {
        val decls = mutableListOf<Pair<String, JsExpr?>>()
        do {
            val name = expect(TokKind.IDENT).text
            val init = if (match(TokKind.EQ)) parseAssign() else null
            decls += name to init
        } while (match(TokKind.COMMA))
        return decls
    }

    private fun parseIf(): JsStmt.If {
        advance()
        expect(TokKind.LPAREN)
        val cond = parseExpr()
        expect(TokKind.RPAREN)
        val thenBranch = parseStmt()
        val elseBranch = if (matchKeyword("else")) parseStmt() else null
        return JsStmt.If(cond, thenBranch, elseBranch)
    }

    private fun parseFor(): JsStmt.For {
        advance()
        expect(TokKind.LPAREN)
        val init: JsStmt? = when {
            peek().kind == TokKind.SEMI -> null
            isKeyword("var") -> {
                advance()
                JsStmt.VarDecl(isLexical = false, decls = parseVarDeclarators())
            }
            isKeyword("let") || isKeyword("const") -> {
                advance()
                JsStmt.VarDecl(isLexical = true, decls = parseVarDeclarators())
            }
            else -> JsStmt.ExprStmt(parseExpr())
        }
        expect(TokKind.SEMI)
        val cond = if (peek().kind == TokKind.SEMI) null else parseExpr()
        expect(TokKind.SEMI)
        val update = if (peek().kind == TokKind.RPAREN) null else parseExpr()
        expect(TokKind.RPAREN)
        val body = parseStmt()
        return JsStmt.For(init, cond, update, body)
    }

    private fun parseWhile(): JsStmt.While {
        advance()
        expect(TokKind.LPAREN)
        val cond = parseExpr()
        expect(TokKind.RPAREN)
        return JsStmt.While(cond, parseStmt())
    }

    private fun parseDoWhile(): JsStmt.DoWhile {
        advance()
        val body = parseStmt()
        if (!matchKeyword("while")) throw IllegalArgumentException("Expected 'while' after do body")
        expect(TokKind.LPAREN)
        val cond = parseExpr()
        expect(TokKind.RPAREN)
        consumeSemicolon()
        return JsStmt.DoWhile(body, cond)
    }

    private fun parseSwitch(): JsStmt.Switch {
        advance()
        expect(TokKind.LPAREN)
        val disc = parseExpr()
        expect(TokKind.RPAREN)
        expect(TokKind.LBRACE)
        val cases = mutableListOf<Pair<JsExpr?, List<JsStmt>>>()
        while (peek().kind != TokKind.RBRACE && peek().kind != TokKind.EOF) {
            val test = when {
                matchKeyword("case") -> {
                    val e = parseExpr()
                    expect(TokKind.COLON)
                    e
                }
                matchKeyword("default") -> {
                    expect(TokKind.COLON)
                    null
                }
                else -> throw IllegalArgumentException("Expected case/default in switch, got ${peek().text}")
            }
            val body = mutableListOf<JsStmt>()
            while (peek().kind != TokKind.RBRACE && peek().kind != TokKind.EOF &&
                !isKeyword("case") && !isKeyword("default")
            ) {
                body += parseStmt()
            }
            cases += test to body
        }
        expect(TokKind.RBRACE)
        return JsStmt.Switch(disc, cases)
    }

    private fun parseTry(): JsStmt.TryCatch {
        advance()
        val tryBlock = parseBlockStmts()
        var catchParam: String? = null
        var catchBlock: List<JsStmt>? = null
        if (matchKeyword("catch")) {
            if (match(TokKind.LPAREN)) {
                catchParam = expect(TokKind.IDENT).text
                expect(TokKind.RPAREN)
            }
            catchBlock = parseBlockStmts()
        }
        val finallyBlock = if (matchKeyword("finally")) parseBlockStmts() else null
        return JsStmt.TryCatch(tryBlock, catchParam, catchBlock, finallyBlock)
    }

    private fun parseParams(): List<JsParam> {
        expect(TokKind.LPAREN)
        val params = mutableListOf<JsParam>()
        while (peek().kind != TokKind.RPAREN && peek().kind != TokKind.EOF) {
            val isRest = match(TokKind.ELLIPSIS)
            val pName = expect(TokKind.IDENT).text
            val defaultExpr = if (!isRest && match(TokKind.EQ)) parseAssign() else null
            params += JsParam(pName, defaultExpr, isRest)
            if (!match(TokKind.COMMA)) break
        }
        expect(TokKind.RPAREN)
        return params
    }

    private fun parseFnDecl(): JsStmt.FnDecl {
        advance()
        val name = expect(TokKind.IDENT).text
        val params = parseParams()
        val body = parseBlockStmts()
        return JsStmt.FnDecl(name, params, body)
    }

    // --- Expressions ---

    private fun parseExpr(): JsExpr {
        val first = parseAssign()
        if (peek().kind != TokKind.COMMA) return first
        val list = mutableListOf(first)
        while (match(TokKind.COMMA)) {
            list += parseAssign()
        }
        return JsExpr.Seq(list)
    }

    private fun parseAssign(): JsExpr {
        // Single-param arrow function: `x => expr`
        if (peek().kind == TokKind.IDENT && peek(1).kind == TokKind.ARROW) {
            val pName = advance().text
            advance() // =>
            val body = if (peek().kind == TokKind.LBRACE) parseBlockStmts() else listOf(JsStmt.Return(parseAssign()))
            return JsExpr.FnExpr(null, listOf(JsParam(pName)), body)
        }
        val left = parseCond()
        val op = when (peek().kind) {
            TokKind.EQ -> "="
            TokKind.PLUS_EQ -> "+="
            TokKind.MINUS_EQ -> "-="
            TokKind.STAR_EQ -> "*="
            TokKind.SLASH_EQ -> "/="
            TokKind.PERCENT_EQ -> "%="
            TokKind.CARET_EQ -> "^="
            TokKind.AMP_EQ -> "&="
            TokKind.PIPE_EQ -> "|="
            else -> return left
        }
        advance()
        val right = parseAssign()
        return JsExpr.Assign(op, left, right)
    }

    private fun parseCond(): JsExpr {
        val test = parseBinary(1)
        if (!match(TokKind.QUESTION)) return test
        val thenExpr = parseAssign()
        expect(TokKind.COLON)
        val elseExpr = parseAssign()
        return JsExpr.Cond(test, thenExpr, elseExpr)
    }

    private fun binaryOpAndPrec(): Pair<String, Int>? {
        val t = peek()
        return when {
            t.kind == TokKind.PIPE_PIPE -> "||" to 1
            t.kind == TokKind.AMP_AMP -> "&&" to 2
            t.kind == TokKind.PIPE -> "|" to 3
            t.kind == TokKind.CARET -> "^" to 4
            t.kind == TokKind.AMP -> "&" to 5
            t.kind == TokKind.EQ_EQ -> "==" to 6
            t.kind == TokKind.BANG_EQ -> "!=" to 6
            t.kind == TokKind.EQ_EQ_EQ -> "===" to 6
            t.kind == TokKind.BANG_EQ_EQ -> "!==" to 6
            t.kind == TokKind.LT -> "<" to 7
            t.kind == TokKind.GT -> ">" to 7
            t.kind == TokKind.LE -> "<=" to 7
            t.kind == TokKind.GE -> ">=" to 7
            isKeyword("in") -> "in" to 7
            isKeyword("instanceof") -> "instanceof" to 7
            t.kind == TokKind.SHL -> "<<" to 8
            t.kind == TokKind.SHR -> ">>" to 8
            t.kind == TokKind.USHR -> ">>>" to 8
            t.kind == TokKind.PLUS -> "+" to 9
            t.kind == TokKind.MINUS -> "-" to 9
            t.kind == TokKind.STAR -> "*" to 10
            t.kind == TokKind.SLASH -> "/" to 10
            t.kind == TokKind.PERCENT -> "%" to 10
            else -> null
        }
    }

    // Precedence-climbing loop keeps Wasm call-stack depth tiny even for deeply nested expressions.
    private fun parseBinary(minPrec: Int): JsExpr {
        var left = parseUnary()
        while (true) {
            val opPrec = binaryOpAndPrec() ?: return left
            if (opPrec.second < minPrec) return left
            val op = opPrec.first
            advance()
            val right = parseBinary(opPrec.second + 1)
            left = if (op == "||" || op == "&&") {
                JsExpr.Logical(op, left, right)
            } else {
                JsExpr.Binary(op, left, right)
            }
        }
    }

    private fun parseUnary(): JsExpr {
        val t = peek()
        when {
            t.kind == TokKind.PLUS_PLUS -> {
                advance()
                return JsExpr.Update("++", prefix = true, target = parseUnary())
            }
            t.kind == TokKind.MINUS_MINUS -> {
                advance()
                return JsExpr.Update("--", prefix = true, target = parseUnary())
            }
            t.kind == TokKind.PLUS -> {
                advance()
                return JsExpr.Unary("+", parseUnary())
            }
            t.kind == TokKind.MINUS -> {
                advance()
                return JsExpr.Unary("-", parseUnary())
            }
            t.kind == TokKind.BANG -> {
                advance()
                return JsExpr.Unary("!", parseUnary())
            }
            t.kind == TokKind.TILDE -> {
                advance()
                return JsExpr.Unary("~", parseUnary())
            }
            isKeyword("typeof") -> {
                advance()
                return JsExpr.Unary("typeof", parseUnary())
            }
            isKeyword("void") -> {
                advance()
                return JsExpr.Unary("void", parseUnary())
            }
            isKeyword("delete") -> {
                advance()
                return JsExpr.Unary("delete", parseUnary())
            }
        }
        return parsePostfix()
    }

    private fun parsePostfix(): JsExpr {
        val expr = parseCallOrMember(allowCall = true)
        if (!peek().lineBreakBefore) {
            if (match(TokKind.PLUS_PLUS)) return JsExpr.Update("++", prefix = false, target = expr)
            if (match(TokKind.MINUS_MINUS)) return JsExpr.Update("--", prefix = false, target = expr)
        }
        return expr
    }

    private fun parseCallOrMember(allowCall: Boolean): JsExpr {
        var expr = if (isKeyword("new")) {
            advance()
            val callee = parseCallOrMember(allowCall = false)
            val args = if (peek().kind == TokKind.LPAREN) parseArgList() else emptyList()
            JsExpr.NewExpr(callee, args)
        } else {
            parsePrimary()
        }
        while (true) {
            expr = when {
                match(TokKind.DOT) -> JsExpr.Member(expr, expect(TokKind.IDENT).text)
                match(TokKind.LBRACK) -> {
                    val key = parseExpr()
                    expect(TokKind.RBRACK)
                    JsExpr.Index(expr, key)
                }
                allowCall && peek().kind == TokKind.LPAREN -> JsExpr.Call(expr, parseArgList())
                else -> return expr
            }
        }
    }

    private fun parseArgList(): List<JsExpr> {
        expect(TokKind.LPAREN)
        val args = mutableListOf<JsExpr>()
        while (peek().kind != TokKind.RPAREN && peek().kind != TokKind.EOF) {
            args += if (match(TokKind.ELLIPSIS)) JsExpr.Spread(parseAssign()) else parseAssign()
            if (!match(TokKind.COMMA)) break
        }
        expect(TokKind.RPAREN)
        return args
    }

    private fun parsePrimary(): JsExpr {
        val t = peek()
        when (t.kind) {
            TokKind.NUM -> {
                advance()
                val num = if (t.text.startsWith("0x", ignoreCase = true)) {
                    t.text.substring(2).toLong(16).toDouble()
                } else {
                    t.text.toDouble()
                }
                return JsExpr.Lit(JsNum(num))
            }
            TokKind.STR -> {
                advance()
                return JsExpr.Lit(JsStr(t.text))
            }
            TokKind.REGEX -> {
                advance()
                return JsExpr.Lit(JsRegex(t.text, t.extra))
            }
            TokKind.TEMPLATE_FULL -> {
                advance()
                return JsExpr.Lit(JsStr(t.text))
            }
            TokKind.TEMPLATE_HEAD -> {
                advance()
                var acc: JsExpr = JsExpr.Lit(JsStr(t.text))
                while (true) {
                    val expr = parseExpr()
                    acc = JsExpr.Binary("+", acc, expr)
                    val next = advance()
                    if (next.text.isNotEmpty()) {
                        acc = JsExpr.Binary("+", acc, JsExpr.Lit(JsStr(next.text)))
                    }
                    if (next.kind == TokKind.TEMPLATE_TAIL || next.kind == TokKind.EOF) break
                }
                return acc
            }
            TokKind.IDENT -> {
                when (t.text) {
                    "true" -> { advance(); return JsExpr.Lit(JsBool(true)) }
                    "false" -> { advance(); return JsExpr.Lit(JsBool(false)) }
                    "null" -> { advance(); return JsExpr.Lit(JsNull) }
                    "this" -> { advance(); return JsExpr.This }
                    "function" -> {
                        advance()
                        val name = if (peek().kind == TokKind.IDENT) advance().text else null
                        val params = parseParams()
                        val body = parseBlockStmts()
                        return JsExpr.FnExpr(name, params, body)
                    }
                    else -> { advance(); return JsExpr.Ident(t.text) }
                }
            }
            TokKind.LPAREN -> {
                // Check for arrow function `(a, b) => ...` or `() => ...`
                val saved = idx
                val arrow = tryParseArrowParams()
                if (arrow != null) {
                    val body = if (peek().kind == TokKind.LBRACE) {
                        parseBlockStmts()
                    } else {
                        listOf(JsStmt.Return(parseAssign()))
                    }
                    return JsExpr.FnExpr(null, arrow, body)
                }
                idx = saved
                advance()
                val inner = parseExpr()
                expect(TokKind.RPAREN)
                return inner
            }
            TokKind.LBRACK -> {
                advance()
                val elems = mutableListOf<JsExpr?>()
                while (peek().kind != TokKind.RBRACK && peek().kind != TokKind.EOF) {
                    if (peek().kind == TokKind.COMMA) {
                        elems += null
                        advance()
                    } else {
                        elems += if (match(TokKind.ELLIPSIS)) JsExpr.Spread(parseAssign()) else parseAssign()
                        if (!match(TokKind.COMMA)) break
                    }
                }
                expect(TokKind.RBRACK)
                return JsExpr.ArrayLit(elems)
            }
            TokKind.LBRACE -> return parseObjectLit()
            else -> throw IllegalArgumentException("Unexpected token ${t.kind} ('${t.text}') at $idx")
        }
    }

    private fun parseObjectLit(): JsExpr.ObjectLit {
        advance()
        val entries = mutableListOf<Pair<JsExpr, JsExpr>>()
        while (peek().kind != TokKind.RBRACE && peek().kind != TokKind.EOF) {
            val tokKind = peek().kind
            val keyExpr: JsExpr = when (tokKind) {
                TokKind.LBRACK -> {
                    advance()
                    val k = parseAssign()
                    expect(TokKind.RBRACK)
                    k
                }
                TokKind.STR, TokKind.NUM, TokKind.IDENT -> JsExpr.Lit(JsStr(advance().text))
                else -> throw IllegalArgumentException("Unexpected object key token: ${peek().text}")
            }
            val valExpr = if (match(TokKind.COLON)) {
                parseAssign()
            } else if (tokKind == TokKind.IDENT && keyExpr is JsExpr.Lit && keyExpr.value is JsStr) {
                JsExpr.Ident(keyExpr.value.value)
            } else {
                throw IllegalArgumentException("Expected COLON after object key")
            }
            entries += keyExpr to valExpr
            if (!match(TokKind.COMMA)) break
        }
        expect(TokKind.RBRACE)
        return JsExpr.ObjectLit(entries)
    }

    private fun tryParseArrowParams(): List<JsParam>? {
        if (peek().kind != TokKind.LPAREN) return null
        advance()
        val params = mutableListOf<JsParam>()
        if (peek().kind != TokKind.RPAREN) {
            while (true) {
                val isRest = match(TokKind.ELLIPSIS)
                if (peek().kind != TokKind.IDENT) return null
                params += JsParam(advance().text, isRest = isRest)
                if (!match(TokKind.COMMA)) break
            }
        }
        if (!match(TokKind.RPAREN)) return null
        if (!match(TokKind.ARROW)) return null
        return params
    }
}

// --- Evaluator ---

private sealed class JsSignal {
    data object Normal : JsSignal()
    class Return(val value: JsVal) : JsSignal()
    class Break(val label: String?) : JsSignal()
    class Continue(val label: String?) : JsSignal()
}

internal class JsVm(private val maxSteps: Int = 500_000) {
    val globalEnv = JsEnv(parent = null, isFunctionScope = true)
    private var steps = 0
    private var callDepth = 0

    init {
        installBuiltins()
    }

    fun resetSteps() {
        steps = 0
        callDepth = 0
    }

    private fun tick() {
        if (++steps > maxSteps) throw JsLimitExceeded()
    }

    fun execute(program: List<JsStmt>) {
        hoistDeclarations(program, globalEnv)
        evalStmts(program, globalEnv, JsUndefined)
    }

    fun invokeFunction(fn: JsVal, thisArg: JsVal = JsUndefined, args: List<JsVal> = emptyList()): JsVal {
        tick()
        if (callDepth >= 64) throw JsThrown(JsStr("RangeError: Maximum call stack size exceeded"))
        callDepth++
        try {
            return when (fn) {
                is JsUserFn -> invokeUserFn(fn, thisArg, args)
                is JsNativeFn -> fn.call(this, thisArg, args)
                else -> throw JsThrown(JsStr("TypeError: value is not a function"))
            }
        } finally {
            callDepth--
        }
    }

    private fun invokeUserFn(fn: JsUserFn, thisArg: JsVal, args: List<JsVal>): JsVal {
        val callEnv = JsEnv(parent = fn.closure, isFunctionScope = true)
        callEnv.declareVar("arguments", JsArr(args.toMutableList()))
        for (i in fn.params.indices) {
            val p = fn.params[i]
            val finalVal = when {
                p.isRest -> JsArr(if (i < args.size) args.subList(i, args.size).toMutableList() else mutableListOf())
                else -> {
                    val argVal = args.getOrNull(i) ?: JsUndefined
                    if (argVal === JsUndefined && p.defaultExpr != null) {
                        evalExpr(p.defaultExpr, callEnv, thisArg)
                    } else {
                        argVal
                    }
                }
            }
            callEnv.declareVar(p.name, finalVal)
        }
        hoistDeclarations(fn.body, callEnv)
        val sig = evalStmts(fn.body, callEnv, thisArg)
        return if (sig is JsSignal.Return) sig.value else JsUndefined
    }

    private fun hoistDeclarations(stmts: List<JsStmt>, env: JsEnv) {
        val stack = ArrayDeque<JsStmt>()
        for (s in stmts) stack.addLast(s)
        while (stack.isNotEmpty()) {
            when (val s = stack.removeFirst()) {
                is JsStmt.FnDecl -> env.declareVar(s.name, JsUserFn(s.params, s.body, env))
                is JsStmt.VarDecl -> if (!s.isLexical) {
                    for (decl in s.decls) {
                        if (!env.vars.containsKey(decl.first)) env.declareVar(decl.first, JsUndefined)
                    }
                }
                is JsStmt.Block -> for (child in s.stmts) stack.addLast(child)
                is JsStmt.Labeled -> stack.addLast(s.stmt)
                is JsStmt.If -> {
                    stack.addLast(s.thenBranch)
                    s.elseBranch?.let { stack.addLast(it) }
                }
                is JsStmt.For -> {
                    s.init?.let { stack.addLast(it) }
                    stack.addLast(s.body)
                }
                is JsStmt.While -> stack.addLast(s.body)
                is JsStmt.DoWhile -> stack.addLast(s.body)
                is JsStmt.Switch -> for (caseEntry in s.cases) for (child in caseEntry.second) stack.addLast(child)
                is JsStmt.TryCatch -> {
                    for (child in s.tryBlock) stack.addLast(child)
                    s.catchBlock?.forEach { stack.addLast(it) }
                    s.finallyBlock?.forEach { stack.addLast(it) }
                }
                else -> {}
            }
        }
    }

    private fun evalStmts(stmts: List<JsStmt>, env: JsEnv, thisVal: JsVal): JsSignal {
        for (s in stmts) {
            val sig = evalStmt(s, env, thisVal)
            if (sig !is JsSignal.Normal) return sig
        }
        return JsSignal.Normal
    }

    private fun evalStmt(stmt: JsStmt, env: JsEnv, thisVal: JsVal): JsSignal {
        tick()
        return when (stmt) {
            is JsStmt.Empty -> JsSignal.Normal
            is JsStmt.FnDecl -> JsSignal.Normal // already hoisted
            is JsStmt.Block -> {
                val blockEnv = JsEnv(env, isFunctionScope = false)
                evalStmts(stmt.stmts, blockEnv, thisVal)
            }
            is JsStmt.Labeled -> {
                val sig = evalStmt(stmt.stmt, env, thisVal)
                if (sig is JsSignal.Break && sig.label == stmt.label) JsSignal.Normal else sig
            }
            is JsStmt.VarDecl -> {
                for (decl in stmt.decls) {
                    val name = decl.first
                    val init = decl.second
                    val v = init?.let { evalExpr(it, env, thisVal) } ?: JsUndefined
                    if (stmt.isLexical) {
                        env.declareLexical(name, v)
                    } else if (init != null || !env.functionScope().vars.containsKey(name)) {
                        env.declareVar(name, v)
                    }
                }
                JsSignal.Normal
            }
            is JsStmt.ExprStmt -> {
                evalExpr(stmt.expr, env, thisVal)
                JsSignal.Normal
            }
            is JsStmt.If -> {
                val cond = toBool(evalExpr(stmt.cond, env, thisVal))
                if (cond) {
                    evalStmt(stmt.thenBranch, env, thisVal)
                } else if (stmt.elseBranch != null) {
                    evalStmt(stmt.elseBranch, env, thisVal)
                } else {
                    JsSignal.Normal
                }
            }
            is JsStmt.For -> {
                val loopEnv = JsEnv(env, isFunctionScope = false)
                stmt.init?.let { evalStmt(it, loopEnv, thisVal) }
                while (stmt.cond == null || toBool(evalExpr(stmt.cond, loopEnv, thisVal))) {
                    tick()
                    when (val sig = evalStmt(stmt.body, loopEnv, thisVal)) {
                        is JsSignal.Normal -> {}
                        is JsSignal.Return -> return sig
                        is JsSignal.Break -> if (sig.label == null) break else return sig
                        is JsSignal.Continue -> if (sig.label != null) return sig
                    }
                    stmt.update?.let { evalExpr(it, loopEnv, thisVal) }
                }
                JsSignal.Normal
            }
            is JsStmt.While -> {
                while (toBool(evalExpr(stmt.cond, env, thisVal))) {
                    tick()
                    when (val sig = evalStmt(stmt.body, env, thisVal)) {
                        is JsSignal.Normal -> {}
                        is JsSignal.Return -> return sig
                        is JsSignal.Break -> if (sig.label == null) break else return sig
                        is JsSignal.Continue -> if (sig.label != null) return sig
                    }
                }
                JsSignal.Normal
            }
            is JsStmt.DoWhile -> {
                do {
                    tick()
                    when (val sig = evalStmt(stmt.body, env, thisVal)) {
                        is JsSignal.Normal -> {}
                        is JsSignal.Return -> return sig
                        is JsSignal.Break -> if (sig.label == null) break else return sig
                        is JsSignal.Continue -> if (sig.label != null) return sig
                    }
                } while (toBool(evalExpr(stmt.cond, env, thisVal)))
                JsSignal.Normal
            }
            is JsStmt.Switch -> evalSwitch(stmt, env, thisVal)
            is JsStmt.TryCatch -> evalTryCatch(stmt, env, thisVal)
            is JsStmt.Return -> JsSignal.Return(stmt.value?.let { evalExpr(it, env, thisVal) } ?: JsUndefined)
            is JsStmt.Throw -> throw JsThrown(evalExpr(stmt.value, env, thisVal))
            is JsStmt.Break -> JsSignal.Break(stmt.label)
            is JsStmt.Continue -> JsSignal.Continue(stmt.label)
        }
    }

    private fun evalSwitch(stmt: JsStmt.Switch, env: JsEnv, thisVal: JsVal): JsSignal {
        val disc = evalExpr(stmt.disc, env, thisVal)
        var matchedIdx = -1
        var defaultIdx = -1
        for (i in stmt.cases.indices) {
            val testExpr = stmt.cases[i].first
            if (testExpr == null) {
                defaultIdx = i
            } else if (matchedIdx < 0 && strictEquals(disc, evalExpr(testExpr, env, thisVal))) {
                matchedIdx = i
                break
            }
        }
        val startIdx = if (matchedIdx >= 0) matchedIdx else defaultIdx
        if (startIdx < 0) return JsSignal.Normal
        for (i in startIdx until stmt.cases.size) {
            when (val sig = evalStmts(stmt.cases[i].second, env, thisVal)) {
                is JsSignal.Normal -> {}
                is JsSignal.Break -> return if (sig.label == null) JsSignal.Normal else sig
                else -> return sig
            }
        }
        return JsSignal.Normal
    }

    private fun evalTryCatch(stmt: JsStmt.TryCatch, env: JsEnv, thisVal: JsVal): JsSignal {
        val result = try {
            evalStmts(stmt.tryBlock, JsEnv(env, isFunctionScope = false), thisVal)
        } catch (e: JsThrown) {
            if (stmt.catchBlock == null) {
                stmt.finallyBlock?.let { evalStmts(it, JsEnv(env, isFunctionScope = false), thisVal) }
                throw e
            }
            val catchEnv = JsEnv(env, isFunctionScope = false)
            stmt.catchParam?.let { catchEnv.declareLexical(it, e.thrown) }
            evalStmts(stmt.catchBlock, catchEnv, thisVal)
        }
        val fin = stmt.finallyBlock?.let { evalStmts(it, JsEnv(env, isFunctionScope = false), thisVal) }
        return if (fin != null && fin !is JsSignal.Normal) fin else result
    }

    private fun evalArrayLit(expr: JsExpr.ArrayLit, env: JsEnv, thisVal: JsVal): JsArr {
        val items = mutableListOf<JsVal>()
        for (el in expr.elems) {
            when (el) {
                null -> items += JsUndefined
                is JsExpr.Spread -> {
                    val v = evalExpr(el.expr, env, thisVal)
                    if (v is JsArr) items.addAll(v.items) else items += v
                }
                else -> items += evalExpr(el, env, thisVal)
            }
        }
        return JsArr(items)
    }

    private fun evalExpr(expr: JsExpr, env: JsEnv, thisVal: JsVal): JsVal {
        tick()
        return when (expr) {
            is JsExpr.Lit -> expr.value
            is JsExpr.This -> thisVal
            is JsExpr.Ident -> env.get(expr.name)
            is JsExpr.ArrayLit -> evalArrayLit(expr, env, thisVal)
            is JsExpr.ObjectLit -> {
                val map = linkedMapOf<String, JsVal>()
                for (entry in expr.entries) {
                    val key = toJsString(evalExpr(entry.first, env, thisVal))
                    map[key] = evalExpr(entry.second, env, thisVal)
                }
                JsObj(map)
            }
            is JsExpr.FnExpr -> {
                val fnEnv = if (expr.name != null) JsEnv(env, isFunctionScope = false) else env
                val fn = JsUserFn(expr.params, expr.body, fnEnv)
                if (expr.name != null) fnEnv.declareLexical(expr.name, fn)
                fn
            }
            is JsExpr.Member -> getProperty(evalExpr(expr.target, env, thisVal), expr.prop)
            is JsExpr.Index -> {
                val target = evalExpr(expr.target, env, thisVal)
                val key = evalExpr(expr.key, env, thisVal)
                getIndexed(target, key)
            }
            is JsExpr.Call -> evalCall(expr, env, thisVal)
            is JsExpr.NewExpr -> {
                val callee = evalExpr(expr.callee, env, thisVal)
                val args = expr.args.map { evalExpr(it, env, thisVal) }
                invokeFunction(callee, JsObj(), args)
            }
            is JsExpr.Unary -> evalUnary(expr, env, thisVal)
            is JsExpr.Update -> evalUpdate(expr, env, thisVal)
            is JsExpr.Binary -> evalBinary(expr, env, thisVal)
            is JsExpr.Logical -> {
                val left = evalExpr(expr.left, env, thisVal)
                if (expr.op == "&&") {
                    if (!toBool(left)) left else evalExpr(expr.right, env, thisVal)
                } else {
                    if (toBool(left)) left else evalExpr(expr.right, env, thisVal)
                }
            }
            is JsExpr.Cond -> {
                if (toBool(evalExpr(expr.cond, env, thisVal))) {
                    evalExpr(expr.thenExpr, env, thisVal)
                } else {
                    evalExpr(expr.elseExpr, env, thisVal)
                }
            }
            is JsExpr.Assign -> evalAssign(expr, env, thisVal)
            is JsExpr.Spread -> evalExpr(expr.expr, env, thisVal)
            is JsExpr.Seq -> {
                var last: JsVal = JsUndefined
                for (e in expr.exprs) last = evalExpr(e, env, thisVal)
                last
            }
        }
    }

    private fun evalCall(expr: JsExpr.Call, env: JsEnv, thisVal: JsVal): JsVal {
        val target = when (val c = expr.callee) {
            is JsExpr.Member -> {
                val recv = evalExpr(c.target, env, thisVal)
                recv to getProperty(recv, c.prop)
            }
            is JsExpr.Index -> {
                val recv = evalExpr(c.target, env, thisVal)
                val key = evalExpr(c.key, env, thisVal)
                recv to getIndexed(recv, key)
            }
            else -> JsUndefined to evalExpr(c, env, thisVal)
        }
        val args = mutableListOf<JsVal>()
        for (a in expr.args) {
            if (a is JsExpr.Spread) {
                val v = evalExpr(a.expr, env, thisVal)
                if (v is JsArr) args.addAll(v.items) else args += v
            } else {
                args += evalExpr(a, env, thisVal)
            }
        }
        return invokeFunction(target.second, target.first, args)
    }

    private fun evalUnary(expr: JsExpr.Unary, env: JsEnv, thisVal: JsVal): JsVal {
        if (expr.op == "typeof") {
            val v = if (expr.arg is JsExpr.Ident && !env.has(expr.arg.name)) {
                JsUndefined
            } else {
                evalExpr(expr.arg, env, thisVal)
            }
            return JsStr(
                when (v) {
                    is JsUndefined -> "undefined"
                    is JsNull, is JsArr, is JsObj, is JsDate, is JsRegex -> "object"
                    is JsBool -> "boolean"
                    is JsNum -> "number"
                    is JsStr -> "string"
                    is JsUserFn, is JsNativeFn -> "function"
                },
            )
        }
        if (expr.op == "delete") {
            when (val target = expr.arg) {
                is JsExpr.Member -> (evalExpr(target.target, env, thisVal) as? JsObj)?.props?.remove(target.prop)
                is JsExpr.Index -> {
                    val obj = evalExpr(target.target, env, thisVal)
                    val k = evalExpr(target.key, env, thisVal)
                    if (obj is JsObj) obj.props.remove(toJsString(k))
                }
                else -> {}
            }
            return JsBool(true)
        }
        val v = evalExpr(expr.arg, env, thisVal)
        return when (expr.op) {
            "+" -> JsNum(toNumber(v))
            "-" -> JsNum(-toNumber(v))
            "!" -> JsBool(!toBool(v))
            "~" -> JsNum(toInt32(toNumber(v)).inv().toDouble())
            "void" -> JsUndefined
            else -> JsUndefined
        }
    }

    private fun evalUpdate(expr: JsExpr.Update, env: JsEnv, thisVal: JsVal): JsVal {
        val delta = if (expr.op == "++") 1.0 else -1.0
        val oldNum = toNumber(readTarget(expr.target, env, thisVal))
        val newVal = JsNum(oldNum + delta)
        writeTarget(expr.target, newVal, env, thisVal)
        return if (expr.prefix) newVal else JsNum(oldNum)
    }

    private fun evalAssign(expr: JsExpr.Assign, env: JsEnv, thisVal: JsVal): JsVal {
        val target = expr.target
        if (expr.op == "=") {
            val evaluatedTarget = resolveWriteSlot(target, env, thisVal)
            val rhs = evalExpr(expr.value, env, thisVal)
            evaluatedTarget.second(rhs)
            return rhs
        }
        val slot = resolveWriteSlot(target, env, thisVal)
        val cur = slot.first()
        val rhs = evalExpr(expr.value, env, thisVal)
        val next = when (expr.op) {
            "+=" -> jsAdd(cur, rhs)
            "-=" -> JsNum(toNumber(cur) - toNumber(rhs))
            "*=" -> JsNum(toNumber(cur) * toNumber(rhs))
            "/=" -> JsNum(toNumber(cur) / toNumber(rhs))
            "%=" -> JsNum(toNumber(cur) % toNumber(rhs))
            "^=" -> JsNum((toInt32(toNumber(cur)) xor toInt32(toNumber(rhs))).toDouble())
            "&=" -> JsNum((toInt32(toNumber(cur)) and toInt32(toNumber(rhs))).toDouble())
            "|=" -> JsNum((toInt32(toNumber(cur)) or toInt32(toNumber(rhs))).toDouble())
            else -> rhs
        }
        slot.second(next)
        return next
    }

    private fun resolveWriteSlot(
        target: JsExpr,
        env: JsEnv,
        thisVal: JsVal,
    ): Pair<() -> JsVal, (JsVal) -> Unit> = when (target) {
        is JsExpr.Ident -> ({ env.get(target.name) }) to ({ v -> env.set(target.name, v) })
        is JsExpr.Member -> {
            val obj = evalExpr(target.target, env, thisVal)
            ({ getProperty(obj, target.prop) }) to ({ v -> setProperty(obj, target.prop, v) })
        }
        is JsExpr.Index -> {
            val obj = evalExpr(target.target, env, thisVal)
            val key = evalExpr(target.key, env, thisVal)
            ({ getIndexed(obj, key) }) to ({ v -> setIndexed(obj, key, v) })
        }
        else -> throw JsThrown(JsStr("ReferenceError: invalid assignment target"))
    }

    private fun readTarget(target: JsExpr, env: JsEnv, thisVal: JsVal): JsVal =
        evalExpr(target, env, thisVal)

    private fun writeTarget(target: JsExpr, value: JsVal, env: JsEnv, thisVal: JsVal) {
        resolveWriteSlot(target, env, thisVal).second(value)
    }

    private fun evalBinary(expr: JsExpr.Binary, env: JsEnv, thisVal: JsVal): JsVal {
        val l = evalExpr(expr.left, env, thisVal)
        val r = evalExpr(expr.right, env, thisVal)
        return when (expr.op) {
            "+" -> jsAdd(l, r)
            "-" -> JsNum(toNumber(l) - toNumber(r))
            "*" -> JsNum(toNumber(l) * toNumber(r))
            "/" -> JsNum(toNumber(l) / toNumber(r))
            "%" -> JsNum(toNumber(l) % toNumber(r))
            "<<" -> JsNum((toInt32(toNumber(l)) shl (toInt32(toNumber(r)) and 0x1F)).toDouble())
            ">>" -> JsNum((toInt32(toNumber(l)) shr (toInt32(toNumber(r)) and 0x1F)).toDouble())
            ">>>" -> JsNum((toInt32(toNumber(l)) ushr (toInt32(toNumber(r)) and 0x1F)).toUInt().toDouble())
            "&" -> JsNum((toInt32(toNumber(l)) and toInt32(toNumber(r))).toDouble())
            "|" -> JsNum((toInt32(toNumber(l)) or toInt32(toNumber(r))).toDouble())
            "^" -> JsNum((toInt32(toNumber(l)) xor toInt32(toNumber(r))).toDouble())
            "===" -> JsBool(strictEquals(l, r))
            "!==" -> JsBool(!strictEquals(l, r))
            "==" -> JsBool(looseEquals(l, r))
            "!=" -> JsBool(!looseEquals(l, r))
            "<" -> JsBool(jsCompare(l, r) < 0)
            "<=" -> JsBool(jsCompare(l, r) <= 0)
            ">" -> JsBool(jsCompare(r, l) < 0)
            ">=" -> JsBool(jsCompare(r, l) <= 0)
            "in" -> {
                val key = toJsString(l)
                JsBool(
                    when (r) {
                        is JsObj -> key in r.props
                        is JsArr -> key.toIntOrNull()?.let { it in 0 until r.items.size } == true
                        else -> false
                    },
                )
            }
            else -> JsUndefined
        }
    }

    private fun jsCompare(l: JsVal, r: JsVal): Int {
        if (l is JsStr && r is JsStr) return l.value.compareTo(r.value)
        val a = toNumber(l)
        val b = toNumber(r)
        if (a.isNaN() || b.isNaN()) return 1 // neither < nor <= holds when comparing NaN
        return when {
            a < b -> -1
            a > b -> 1
            else -> 0
        }
    }

    private fun jsAdd(l: JsVal, r: JsVal): JsVal {
        if (l is JsStr || r is JsStr || l is JsArr || r is JsArr || l is JsObj || r is JsObj) {
            return JsStr(toJsString(l) + toJsString(r))
        }
        return JsNum(toNumber(l) + toNumber(r))
    }

    private fun getIndexed(target: JsVal, key: JsVal): JsVal {
        if (target is JsNull || target is JsUndefined) {
            throw JsThrown(JsStr("TypeError: cannot read property of null/undefined"))
        }
        if (target is JsArr) {
            val idx = keyToArrayIndex(key)
            if (idx != null) {
                return target.items.getOrElse(idx) { JsUndefined }
            }
        }
        if (target is JsStr) {
            val idx = keyToArrayIndex(key)
            if (idx != null) {
                return if (idx in target.value.indices) JsStr(target.value[idx].toString()) else JsUndefined
            }
        }
        return getProperty(target, toJsString(key))
    }

    private fun setIndexed(target: JsVal, key: JsVal, value: JsVal) {
        if (target is JsNull || target is JsUndefined) {
            throw JsThrown(JsStr("TypeError: cannot set property of null/undefined"))
        }
        if (target is JsArr) {
            val idx = keyToArrayIndex(key)
            if (idx != null && idx >= 0) {
                while (target.items.size <= idx) target.items += JsUndefined
                target.items[idx] = value
                return
            }
        }
        setProperty(target, toJsString(key), value)
    }

    private fun setProperty(target: JsVal, prop: String, value: JsVal) {
        when (target) {
            is JsNull, is JsUndefined -> throw JsThrown(JsStr("TypeError: cannot set '$prop' of null/undefined"))
            is JsObj -> target.props[prop] = value
            is JsArr -> {
                if (prop == "length") {
                    val newLen = toInt32(toNumber(value)).coerceAtLeast(0)
                    while (target.items.size > newLen) target.items.removeAt(target.items.lastIndex)
                    while (target.items.size < newLen) target.items += JsUndefined
                }
            }
            else -> {}
        }
    }

    private fun getProperty(target: JsVal, prop: String): JsVal = when (target) {
        is JsNull, is JsUndefined -> throw JsThrown(JsStr("TypeError: cannot read '$prop' of null/undefined"))
        is JsObj -> target.props[prop] ?: JsUndefined
        is JsArr -> getArrayProperty(target, prop)
        is JsStr -> getStringProperty(target, prop)
        is JsUserFn, is JsNativeFn -> getFunctionProperty(target, prop)
        is JsDate -> when (prop) {
            "getTime", "valueOf" -> JsNativeFn { _, _, _ -> JsNum(target.epochMs) }
            else -> JsUndefined
        }
        else -> JsUndefined
    }

    private fun getArrayProperty(arr: JsArr, prop: String): JsVal = when (prop) {
        "length" -> JsNum(arr.items.size.toDouble())
        "push" -> JsNativeFn { _, _, args ->
            arr.items.addAll(args)
            JsNum(arr.items.size.toDouble())
        }
        "pop" -> JsNativeFn { _, _, _ ->
            if (arr.items.isEmpty()) JsUndefined else arr.items.removeAt(arr.items.lastIndex)
        }
        "shift" -> JsNativeFn { _, _, _ ->
            if (arr.items.isEmpty()) JsUndefined else arr.items.removeAt(0)
        }
        "unshift" -> JsNativeFn { _, _, args ->
            for (i in args.indices.reversed()) arr.items.add(0, args[i])
            JsNum(arr.items.size.toDouble())
        }
        "reverse" -> JsNativeFn { _, _, _ ->
            arr.items.reverse()
            arr
        }
        "join" -> JsNativeFn { _, _, args ->
            val sep = if (args.isEmpty() || args[0] === JsUndefined) "," else toJsString(args[0])
            JsStr(joinArraySafe(arr, sep, mutableListOf()))
        }
        "indexOf" -> JsNativeFn { _, _, args ->
            val needle = args.getOrElse(0) { JsUndefined }
            val fromRaw = if (args.size >= 2) toInt32(toNumber(args[1])) else 0
            val start = if (fromRaw < 0) (arr.items.size + fromRaw).coerceAtLeast(0) else fromRaw
            var found = -1
            for (i in start until arr.items.size) {
                if (strictEquals(arr.items[i], needle)) {
                    found = i
                    break
                }
            }
            JsNum(found.toDouble())
        }
        "splice" -> JsNativeFn { _, _, args ->
            val size = arr.items.size
            if (args.isEmpty()) return@JsNativeFn JsArr()
            val rawStart = toInt32(toNumber(args[0]))
            val start = if (rawStart < 0) max(size + rawStart, 0) else min(rawStart, size)
            val deleteCount = if (args.size < 2) {
                size - start
            } else {
                toInt32(toNumber(args[1])).coerceIn(0, size - start)
            }
            val removed = mutableListOf<JsVal>()
            repeat(deleteCount) { removed += arr.items.removeAt(start) }
            if (args.size > 2) {
                for (i in 2 until args.size) {
                    arr.items.add(start + (i - 2), args[i])
                }
            }
            JsArr(removed)
        }
        "slice" -> JsNativeFn { _, _, args ->
            val size = arr.items.size
            val rawStart = if (args.isEmpty() || args[0] === JsUndefined) 0 else toInt32(toNumber(args[0]))
            val rawEnd = if (args.size < 2 || args[1] === JsUndefined) size else toInt32(toNumber(args[1]))
            val start = if (rawStart < 0) max(size + rawStart, 0) else min(rawStart, size)
            val end = if (rawEnd < 0) max(size + rawEnd, 0) else min(rawEnd, size)
            if (end <= start) JsArr() else JsArr(arr.items.subList(start, end).toMutableList())
        }
        "forEach" -> JsNativeFn { vm, _, args ->
            val cb = args.getOrElse(0) { JsUndefined }
            val cbThis = args.getOrElse(1) { JsUndefined }
            val snapshotLen = arr.items.size
            for (i in 0 until snapshotLen) {
                if (i >= arr.items.size) break
                vm.invokeFunction(cb, cbThis, listOf(arr.items[i], JsNum(i.toDouble()), arr))
            }
            JsUndefined
        }
        "concat" -> JsNativeFn { _, _, args ->
            val out = arr.items.toMutableList()
            for (a in args) {
                if (a is JsArr) out.addAll(a.items) else out += a
            }
            JsArr(out)
        }
        else -> JsUndefined
    }

    private fun getStringProperty(str: JsStr, prop: String): JsVal = when (prop) {
        "length" -> JsNum(str.value.length.toDouble())
        "split" -> JsNativeFn { _, _, args ->
            if (args.isEmpty() || args[0] === JsUndefined) {
                JsArr(mutableListOf(str))
            } else {
                val sep = toJsString(args[0])
                val parts = if (sep.isEmpty()) {
                    str.value.map { JsStr(it.toString()) }
                } else {
                    str.value.split(sep).map { JsStr(it) }
                }
                JsArr(parts.toMutableList())
            }
        }
        "indexOf" -> JsNativeFn { _, _, args ->
            val needle = toJsString(args.getOrElse(0) { JsUndefined })
            val from = if (args.size >= 2) toInt32(toNumber(args[1])).coerceAtLeast(0) else 0
            JsNum(str.value.indexOf(needle, from).toDouble())
        }
        "slice" -> JsNativeFn { _, _, args ->
            val size = str.value.length
            val rawStart = if (args.isEmpty() || args[0] === JsUndefined) 0 else toInt32(toNumber(args[0]))
            val rawEnd = if (args.size < 2 || args[1] === JsUndefined) size else toInt32(toNumber(args[1]))
            val start = if (rawStart < 0) max(size + rawStart, 0) else min(rawStart, size)
            val end = if (rawEnd < 0) max(size + rawEnd, 0) else min(rawEnd, size)
            JsStr(if (end <= start) "" else str.value.substring(start, end))
        }
        "substring" -> JsNativeFn { _, _, args ->
            val size = str.value.length
            val a = if (args.isEmpty() || args[0] === JsUndefined) 0 else toInt32(toNumber(args[0])).coerceIn(0, size)
            val b = if (args.size < 2 || args[1] === JsUndefined) size else toInt32(toNumber(args[1])).coerceIn(0, size)
            val start = min(a, b)
            val end = max(a, b)
            JsStr(str.value.substring(start, end))
        }
        "charCodeAt" -> JsNativeFn { _, _, args ->
            val idx = if (args.isEmpty()) 0 else toInt32(toNumber(args[0]))
            JsNum(if (idx in str.value.indices) str.value[idx].code.toDouble() else Double.NaN)
        }
        "startsWith" -> JsNativeFn { _, _, args ->
            val prefix = toJsString(args.getOrElse(0) { JsUndefined })
            val pos = if (args.size >= 2) toInt32(toNumber(args[1])).coerceAtLeast(0) else 0
            JsBool(str.value.startsWith(prefix, pos))
        }
        "replace" -> JsNativeFn { _, _, args ->
            val search = args.getOrElse(0) { JsUndefined }
            val repl = toJsString(args.getOrElse(1) { JsUndefined })
            val out = if (search is JsRegex) {
                val r = Regex(search.pattern)
                if ('g' in search.flags) r.replace(str.value, repl) else r.replaceFirst(str.value, repl)
            } else {
                str.value.replaceFirst(toJsString(search), repl)
            }
            JsStr(out)
        }
        "toString" -> JsNativeFn { _, _, _ -> str }
        else -> JsUndefined
    }

    private fun getFunctionProperty(fn: JsVal, prop: String): JsVal = when (prop) {
        "call" -> JsNativeFn { vm, _, args ->
            val thisArg = args.getOrElse(0) { JsUndefined }
            val callArgs = if (args.size > 1) args.subList(1, args.size) else emptyList()
            vm.invokeFunction(fn, thisArg, callArgs)
        }
        "apply" -> JsNativeFn { vm, _, args ->
            val thisArg = args.getOrElse(0) { JsUndefined }
            val callArgs = (args.getOrNull(1) as? JsArr)?.items ?: emptyList()
            vm.invokeFunction(fn, thisArg, callArgs)
        }
        else -> JsUndefined
    }

    private fun installBuiltins() {
        globalEnv.declareVar("undefined", JsUndefined)
        globalEnv.declareVar("NaN", JsNum(Double.NaN))
        globalEnv.declareVar("Infinity", JsNum(Double.POSITIVE_INFINITY))

        val stringObj = JsObj(
            linkedMapOf(
                "fromCharCode" to JsNativeFn { _, _, args ->
                    val sb = StringBuilder(args.size)
                    for (a in args) {
                        sb.append((toInt32(toNumber(a)) and 0xFFFF).toChar())
                    }
                    JsStr(sb.toString())
                },
            ),
        )
        globalEnv.declareVar("String", stringObj)

        val dateFn = JsNativeFn { _, _, args ->
            val raw = args.firstOrNull()
            val ms = when (raw) {
                is JsStr -> parseJsDateMs(raw.value)
                is JsNum -> raw.value
                else -> Double.NaN
            }
            JsDate(ms)
        }
        globalEnv.declareVar("Date", dateFn)

        val objectObj = JsObj(
            linkedMapOf(
                "assign" to JsNativeFn { _, _, args ->
                    val target = args.firstOrNull() as? JsObj ?: return@JsNativeFn JsObj()
                    for (i in 1 until args.size) {
                        val src = args[i] as? JsObj ?: continue
                        target.props.putAll(src.props)
                    }
                    target
                },
                "keys" to JsNativeFn { _, _, args ->
                    val obj = args.firstOrNull() as? JsObj ?: return@JsNativeFn JsArr()
                    JsArr(obj.props.keys.mapTo(mutableListOf()) { JsStr(it) })
                },
            ),
        )
        globalEnv.declareVar("Object", objectObj)

        val mathObj = JsObj(
            linkedMapOf(
                "floor" to JsNativeFn { _, _, args -> JsNum(floor(toNumber(args.getOrElse(0) { JsUndefined }))) },
                "abs" to JsNativeFn { _, _, args -> JsNum(abs(toNumber(args.getOrElse(0) { JsUndefined }))) },
                "pow" to JsNativeFn { _, _, args ->
                    JsNum(toNumber(args.getOrElse(0) { JsUndefined }).pow(toNumber(args.getOrElse(1) { JsUndefined })))
                },
            ),
        )
        globalEnv.declareVar("Math", mathObj)

        globalEnv.declareVar(
            "encodeURIComponent",
            JsNativeFn { _, _, args ->
                JsStr(toJsString(args.getOrElse(0) { JsUndefined }).encodeURLParameter())
            },
        )
        globalEnv.declareVar(
            "decodeURIComponent",
            JsNativeFn { _, _, args ->
                JsStr(decodeQueryComponentSafe(toJsString(args.getOrElse(0) { JsUndefined })))
            },
        )
    }

    companion object {
        fun toBool(v: JsVal): Boolean = when (v) {
            is JsUndefined, is JsNull -> false
            is JsBool -> v.value
            is JsNum -> !v.value.isNaN() && v.value != 0.0
            is JsStr -> v.value.isNotEmpty()
            is JsDate, is JsRegex, is JsArr, is JsObj, is JsUserFn, is JsNativeFn -> true
        }

        fun toNumber(v: JsVal): Double = when (v) {
            is JsUndefined -> Double.NaN
            is JsNull -> 0.0
            is JsBool -> if (v.value) 1.0 else 0.0
            is JsNum -> v.value
            is JsDate -> v.epochMs
            is JsStr -> {
                val t = v.value.trim()
                if (t.isEmpty()) 0.0 else t.toDoubleOrNull() ?: Double.NaN
            }
            is JsArr -> if (v.items.isEmpty()) 0.0 else toJsString(v).trim().toDoubleOrNull() ?: Double.NaN
            else -> Double.NaN
        }

        fun toInt32(d: Double): Int {
            if (d.isNaN() || d.isInfinite() || d == 0.0) return 0
            val truncated = truncate(d)
            val mod = truncated % 4294967296.0
            val wrapped = if (mod < 0.0) mod + 4294967296.0 else mod
            val longVal = wrapped.toLong()
            return if (longVal >= 2147483648L) (longVal - 4294967296L).toInt() else longVal.toInt()
        }

        fun toJsString(v: JsVal, visited: MutableList<JsArr> = mutableListOf()): String = when (v) {
            is JsUndefined -> "undefined"
            is JsNull -> "null"
            is JsBool -> if (v.value) "true" else "false"
            is JsNum -> formatJsNum(v.value)
            is JsStr -> v.value
            is JsDate -> formatJsNum(v.epochMs)
            is JsArr -> joinArraySafe(v, ",", visited)
            else -> "[object Object]"
        }

        private fun joinArraySafe(arr: JsArr, sep: String, visited: MutableList<JsArr>): String {
            if (visited.any { it === arr }) return ""
            visited += arr
            return try {
                arr.items.joinToString(sep) { el ->
                    if (el === JsNull || el === JsUndefined) "" else toJsString(el, visited)
                }
            } finally {
                visited.removeAt(visited.lastIndex)
            }
        }

        private fun formatJsNum(d: Double): String {
            if (d.isNaN()) return "NaN"
            if (d.isInfinite()) return if (d > 0) "Infinity" else "-Infinity"
            if (d == 0.0) return "0"
            val asLong = d.toLong()
            return if (asLong.toDouble() == d) asLong.toString() else d.toString()
        }

        fun keyToArrayIndex(key: JsVal): Int? = when (key) {
            is JsNum -> {
                val i = key.value.toInt()
                if (!key.value.isNaN() && i.toDouble() == key.value && i >= 0) i else null
            }
            is JsStr -> key.value.toIntOrNull()?.takeIf { it >= 0 && it.toString() == key.value }
            else -> null
        }

        fun strictEquals(a: JsVal, b: JsVal): Boolean = when (a) {
            is JsUndefined -> b is JsUndefined
            is JsNull -> b is JsNull
            is JsBool -> b is JsBool && a.value == b.value
            is JsNum -> b is JsNum && a.value == b.value
            is JsStr -> b is JsStr && a.value == b.value
            else -> a === b
        }

        fun looseEquals(a: JsVal, b: JsVal): Boolean = when {
            strictEquals(a, b) -> true
            (a is JsNull && b is JsUndefined) || (a is JsUndefined && b is JsNull) -> true
            a is JsNum && b is JsStr -> a.value == toNumber(b)
            a is JsStr && b is JsNum -> toNumber(a) == b.value
            a is JsBool -> looseEquals(JsNum(if (a.value) 1.0 else 0.0), b)
            b is JsBool -> looseEquals(a, JsNum(if (b.value) 1.0 else 0.0))
            else -> false
        }

        @OptIn(ExperimentalTime::class)
        fun parseJsDateMs(raw: String): Double {
            val trimmed = raw.trim()
            runCatching { Instant.parse(trimmed).toEpochMilliseconds().toDouble() }
                .getOrNull()?.let { return it }
            // Fallback for ISO-like strings with spaces instead of 'T'
            val normalized = trimmed.replace(' ', 'T')
            return runCatching { Instant.parse(normalized).toEpochMilliseconds().toDouble() }
                .getOrElse { Double.NaN }
        }
    }
}
