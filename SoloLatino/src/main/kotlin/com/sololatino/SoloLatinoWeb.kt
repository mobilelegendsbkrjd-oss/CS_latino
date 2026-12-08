package com.sololatino

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

internal class SoloLatinoBlockedException(message: String) : Exception(message)
internal class SoloLatinoBrowserRejectedException(message: String) : Exception(message)

internal object SoloLatinoWeb {
    const val HOME = "https://sololatino.net/"
    private const val CHUNK = 120_000
    private const val LOAD_TIMEOUT_MS = 45_000L
    internal const val SCRIPT_TIMEOUT_MS = 90_000L
    private val mutex = Mutex()

    @Volatile private var context: Context? = null
    @Volatile private var activity: Activity? = null
    @Volatile private var view: WebView? = null
    @Volatile internal var origin: String? = null
    @Volatile internal var interceptedStream: String? = null
    @Volatile internal var interceptedHeaders: Map<String, String> = emptyMap()

    private val STREAM_REGEX = Regex(
        """(?i)(\.m3u8|\.mp4|\.mpd)(\?|$)|urlset/master\.txt|/master\.txt|/master\.m3u8""",
    )

    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

    @Volatile private var userAgent: String? = null
    @Volatile private var alternativeUserAgent = false
    @Volatile internal var forceReload = false

    internal fun normalizeUrl(url: String): String {
        val noHash = url.substringBefore("#")
        val mark = noHash.indexOf('?')
        val base = (if (mark >= 0) noHash.substring(0, mark) else noHash).trimEnd('/')
        val query = if (mark >= 0) noHash.substring(mark + 1) else ""
        val params = query.split('&').filter { it.isNotBlank() }.sorted().joinToString("&")
        return if (params.isEmpty()) base else "$base?$params"
    }

    private fun currentUserAgent(): String {
        userAgent?.let { return it }
        val system = runCatching { WebSettings.getDefaultUserAgent(appContext()) }.getOrNull().orEmpty()
        val clean = system.replace("; wv", "").replace("Version/4.0 ", "")
        val chosen = if (alternativeUserAgent || clean.isBlank()) DESKTOP_USER_AGENT else clean
        userAgent = chosen
        return chosen
    }

    internal fun browserUserAgent(): String = currentUserAgent()

    internal fun useAlternativeUserAgent() {
        alternativeUserAgent = true
        userAgent = DESKTOP_USER_AGENT
        view?.settings?.userAgentString = DESKTOP_USER_AGENT
        forceReload = true
        Log.w(TAG, "Se prueba con el user-agent de escritorio")
    }

    fun attach(ctx: Context) {
        if (context == null) context = ctx.applicationContext
        if (activity == null) activity = ctx as? Activity
    }

    suspend fun <T> withBrowser(block: suspend (SoloLatinoBrowser) -> T): T =
        mutex.withLock { block(SoloLatinoBrowser()) }

    private fun appContext(): Context =
        context ?: CloudStreamApp.context ?: error("No hay contexto de Android para el WebView")

    @SuppressLint("SetJavaScriptEnabled")
    private fun createView(): WebView {
        val web = WebView(appContext())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = currentUserAgent()
        web.settings.blockNetworkImage = true
        web.settings.loadsImagesAutomatically = false
        web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        web.setBackgroundColor(0)
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                origin = originOf(url.orEmpty())
            }

            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?,
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (STREAM_REGEX.containsMatchIn(url)) {
                    interceptedStream = url
                    interceptedHeaders = request.getRequestHeaders()
                        ?.filterKeys {
                            it.equals("Referer", true) ||
                                    it.equals("Origin", true) ||
                                    it.equals("Cookie", true)
                        }
                        ?.mapKeys { it.key.lowercase() }
                        ?: emptyMap()
                }
                return null
            }

            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?, error: WebResourceError?,
            ) {}
        }
        view = web
        attachToWindow(web)
        return web
    }

    private fun attachToWindow(web: WebView) {
        runCatching {
            val activity = activity ?: return@runCatching
            web.visibility = View.INVISIBLE
            activity.addContentView(web, ViewGroup.LayoutParams(1, 1))
        }
    }

    private suspend fun ensureView(): WebView = withContext(Dispatchers.Main) {
        view ?: createView()
    }

    internal suspend fun load(
        url: String, headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        repeat(2) { attempt ->
            if (loadOnce(url, headers, timeoutMs)) return true
            if (attempt == 0) delay(800L)
        }
        return false
    }

    internal suspend fun loadOnce(
        url: String, headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        val web = ensureView()
        val started = System.currentTimeMillis()
        val previous = runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty()
        val previousDoc = runCatching {
            decode(evalRaw("String(performance.timeOrigin||0)"))
        }.getOrNull().orEmpty()
        withContext(Dispatchers.Main) {
            if (headers.isEmpty()) web.loadUrl(url) else web.loadUrl(url, headers)
        }
        val target = url.substringBefore("#")
        val deadline = started + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(150)
            val state = runCatching {
                decode(evalRaw(
                    "String(performance.timeOrigin||0)+" +
                            "String.fromCharCode(1)+location.href+" +
                            "String.fromCharCode(1)+document.readyState"
                ))
            }.getOrNull().orEmpty()
            val parts = state.split('\u0001')
            if (parts.size < 3) continue
            val docId = parts[0]
            val href = parts[1]
            val ready = parts[2]
            if (ready != "interactive" && ready != "complete") continue
            if (normalizeUrl(href) == normalizeUrl(target)) {
                val reloaded = docId.isNotBlank() && docId != previousDoc
                if (!forceReload || reloaded || System.currentTimeMillis() - started > 3_000) {
                    origin = originOf(href)
                    Log.d(TAG, "load ok (${System.currentTimeMillis() - started} ms): $url")
                    return true
                }
                continue
            }
            if (href.isNotBlank() && normalizeUrl(href) != normalizeUrl(previous) && href != "about:blank") {
                origin = originOf(href)
                Log.d(TAG, "load ok (redirige a $href): $url")
                return true
            }
        }
        Log.w(TAG, "load timeout: $url")
        return false
    }

    internal suspend fun pageUrl(): String =
        runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty()

    internal suspend fun navigateReal(url: String): Boolean {
        val web = ensureView()
        withContext(Dispatchers.Main) {
            web.evaluateJavascript("location.href=${JSONObject.quote(url)};1") { }
        }
        val target = url.substringBefore("#")
        val path = target.substringAfter("://").substringAfter('/')
        val deadline = System.currentTimeMillis() + LOAD_TIMEOUT_MS
        var arrived = false
        while (System.currentTimeMillis() < deadline) {
            delay(250)
            val current = runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty()
            if (normalizeUrl(current) == normalizeUrl(target) || current.contains(path)) {
                arrived = true; break
            }
        }
        if (!arrived) { Log.w(TAG, "navigateReal: no se llegó a $url"); return false }
        val fullDeadline = minOf(deadline, System.currentTimeMillis() + 15_000)
        while (System.currentTimeMillis() < fullDeadline) {
            val ready = runCatching { decode(evalRaw("document.readyState")) }.getOrNull().orEmpty()
            if (ready == "complete") {
                origin = originOf(runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty())
                return true
            }
            delay(200)
        }
        val ready = runCatching { decode(evalRaw("document.readyState")) }.getOrNull().orEmpty()
        if (ready == "interactive" || ready == "complete") {
            origin = originOf(runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty())
            return true
        }
        return false
    }

    internal suspend fun navigateWithReferer(url: String, refererUrl: String): Boolean {
        if (!navigateReal(refererUrl)) return false
        return navigateReal(url)
    }

    internal suspend fun loadIframe(
        origin: String, url: String, sandboxed: Boolean = false,
    ): Boolean {
        val web = ensureView()
        val sandbox = if (sandboxed) " sandbox=\"allow-same-origin\"" else ""
        val html = "<!doctype html><html><head><meta charset=\"utf-8\"></head>" +
                "<body style=\"margin:0;background:#000\">" +
                "<iframe id=\"player\" src=\"${escapeAttribute(url)}\"$sandbox " +
                "style=\"border:0;width:100%;height:100vh\"></iframe>" +
                "</body></html>"
        withContext(Dispatchers.Main) {
            web.loadDataWithBaseURL(origin, html, "text/html", "utf-8", null)
        }
        this.origin = origin
        return true
    }

    private fun escapeAttribute(value: String): String {
        val amp = 38.toChar(); val quote = 34.toChar()
        val less = 60.toChar(); val greater = 62.toChar()
        return value
            .replace(amp.toString(), "$amp" + "amp;")
            .replace(quote.toString(), "$amp" + "quot;")
            .replace(less.toString(), "$amp" + "lt;")
            .replace(greater.toString(), "$amp" + "gt;")
    }

    private suspend fun evalRaw(script: String): String = withContext(Dispatchers.Main) {
        val web = ensureView()
        suspendCancellableCoroutine { cont ->
            web.evaluateJavascript(script) { result ->
                if (cont.isActive) cont.resume(result ?: "null")
            }
        }
    }

    internal suspend fun evalAsync(script: String): String {
        evalRaw(
            "window.__slOk=false;window.__slVal=null;" +
                    "Promise.resolve().then(function(){return (" + script + ");})" +
                    ".then(function(v){window.__slVal=(v===undefined||v===null)?'':String(v);window.__slOk=true;}," +
                    "function(e){window.__slVal='__SL_ERROR__'+(e&&e.message?e.message:String(e));window.__slOk=true;});1;"
        )
        val deadline = System.currentTimeMillis() + SCRIPT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (evalRaw("window.__slOk===true") == "true") {
                val value = readValue()
                if (value.startsWith("__SL_ERROR__"))
                    throw IllegalStateException(value.removePrefix("__SL_ERROR__"))
                return value
            }
            delay(100)
        }
        throw IllegalStateException("El script de la página no respondió a tiempo")
    }

    private suspend fun readValue(): String {
        val length = evalRaw("String(window.__slVal||'').length").trim().toIntOrNull() ?: 0
        if (length <= CHUNK) return decode(evalRaw("window.__slVal||''"))
        val out = StringBuilder(length)
        var index = 0
        while (index < length) {
            val end = minOf(index + CHUNK, length)
            out.append(decode(evalRaw("window.__slVal.slice($index,$end)")))
            index = end
        }
        return out.toString()
    }

    private fun decode(raw: String): String {
        val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        return value?.toString().orEmpty()
    }

    private fun originOf(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val scheme = uri.scheme ?: return url
        val authority = uri.authority ?: return url
        return "$scheme://$authority"
    }

    internal const val TAG = "SoloLatino"
}

internal class SoloLatinoFetch(val status: Int, val ok: Boolean, val body: String)
internal class SoloLatinoPage(val dom: String, val html: String)

internal class SoloLatinoBrowser internal constructor() {

    suspend fun html(url: String, waitSelector: String? = null): String {
        ensureOrigin(url)
        val current = SoloLatinoWeb.pageUrl()
        val target = url.substringBefore("#")
        if (SoloLatinoWeb.normalizeUrl(current) == SoloLatinoWeb.normalizeUrl(target)) {
            val dom = readStableDom(waitSelector)
            if (dom.isNotBlank()) {
                checkBlocked(dom, url); return dom
            }
        }
        val response = fetch(url)
        if (response.ok) { checkBlocked(response.body, url); return response.body }
        val dom = runCatching { navigateAndRead(url, waitSelector) }.getOrNull().orEmpty()
        if (dom.isNotBlank()) { checkBlocked(dom, url); return dom }
        throw SoloLatinoBlockedException("sololatino.net respondió HTTP ${response.status} a $url")
    }

    private fun checkBlocked(body: String, url: String) {
        if (body.contains("Sorry, you have been blocked") ||
            body.contains("Attention Required! | Cloudflare") ||
            body.contains("cf-browser-verification")
        ) throw SoloLatinoBlockedException("Cloudflare ha bloqueado el acceso a $url")
        if (body.contains("Navegador no compatible") || body.contains(" navegador no compatible"))
            throw SoloLatinoBrowserRejectedException("sololatino.net no acepta el navegador embebido ($url)")
    }

    private suspend fun navigateAndRead(url: String, waitSelector: String? = null): String {
        if (!SoloLatinoWeb.navigateReal(url)) return ""
        return readStableDom(waitSelector)
    }

    private suspend fun readStableDom(waitSelector: String? = null): String {
        var last = ""; var stable = 0
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            val dom = runCatching { eval("document.documentElement.outerHTML") }.getOrNull().orEmpty()
            if (dom.isNotBlank()) {
                if (dom == last) stable++ else stable = 0
                last = dom
                if (waitSelector == null) { if (stable >= 1) return dom }
                else if (hasElement(waitSelector)) return dom
            }
            delay(350)
        }
        return last
    }

    private suspend fun hasElement(selector: String): Boolean {
        val count = runCatching {
            eval("document.querySelectorAll(${JSONObject.quote(selector)}).length")
        }.getOrNull().orEmpty().trim()
        return count.toIntOrNull()?.let { it > 0 } ?: false
    }

    suspend fun navigate(url: String, headers: Map<String, String> = emptyMap()): SoloLatinoPage {
        if (!SoloLatinoWeb.load(url, headers))
            throw SoloLatinoBlockedException("No se pudo cargar $url en el navegador")
        val dom = runCatching { eval("document.documentElement.outerHTML") }.getOrNull().orEmpty()
        val response = runCatching { fetch(url) }.getOrNull()
        return SoloLatinoPage(dom, response?.body.orEmpty())
    }

    suspend fun navigateFrom(url: String, refererUrl: String): SoloLatinoPage {
        if (!SoloLatinoWeb.navigateWithReferer(url, refererUrl))
            throw SoloLatinoBlockedException("No se pudo cargar $url en el navegador")
        val dom = runCatching { eval("document.documentElement.outerHTML") }.getOrNull().orEmpty()
        return SoloLatinoPage(dom, "")
    }

    suspend fun loadPlayerIframe(origin: String, url: String): String {
        if (!SoloLatinoWeb.loadIframe(origin, url, sandboxed = true))
            throw SoloLatinoBlockedException("No se pudo cargar el reproductor $url")
        val deadline = System.currentTimeMillis() + SoloLatinoWeb.SCRIPT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching {
                eval(
                    "(()=>{try{const f=document.getElementById('player');" +
                            "if(!f||!f.contentDocument)return 'sin iframe';" +
                            "const d=f.contentDocument;" +
                            "return (d.readyState||'?')+'|'+(d.documentElement?d.documentElement.outerHTML.length:0);" +
                            "}catch(e){return 'error: '+e.message;}})()"
                )
            }.getOrNull().orEmpty()
            if (state.startsWith("complete|")) {
                val html = runCatching {
                    eval(
                        "(()=>{try{const f=document.getElementById('player');" +
                                "return f.contentDocument.documentElement.outerHTML;}" +
                                "catch(e){return '';}})()"
                    )
                }.getOrNull().orEmpty()
                if (html.isNotBlank()) return html
            }
            delay(300)
        }
        return ""
    }

    suspend fun eval(script: String): String = SoloLatinoWeb.evalAsync(script)

    suspend fun post(
        url: String, body: String,
        contentType: String = "application/x-www-form-urlencoded;charset=UTF-8",
        headers: Map<String, String> = emptyMap(),
    ): String {
        val response = fetch(url, "POST", body, headers + ("Content-Type" to contentType))
        if (!response.ok) throw SoloLatinoBlockedException("HTTP ${response.status} al pedir $url")
        return response.body
    }

    private suspend fun fetch(
        url: String, method: String = "GET", body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): SoloLatinoFetch {
        val script = buildString {
            append("(async()=>{try{")
            append("const r=await fetch(").append(JSONObject.quote(url)).append(",{")
            append("method:").append(JSONObject.quote(method))
            append(",credentials:'include',cache:'no-store'")
            if (body != null) append(",body:").append(JSONObject.quote(body))
            if (headers.isNotEmpty()) {
                append(",headers:{")
                headers.entries.forEachIndexed { index, entry ->
                    if (index > 0) append(",")
                    append(JSONObject.quote(entry.key)).append(":")
                        .append(JSONObject.quote(entry.value))
                }
                append("}")
            }
            append("});const t=await r.text();")
            append("return JSON.stringify({status:r.status,ok:r.ok,body:t});")
            append("}catch(e){return JSON.stringify({status:0,ok:false,body:String(e)});}})()")
        }
        val raw = eval(script)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw SoloLatinoBlockedException("Respuesta ilegible del navegador: $raw")
        return SoloLatinoFetch(
            status = json.optInt("status"),
            ok = json.optBoolean("ok"),
            body = json.optString("body"),
        )
    }

    private suspend fun ensureOrigin(url: String) {
        val target = originOf(url)
        if (SoloLatinoWeb.origin == target && !SoloLatinoWeb.forceReload) return
        val page = if (url == SoloLatinoWeb.HOME) SoloLatinoWeb.HOME else url
        if (!SoloLatinoWeb.load(page))
            throw SoloLatinoBlockedException("No se pudo cargar $page en el navegador")
        SoloLatinoWeb.forceReload = false
    }

    private fun originOf(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val scheme = uri.scheme ?: return url
        val authority = uri.authority ?: return url
        return "$scheme://$authority"
    }
}