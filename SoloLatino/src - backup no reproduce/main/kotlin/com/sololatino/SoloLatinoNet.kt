package com.sololatino

import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.Requests
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/**
 * Cliente HTTP de respaldo para sololatino.net.
 *
 * El sitio esta protegido por Cloudflare con una regla de firewall (error
 * 1020, "Sorry, you have been blocked") que decide por la huella del cliente:
 * da igual el user-agent, las cabeceras o la cookie `cf_clearance`, la
 * respuesta es siempre 403, mientras que la misma url cargada en un
 * navegador responde 200. Por eso el camino principal es el WebView de
 * [SoloLatinoWeb].
 *
 * Este cliente se queda como respaldo (por si Cloudflare deja de bloquear a
 * los clientes scripted) y para las paginas del reproductor que si se pueden
 * pedir con OkHttp. No se usa [com.lagradost.cloudstream3.network.CloudflareKiller]
 * a proposito: ese interceptor espera a que aparezca una cookie
 * `cf_clearance`, que aqui nunca se emite porque no hay reto que resolver, y
 * por lo tanto se quedaba 60 segundos esperando antes de devolver la pagina
 * de bloqueo.
 *
 * Ademas tiene timeouts propios: el cliente por defecto de CloudStream deja
 * el `readTimeout` de OkHttp (10 s), que es poco para este sitio.
 */
internal object SoloLatinoNet {
    /** Segundos para establecer la conexion. */
    private const val CONNECT_TIMEOUT = 20L

    /** Segundos para leer la respuesta. */
    private const val READ_TIMEOUT = 30L

    /**
     * Cliente HTTP propio. Se deriva del de CloudStream (para heredar la
     * cache, las cabeceras y el user-agent de navegador) pero con timeouts
     * adecuados y sin limite total de llamada.
     */
    val requests: Requests by lazy {
        val client = app.baseClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(CONNECT_TIMEOUT, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT, TimeUnit.SECONDS)
            .writeTimeout(READ_TIMEOUT, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
        Requests().apply {
            baseClient = client
            defaultHeaders = app.defaultHeaders
            defaultReferer = app.defaultReferer
            defaultData = app.defaultData
            defaultCookies = app.defaultCookies
            // Sin cache: la pagina del episodio incluye un token con
            // caducidad y una copia cacheada devolveria enlaces expirados.
            defaultCacheTime = 0
            defaultCacheTimeUnit = TimeUnit.SECONDS
            // 0 = no sobrescribir los timeouts del cliente con los de NiceHttp.
            defaultTimeOut = 0L
            responseParser = app.responseParser
        }
    }
}