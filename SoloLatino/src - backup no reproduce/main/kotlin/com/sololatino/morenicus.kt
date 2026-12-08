package com.sololatino

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.M3u8Helper
import android.util.Log

class MorenciusExtractor : ExtractorApi() {
    override val name = "Morencius"
    override val mainUrl = "https://morencius.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36",
                "Referer" to (referer ?: mainUrl)
            )
            val html = app.get(url, headers = headers).text

            // Buscar TODOS los eval(function(p,a,c,k,e,d)...)
            val packedRegex = Regex("""eval\(function\(p,a,c,k,e,[rd]\).*?\)\)""", RegexOption.DOT_MATCHES_ALL)
            val unpacked = packedRegex.findAll(html)
                .mapNotNull { JsUnpacker(it.value).unpack() }
                .toList()

            val ref = url.substringBefore("/embed/")
            var found = false

            // Buscar sources en el JS desempaquetado
            for (script in unpacked) {
                // sources: [{file: "..."}]
                Regex("""file\s*:\s*["']([^"']+)["']""").findAll(script).forEach { m ->
                    val link = m.groupValues[1].replace("\\/", "/")
                    if (link.startsWith("http") && (link.contains(".m3u8") || link.contains(".mp4"))) {
                        if (link.contains(".m3u8")) {
                            M3u8Helper.generateM3u8(
                                source = name,
                                streamUrl = link,
                                referer = ref,
                                headers = headers
                            ).forEach(callback)
                        } else {
                            callback.invoke(
                                newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                                    this.referer = ref
                                    this.headers = headers
                                }
                            )
                        }
                        found = true
                    }
                }
                // Fallback: URLs directas en el JS
                Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)[^\s"'<>\\]*""").findAll(script).forEach { m ->
                    val link = m.value.replace("\\/", "/")
                    if (link.contains(".m3u8")) {
                        M3u8Helper.generateM3u8(name, link, ref, headers = headers).forEach(callback)
                    } else {
                        callback.invoke(
                            newExtractorLink(name, name, link, ExtractorLinkType.VIDEO) {
                                this.referer = ref
                                this.headers = headers
                            }
                        )
                    }
                    found = true
                }
            }

            if (!found) {
                Log.w("Morencius", "No se pudo desempaquetar sources de $url")
            }
        } catch (e: Exception) {
            Log.e("Morencius", "Error: ${e.message}", e)
        }
    }
}