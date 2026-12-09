package com.sololatino

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.select.Elements
import java.io.ByteArrayOutputStream
import java.net.URLEncoder

internal enum class SoloLatinoKind { HLS, MP4, EMBED }

internal data class SoloLatinoLink(
    val name: String,
    val url: String,
    val kind: SoloLatinoKind,
    val referer: String?,
    val headers: Map<String, String> = emptyMap(),
)

internal object SoloLatinoPlayer {
    private const val BASE = "https://sololatino.net"
    private const val PLAYER = "https://player.pelisserieshoy.com"
    private const val MAX_REQUEST_ATTEMPTS = 2

    private val TOKEN_REGEX = Regex("""_t\s*=\s*'([^']+)'""")
    private val CONTENT_REGEX = Regex("""_qc\s*=\s*"([^"]*)"""")
    private val SHARDS_REGEX = Regex("""_qk\s*=\s*\[([^\]]*)]""")

    private class Server(val label: String, val url: String, val type: String)
    private class PlayerPlan(
        val sessionToken: String, val contentId: String,
        val signedToken: String, val proof: String,
    )
    private class Resolution(val links: List<SoloLatinoLink>, val failures: Map<String, String>)

    suspend fun resolve(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): List<SoloLatinoLink> {
        android.util.Log.d("SoloLatino", "[Player] resolve() INICIO: $pageUrl")
        val started = System.currentTimeMillis()
        var error: Throwable? = null
        val failures = LinkedHashMap<String, String>()

        val web = runCatching {
            android.util.Log.d("SoloLatino", "[Player] entrando a resolveWeb")
            resolveWeb(pageUrl, subtitleCallback, callback)
        }.onFailure {
            android.util.Log.e("SoloLatino", "[Player] resolveWeb falló: ${it.message}", it)
            error = it
        }.getOrNull()

        android.util.Log.d("SoloLatino", "[Player] resolveWeb devolvió: ${web?.links?.size ?: "null"} enlaces")

        if (web != null) {
            failures.putAll(web.failures)
            if (web.links.isNotEmpty()) {
                android.util.Log.d(SoloLatinoWeb.TAG,
                    "resueltos ${web.links.size} enlaces en ${System.currentTimeMillis() - started} ms: " +
                            web.links.joinToString { it.name })
                return web.links
            }
        }

        val http = runCatching {
            android.util.Log.d("SoloLatino", "[Player] entrando a resolveHttp (fallback)")
            resolveHttp(pageUrl, subtitleCallback, callback)
        }.onFailure {
            if (error == null) error = it
            android.util.Log.e("SoloLatino", "[Player] resolveHttp falló: ${it.message}", it)
        }.getOrDefault(emptyList())

        android.util.Log.d("SoloLatino", "[Player] resolveHttp devolvió: ${http.size} enlaces")
        if (http.isNotEmpty()) return http

        val reasons = failures.entries.joinToString("; ") { "${it.key}: ${it.value}" }
        val detail = when {
            error?.message?.isNotBlank() == true -> ": ${error.message}"
            reasons.isNotBlank() -> ": $reasons"
            else -> ""
        }
        throw IllegalStateException("No se han encontrado enlaces en $pageUrl$detail")
    }

    private suspend fun resolveWeb(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Resolution = SoloLatinoWeb.withBrowser { browser ->
        android.util.Log.d(SoloLatinoWeb.TAG, "[resolveWeb] withBrowser OK, cargando $pageUrl")
        val html = browser.html(pageUrl)
        android.util.Log.d(SoloLatinoWeb.TAG, "[resolveWeb] html=${html.length} chars")
        val buttons = Jsoup.parse(html).select("button.server-btn")
        android.util.Log.d(SoloLatinoWeb.TAG, "[resolveWeb] buttons=${buttons.size}")

        val servers = resolveServers(browser, buttons)
        android.util.Log.d(SoloLatinoWeb.TAG,
            "[resolveWeb] servidores: " + servers.joinToString { "${it.label}=${it.url.take(70)}" })

        val ordered = servers.sortedBy { if (it.url.contains("embed69")) 0 else 1 }
        val links = LinkedHashMap<String, SoloLatinoLink>()
        val failures = LinkedHashMap<String, String>()

        for (server in ordered) {
            if (server.url.isBlank()) continue
            try {
                for (link in resolveWebUrl(browser, server, pageUrl, subtitleCallback, callback)) {
                    links.putIfAbsent(link.url, link)
                }
            } catch (e: Exception) {
                val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                failures[server.label] = reason
                android.util.Log.w(SoloLatinoWeb.TAG, "servidor ${server.label} falló: $reason")
            }
        }
        Resolution(links.values.toList(), failures)
    }

    private suspend fun resolveServers(
        browser: SoloLatinoBrowser, buttons: Elements,
    ): List<Server> {
        val items = JSONArray()
        for (button in buttons) {
            val label = button.text().trim().ifEmpty { "Principal" }
            val resolved = button.attr("data-resolved-url").trim()
            if (resolved.isNotBlank()) {
                items.put(JSONObject().put("label", label)
                    .put("resolved", resolved).put("type", button.attr("data-resolved-type").trim()))
                continue
            }
            val token = button.attr("data-player-token").trim()
            if (token.isBlank()) continue
            items.put(JSONObject().put("label", label).put("token", token)
                .put("shield", SoloLatinoShield.render(token)))
        }
        if (items.length() == 0) return emptyList()

        val script = """
            (async()=>{const items=JSON.parse(${JSONObject.quote(items.toString())});
            const xsrf=(document.cookie.split(';').map(s=>s.trim()).find(s=>s.indexOf('XSRF-TOKEN=')===0)||'').substring(10);
            const out=[];
            for(const it of items){
              if(it.resolved){out.push({label:it.label,url:it.resolved,type:it.type||''});continue;}
              try{
                const r=await fetch('/api/player-url',{method:'POST',credentials:'include',
                  headers:{'Accept':'application/json, text/plain, */*','Content-Type':'application/json',
                           'X-Requested-With':'XMLHttpRequest','X-XSRF-TOKEN':xsrf,'X-SL-Render':it.shield},
                  body:JSON.stringify({t:it.token})});
                const t=await r.text();let j=null;try{j=JSON.parse(t)}catch(e){}
                out.push({label:it.label,url:(j&&j.url)||'',type:(j&&j.type)||'',status:r.status});
              }catch(e){out.push({label:it.label,url:'',type:'',status:0});}
            }
            return JSON.stringify(out);})()
        """.trimIndent()

        val raw = runCatching { browser.eval(script) }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val servers = ArrayList<Server>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            servers.add(Server(
                label = item.optString("label").ifBlank { "Principal" },
                url = item.optString("url").trim(),
                type = item.optString("type").trim(),
            ))
        }
        return servers
    }

    private suspend fun resolveWebUrl(
        browser: SoloLatinoBrowser,
        server: Server,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): List<SoloLatinoLink> {
        val absolute = absolute(server.url)
        if (absolute.isBlank()) return emptyList()
        return when {
            absolute.contains("pelisserieshoy") -> resolvePlayerWeb(browser, absolute)
            absolute.contains("embed69") -> resolveEmbed69(absolute, pageUrl, subtitleCallback, callback)
            absolute.contains("re.sololatino.net") -> resolveFembed(browser, absolute, pageUrl)
            server.type.equals("mp4", true) || absolute.endsWith(".mp4") -> listOf(
                SoloLatinoLink(server.label, absolute, SoloLatinoKind.MP4, pageUrl))
            server.type.equals("hls", true) || server.type.equals("m3u8", true) ||
                    absolute.endsWith(".m3u8") -> listOf(
                SoloLatinoLink(server.label, absolute, SoloLatinoKind.HLS, pageUrl))
            else -> emptyList()
        }
    }

    private suspend fun resolveEmbed69(
        url: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): List<SoloLatinoLink> {
        val servers = Embed69.resolve(url, pageUrl, fixHosts = false)
        if (servers.isEmpty()) return emptyList()

        val results = LinkedHashMap<String, SoloLatinoLink>()
        for (server in servers) {
            val playerUrl = server.url
            val label = server.name
            val lang = if (label.contains("SUB", true)) "SUB" else "LAT"
            try {
                when {
                    playerUrl.contains("morencius") ||
                            playerUrl.contains("minochinos") ||
                            playerUrl.contains("vidhide") ||
                            playerUrl.contains("mivalyo") ||
                            playerUrl.contains("dinisglows") ||
                            playerUrl.contains("dhtpre") -> {
                        MinochinosExtractorV2().withLanguage(lang)
                            .getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                                results.putIfAbsent(link.url, SoloLatinoLink(
                                    "$lang [Vidhide]", link.url, SoloLatinoKind.HLS,
                                    link.referer, link.headers))
                            }
                    }
                    playerUrl.contains("hglink") ||
                            playerUrl.contains("swdyu") ||
                            playerUrl.contains("cybervynx") ||
                            playerUrl.contains("dumbalag") ||
                            playerUrl.contains("streamwish") -> {
                        HglinkToCineMM()
                            .getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                                results.putIfAbsent(link.url, SoloLatinoLink(
                                    "$lang [Streamwish]", link.url, SoloLatinoKind.HLS,
                                    link.referer, link.headers))
                            }
                    }
                    playerUrl.contains("voe.") -> {
                        VoeExtractor().withLanguage(lang)
                            .getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                                results.putIfAbsent(link.url, SoloLatinoLink(
                                    "$lang [Voe]", link.url, SoloLatinoKind.HLS,
                                    link.referer, link.headers))
                            }
                    }
                    playerUrl.contains("dood") || playerUrl.contains("do7go") -> {
                        DoodExtractor().getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                            results.putIfAbsent(link.url, SoloLatinoLink(
                                "$lang [Dood]", link.url, SoloLatinoKind.HLS,
                                link.referer, link.headers))
                        }
                    }
                    playerUrl.contains("filemoon") -> {
                        FileMoonSx().withLanguage(lang)
                            .getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                                results.putIfAbsent(link.url, SoloLatinoLink(
                                    "$lang [Filemoon]", link.url, SoloLatinoKind.HLS,
                                    link.referer, link.headers))
                            }
                    }
                    playerUrl.contains("f75s") -> {
                        F75s().withLanguage(lang)
                            .getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                                results.putIfAbsent(link.url, SoloLatinoLink(
                                    "$lang [F75s]", link.url, SoloLatinoKind.HLS,
                                    link.referer, link.headers))
                            }
                    }
                    playerUrl.contains("playhydrax") || playerUrl.contains("abyssplayer") -> {
                        PlayHydrax().withLanguage(lang)
                            .getUrl(playerUrl, pageUrl, subtitleCallback) { link ->
                                results.putIfAbsent(link.url, SoloLatinoLink(
                                    "$lang [PlayHydrax]", link.url, SoloLatinoKind.HLS,
                                    link.referer, link.headers))
                            }
                    }
                    else -> {
                        val stream = SoloLatinoStream.resolve(server.name, playerUrl, pageUrl)
                        if (stream != null) {
                            results.putIfAbsent(stream.url, stream)
                        } else {
                            results.putIfAbsent(playerUrl, SoloLatinoLink(
                                label, playerUrl, SoloLatinoKind.EMBED, pageUrl))
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w(SoloLatinoWeb.TAG, "extractor falló $playerUrl: ${e.message}")
                results.putIfAbsent(playerUrl, SoloLatinoLink(
                    label, playerUrl, SoloLatinoKind.EMBED, pageUrl))
            }
        }
        return results.values.toList()
    }

    private suspend fun resolveFembed(
        browser: SoloLatinoBrowser, url: String, pageUrl: String,
    ): List<SoloLatinoLink> {
        val page = runCatching { browser.navigate(url, mapOf("Referer" to pageUrl)) }.getOrNull()
            ?: return emptyList()
        val document = Jsoup.parse(page.dom.ifBlank { page.html })
        val links = LinkedHashMap<String, SoloLatinoLink>()
        for (element in document.select("video[src], source[src], iframe[src]")) {
            val source = element.attr("src").trim()
            if (source.isBlank()) continue
            val absolute = absolute(source)
            val kind = when {
                absolute.contains(".m3u8") -> SoloLatinoKind.HLS
                absolute.contains(".mp4") -> SoloLatinoKind.MP4
                else -> continue
            }
            links.putIfAbsent(absolute, SoloLatinoLink("FEMBED", absolute, kind, pageUrl))
        }
        return links.values.toList()
    }

    private suspend fun resolvePlayerWeb(
        browser: SoloLatinoBrowser, playerUrl: String,
    ): List<SoloLatinoLink> {
        val html = browser.loadPlayerIframe(playerOrigin(playerUrl), playerUrl)
        val plan = playerPlan(html)
            ?: throw IllegalStateException("player no devolvió tokens (${html.length} chars)")
        val common = playerParams(plan)
        runCatching { browser.post("/s.php", form(common + ("a" to "1"))) }
        runCatching { browser.post("/s.php", form(common + ("a" to "click") + ("ts" to "1"))) }
        val listText = runCatching { browser.post("/s.php", form(common + ("a" to "1"))) }
            .getOrNull() ?: return emptyList()
        val list = runCatching { JSONObject(listText) }.getOrNull() ?: return emptyList()
        val links = LinkedHashMap<String, SoloLatinoLink>()
        for ((language, servers) in serversByLanguage(list)) {
            for (index in 0 until servers.length()) {
                val server = servers.optJSONArray(index) ?: continue
                val label = server.optString(0)
                val id = server.optString(1)
                if (id.isBlank()) continue
                val resolved = runCatching {
                    JSONObject(browser.post("/s.php", form(common + ("a" to "2") + ("v" to id))))
                }.getOrNull() ?: continue
                val type = resolved.optString("type")
                val direct = resolved.optString("u")
                val signature = resolved.optString("sig")
                when {
                    type == "iframe" && resolved.optString("url").isNotBlank() ->
                        links.putIfAbsent(resolved.optString("url"), SoloLatinoLink(
                            "$language [$label]", resolved.optString("url"),
                            SoloLatinoKind.MP4, playerUrl))
                    direct.startsWith("http") -> {
                        val proxy = "$PLAYER/p.php?url=${encode(direct)}&sig=${encode(signature)}"
                        links.putIfAbsent(proxy, SoloLatinoLink(
                            "$language [$label]", proxy, SoloLatinoKind.HLS, playerUrl))
                    }
                }
            }
        }
        return links.values.toList()
    }

    private suspend fun resolveHttp(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): List<SoloLatinoLink> {
        val page = fetchPage(pageUrl)
        val buttons = page.select("button.server-btn")
        val links = LinkedHashMap<String, SoloLatinoLink>()
        for (button in buttons) {
            val url = button.attr("data-resolved-url").trim()
            if (url.isEmpty()) continue
            val type = button.attr("data-resolved-type").trim()
            val label = button.text().trim().ifEmpty { "Principal" }
            for (link in resolveHttpUrl(url, type, label, pageUrl, subtitleCallback, callback)) {
                links.putIfAbsent(link.url, link)
            }
        }
        val tokens = buttons.mapNotNull {
            it.attr("data-player-token").trim().takeIf { t -> t.isNotBlank() }
        }.distinct()
        if (tokens.isEmpty()) return links.values.toList()
        val session = openSession()
        for (token in tokens) {
            for (link in resolveToken(token, pageUrl, session)) {
                links.putIfAbsent(link.url, link)
            }
        }
        return links.values.toList()
    }

    private suspend fun resolveHttpUrl(
        url: String, type: String, label: String, pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): List<SoloLatinoLink> {
        val absolute = absolute(url)
        if (absolute.isBlank()) return emptyList()
        return when {
            absolute.contains("pelisserieshoy") -> resolvePlayerHttp(absolute, pageUrl)
            absolute.contains("embed69") -> resolveEmbed69(absolute, pageUrl, subtitleCallback, callback)
            type.equals("mp4", true) || absolute.endsWith(".mp4") -> listOf(
                SoloLatinoLink(label, absolute, SoloLatinoKind.MP4, pageUrl))
            type.equals("hls", true) || type.equals("m3u8", true) ||
                    absolute.endsWith(".m3u8") -> listOf(
                SoloLatinoLink(label, absolute, SoloLatinoKind.HLS, pageUrl))
            else -> emptyList()
        }
    }

    private suspend fun fetchPage(pageUrl: String) =
        SoloLatinoNet.requests.get(pageUrl, headers = mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "es-ES,es;q=0.9",
        )).document

    private suspend fun openSession(): Session {
        val response = SoloLatinoNet.requests.get(
            "$BASE/sanctum/csrf-cookie",
            headers = mapOf("Accept" to "application/json, text/plain, */*"),
        )
        val jar = response.headers.values("Set-Cookie")
            .map { it.substringBefore(";").trim() }
            .filter { it.contains("=") }
        val xsrf = decodePercent(jar.firstOrNull { it.startsWith("XSRF-TOKEN=") }
            ?.substringAfter("XSRF-TOKEN=").orEmpty())
        return Session(jar.joinToString("; "), xsrf)
    }

    private class Session(val cookie: String, val xsrf: String) {
        fun headers(): Map<String, String> =
            if (cookie.isBlank()) emptyMap() else mapOf("Cookie" to cookie)
    }

    private suspend fun resolveToken(
        token: String, pageUrl: String, session: Session,
    ): List<SoloLatinoLink> {
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                val response = SoloLatinoNet.requests.post(
                    "$BASE/api/player-url",
                    headers = mapOf(
                        "Accept" to "application/json, text/plain, */*",
                        "Content-Type" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest",
                        "X-XSRF-TOKEN" to session.xsrf,
                        "X-SL-Render" to SoloLatinoShield.render(token),
                        "Referer" to pageUrl,
                        "Origin" to BASE,
                    ) + session.headers(),
                    data = null,
                    json = JsonAsString("""{"t":"$token"}"""),
                )
                val json = runCatching { JSONObject(response.text) }.getOrNull() ?: return emptyList()
                val url = json.optString("url")
                val type = json.optString("type")
                return resolveHttpUrl(url, type, "Principal", pageUrl, {}, {})
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt); continue
                }
            }
        }
        return emptyList()
    }

    private suspend fun resolvePlayerHttp(playerUrl: String, pageUrl: String): List<SoloLatinoLink> {
        var html = ""
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                html = SoloLatinoNet.requests.get(playerUrl, headers = mapOf(
                    "Referer" to pageUrl,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                )).text
                if (html.isNotEmpty()) break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) { kotlinx.coroutines.delay(1_000L * attempt); continue }
                return emptyList()
            }
        }
        val plan = playerPlan(html) ?: return emptyList()
        val common = playerParams(plan)
        val headers = mapOf(
            "Referer" to playerUrl, "Origin" to PLAYER,
            "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
        )
        var started = false
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try { JSONObject(playerPost(headers, mapOf("a" to "1") + common)); started = true; break }
            catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) { kotlinx.coroutines.delay(1_000L * attempt); continue }
            }
        }
        if (!started) return emptyList()
        runCatching { playerPost(headers, mapOf("a" to "click", "ts" to "1") + common) }
        var list: JSONObject? = null
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try { list = JSONObject(playerPost(headers, mapOf("a" to "1") + common)); break }
            catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) { kotlinx.coroutines.delay(1_000L * attempt); continue }
            }
        }
        if (list == null) return emptyList()
        val links = LinkedHashMap<String, SoloLatinoLink>()
        for ((language, servers) in serversByLanguage(list)) {
            for (index in 0 until servers.length()) {
                val server = servers.optJSONArray(index) ?: continue
                val label = server.optString(0)
                val id = server.optString(1)
                if (id.isBlank()) continue
                var resolved: JSONObject? = null
                for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
                    try { resolved = JSONObject(playerPost(headers, mapOf("a" to "2", "v" to id) + common)); break }
                    catch (e: Exception) {
                        if (attempt < MAX_REQUEST_ATTEMPTS) { kotlinx.coroutines.delay(1_000L * attempt); continue }
                    }
                }
                val json = resolved ?: continue
                val type = json.optString("type")
                val direct = json.optString("u")
                val signature = json.optString("sig")
                when {
                    type == "iframe" && json.optString("url").isNotBlank() ->
                        links.putIfAbsent(json.optString("url"), SoloLatinoLink(
                            "$language [$label]", json.optString("url"),
                            SoloLatinoKind.MP4, playerUrl))
                    direct.startsWith("http") -> {
                        val proxy = "$PLAYER/p.php?url=${encode(direct)}&sig=${encode(signature)}"
                        links.putIfAbsent(proxy, SoloLatinoLink(
                            "$language [$label]", proxy, SoloLatinoKind.HLS, playerUrl))
                    }
                }
            }
        }
        return links.values.toList()
    }

    private suspend fun playerPost(headers: Map<String, String>, data: Map<String, String>): String =
        SoloLatinoNet.requests.post("$PLAYER/s.php", headers = headers, data = data).text

    private fun playerPlan(html: String): PlayerPlan? {
        val sessionToken = TOKEN_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val contentId = CONTENT_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val shards = SHARDS_REGEX.find(html)?.groupValues?.get(1)
            ?.split(",")?.map { it.trim().trim('"', '\'') } ?: return null
        if (shards.size < 4) return null
        val signedToken = shards[1] + shards[3] + shards[0] + shards[2]
        val proof = SoloLatinoShield.fnv1a("$signedToken|clk|$contentId")
        return PlayerPlan(sessionToken, contentId, signedToken, proof)
    }

    private fun playerParams(plan: PlayerPlan): Map<String, String> = mapOf(
        "tok" to plan.sessionToken, "rt" to plan.signedToken,
        "tk" to plan.proof, "ao" to BASE,
    )

    private fun form(data: Map<String, String>): String =
        data.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }

    private fun serversByLanguage(list: JSONObject): Map<String, JSONArray> {
        val languages = list.optJSONObject("langs_s")
        if (languages != null && languages.length() > 0) {
            val result = LinkedHashMap<String, JSONArray>()
            for (key in languages.keys()) {
                val servers = languages.optJSONArray(key) ?: continue
                result[key] = servers
            }
            if (result.isNotEmpty()) return result
        }
        val fallback = list.optJSONArray("s") ?: return emptyMap()
        return mapOf("LAT" to fallback)
    }

    private fun absolute(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$BASE$url"
        else -> url
    }

    private fun playerOrigin(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val host = uri?.host ?: return "$PLAYER/"
        return "${uri.scheme ?: "https"}://$host/"
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun decodePercent(value: String): String {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val char = value[i]
            if (char == '%' && i + 2 < value.length) {
                val byte = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (byte != null) { out.write(byte); i += 3; continue }
            }
            out.write(char.toString().toByteArray(Charsets.UTF_8)); i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}