package com.personal.financecollector.admin

import com.personal.financecollector.sync.BackendApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface AdminResult {
    data class Ok(val value: String) : AdminResult
    data object Unauthorized : AdminResult
    data class Failed(val message: String) : AdminResult
}

/** The dashboard's admin API from the phone. The session cookie is kept only in memory, never saved. */
class AdminApi(client: OkHttpClient) {

    private val http = client.newBuilder().readTimeout(100, TimeUnit.SECONDS).callTimeout(110, TimeUnit.SECONDS).build()
    private val json = "application/json".toMediaType()

    @Volatile
    private var session: String? = null

    fun forget() {
        session = null
    }

    suspend fun login(baseUrl: String, user: String, password: String): AdminResult {
        val body = JSONObject().put("username", user).put("password", password).toString().toRequestBody(json)
        return send(baseUrl, "/api/admin/login", captureSession = true) { it.post(body) }
    }

    suspend fun logout(baseUrl: String) {
        send(baseUrl, "/api/admin/logout", captureSession = false) { it.post("".toRequestBody(json)) }
    }

    suspend fun get(baseUrl: String, path: String, query: Map<String, String?>): AdminResult =
        send(baseUrl, path, query = query, captureSession = false) { it.get() }

    private suspend fun send(
        baseUrl: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        captureSession: Boolean,
        method: (Request.Builder) -> Request.Builder,
    ): AdminResult = withContext(Dispatchers.IO) {
        val base = BackendApi.normalizeBaseUrl(baseUrl) ?: return@withContext AdminResult.Failed("The server address is not https")
        val url = "$base$path".toHttpUrl().newBuilder().apply {
            query.forEach { (key, value) -> if (!value.isNullOrEmpty()) addQueryParameter(key, value) }
        }.build()
        val builder = Request.Builder().url(url)
        session?.let { builder.header("Cookie", "$COOKIE=$it") }
        try {
            http.newCall(method(builder).build()).execute().use { response ->
                when (val code = response.code) {
                    in 200..299 -> {
                        if (captureSession) {
                            session = response.headers("Set-Cookie")
                                .firstNotNullOfOrNull { Regex("^$COOKIE=([^;]+)").find(it)?.groupValues?.get(1) }
                        }
                        AdminResult.Ok(response.body.string())
                    }
                    401, 403 -> AdminResult.Unauthorized
                    429 -> AdminResult.Failed("Too many attempts, wait a minute")
                    else -> AdminResult.Failed("HTTP $code")
                }
            }
        } catch (e: IOException) {
            AdminResult.Failed("Could not reach the server (${e.javaClass.simpleName})")
        }
    }

    private companion object {
        const val COOKIE = "fin_session"
    }
}
