package com.sololatino

import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.Requests
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

internal object SoloLatinoNet {
    private const val CONNECT_TIMEOUT = 20L
    private const val READ_TIMEOUT = 30L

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
            defaultCacheTime = 0
            defaultCacheTimeUnit = TimeUnit.SECONDS
            defaultTimeOut = 0L
            responseParser = app.responseParser
        }
    }
}