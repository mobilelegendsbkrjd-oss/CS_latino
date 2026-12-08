package com.sololatino

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VoeExtractor : ExtractorApi() {
    override val name = "Voe"
    override val mainUrl = "https://voe.sx"
    override val requiresReferer = true

    private var language = "LAT"
    fun withLanguage(lang: String): VoeExtractor { language = lang; return this }

    override suspend fun getUrl(
        url: String, referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        try {
            val headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                "Referer" to (referer ?: mainUrl),
            )
            val html = app.get(url, headers = headers).text

            Regex(""""source"\s*:\s*"(https?://[^"]+\.m3u8[^"]*)"""")
                .find(html)?.groupValues?.get(1)?.let { emit(it, url, headers, callback); return }
            Regex(""""file"\s*:\s*"(https?://[^"]+\.m3u8[^"]*)"""")
                .find(html)?.groupValues?.get(1)?.let { emit(it, url, headers, callback); return }

            val encMatch = Regex(""""encrypted"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            if (encMatch != null) {
                val keyMatch = Regex(""""key"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
                if (keyMatch != null) {
                    val raw = Base64.decode(encMatch, Base64.DEFAULT)
                    val iv = raw.copyOfRange(0, 12)
                    val data = raw.copyOfRange(12, raw.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        SecretKeySpec(Base64.decode(keyMatch, Base64.DEFAULT), "AES"),
                        GCMParameterSpec(128, iv)
                    )
                    val json = JSONObject(String(cipher.doFinal(data)))
                    val src = json.optString("source").ifBlank { json.optString("file") }
                    if (src.isNotBlank()) { emit(src, url, headers, callback); return }
                }
            }
            Log.w("Voe", "No se pudo resolver: $url")
        } catch (e: Exception) {
            Log.e("Voe", "Error: ${e.message}")
        }
    }

    // newExtractorLink es suspend: hay que marcarlo suspend
    private suspend fun emit(
        link: String, referer: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback.invoke(
            newExtractorLink(name, "$language[Voe]", link, ExtractorLinkType.M3U8) {
                this.referer = referer
                this.headers = headers
            }
        )
    }
}