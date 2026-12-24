package com.kizaku.sdk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit

class ZakuHttpClient(
    private val defaultUserAgent: String =
        "Mozilla/5.0 (Linux; Android 14; Kestrel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
) {
    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun getText(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): String = withContext(Dispatchers.IO) {
        val merged = buildMap<String, String> {
            put("User-Agent", defaultUserAgent)
            put("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
            putAll(headers)
        }
        val request = Request.Builder()
            .url(url)
            .headers(merged.toHeaders())
            .get()
            .build()

        okHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ZakuNetworkException(response.code, "HTTP ${response.code} for $url")
            }
            response.body?.string().orEmpty()
        }
    }

    suspend fun getDocument(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): Document {
        val html = getText(url, headers)
        return Jsoup.parse(html, url)
    }

    suspend fun postForm(
        url: String,
        formParams: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): String = withContext(Dispatchers.IO) {
        val formBody = FormBody.Builder().apply {
            formParams.forEach { (k, v) -> add(k, v) }
        }.build()

        val merged = buildMap<String, String> {
            put("User-Agent", defaultUserAgent)
            putAll(headers)
        }

        val request = Request.Builder()
            .url(url)
            .headers(merged.toHeaders())
            .post(formBody)
            .build()

        okHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ZakuNetworkException(response.code, "HTTP ${response.code} for $url")
            }
            response.body?.string().orEmpty()
        }
    }
}

class ZakuNetworkException(val statusCode: Int, message: String) : Exception(message)
