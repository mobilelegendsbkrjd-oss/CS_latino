package com.verpeliculasonline

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow

// ═══════════════════════════════════════════════════════════════
//  UniversalHostResolver
//  Usa la lógica de extractores de MundoDonghua (probada en Voe,
//  VidHide, StreamWish, Byse). Funciona como resolver unificado.
// ═══════════════════════════════════════════════════════════════

object UniversalHostResolver {

    // ---------- Helpers ----------
    private val ROOT_REGEX = Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE)
    private val M3U8_REGEX = Regex("""["']((?:https?:)?/[^"'\s]*?m3u8[^"'\s]*)["']""")
    private val MP4_REGEX = Regex("""["']((?:https?:)?//[^"'\s]+?\.mp4[^"'\s]*)["']""")

    private fun root(url: String, fallback: String): String =
        ROOT_REGEX.find(url)?.groupValues?.get(1) ?: fallback

    private fun clean(text: String): String =
        text.replace("\\/", "/").replace("&amp;", "&").trim()

    private fun absolute(base: String, url: String): String {
        if (url.startsWith("http", true)) return url
        if (url.startsWith("//")) return "https:$url"
        return try { URI(base).resolve(url).toString() } catch (_: Exception) { url }
    }

    private fun decodeB64(text: String): ByteArray? {
        return try {
            var s = text.trim().replace('-', '+').replace('_', '/').trimEnd('=')
            while (s.length % 4 != 0) s += "="
            Base64.decode(s, Base64.DEFAULT)
        } catch (_: Exception) { null }
    }

    private fun aesGcm(blob: ByteArray, key: ByteArray, iv: ByteArray): String? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(blob), Charsets.UTF_8)
        } catch (_: Exception) { null }
    }

    private suspend fun fetch(url: String, ref: String?): String? {
        return try {
            app.get(url, referer = ref, headers = mapOf("User-Agent" to USER_AGENT), timeout = 20).text
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null }
    }

    private fun quality(label: String?): Int =
        Regex("""(\d{3,4})""").find(label ?: "")?.value?.toIntOrNull() ?: Qualities.Unknown.value

    private suspend fun emitStream(
        name: String,
        url: String,
        ref: String,
        hdrs: Map<String, String>,
        label: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (url.isBlank()) return false
        if (url.contains("m3u8", true)) {
            val links = M3u8Helper.generateM3u8(name, url, referer = ref, headers = hdrs)
            links.forEach(callback)
            return links.isNotEmpty()
        }
        callback(
            newExtractorLink(name, name, url, ExtractorLinkType.VIDEO) {
                this.referer = ref
                this.quality = quality(label)
                this.headers = hdrs
            }
        )
        return true
    }

    // ---------- Punto de entrada ----------
    suspend fun resolve(
        rawUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val url = rawUrl.trim().replace("\\/", "/")
        if (!url.startsWith("http")) return false

        val lower = url.lowercase()

        return try {
            when {
                isVoe(lower) -> extractVoe(url, referer, subtitleCallback, callback)
                isVidHidePro(lower) -> extractVidHidePro(url, referer, subtitleCallback, callback)
                isStreamWish(lower) -> extractStreamWish(url, referer, subtitleCallback, callback)
                isByse(lower) -> extractByse(url, referer, subtitleCallback, callback)
                else -> {
                    var found = false
                    try {
                        loadExtractor(url, referer, subtitleCallback) {
                            found = true
                            callback.invoke(it)
                        }
                    } catch (_: Exception) {}
                    if (!found) {
                        found = tryGeneric(url, referer, callback)
                    }
                    found
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  VOE
    // ═══════════════════════════════════════════════════════════
    private fun isVoe(lower: String): Boolean {
        val aliases = listOf(
            "voe.sx", "voe.", "jilliandescribecompany.com", "mikayalaarealike.com",
            "christopheruntilpoint.com", "walterprettytheir.com", "crystaltreatmenteast.com",
            "lauradaydo.com", "lancewhosedifficult.com", "dianaavoidthey.com",
            "jefferycontrolmodel.com", "charlestoughrace.com", "richardquestionbuilding.com",
            "jessicayeahcatch.com"
        )
        return aliases.any { lower.contains(it) }
    }

    private suspend fun extractVoe(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageReferer = referer.ifBlank { "https://voe.sx" }
        var current = url
        var page = fetch(current, pageReferer) ?: return false

        val hop = VOE_REDIRECT.find(page)?.groupValues?.get(1)
        if (hop != null && hop != current) {
            current = hop
            page = fetch(current, pageReferer) ?: return false
        }

        val headers = voePlaybackHeaders(current)
        val config = voeConfigIn(page)
        if (config == null) {
            return emitFromPlayerPage("VOE", current, page, current, headers, callback)
        }

        val tree = try { JSONObject(config) } catch (_: Exception) { null }

        tree?.optJSONArray("captions")?.let { caps ->
            for (i in 0 until caps.length()) {
                val track = caps.optJSONObject(i) ?: continue
                val file = track.optString("file").ifBlank { track.optString("url") }
                if (file.isBlank()) continue
                val label = track.optString("label").ifBlank { track.optString("language") }
                try {
                    subtitleCallback(SubtitleFile(label.ifBlank { "Unknown" }, absolute(current, clean(file))))
                } catch (_: Exception) {}
            }
        }

        val hls = tree?.optString("source").orEmpty()
        val direct = tree?.optString("direct_access_url").orEmpty()
        var produced = false
        if (hls.isNotBlank()) produced = emitStream("VOE", clean(hls), current, headers, null, callback)
        if (!produced && direct.isNotBlank()) produced = emitStream("VOE", clean(direct), current, headers, null, callback)
        return produced
    }

    private fun voePlaybackHeaders(pageUrl: String): Map<String, String> =
        mapOf("User-Agent" to USER_AGENT, "Referer" to pageUrl, "Origin" to root(pageUrl, "https://voe.sx"))

    private fun voeConfigIn(page: String): String? {
        val packed = VOE_PAYLOAD.find(page)?.groupValues?.get(1)?.trim() ?: return null
        var text = packed
        for (junk in VOE_JUNK) text = text.replace(junk, "")
        text = rotate13(text)
        text = text.filter { it in BASE64_ALPHABET }

        val once = decodeB64(text)?.toString(Charsets.UTF_8) ?: return null
        val shifted = String(CharArray(once.length) { (once[it].code - 3).toChar() })
        val decoded = decodeB64(shifted.reversed())?.toString(Charsets.UTF_8) ?: return null
        return decoded.takeIf { it.trimStart().startsWith("{") }
    }

    private fun rotate13(text: String): String = buildString(text.length) {
        for (c in text) {
            append(
                when {
                    c in 'a'..'z' -> 'a' + (c - 'a' + 13) % 26
                    c in 'A'..'Z' -> 'A' + (c - 'A' + 13) % 26
                    else -> c
                }
            )
        }
    }

    private val VOE_PAYLOAD = Regex(
        """<script[^>]+application/json[^>]*>\s*\[\s*"([^"]+)"\s*]\s*</script>""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val VOE_REDIRECT = Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""")
    private val VOE_JUNK = listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")
    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/="

    // ═══════════════════════════════════════════════════════════
    //  VIDHIDE PRO
    // ═══════════════════════════════════════════════════════════
    private fun isVidHidePro(lower: String): Boolean {
        val aliases = listOf(
            "vidhidepro.com", "dhtpre.com", "peytonepre.com", "vidhideplus.com",
            "mivalyo", "dinisglows", "dingtezuni.com", "dintezuvio.com",
            "minochinos.com", "moflix-stream.click", "filelions.to"
        )
        return aliases.any { lower.contains(it) }
    }

    private suspend fun extractVidHidePro(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embed = when {
            url.contains("/d/") -> url.replace("/d/", "/v/")
            url.contains("/download/") -> url.replace("/download/", "/v/")
            url.contains("/file/") -> url.replace("/file/", "/v/")
            else -> url.replace("/f/", "/v/")
        }
        val rootUrl = root(embed, "https://vidhidepro.com")
        val headers = mapOf(
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Origin" to rootUrl,
            "User-Agent" to USER_AGENT
        )
        val page = fetch(embed, referer.ifBlank { "$rootUrl/" }) ?: return false
        return emitFromPlayerPage("VIDHIDE", embed, page, "$rootUrl/", headers, callback)
    }

    // ═══════════════════════════════════════════════════════════
    //  STREAMWISH
    // ═══════════════════════════════════════════════════════════
    private fun isStreamWish(lower: String): Boolean {
        val aliases = listOf("embedwish.com", "hlswish.com", "flaswish.com", "streamwish.to", "swdyu.com", "hglink.to")
        return aliases.any { lower.contains(it) }
    }

    private suspend fun extractStreamWish(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val candidates = buildList {
            add(url)
            val id = wishFileId(url)
            if (id != null) {
                for (host in listOf("https://hlswish.com", "https://flaswish.com", "https://embedwish.com")) {
                    if (!url.startsWith(host)) add("$host/e/$id")
                }
            }
        }
        for (candidate in candidates) {
            val rootUrl = root(candidate, "https://embedwish.com")
            val pageRef = if (candidate == url) referer.ifBlank { "$rootUrl/" } else "$rootUrl/"
            val headers = mapOf("Origin" to rootUrl, "User-Agent" to USER_AGENT)
            val page = fetch(candidate, pageRef) ?: continue
            if (emitFromPlayerPage("STREAMWISH", candidate, page, "$rootUrl/", headers, callback)) return true

            val iframe = Regex("""<iframe[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(page)?.groupValues?.get(1)?.let { absolute(rootUrl, clean(it)) }
            if (iframe != null && iframe != candidate) {
                val embedPage = fetch(iframe, pageRef) ?: continue
                if (emitFromPlayerPage("STREAMWISH", iframe, embedPage, "$rootUrl/", headers, callback)) return true
            }
        }
        return false
    }

    private fun wishFileId(url: String): String? {
        val path = url.substringAfter("://", "").substringAfter('/', "")
            .substringBefore('?').substringBefore('#')
        val last = path.trimEnd('/').substringAfterLast('/').substringBefore('.')
        return last.takeIf { it.length >= 6 && it.all(Char::isLetterOrDigit) }
    }

    // ═══════════════════════════════════════════════════════════
    //  BYSE
    // ═══════════════════════════════════════════════════════════
    private fun isByse(lower: String): Boolean {
        val aliases = listOf("bysekoze.com", "bysejikuar", "f75s", "bysevepoin", "g9r6.com")
        return aliases.any { lower.contains(it) }
    }

    private suspend fun extractByse(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = root(url, "https://bysekoze.com")
        val code = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        if (code.isEmpty()) return false

        val body = fetch("$base/api/videos/$code", url) ?: return false
        val playback = try { JSONObject(body).optJSONObject("playback") } catch (_: Exception) { null } ?: return false

        val partsArr = playback.optJSONArray("key_parts")
        val parts = (0 until (partsArr?.length() ?: 0))
            .mapNotNull { partsArr?.optString(it)?.takeIf { s -> s.isNotEmpty() } }
        val version = playback.optInt("version", 0)
        val pair = listOf(version, 31 - version)
        val keyParts = if (pair.any { it < 1 || it > parts.size }) parts else pair.map { parts[it - 1] }
        val key = keyParts.mapNotNull { decodeB64(it) }.fold(ByteArray(0)) { acc, p -> acc + p }
        val iv = decodeB64(playback.optString("iv", ""))
        val blob = decodeB64(playback.optString("payload", ""))

        if (key.size !in setOf(16, 24, 32) || iv == null || blob == null) return false
        val config = aesGcm(blob, key, iv) ?: return false

        val cfg = try { JSONObject(config) } catch (_: Exception) { return false }
        val playbackHeaders = mapOf("User-Agent" to USER_AGENT, "Origin" to base, "Referer" to "$base/")

        cfg.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                if (t.optString("kind").equals("thumbnails", true)) continue
                val file = t.optString("file").ifBlank { t.optString("url") }
                if (file.isBlank()) continue
                val lang = t.optString("label").ifBlank { t.optString("language").ifBlank { "Unknown" } }
                try { subtitleCallback(SubtitleFile(lang, absolute(base, clean(file)))) } catch (_: Exception) {}
            }
        }

        val sources = cfg.optJSONArray("sources") ?: return false
        var produced = false
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val stream = s.optString("url")
            if (stream.isBlank()) continue
            val label = s.optString("label").ifBlank { s.optString("height") }
            produced = emitStream("BYSE", clean(stream), "$base/", playbackHeaders, label, callback) || produced
        }
        return produced
    }

    // ═══════════════════════════════════════════════════════════
    //  Búsqueda genérica de streams en página de player
    // ═══════════════════════════════════════════════════════════
    private suspend fun emitFromPlayerPage(
        name: String,
        pageUrl: String,
        page: String,
        ref: String,
        hdrs: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val texts = mutableListOf(page.replace("\\/", "/"))

        // JsUnpacker local (reemplaza getPacked/getAndUnpack de CloudStream)
        if (page.contains("eval(function(p,a,c,k,e")) {
            try {
                val unpacked = JsUnpacker(page).unpack()
                if (!unpacked.isNullOrBlank()) {
                    texts.add(unpacked.replace("\\/", "/"))
                }
            } catch (_: Exception) {}
        }

        var produced = false
        val seen = mutableSetOf<String>()

        for (text in texts) {
            for (m in M3U8_REGEX.findAll(text)) {
                if (seen.size >= 3) break
                val stream = absolute(pageUrl, clean(m.groupValues[1]))
                if (!seen.add(stream)) continue
                produced = emitStream(name, stream, ref, hdrs, null, callback) || produced
            }
        }

        if (!produced) {
            for (text in texts) {
                val mp4 = MP4_REGEX.find(text)?.groupValues?.get(1) ?: continue
                val stream = absolute(pageUrl, clean(mp4))
                produced = emitStream(name, stream, ref, hdrs, null, callback) || produced
                if (produced) break
            }
        }
        return produced
    }

    // ═══════════════════════════════════════════════════════════
    //  Fallback genérico simple
    // ═══════════════════════════════════════════════════════════
    private suspend fun tryGeneric(
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val page = fetch(url, referer) ?: return false
        return emitFromPlayerPage("GENERIC", url, page, referer, mapOf("User-Agent" to USER_AGENT), callback)
    }

    // ═══════════════════════════════════════════════════════════
    //  JsUnpacker local (para no depender de getPacked/getAndUnpack)
    // ═══════════════════════════════════════════════════════════
    class JsUnpacker(private val packedJS: String?) {

        fun detect(): Boolean {
            val js = packedJS?.replace(" ", "") ?: return false
            val p = java.util.regex.Pattern.compile("eval\\(function\\(p,a,c,k,e,[rd]")
            val m = p.matcher(js)
            return m.find()
        }

        fun unpack(): String? {
            val js = packedJS ?: return null
            return try {
                var p = java.util.regex.Pattern.compile(
                    """}\s*\('(.*)',\s*(.*?),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""",
                    java.util.regex.Pattern.DOTALL
                )
                var m = p.matcher(js)
                if (m.find() && m.groupCount() == 4) {
                    val payload = m.group(1).replace("\\'", "'")
                    val radixStr = m.group(2)
                    val countStr = m.group(3)
                    val symtab = m.group(4).split("\\|".toRegex()).toTypedArray()

                    val radix = radixStr.toIntOrNull() ?: 36
                    val count = countStr.toIntOrNull() ?: 0
                    if (symtab.size != count) return null

                    val unbase = Unbase(radix)
                    p = java.util.regex.Pattern.compile("\\b\\w+\\b")
                    m = p.matcher(payload)
                    val decoded = StringBuilder(payload)
                    var replaceOffset = 0

                    while (m.find()) {
                        val word = m.group(0)
                        val x = try { unbase.unbase(word) } catch (_: Exception) { break }
                        val value = if (x < symtab.size && x >= 0) symtab[x] else null
                        if (!value.isNullOrEmpty()) {
                            decoded.replace(m.start() + replaceOffset, m.end() + replaceOffset, value)
                            replaceOffset += value.length - word.length
                        }
                    }
                    decoded.toString()
                } else null
            } catch (_: Exception) { null }
        }

        private inner class Unbase(private val radix: Int) {
            private val alphabet62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            private val alphabet95 =
                " !\"#$%&\\'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\\\]^_`abcdefghijklmnopqrstuvwxyz{|}~"

            private var alphabet: String? = null
            private var dictionary: HashMap<String, Int>? = null

            fun unbase(str: String): Int {
                var ret = 0
                if (alphabet == null) {
                    ret = str.toInt(radix)
                } else {
                    val tmp = StringBuilder(str).reverse().toString()
                    for (i in tmp.indices) {
                        ret += (radix.toDouble().pow(i.toDouble()) * dictionary!![tmp.substring(i, i + 1)]!!).toInt()
                    }
                }
                return ret
            }

            init {
                if (radix > 36) {
                    when {
                        radix < 62 -> alphabet = alphabet62.substring(0, radix)
                        radix in 63..94 -> alphabet = alphabet95.substring(0, radix)
                        radix == 62 -> alphabet = alphabet62
                        radix == 95 -> alphabet = alphabet95
                    }
                    dictionary = HashMap(95)
                    for (i in 0 until alphabet!!.length) {
                        dictionary!![alphabet!!.substring(i, i + 1)] = i
                    }
                }
            }
        }
    }
}