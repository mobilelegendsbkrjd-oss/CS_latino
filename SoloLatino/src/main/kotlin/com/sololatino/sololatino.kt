package com.sololatino

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.WebViewResolver
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

class SoloLatino : MainAPI() {
    override var mainUrl = "https://sololatino.net"
    override var name = "SoloLatino"
    override val hasMainPage = true
    override var lang = "mx"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    private val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"
    private val TAG = "SoloLatino"

    // ====================== SAGAS ======================
    data class SagaMovie(
        val name: String? = null,
        val url: String? = null
    )

    data class SagaItem(
        val title: String? = null,
        val poster: String? = null,
        val description: String? = null,
        val movies: List<SagaMovie>? = null
    )

    private val sagasJson =
        "https://raw.githubusercontent.com/mobilelegendsbkrjd-oss/lat_cs_bkrjd/main/sagas.json"
    private var sagasCache: List<SagaItem>? = null

    // ====================== PARSER JSON-LD (NUEVO) ======================
    private fun parseJsonLdCards(doc: org.jsoup.nodes.Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        doc.select("script[type=application/ld+json]").forEach { script ->
            val json = script.data()
            if (!json.contains("\"ItemList\"")) return@forEach
            try {
                val root = JSONObject(json)
                val graph = root.optJSONArray("@graph") ?: return@forEach
                for (i in 0 until graph.length()) {
                    val node = graph.getJSONObject(i)
                    if (node.optString("@type") != "ItemList") continue
                    val items = node.optJSONArray("itemListElement") ?: continue
                    Log.d(TAG, "JSON-LD ItemList con ${items.length()} items")

                    for (j in 0 until items.length()) {
                        val item = items.getJSONObject(j)
                        val url = item.optString("url")
                        val title = item.optString("name")
                        var image = item.optString("image")
                        if (url.isBlank() || title.isBlank()) continue

                        // Asegurar que la imagen sea URL absoluta
                        if (image.startsWith("/")) image = mainUrl + image
                        val finalPoster = image.ifBlank { null }

                        val isMovie = url.contains("/pelicula/")
                        val isAnime = url.contains("/anime/") || url.contains("/animes/")

                        when {
                            isAnime -> results.add(newAnimeSearchResponse(title, url, TvType.Anime) {
                                this.posterUrl = finalPoster
                            })
                            isMovie -> results.add(newMovieSearchResponse(title, url, TvType.Movie) {
                                this.posterUrl = finalPoster
                            })
                            else -> results.add(newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                                this.posterUrl = finalPoster
                            })
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parseando JSON-LD: ${e.message}")
            }
        }
        return results
    }

    // ====================== PARSE CARDS (FALLBACK) ======================
    private fun parseCards(element: org.jsoup.nodes.Element): List<SearchResponse> {
        val doc: org.jsoup.nodes.Document = when (element) {
            is org.jsoup.nodes.Document -> element
            else -> element.ownerDocument() ?: org.jsoup.Jsoup.parse("")
        }

        val fromJsonLd = parseJsonLdCards(doc)
        if (fromJsonLd.isNotEmpty()) {
            Log.d(TAG, "parseCards: ${fromJsonLd.size} desde JSON-LD")
        }

        val cards = element.select(".card, article.card")
        val fromCards = cards.mapNotNull { card ->
            val linkElement = card.selectFirst("a") ?: return@mapNotNull null
            val href = linkElement.attr("href")
            val absoluteUrl = fixUrl(href)
            val title = card.selectFirst(".card__title, h3, h2")?.text()?.trim()
                ?: return@mapNotNull null

            val img = card.selectFirst("img")
            var poster: String? = null
            if (img != null) {
                poster = img.attr("data-src")
                if (poster.isNullOrBlank()) poster = img.attr("data-lazy-src")
                if (poster.isNullOrBlank()) poster = img.attr("src")
                poster = poster?.replace(Regex("-\\d+x\\d+"), "")
                if (poster?.startsWith("/") == true) poster = mainUrl + poster
            }

            val isMovie = absoluteUrl.contains("/pelicula/")
            val isAnime = absoluteUrl.contains("/anime/") || absoluteUrl.contains("/animes/")

            when {
                isAnime -> newAnimeSearchResponse(title, absoluteUrl, TvType.Anime) {
                    this.posterUrl = poster
                }
                isMovie -> newMovieSearchResponse(title, absoluteUrl, TvType.Movie) {
                    this.posterUrl = poster
                }
                else -> newTvSeriesSearchResponse(title, absoluteUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            }
        }

        if (fromCards.isNotEmpty()) {
            Log.d(TAG, "parseCards: ${fromCards.size} desde .card (fallback)")
        }

        val finalList = (fromJsonLd + fromCards).filter { it.name.isNotBlank() && it.url.isNotBlank() }.distinctBy { it.url }
        return finalList
    }

    // ====================== RECOMMENDATIONS ======================
    private fun getRecommendations(doc: org.jsoup.nodes.Document): List<SearchResponse> {
        val relatedSection = doc.selectFirst("h2:matchesOwn((?i)Relacionadas|Recomendadas|Similares)")
            ?.parent()
            ?: return emptyList()

        val cards = relatedSection.select(".scroll-row .card")
        if (cards.isEmpty()) return emptyList()

        val container = org.jsoup.nodes.Element("div")
        cards.forEach { container.appendChild(it.clone()) }

        return parseCards(container).distinctBy { it.url }
    }

    // ====================== SAGAS HELPERS ======================
    private suspend fun getSagasRaw(): List<SagaItem> {
        sagasCache?.let { return it }

        return try {
            val arr = JSONArray(app.get(sagasJson).text)
            val out = mutableListOf<SagaItem>()

            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val movies = mutableListOf<SagaMovie>()
                val mArr = o.optJSONArray("movies")

                if (mArr != null) {
                    for (j in 0 until mArr.length()) {
                        val m = mArr.getJSONObject(j)
                        movies.add(
                            SagaMovie(
                                m.optString("name", null),
                                m.optString("url", null)
                            )
                        )
                    }
                }

                out.add(
                    SagaItem(
                        o.optString("title", null),
                        o.optString("poster", null),
                        o.optString("description", null),
                        movies
                    )
                )
            }

            sagasCache = out
            out
        } catch (e: Exception) {
            Log.e(TAG, "Error cargando sagas: ${e.message}")
            emptyList()
        }
    }

    private suspend fun getSagas(): List<SearchResponse> {
        return getSagasRaw().mapIndexedNotNull { index, saga ->
            val title = saga.title ?: return@mapIndexedNotNull null
            newTvSeriesSearchResponse(title, "$mainUrl/saga/$index", TvType.TvSeries) {
                this.posterUrl = saga.poster
            }
        }
    }

    private suspend fun getSagaData(index: Int): SagaItem? {
        return getSagasRaw().getOrNull(index)
    }

    // ====================== CATEGORY ======================
    private suspend fun getCategory(title: String, url: String): HomePageList {
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "es-ES,es;q=0.9,en;q=0.8",
            "Referer" to mainUrl
        )

        return try {
            val response = app.get(url, headers = headers)
            val doc = response.document
            val parsed = parseCards(doc)
            Log.d(TAG, "getCategory [$title] → ${parsed.size} items desde $url")
            HomePageList(title, parsed.distinctBy { it.url })
        } catch (e: Exception) {
            Log.e(TAG, "$title -> ${e.message}")
            HomePageList(title, emptyList())
        }
    }

    // ====================== MAIN PAGE ======================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        coroutineScope {
            val pageSuffix = if (page == 1) "" else "&page=$page"

            val tasks = listOf(
                async {
                    val sagas = getSagas()
                    if (sagas.isNotEmpty()) HomePageList("🔥 Sagas", sagas.take(20)) else null
                },
                async {
                    getCategory(
                        "🎬 Películas Recientes",
                        "$mainUrl/peliculas?año=0&nota=0&sort=updated$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "📺 Series Recientes",
                        "$mainUrl/series?año=0&nota=0&sort=updated$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🔴 Netflix",
                        "$mainUrl/red/netflix?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🔵 Prime Video",
                        "$mainUrl/red/amazon-prime-video?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🍎 Apple TV",
                        "$mainUrl/red/apple-tv?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🏰 DisneyPlus",
                        "$mainUrl/red/disney?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🟣 HBO Max",
                        "$mainUrl/red/hbo-max?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "⚫ HBO",
                        "$mainUrl/red/hbo?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🟡 AT-X",
                        "$mainUrl/red/at-x?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🔵 BS11",
                        "$mainUrl/red/bs11?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🗻 Fuji TV",
                        "$mainUrl/red/fuji-tv?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🏮 TVTokyo",
                        "$mainUrl/red/tv-tokyo?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "🗼 TokyoMX",
                        "$mainUrl/red/tokyo-mx?año=0&nota=0&orden=recientes$pageSuffix"
                    )
                },
                async {
                    getCategory(
                        "⛩️ Anime",
                        "$mainUrl/animes?año=0&nota=0&sort=updated$pageSuffix"
                    )
                }
            )

            val lists = tasks.awaitAll().filterNotNull().filter { it.list.isNotEmpty() }
            Log.d(TAG, "getMainPage: ${lists.size} categorías con contenido")
            newHomePageResponse(lists)
        }

    // ====================== SEARCH ======================
    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()

        val results = mutableListOf<SearchResponse>()
        try {
            results.addAll(
                getSagas().filter { it.name?.contains(query, ignoreCase = true) == true }
            )
        } catch (_: Exception) {}

        try {
            val doc = app.get(fixUrl("/buscar?q=$query")).document
            results.addAll(parseCards(doc))
        } catch (e: Exception) {
            Log.e(TAG, "Error en search: ${e.message}")
        }
        return results.distinctBy { it.url }
    }

    // ====================== LOAD ======================
    override suspend fun load(url: String): LoadResponse? {
        // ---------- SAGAS ----------
        if (url.contains("/saga/")) {
            val index = url.substringAfter("/saga/").toIntOrNull()
                ?: throw ErrorLoadingException()
            val saga = getSagaData(index) ?: throw ErrorLoadingException()

            val episodes = saga.movies?.mapIndexedNotNull { i, movie ->
                val movieUrl = movie.url ?: return@mapIndexedNotNull null
                try {
                    val doc = app.get(movieUrl).document
                    val realTitle = doc.selectFirst("meta[property=og:title]")
                        ?.attr("content")
                        ?.substringBefore("|")
                        ?.trim()
                        ?.replace(Regex("^Ver\\s+", RegexOption.IGNORE_CASE), "")
                        ?.replace(Regex("\\s+Online.*$", RegexOption.IGNORE_CASE), "")
                        ?: movie.name
                        ?: "Película ${i + 1}"

                    val realPoster =
                        doc.selectFirst("meta[property=og:image]")?.attr("content")
                            ?: saga.poster
                    val realDesc =
                        doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

                    newEpisode(movieUrl) {
                        this.name = realTitle
                        this.description = realDesc
                        this.posterUrl = realPoster
                        this.episode = i + 1
                        this.season = 1
                    }
                } catch (_: Exception) {
                    newEpisode(movieUrl) {
                        this.name = movie.name ?: "Película ${i + 1}"
                        this.posterUrl = saga.poster
                        this.episode = i + 1
                        this.season = 1
                    }
                }
            } ?: emptyList()

            return newTvSeriesLoadResponse(
                saga.title ?: "Saga",
                url,
                TvType.TvSeries,
                episodes
            ) {
                this.posterUrl = saga.poster
                this.plot = saga.description
            }
        }

        // ---------- NORMAL ----------
        val doc = app.get(url).document
        var isAnime = url.contains("/anime/") || url.contains("/animes/")
        val isSeries = url.contains("/serie/")

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")
                ?.attr("content")
                ?.substringBefore("|")
                ?.trim()
            ?: "Sin título"

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[name=description]")?.attr("content") ?: ""
        val recommendations = getRecommendations(doc)

        // Detectar anime por badges/tags aunque la URL sea /serie/
        if (isSeries && !isAnime) {
            val hasAnimeBadge = doc.selectFirst(".badge-anime") != null
            val hasAnimeText = doc.select(".detail-field span")
                .any { it.text().equals("anime", ignoreCase = true) }
            val hasAnimeTag = doc.select(".tags a")
                .any { it.text().contains("anime", ignoreCase = true) }
            isAnime = hasAnimeBadge || hasAnimeText || hasAnimeTag
            if (isAnime) Log.d(TAG, "✅ Detectado anime por badge/tag: $title")
        }

        val episodes = mutableListOf<Episode>()
        doc.select("a.ep-item").forEach { ep ->
            val epUrl = fixUrl(ep.attr("href"))
            val epNum = ep.selectFirst(".ep-num")
                ?.text()
                ?.replace("E", "")
                ?.trim()
                ?.toIntOrNull()
                ?: 0
            val season = Regex("""temporada-(\d+)""")
                .find(epUrl)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: 1
            val epTitle = ep.selectFirst("p.text-sm, p.leading-tight")
                ?.text()
                ?.trim()
                ?: "Episodio $epNum"

            var thumb: String? = null
            val imgElement = ep.selectFirst("img")
            if (imgElement != null) {
                thumb = imgElement.attr("data-src")
                if (thumb.isNullOrEmpty()) thumb = imgElement.attr("src")
            }

            val description = ep.select("p.text-xs, p.line-clamp-2")
                .map { it.text().trim() }
                .firstOrNull {
                    it.length > 10 && !it.matches(Regex("""\d{2}/\d{2}/\d{4}"""))
                }

            episodes.add(
                newEpisode(epUrl) {
                    this.name = epTitle
                    this.description = description
                    this.episode = epNum
                    this.season = season
                    this.posterUrl = thumb ?: poster
                }
            )
        }

        Log.d(TAG, "load($url) → title='$title' isAnime=$isAnime isSeries=$isSeries episodes=${episodes.size}")

        if (isAnime) {
            if (episodes.size <= 1 && !isSeries) {
                val movieUrl = episodes.firstOrNull()?.data ?: url
                return newMovieLoadResponse(title, url, TvType.AnimeMovie, movieUrl) {
                    this.recommendations = recommendations
                    this.posterUrl = poster
                    this.plot = plot
                }
            }

            return newAnimeLoadResponse(title, url, TvType.Anime) {
                this.posterUrl = poster
                this.plot = plot
                addEpisodes(
                    DubStatus.Dubbed,
                    episodes.sortedWith(compareBy({ it.season }, { it.episode }))
                )
                this.recommendations = recommendations
            }
        }

        if (isSeries) {
            return newTvSeriesLoadResponse(
                title,
                url,
                TvType.TvSeries,
                episodes.sortedWith(compareBy({ it.season }, { it.episode }))
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.recommendations = recommendations
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.recommendations = recommendations
        }
    }

    // ====================== GENERADOR DEL ESCUDO X-SL-RENDER ======================
    private fun generateSlRender(token: String, timeOffsetMs: Long = 0): String {
        val minute = (System.currentTimeMillis() + timeOffsetMs) / 60000
        val input = "$token:$minute:sololatino_render_shield_2026"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return hash.substring(0, 16)
    }

    // ====================== LOAD LINKS ======================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(TAG, "========== loadLinks INICIO ==========")
        Log.d(TAG, "URL solicitada: $data")

        try {
            // 1. Obtener la página y los tokens
            val response = app.get(
                data,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Referer" to mainUrl
                )
            )
            val doc = response.document
            val xsrf = response.cookies["XSRF-TOKEN"]?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: ""
            val tokens = doc.select("button[data-player-token], [data-player-token]")
                .mapNotNull { btn ->
                    val label = (btn.text() + " " + btn.attr("class")).lowercase()
                    if (label.contains("trailer") || label.contains("preview")) null
                    else btn.attr("data-player-token").takeIf { it.isNotBlank() }
                }.distinct()

            Log.d(TAG, "Tokens encontrados: ${tokens.size}")
            if (tokens.isEmpty()) return false

            // 2. Procesar cada token
            for (token in tokens) {
                try {
                    // Calculamos el hash X-SL-Render
                    val slRender = generateSlRender(token)
                    Log.d(TAG, "Header X-SL-Render generado: $slRender")

                    val headers = mutableMapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "application/json",
                        "Content-Type" to "application/json",
                        "Origin" to mainUrl,
                        "Referer" to data,
                        "X-Requested-With" to "XMLHttpRequest",
                        "X-SL-Render" to slRender // <--- AQUI INYECTAMOS EL ESCUDO
                    )
                    if (xsrf.isNotBlank()) {
                        headers["X-XSRF-TOKEN"] = xsrf
                    }

                    val res = app.post(
                        "$mainUrl/api/player-url",
                        headers = headers,
                        json = mapOf("t" to token)
                    )

                    val body = res.text
                    Log.d(TAG, "API /player-url status=${res.code}")
                    Log.d(TAG, "API /player-url body: ${body.take(400)}")

                    if (res.code == 200) {
                        val playerUrl = Regex(""""url"\s*:\s*"([^"]+)"""")
                            .find(body)?.groupValues?.get(1)
                            ?.replace("\\/", "/")
                            ?: Regex(""""player_url"\s*:\s*"([^"]+)"""")
                                .find(body)?.groupValues?.get(1)
                                ?.replace("\\/", "/")
                            ?: Regex("""https?://(?:player\.pelisserieshoy\.com|embed69\.org|morencius\.com)/[^\s"']+""")
                                .find(body)?.value

                        if (!playerUrl.isNullOrBlank()) {
                            Log.d(TAG, "✅ URL del reproductor encontrada: $playerUrl")
                            // Enviamos la URL al extractor final
                            Embed69Extractor.load(playerUrl, data, subtitleCallback, callback)
                            return true
                        }
                    } else {
                        Log.w(TAG, "❌ Falló el token, código HTTP: ${res.code}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error procesando token: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error general en loadLinks: ${e.message}", e)
        }

        Log.d(TAG, "========== loadLinks FIN: No se encontraron enlaces ==========")
        return false
    }
}