package com.sololatino

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor

class XupalaceExtractor : ExtractorApi() {

    override val name = "Xupalace"
    override val mainUrl = "https://xupalace.org"
    override val requiresReferer = true

    private var language: String = "LAT"

    fun withLanguage(lang: String): XupalaceExtractor {
        this.language = lang
        return this
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val safeUrl = url.replace("xupalace.com", "xupalace.org")
            val mainReferer = referer ?: mainUrl

            println("[Xupalace] Procesando: $safeUrl (Idioma: $language)")

            val doc = app.get(safeUrl, referer = mainReferer).document
            val html = doc.html()

            val candidates = mutableListOf<String>()

            fun clean(u: String): String {
                return u.replace("\\/", "/")
                    .replace("&amp;", "&")
                    .trim()
            }

            // go_to_playerVast
            Regex("""go_to_playerVast\s*\(\s*['"]([^'"]+)""")
                .findAll(html)
                .forEach {
                    candidates.add(clean(it.groupValues[1]))
                }

            // go_to_player
            Regex("""go_to_player\s*\(\s*['"]([^'"]+)""")
                .findAll(html)
                .forEach {
                    candidates.add(clean(it.groupValues[1]))
                }

            // iframes
            doc.select("iframe[src]").forEach {
                val src = it.attr("abs:src")
                if (src.startsWith("http")) {
                    candidates.add(clean(src))
                }
            }

            // raw urls
            Regex("""https?://[^\s'"]+""")
                .findAll(html)
                .forEach {
                    val link = it.value
                    if (knownHosts.any { h -> link.contains(h) }) {
                        candidates.add(clean(link))
                    }
                }

            // limpiar + ordenar
            val unique = candidates
                .distinct()
                .filter { it.startsWith("http") }
                .sortedBy {
                    when {
                        it.contains("vidhide") -> 0
                        it.contains("filemoon") -> 1
                        it.contains("dood") -> 2
                        it.contains("voe") -> 3
                        it.contains("wish") -> 4
                        it.contains("minochinos") -> 5
                        else -> 99
                    }
                }

            var found = false

            for (embed in unique) {
                println("[Xupalace] -> $embed")

                try {
                    when {
                        // DOOD
                        embed.contains("dood") -> {
                            DoodExtractor().getUrl(embed, safeUrl, subtitleCallback, callback)
                            found = true
                        }
                        // MINOCHINOS / VIDHIDE
                        embed.contains("minochinos") || embed.contains("vidhide") -> {
                            MinochinosExtractorV2().withLanguage(language).getUrl(embed, safeUrl, subtitleCallback, callback)
                            found = true
                        }
                        // PLAYHYDRAX
                        embed.contains("playhydrax") -> {
                            PlayHydrax().withLanguage(language).getUrl(embed, safeUrl, subtitleCallback, callback)
                            found = true
                        }
                        // STREAMWISH
                        embed.contains("wish") || embed.contains("streamwish") || embed.contains("hglink") -> {
                            loadExtractor(embed, safeUrl, subtitleCallback) {
                                found = true
                                callback(it)
                            }
                        }
                        // FILEMOON
                        embed.contains("filemoon") -> {
                            loadExtractor(embed, safeUrl, subtitleCallback) {
                                found = true
                                callback(it)
                            }
                        }
                        // VOE
                        embed.contains("voe") -> {
                            loadExtractor(embed, safeUrl, subtitleCallback) {
                                found = true
                                callback(it)
                            }
                        }
                        // DEFAULT
                        else -> {
                            loadExtractor(embed, safeUrl, subtitleCallback) {
                                found = true
                                callback(it)
                            }
                        }
                    }
                } catch (e: Exception) {
                    println("[Xupalace] error: ${e.message}")
                }
            }

            // fallback
            if (!found) {
                println("[Xupalace] fallback")
                loadExtractor(safeUrl, mainReferer, subtitleCallback) {
                    callback(it)
                }
            }

        } catch (e: Exception) {
            println("[Xupalace] fatal error: ${e.message}")
        }
    }

    private val knownHosts = listOf(
        "vidhide",
        "filemoon",
        "dood",
        "voe",
        "wish",
        "streamwish",
        "minochinos",
        "playhydrax"
    )
}