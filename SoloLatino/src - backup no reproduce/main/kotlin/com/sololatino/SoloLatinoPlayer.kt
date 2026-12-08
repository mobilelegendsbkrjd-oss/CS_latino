package com.sololatino

import com.Embed69
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.select.Elements
import java.io.ByteArrayOutputStream
import java.net.URLEncoder

/** Tipo de enlace resuelto. */
internal enum class SoloLatinoKind {
    /** Playlist HLS directa (ya resuelta por el proxy del sitio). */
    HLS,

    /** Video en un solo archivo. */
    MP4,

    /** Reproductor externo (Voe, Streamwish, Vidhide...) que resuelve CloudStream. */
    EMBED,
}

/** Enlace de streaming ya resuelto y listo para reproducirse. */
internal data class SoloLatinoLink(
    val name: String,
    val url: String,
    val kind: SoloLatinoKind,
    val referer: String?,
    /** Cabeceras que hay que enviar al pedir el video. */
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Resolutor de enlaces de sololatino.net.
 *
 * ## Por que se usa un navegador
 *
 * Cloudflare bloquea con la regla 1020 ("Sorry, you have been blocked") a
 * cualquier cliente que no sea un navegador: da igual el user-agent, las
 * cabeceras o la cookie `cf_clearance`, la respuesta es siempre 403. La
 * peticion se hace por eso desde dentro de un WebView real (ver
 * [SoloLatinoWeb]).
 *
 * ## Flujo
 *
 *  1. Se descarga la pagina del episodio y se leen sus botones de servidor.
 *     Cada boton trae un token (`data-player-token`) que hay que canjear
 *     contra `POST /api/player-url`, que exige la cabecera `X-SL-Render` que
 *     calcula el sitio con un SHA-256 truncado (ver [SoloLatinoShield]). Esa
 *     llamada se hace desde dentro de la pagina, con las cookies de sesion y
 *     con la huella real del navegador.
 *
 *  2. El reproductor real es `player.pelisserieshoy.com`. Su pagina incluye
 *     el token de sesion (`_t`), el identificador del contenido (`_qc`) y un
 *     token firmado (`rt`) repartido en un array de 4 trozos para dificultar la
 *     extraccion.
 *
 *  3. `POST /s.php` con `a=1` devuelve los servidores disponibles, `a=click`
 *     valida la reproduccion y `a=2` resuelve cada servidor a una url m3u8
 *     firmada (`sig`). Los servidores vienen agrupados por idioma
 *     (`langs_s`), asi que se resuelven tanto la version latino como la
 *     subtitulada.
 *
 *  4. El m3u8 se reproduce a traves del proxy del propio sitio
 *     (`/p.php?url=...&sig=...`), que es el unico que acepta las peticiones:
 *     con un `Referer` de sololatino.net responde 403.
 *
 * El segundo boton de servidor apunta a `embed69.org`, que es el reproductor
 * EMBED69 protegido con Anubis (proof of work) y del que se sacan fuentes
 * adicionales (ver [Embed69]).
 */
internal object SoloLatinoPlayer {
    private const val BASE = "https://sololatino.net"
    private const val PLAYER = "https://player.pelisserieshoy.com"

    /** Numero de intentos por peticion individual. */
    private const val MAX_REQUEST_ATTEMPTS = 2

    private val TOKEN_REGEX = Regex("""_t\s*=\s*'([^']+)'""")
    private val CONTENT_REGEX = Regex("""_qc\s*=\s*"([^"]*)"""")
    private val SHARDS_REGEX = Regex("""_qk\s*=\s*\[([^\]]*)]""")

    /** Servidor del sitio listo para reproducirse. */
    private class Server(val label: String, val url: String, val type: String)

    /** Datos que exige el reproductor del sitio. */
    private class PlayerPlan(
        val sessionToken: String,
        val contentId: String,
        val signedToken: String,
        val proof: String,
    )

    /**
     * Resultado de resolver un episodio: los enlaces encontrados y el motivo
     * por el que fallo cada servidor que no se pudo resolver.
     */
    private class Resolution(
        val links: List<SoloLatinoLink>,
        val failures: Map<String, String>,
    )

    /**
     * Resuelve todos los servidores de una pelicula o de un episodio.
     *
     * Si no se encuentra nada se lanza un error con el motivo: devolver una
     * lista vacia haria que CloudStream solo dijera "no links found", sin
     * decir por que.
     *
     * @param pageUrl url de la pelicula (`/pelicula/...`) o del episodio
     *                (`/serie/.../temporada-1/episodio-1`).
     */
    suspend fun resolve(pageUrl: String): List<SoloLatinoLink> {
        val started = System.currentTimeMillis()
        var error: Throwable? = null
        val failures = LinkedHashMap<String, String>()
        // Camino principal: todo desde el navegador.
        val web = runCatching { resolveWeb(pageUrl) }.onFailure {
            error = it
            android.util.Log.w(SoloLatinoWeb.TAG, "Fallo al resolver con el navegador: ${it.message}")
        }.getOrNull()
        if (web != null) {
            failures.putAll(web.failures)
            if (web.links.isNotEmpty()) {
                android.util.Log.d(
                    SoloLatinoWeb.TAG,
                    "resueltos ${web.links.size} enlaces en " +
                            "${System.currentTimeMillis() - started} ms: " +
                            web.links.joinToString { it.name },
                )
                return web.links
            }
        }

        // Respaldo: cliente HTTP normal, por si Cloudflare deja de bloquear a
        // los clientes que no son navegadores.
        val http = runCatching { resolveHttp(pageUrl) }.onFailure {
            if (error == null) error = it
            android.util.Log.w(SoloLatinoWeb.TAG, "Fallo al resolver por HTTP: ${it.message}")
        }.getOrDefault(emptyList())
        if (http.isNotEmpty()) return http

        val reasons = failures.entries.joinToString("; ") { "${it.key}: ${it.value}" }
        val detail = when {
            error?.message?.isNotBlank() == true -> ": ${error.message}"
            reasons.isNotBlank() -> ": $reasons"
            else -> ""
        }
        throw IllegalStateException("No se han encontrado enlaces en $pageUrl$detail")
    }

    // ------------------------------------------------------------------ web

    /** Resuelve el episodio haciendo todo desde dentro del navegador. */
    private suspend fun resolveWeb(pageUrl: String): Resolution =
        SoloLatinoWeb.withBrowser { browser ->
            val html = browser.html(pageUrl)
            val buttons = Jsoup.parse(html).select("button.server-btn")
            val servers = resolveServers(browser, buttons)
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "servidores: " + servers.joinToString { "${it.label}=${it.url.take(70)}" }
            )
            // El servidor EMBED69 se prueba primero: es el que responde y no
            // necesita el reproductor del sitio (que se bloquea a si mismo
            // cuando no ve que esta embebido en sololatino.net).
            val ordered = servers.sortedBy { server ->
                if (server.url.contains("embed69")) 0 else 1
            }
            val links = LinkedHashMap<String, SoloLatinoLink>()
            val failures = LinkedHashMap<String, String>()
            for (server in ordered) {
                if (server.url.isBlank()) continue
                // Cada servidor se prueba por separado: si uno falla (el
                // reproductor principal puede estar bloqueado) los demas
                // siguen dando enlaces.
                try {
                    for (link in resolveWebUrl(browser, server, pageUrl)) {
                        links.putIfAbsent(link.url, link)
                    }
                } catch (e: Exception) {
                    val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    failures[server.label] = reason
                    android.util.Log.w(
                        SoloLatinoWeb.TAG,
                        "servidor ${server.label} falló: $reason",
                    )
                }
                // El servidor principal suele bastar; si ya hay enlaces no hace
                // falta seguir gastando tiempo con los demas.
                if (links.isNotEmpty()) return@withBrowser Resolution(links.values.toList(), failures)
            }
            Resolution(links.values.toList(), failures)
        }
    /**
     * Canjea los tokens de los botones de servidor por sus urls, usando la
     * API del sitio desde dentro de la pagina cargada.
     */
    private suspend fun resolveServers(
        browser: SoloLatinoBrowser,
        buttons: Elements,
    ): List<Server> {
        val items = JSONArray()
        for (button in buttons) {
            val label = button.text().trim().ifEmpty { "Principal" }
            val resolved = button.attr("data-resolved-url").trim()
            if (resolved.isNotBlank()) {
                items.put(
                    JSONObject()
                        .put("label", label)
                        .put("resolved", resolved)
                        .put("type", button.attr("data-resolved-type").trim()),
                )
                continue
            }
            val token = button.attr("data-player-token").trim()
            if (token.isBlank()) continue
            items.put(
                JSONObject()
                    .put("label", label)
                    .put("token", token)
                    // El escudo caduca cada minuto, asi que se calcula aqui y
                    // no en el navegador.
                    .put("shield", SoloLatinoShield.render(token)),
            )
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
            servers.add(
                Server(
                    label = item.optString("label").ifBlank { "Principal" },
                    url = item.optString("url").trim(),
                    type = item.optString("type").trim(),
                ),
            )
        }
        return servers
    }

    /** Traduce la url (y el tipo) de un servidor a enlaces reproducibles. */
    private suspend fun resolveWebUrl(
        browser: SoloLatinoBrowser,
        server: Server,
        pageUrl: String,
    ): List<SoloLatinoLink> {
        val absolute = absolute(server.url)
        if (absolute.isBlank()) return emptyList()
        return when {
            absolute.contains("pelisserieshoy") -> resolvePlayerWeb(browser, absolute)

            absolute.contains("embed69") -> resolveEmbed69(absolute, pageUrl)

            // Reproductor propio del sitio: se carga en el navegador y se
            // busca el stream dentro de la pagina.
            absolute.contains("re.sololatino.net") -> resolveFembed(browser, absolute, pageUrl)

            server.type.equals("mp4", true) || absolute.endsWith(".mp4") -> listOf(
                SoloLatinoLink(server.label, absolute, SoloLatinoKind.MP4, referer = pageUrl)
            )

            server.type.equals("hls", true) || server.type.equals("m3u8", true) ||
                    absolute.endsWith(".m3u8") -> listOf(
                SoloLatinoLink(server.label, absolute, SoloLatinoKind.HLS, referer = pageUrl)
            )

            else -> emptyList()
        }
    }

    /**
     * Resuelve los servidores que da el reproductor EMBED69 (Voe, Streamwish,
     * Vidhide...).
     *
     * Cada servidor se abre en el navegador y se espera a que pida su
     * playlist: asi se obtiene el video directamente, sin depender de los
     * extractores de CloudStream (que con estos reproductores fallan y
     * dejan la descarga sin enlaces).
     *
     * Si ningun servidor responde se devuelven los enlaces al reproductor,
     * por si CloudStream consigue resolverlos.
     */
    private suspend fun resolveEmbed69(url: String, pageUrl: String): List<SoloLatinoLink> {
        // Los dominios que da el reproductor son los que funcionan (por
        // ejemplo `morencius.com`): los "arreglados" que usa CloudStream
        // devuelven 404, asi que se abren tal cual en el navegador.
        val servers = Embed69.resolve(url, pageUrl, fixHosts = false)
        if (servers.isEmpty()) return emptyList()
        val fallbacks = servers.map {
            SoloLatinoLink(it.name, Embed69.fixHost(it.url), SoloLatinoKind.EMBED, referer = it.referer)
        }
        for (server in servers) {
            val direct = SoloLatinoStream.resolve(server.name, server.url, server.referer)
            if (direct != null) return listOf(direct) + fallbacks
        }
        return fallbacks
    }

    /**
     * Resuelve el reproductor propio del sitio (`re.sololatino.net`). Se
     * carga en el navegador y se busca el video (o su playlist) dentro de la
     * pagina.
     *
     * La pagina de este servidor es unmenu con los reproductores de terceros
     * (Streamtape, Watchsb, Abyssplayer...) en un `onclick`, no un video
     * directo. Ademas, los ids que da el sitio van desplazados un capitulo
     * (el capitulo 18 de Sword Art Online 2 sirve el video del 17), asi que
     * sus enlaces no se usan: se devolverian enlaces del episode anterior.
     */
    private suspend fun resolveFembed(
        browser: SoloLatinoBrowser,
        url: String,
        pageUrl: String,
    ): List<SoloLatinoLink> {
        val page = runCatching {
            browser.navigate(url, mapOf("Referer" to pageUrl))
        }.getOrNull() ?: return emptyList()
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
            links.putIfAbsent(
                absolute,
                SoloLatinoLink("FEMBED", absolute, kind, referer = pageUrl),
            )
        }
        android.util.Log.d(
            SoloLatinoWeb.TAG,
            "enlaces del reproductor del sitio: " + links.size,
        )
        if (links.isEmpty() && document.select("[onclick*=go_to_player]").isNotEmpty()) {
            android.util.Log.w(
                SoloLatinoWeb.TAG,
                "El reproductor del sitio solo ofrece reproductores de terceros y sus ids " +
                        "van desplazados un capitulo: no se usan",
            )
        }
        return links.values.toList()
    }

    /** Resuelve los servidores que expone el reproductor del sitio. */
    private suspend fun resolvePlayerWeb(
        browser: SoloLatinoBrowser,
        playerUrl: String,
    ): List<SoloLatinoLink> {
        // El reproductor solo sirve su pagina si va dentro de un iframe (si se
        // abre como pagina normal responde 302 y manda a google.com), asi que
        // se carga en un iframe del mismo origen. El iframe va sandboxado (sin
        // scripts) porque el reproductor se bloquea a si mismo cuando no
        // detecta que esta embebido en sololatino.net.
        val html = browser.loadPlayerIframe(playerOrigin(playerUrl), playerUrl)
        val plan = playerPlan(html)
            ?: throw IllegalStateException(
                "el reproductor no ha devuelto los tokens (${html.length} chars)",
            )
        val common = playerParams(plan)

        // Iniciar la reproduccion y marcarla como vista (a=click no es
        // imprescindible, asi que un fallo aqui no tumba la resolucion).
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
                    // Reproductor embebido: el propio sitio lo mete en un iframe.
                    type == "iframe" && resolved.optString("url").isNotBlank() -> links.putIfAbsent(
                        resolved.optString("url"),
                        SoloLatinoLink(
                            "$language [$label]",
                            resolved.optString("url"),
                            SoloLatinoKind.MP4,
                            referer = playerUrl,
                        ),
                    )

                    // Playlist HLS firmada: hay que pasar por el proxy del sitio.
                    direct.startsWith("http") -> {
                        val proxy = "$PLAYER/p.php?url=${encode(direct)}&sig=${encode(signature)}"
                        links.putIfAbsent(
                            proxy,
                            SoloLatinoLink(
                                "$language [$label]",
                                proxy,
                                SoloLatinoKind.HLS,
                                referer = playerUrl,
                            ),
                        )
                    }
                }
            }
        }
        android.util.Log.d(
            SoloLatinoWeb.TAG,
            "enlaces del reproductor: " + links.size + " " + links.keys.joinToString { it.take(70) }
        )
        return links.values.toList()
    }

    // ----------------------------------------------------------------- http

    /** Resuelve el episodio con el cliente HTTP normal. */
    private suspend fun resolveHttp(pageUrl: String): List<SoloLatinoLink> {
        val page = fetchPage(pageUrl)
        val buttons = page.select("button.server-btn")
        val links = LinkedHashMap<String, SoloLatinoLink>()

        for (button in buttons) {
            val url = button.attr("data-resolved-url").trim()
            if (url.isEmpty()) continue
            val type = button.attr("data-resolved-type").trim()
            val label = button.text().trim().ifEmpty { "Principal" }
            for (link in resolveHttpUrl(url, type, label, pageUrl)) {
                links.putIfAbsent(link.url, link)
            }
            if (links.isNotEmpty()) return links.values.toList()
        }

        val tokens = buttons
            .mapNotNull { it.attr("data-player-token").trim().takeIf { token -> token.isNotBlank() } }
            .distinct()
        if (tokens.isEmpty()) return links.values.toList()

        val session = openSession()
        for (token in tokens) {
            for (link in resolveToken(token, pageUrl, session)) {
                links.putIfAbsent(link.url, link)
            }
        }
        return links.values.toList()
    }

    /** Traduce la url (y el tipo) de un servidor a enlaces reproducibles. */
    private suspend fun resolveHttpUrl(
        url: String,
        type: String,
        label: String,
        pageUrl: String,
    ): List<SoloLatinoLink> {
        val absolute = absolute(url)
        if (absolute.isBlank()) return emptyList()
        return when {
            absolute.contains("pelisserieshoy") -> resolvePlayerHttp(absolute, pageUrl)

            absolute.contains("embed69") -> Embed69.resolve(absolute, pageUrl).map {
                SoloLatinoLink(it.name, it.url, SoloLatinoKind.EMBED, referer = it.referer)
            }

            type.equals("mp4", true) || absolute.endsWith(".mp4") -> listOf(
                SoloLatinoLink(label, absolute, SoloLatinoKind.MP4, referer = pageUrl)
            )

            type.equals("hls", true) || type.equals("m3u8", true) ||
                    absolute.endsWith(".m3u8") -> listOf(
                SoloLatinoLink(label, absolute, SoloLatinoKind.HLS, referer = pageUrl)
            )

            else -> emptyList()
        }
    }

    /** Descarga la pagina del episodio. */
    private suspend fun fetchPage(pageUrl: String) =
        SoloLatinoNet.requests.get(
            pageUrl,
            headers = mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "es-ES,es;q=0.9",
            ),
        ).document

    /**
     * Abre sesion en el sitio. El backend es Laravel/Sanctum, asi que hace
     * falta la cookie `XSRF-TOKEN` (y su session) para poder llamar a la API.
     */
    private suspend fun openSession(): Session {
        val response = SoloLatinoNet.requests.get(
            "$BASE/sanctum/csrf-cookie",
            headers = mapOf("Accept" to "application/json, text/plain, */*"),
        )
        val jar = response.headers.values("Set-Cookie")
            .map { it.substringBefore(";").trim() }
            .filter { it.contains("=") }
        val xsrf = decodePercent(
            jar.firstOrNull { it.startsWith("XSRF-TOKEN=") }
                ?.substringAfter("XSRF-TOKEN=")
                .orEmpty()
        )
        return Session(jar.joinToString("; "), xsrf)
    }

    /** Sesion de Laravel: cookie de sesion y token XSRF. */
    private class Session(val cookie: String, val xsrf: String) {
        /** Cabeceras con la cookie de sesion (si se ha abierto sesion). */
        fun headers(): Map<String, String> =
            if (cookie.isBlank()) emptyMap() else mapOf("Cookie" to cookie)
    }

    /** Resuelve un boton de servidor concreto a traves de la API. */
    private suspend fun resolveToken(
        token: String,
        pageUrl: String,
        session: Session,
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
                val json = runCatching { JSONObject(response.text) }.getOrNull()
                    ?: return emptyList()
                val url = json.optString("url")
                val type = json.optString("type")
                return resolveHttpUrl(url, type, "Principal", pageUrl)
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
            }
        }
        return emptyList()
    }

    /** Resuelve los servidores que expone el reproductor del sitio (HTTP). */
    private suspend fun resolvePlayerHttp(playerUrl: String, pageUrl: String): List<SoloLatinoLink> {
        var html = ""
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                html = SoloLatinoNet.requests.get(
                    playerUrl,
                    headers = mapOf(
                        "Referer" to pageUrl,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    ),
                ).text
                if (html.isNotEmpty()) break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
                return emptyList()
            }
        }
        val plan = playerPlan(html) ?: return emptyList()
        val common = playerParams(plan)

        val headers = mapOf(
            "Referer" to playerUrl,
            "Origin" to PLAYER,
            "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
        )

        var started = false
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                JSONObject(playerPost(headers, mapOf("a" to "1") + common))
                started = true
                break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
            }
        }
        if (!started) return emptyList()

        runCatching { playerPost(headers, mapOf("a" to "click", "ts" to "1") + common) }

        var list: JSONObject? = null
        for (attempt in 1..MAX_REQUEST_ATTEMPTS) {
            try {
                list = JSONObject(playerPost(headers, mapOf("a" to "1") + common))
                break
            } catch (e: Exception) {
                if (attempt < MAX_REQUEST_ATTEMPTS) {
                    kotlinx.coroutines.delay(1_000L * attempt)
                    continue
                }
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
                    try {
                        resolved = JSONObject(playerPost(headers, mapOf("a" to "2", "v" to id) + common))
                        break
                    } catch (e: Exception) {
                        if (attempt < MAX_REQUEST_ATTEMPTS) {
                            kotlinx.coroutines.delay(1_000L * attempt)
                            continue
                        }
                    }
                }
                val json = resolved ?: continue

                val type = json.optString("type")
                val direct = json.optString("u")
                val signature = json.optString("sig")
                when {
                    type == "iframe" && json.optString("url").isNotBlank() -> links.putIfAbsent(
                        json.optString("url"),
                        SoloLatinoLink(
                            "$language [$label]",
                            json.optString("url"),
                            SoloLatinoKind.MP4,
                            referer = playerUrl,
                        ),
                    )

                    direct.startsWith("http") -> {
                        val proxy = "$PLAYER/p.php?url=${encode(direct)}&sig=${encode(signature)}"
                        links.putIfAbsent(
                            proxy,
                            SoloLatinoLink(
                                "$language [$label]",
                                proxy,
                                SoloLatinoKind.HLS,
                                referer = playerUrl,
                            ),
                        )
                    }
                }
            }
        }
        return links.values.toList()
    }

    /** POST del reproductor con cuerpo de formulario. */
    private suspend fun playerPost(
        headers: Map<String, String>,
        data: Map<String, String>,
    ): String = SoloLatinoNet.requests.post(
        "$PLAYER/s.php",
        headers = headers,
        data = data,
    ).text

    // -------------------------------------------------------------- helpers

    /**
     * Datos que pide el reproductor: token de sesion, identificador del
     * contenido y token firmado.
     */
    private fun playerPlan(html: String): PlayerPlan? {
        val sessionToken = TOKEN_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val contentId = CONTENT_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val shards = SHARDS_REGEX.find(html)?.groupValues?.get(1)
            ?.split(",")
            ?.map { it.trim().trim('"', '\'') }
            ?: return null
        if (shards.size < 4) return null

        // El token firmado va repartido en 4 trozos que se recomponen en otro orden.
        val signedToken = shards[1] + shards[3] + shards[0] + shards[2]
        val proof = SoloLatinoShield.fnv1a("$signedToken|clk|$contentId")
        return PlayerPlan(sessionToken, contentId, signedToken, proof)
    }

    /** Parametros comunes de las peticiones al reproductor. */
    private fun playerParams(plan: PlayerPlan): Map<String, String> = mapOf(
        "tok" to plan.sessionToken,
        "rt" to plan.signedToken,
        "tk" to plan.proof,
        "ao" to BASE,
    )

    /** Cuerpo de formulario `application/x-www-form-urlencoded`. */
    private fun form(data: Map<String, String>): String =
        data.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }

    /**
     * Servidores agrupados por idioma. El sitio los publica en `langs_s`
     * (por ejemplo `LAT` y `SUB`); si no, se usa la lista por defecto `s`.
     */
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

    /** Convierte una url relativa del sitio en una url absoluta. */
    private fun absolute(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$BASE$url"
        else -> url
    }

    /**
     * Origen (`https://host/`) de la url del reproductor. Se usa como url base
     * de la pagina que contiene el iframe del reproductor, para que el iframe
     * sea del mismo origen y se pueda leer su contenido.
     */
    private fun playerOrigin(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val host = uri?.host ?: return "$PLAYER/"
        val scheme = uri.scheme ?: "https"
        return "$scheme://$host/"
    }

    /** Codifica un valor para un cuerpo `application/x-www-form-urlencoded`. */
    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * Decodifica percent-encoding sin tocar el `+`, que en una cookie significa
     * `+` y no un espacio (a diferencia de [URLEncoder]).
     */
    private fun decodePercent(value: String): String {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val char = value[i]
            if (char == '%' && i + 2 < value.length) {
                val byte = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (byte != null) {
                    out.write(byte)
                    i += 3
                    continue
                }
            }
            out.write(char.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}