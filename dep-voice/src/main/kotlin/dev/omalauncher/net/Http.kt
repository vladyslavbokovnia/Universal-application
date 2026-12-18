package dev.omalauncher.net

import java.net.HttpURLConnection
import java.net.URL

fun openHttp(url: String, readTimeout: Int = 30_000): HttpURLConnection {
    return (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        this.readTimeout = readTimeout
        instanceFollowRedirects = true
        requestMethod = "GET"
    }
}
