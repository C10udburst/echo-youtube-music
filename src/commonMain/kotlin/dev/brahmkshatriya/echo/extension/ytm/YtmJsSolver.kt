package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoWebView
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.WebViewTask
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class YtmCipherInput(
    val url: String,
    val sp: String = "",
    val s: String = "",
)

private val queryNRegex = Regex("""([?&]n=)([^&#]+)""")
private const val MAX_N_CACHE_ENTRIES = 128

internal fun extractUrlNParam(url: String): String? =
    queryNRegex.find(url)?.groupValues?.get(2)?.takeIf { it.isNotBlank() }

internal fun replaceUrlNParam(url: String, transformedN: String): String {
    val match = queryNRegex.find(url) ?: return url
    val encoded = transformedN.encodeURLParameter()
    return url.replaceRange(match.range, "${match.groupValues[1]}$encoded")
}

/**
 * Extracts raw `(url, sp, s)` from a YouTube adaptiveFormat object so either the hidden WebView
 * `base.js` solver or the pure-Kotlin cipher fallback can resolve it.
 */
internal fun extractCipherInput(formatObj: JsonObject): YtmCipherInput? {
    formatObj.str("url")?.takeIf { it.isNotBlank() }?.let { directUrl ->
        return YtmCipherInput(url = directUrl)
    }
    val rawCipher = formatObj.str("signatureCipher")?.takeIf { it.isNotBlank() }
        ?: formatObj.str("cipher")?.takeIf { it.isNotBlank() }
        ?: return null
    var rawUrl: String? = null
    var rawSig = ""
    var sigParam = "sig"
    for (pair in rawCipher.split('&')) {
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
    return YtmCipherInput(url = baseUrl, sp = sigParam, s = rawSig)
}

/**
 * Normalizes a YouTube `base.js` URL to a same-origin path when hosted on `music.youtube.com`
 * or `www.youtube.com` so the hidden WebView at `https://music.youtube.com/robots.txt` fetches
 * it same-origin and hits Chromium's HTTP disk cache on subsequent tracks.
 */
internal fun toSameOriginPlayerPath(jsUrl: String): String {
    val idx = jsUrl.indexOf("/s/player/")
    return if (idx >= 0) jsUrl.substring(idx) else jsUrl
}

/**
 * Builds the DocumentEnd JavaScript payload run inside a hidden WebView at
 * `https://music.youtube.com/robots.txt`. It fetches YouTube's `base.js` (same-origin, cached by
 * Chromium after the first call), exports YouTube's internal URL builder (`WG(url, sp, s)`), and
 * solves both `signatureCipher` (`s` -> `sig`) and the `n` anti-bot challenge in one batch.
 */
internal fun buildBaseJsSolverScript(jsPath: String, inputs: List<YtmCipherInput>): String {
    val inputsJson = buildJsonArray {
        for (item in inputs) {
            add(
                buildJsonObject {
                    put("u", item.url)
                    put("sp", item.sp)
                    put("s", item.s)
                },
            )
        }
    }.toString()
    val encodedPath = JsonPrimitive(jsPath).toString()
    return """
(function(){
  if (window.__echoYtmSolved) return;
  window.__echoYtmSolved = true;
  var sent = false;
  function send(obj) {
    if (sent) return;
    sent = true;
    try { window.__echoYtmResult = obj; } catch (e) {}
    try { window.webviewKmp.postMessage(JSON.stringify(obj)); } catch (e) {}
  }
  var timer = setTimeout(function(){ send({ error: "js_timeout" }); }, 12000);
  (async function(){
    try {
      var resp = await fetch($encodedPath, { credentials: "omit" });
      if (!resp.ok) { send({ error: "fetch_" + resp.status }); return; }
      var js = await resp.text();
      var m = js.match(/([a-zA-Z0-9_\u0024]+)=function\(([a-zA-Z0-9_\u0024]+),([a-zA-Z0-9_\u0024]+)="",([a-zA-Z0-9_\u0024]+)=""\)\{\2=new\s+[a-zA-Z0-9_.\u0024]+\(\2,!0\);\2\.set\("alr","yes"\)/);
      if (!m) { send({ error: "no_url_builder" }); return; }
      var fnName = m[1];
      var tailIdx = js.lastIndexOf("})(_yt_player)");
      if (tailIdx < 0) { send({ error: "no_iife_end" }); return; }
      var patched = js.slice(0, tailIdx) + ";g.__echo_wg=" + fnName + ";" + js.slice(tailIdx);
      (0, eval)(patched);
      var wg = window._yt_player && window._yt_player.__echo_wg;
      if (typeof wg !== "function") { send({ error: "wg_not_fn" }); return; }
      var inputs = $inputsJson;
      var out = [];
      var urlMethod = null;
      for (var i = 0; i < inputs.length; i++) {
        var item = inputs[i];
        try {
          var obj = wg(item.u, item.sp || "", item.s || "");
          if (!urlMethod && obj) {
            var proto = Object.getPrototypeOf(obj);
            var keys = Object.getOwnPropertyNames(proto);
            for (var j = 0; j < keys.length; j++) {
              var k = keys[j];
              if (k === "constructor") continue;
              try {
                var v = obj[k]();
                if (typeof v === "string" && v.indexOf("https://") === 0) {
                  urlMethod = k;
                  break;
                }
              } catch (_) {}
            }
          }
          var solved = (urlMethod && obj && typeof obj[urlMethod] === "function") ? obj[urlMethod]() : null;
          out.push(typeof solved === "string" && solved.indexOf("https://") === 0 ? solved : null);
        } catch (_) {
          out.push(null);
        }
      }
      send({ urls: out });
    } catch (err) {
      send({ error: String(err && err.message ? err.message : err) });
    } finally {
      clearTimeout(timer);
    }
  })();
})();
    """.trimIndent()
}

/**
 * Solves `signatureCipher` + `n` challenge URLs via Echo's hidden WebView running YouTube's own
 * `base.js`, with an in-memory `n`-transform cache (per `jsUrl`) so repeat solves with the same
 * `n` parameter complete in 0 ms using pure Kotlin.
 */
internal class YtmJsSolver(
    private val webView: EchoWebView?,
    private val logger: EchoLogger?,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var cachedJsUrl: String? = null
    private val nCache = linkedMapOf<String, String>()

    private fun parseSolverPayload(raw: String?): JsonObject? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
        val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
        if (parsed is JsonObject) return parsed
        val unwrapped = (parsed as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return runCatching { json.parseToJsonElement(unwrapped) as? JsonObject }.getOrNull()
    }

    private fun ensureJsUrl(jsUrl: String) {
        if (cachedJsUrl != jsUrl) {
            cachedJsUrl = jsUrl
            nCache.clear()
        }
    }

    private fun cacheN(origN: String, solvedN: String) {
        if (origN == solvedN) return
        if (nCache.size >= MAX_N_CACHE_ENTRIES) {
            nCache.keys.firstOrNull()?.let { nCache.remove(it) }
        }
        nCache[origN] = solvedN
    }

    private fun trySolveLocally(
        input: YtmCipherInput,
        cipher: YtmPlayerCipher?,
    ): String? {
        val origN = extractUrlNParam(input.url)
        val transformedN = if (origN != null) nCache[origN] ?: return null else null
        var resolved = if (transformedN != null) replaceUrlNParam(input.url, transformedN) else input.url
        if (input.s.isNotBlank()) {
            val steps = cipher?.steps?.takeIf { it.isNotEmpty() } ?: return null
            val sig = decipherSignature(input.s, steps)
            val sp = input.sp.ifBlank { "sig" }
            val sep = if ('?' in resolved) '&' else '?'
            resolved = "$resolved$sep${sp.encodeURLParameter()}=${sig.encodeURLParameter()}"
        }
        return resolved
    }

    suspend fun solveBatch(
        jsUrl: String,
        inputs: List<YtmCipherInput>,
        cipher: YtmPlayerCipher?,
    ): List<String?> {
        if (inputs.isEmpty()) return emptyList()
        ensureJsUrl(jsUrl)

        val localAttempt = inputs.map { trySolveLocally(it, cipher) }
        if (localAttempt.all { it != null }) {
            return localAttempt
        }

        val runner = webView ?: return localAttempt
        val jsPath = toSameOriginPlayerPath(jsUrl)
        val script = buildBaseJsSolverScript(jsPath, inputs)
        val result = try {
            runner.run(
                WebViewTask(
                    url = "${YtmClients.ORIGIN}/robots.txt",
                    userAgent = YtmClients.USER_AGENT_WEB,
                    profile = WebProfile.Persistent("ytm-js-solver"),
                    interactive = false,
                    userScripts = listOf(script),
                    awaitPostMessage = true,
                    evaluateJsOnStop = "(function(){ return window.__echoYtmResult || null; })()",
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger?.warn("YTM WebView JS solver failed: ${e.message}")
            return localAttempt
        }

        val payload = parseSolverPayload(result.jsResult)
            ?: result.messages.lastOrNull()?.let(::parseSolverPayload)
        if (payload == null) {
            logger?.warn(
                "YTM WebView JS solver returned no payload (jsResult=${result.jsResult != null}, messages=${result.messages.size})",
            )
            return localAttempt
        }
        payload.str("error")?.let { err ->
            logger?.warn("YTM WebView JS solver error: $err")
            return localAttempt
        }
        val urlsArr = payload["urls"] as? JsonArray ?: return localAttempt
        return inputs.mapIndexed { idx, input ->
            val solved = (urlsArr.getOrNull(idx) as? JsonPrimitive)?.contentOrNull?.takeIf {
                it.startsWith("https://")
            }
            if (solved != null) {
                val origN = extractUrlNParam(input.url)
                val solvedN = extractUrlNParam(solved)
                if (origN != null && solvedN != null) {
                    cacheN(origN, solvedN)
                }
            }
            solved ?: localAttempt[idx]
        }
    }
}
