package com.sololatino

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class PlayHydrax : ExtractorApi() {
    override var name = "PlayHydrax"
    override var mainUrl = "https://playhydrax.com"
    override val requiresReferer = true

    private var language: String = "LAT"

    fun withLanguage(lang: String): PlayHydrax {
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
            val headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                "Origin" to "https://playhydrax.com",
                "Referer" to "https://playhydrax.com/"
            )

            val html = app.get(url, headers = headers).text
            val encryptedRegex = Regex("""const\s+datas\s*=\s*"([^"]*)"""")
            val encryptedMatch = encryptedRegex.find(html)

            if (encryptedMatch == null) {
                Log.e("PlayHydrax", "No se encontró 'const datas'")
                return
            }

            val encrypted = encryptedMatch.groupValues[1]
            val jsonBody = """{"text": "$encrypted"}""".trimIndent()
            val requestBody = jsonBody.toRequestBody("application/json".toMediaType())

            val apiResponse = app.post(
                url = "https://enc-dec.app/api/dec-abyss",
                headers = headers,
                requestBody = requestBody
            )

            if (apiResponse.code != 200) return

            val json = JSONObject(apiResponse.text)
            if (json.optLong("status", 0) != 200L) return
            val result = json.optJSONObject("result") ?: return
            val sourcesArray = result.optJSONArray("sources") ?: return

            for (i in 0 until sourcesArray.length()) {
                val source = sourcesArray.getJSONObject(i)
                if (!source.optBoolean("status", false)) continue
                val videoUrl = source.optString("url")
                if (videoUrl.isBlank()) continue
                val type = source.optString("type")
                val codec = source.optString("codec")
                val quality = getQualityFromName(type)
                val nameStr = if (codec.isNotBlank()) {
                    "$language[$name-${codec.uppercase()}]"
                } else {
                    "$language[$name]"
                }
                callback.invoke(
                    newExtractorLink(
                        source = "SoloLatino",
                        name = nameStr,
                        url = videoUrl,
                        type = INFER_TYPE
                    ) {
                        this.quality = quality
                        this.headers = mapOf("Referer" to "https://playhydrax.com/")
                    }
                )
            }
        } catch (e: Exception) {
            Log.e("PlayHydrax", "Error: ${e.message}")
        }
    }
}