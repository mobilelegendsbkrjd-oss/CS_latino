package com.sololatino

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class F75s : ExtractorApi() {
    override var name = "F75s"
    override var mainUrl = "https://f75s.com"
    override val requiresReferer = true

    private var language: String = "LAT"

    fun withLanguage(lang: String): F75s {
        this.language = lang
        return this
    }

    private fun decode(value: String): ByteArray {
        val normalized = value + "=".repeat((4 - (value.length % 4)) % 4)
        return Base64.decode(normalized, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            if (language != "LAT" && language != "SUB") return

            val code = url.substringAfterLast("/")
            val embedUrl = "$mainUrl/embed/$code"

            val headers = mapOf(
                "Referer" to (referer ?: mainUrl),
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
            )

            val res = app.get(embedUrl, headers = headers)

            try {
                val root = JSONObject(res.text)
                val playback = root.optJSONObject("playback")
                if (playback != null) {
                    val algorithm = playback.optString("algorithm")
                    if (algorithm.contains("AES-256-GCM", true)) {
                        val iv = playback.getString("iv")
                        val payload = playback.getString("payload")
                        val keyParts = root.optJSONArray("keys") ?: JSONArray()
                        val key = buildString {
                            for (i in 0 until keyParts.length()) append(keyParts.getString(i))
                        }
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(
                            Cipher.DECRYPT_MODE,
                            SecretKeySpec(key.toByteArray(), "AES"),
                            GCMParameterSpec(128, decode(iv))
                        )
                        val decrypted = cipher.doFinal(decode(payload))
                        val json = JSONObject(String(decrypted))
                        val sources = json.optJSONArray("sources") ?: JSONArray()
                        for (i in 0 until sources.length()) {
                            val file = sources.getJSONObject(i).optString("file")
                            if (file.isNullOrBlank()) continue
                            callback.invoke(
                                newExtractorLink("SoloLatino", "$language[$name]", file) {
                                    this.type = if (file.contains(".m3u8")) ExtractorLinkType.M3U8
                                    else ExtractorLinkType.VIDEO
                                    this.referer = embedUrl
                                }
                            )
                        }
                        return
                    }
                }
            } catch (_: Exception) {}

            Regex("""https?:\/\/[^\s"'<>]+""")
                .findAll(res.text)
                .map { it.value }
                .distinct()
                .forEach { file ->
                    if (file.contains(".m3u8") || file.contains(".mp4")) {
                        callback.invoke(
                            newExtractorLink("SoloLatino", "$language[$name]", file) {
                                this.type = if (file.contains(".m3u8")) ExtractorLinkType.M3U8
                                else ExtractorLinkType.VIDEO
                                this.referer = embedUrl
                            }
                        )
                    }
                }
        } catch (e: Exception) {
            Log.e("F75s", "Error: ${e.message}")
        }
    }
}