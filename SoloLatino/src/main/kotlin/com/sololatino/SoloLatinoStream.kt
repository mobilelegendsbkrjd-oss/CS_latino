package com.sololatino

import android.webkit.CookieManager
import kotlinx.coroutines.delay

internal object SoloLatinoStream {
    private const val TIMEOUT_MS = 20_000L
    private const val LOAD_TIMEOUT_MS = 12_000L

    suspend fun resolve(name: String, playerUrl: String, referer: String?): SoloLatinoLink? {
        SoloLatinoWeb.interceptedStream = null
        SoloLatinoWeb.interceptedHeaders = emptyMap()
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        if (!SoloLatinoWeb.loadOnce(playerUrl, headers, LOAD_TIMEOUT_MS)) {
            return null
        }
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val stream = SoloLatinoWeb.interceptedStream
            if (!stream.isNullOrBlank()) {
                val requestHeaders = SoloLatinoWeb.interceptedHeaders
                val page = requestHeaders["referer"] ?: referer ?: playerUrl
                val streamHeaders = buildMap {
                    put("Referer", page)
                    put("User-Agent", SoloLatinoWeb.browserUserAgent())
                    requestHeaders["origin"]?.let { put("Origin", it) }
                    requestHeaders["cookie"]?.let { put("Cookie", it) }
                    runCatching { CookieManager.getInstance().getCookie(stream) }
                        .getOrNull()?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
                }
                return SoloLatinoLink(name, stream, SoloLatinoKind.HLS, page, streamHeaders)
            }
            delay(250)
        }
        return null
    }
}