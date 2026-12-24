package me.rerere.rikkahub.plugin

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MAX_FETCH_BYTES = 2 * 1024 * 1024
private const val MAX_FETCH_REQUEST_BYTES = 2 * 1024 * 1024
private const val DEFAULT_FETCH_TIMEOUT_MS = 20_000
private const val MAX_FETCH_TIMEOUT_MS = 60_000
private const val DEFAULT_MAX_REDIRECTS = 5
private const val MAX_REDIRECTS_LIMIT = 10

private val HTTP_CLIENT: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
}

private val STREAM_HTTP_CLIENT: OkHttpClient by lazy {
    HTTP_CLIENT.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
}

private val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
private val FORBIDDEN_HTTP_HEADERS = setOf("host", "content-length", "connection", "transfer-encoding")
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private val SENSITIVE_REDIRECT_HEADERS = setOf("authorization", "cookie", "proxy-authorization")

internal data class PluginHttpRequestSpec(
    val url: HttpUrl,
    val method: String,
    val headers: Map<String, String>,
    val bodyBytes: ByteArray?,
    val followRedirects: Boolean,
    val maxRedirects: Int,
    val responseType: String,
    val defaultContentType: String,
    val timeoutMs: Int,
)

internal fun hasPluginHttpPermission(manifest: PluginManifest, url: HttpUrl): Boolean {
    return manifest.permissions.any { permission ->
        if (!permission.startsWith("http:")) return@any false
        val allowed = permission.removePrefix("http:").toHttpUrlOrNull() ?: return@any false
        if (allowed.scheme != url.scheme || allowed.host != url.host || allowed.port != url.port) {
            return@any false
        }
        val prefix = allowed.encodedPath
        prefix == "/" || url.encodedPath == prefix || url.encodedPath.startsWith(prefix.trimEnd('/') + "/")
    }
}

internal fun parsePluginHttpRequest(manifest: PluginManifest, obj: JsonObject): PluginHttpRequestSpec {
    val urlText = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("fetch: url required")
    val url = urlText.toHttpUrlOrNull() ?: throw IllegalArgumentException("fetch: invalid url")
    if (!hasPluginHttpPermission(manifest, url)) {
        throw IllegalArgumentException("permission denied: declare http:<origin> in plugin.json")
    }
    val method = (obj["method"]?.jsonPrimitive?.contentOrNull ?: "GET").uppercase()
    if (method !in ALLOWED_HTTP_METHODS) throw IllegalArgumentException("fetch: unsupported method $method")

    val headers = LinkedHashMap<String, String>()
    val headersObj = obj["headers"] as? JsonObject
    if (headersObj != null) {
        for ((name, value) in headersObj) {
            if (headers.size >= 64) throw IllegalArgumentException("fetch: too many headers")
            val text = value.jsonPrimitive.contentOrNull ?: continue
            headers[name] = text
        }
    }

    val bodyText = obj["body"]?.let { el ->
        when (el) {
            is JsonPrimitive -> el.contentOrNull ?: ""
            else -> throw IllegalArgumentException("fetch: body must be a string")
        }
    }
    val bodyBase64 = obj["bodyBase64"]?.let { el ->
        when (el) {
            is JsonPrimitive -> el.contentOrNull
            else -> throw IllegalArgumentException("fetch: bodyBase64 must be a string")
        }
    }
    if (bodyText != null && bodyBase64 != null) {
        throw IllegalArgumentException("fetch: body and bodyBase64 cannot both be set")
    }
    val bodyBytes: ByteArray? = when {
        bodyBase64 != null -> runCatching { Base64.getDecoder().decode(bodyBase64) }.getOrElse {
            throw IllegalArgumentException("fetch: invalid bodyBase64")
        }
        bodyText != null -> bodyText.toByteArray(Charsets.UTF_8)
        else -> null
    }
    if (bodyBytes != null && bodyBytes.size > MAX_FETCH_REQUEST_BYTES) {
        throw IllegalArgumentException("fetch: request body exceeds 2MB limit")
    }
    if (bodyBytes != null && (method == "GET" || method == "HEAD")) {
        throw IllegalArgumentException("fetch: body not allowed for $method")
    }

    val followRedirects = obj["followRedirects"]?.jsonPrimitive?.booleanOrNull ?: false
    val maxRedirects = (obj["maxRedirects"]?.jsonPrimitive?.intOrNull ?: DEFAULT_MAX_REDIRECTS)
        .coerceIn(0, MAX_REDIRECTS_LIMIT)
    val responseType = (obj["responseType"]?.jsonPrimitive?.contentOrNull ?: "text").lowercase()
    if (responseType != "text" && responseType != "base64") {
        throw IllegalArgumentException("fetch: responseType must be text or base64")
    }
    val defaultContentType = if (bodyBase64 != null) "application/octet-stream" else "text/plain; charset=utf-8"
    val timeoutMs = (obj["timeoutMs"]?.jsonPrimitive?.intOrNull ?: DEFAULT_FETCH_TIMEOUT_MS)
        .coerceIn(1000, MAX_FETCH_TIMEOUT_MS)

    return PluginHttpRequestSpec(
        url = url,
        method = method,
        headers = headers,
        bodyBytes = bodyBytes,
        followRedirects = followRedirects,
        maxRedirects = maxRedirects,
        responseType = responseType,
        defaultContentType = defaultContentType,
        timeoutMs = timeoutMs,
    )
}

private suspend fun awaitResponse(call: Call): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { call.cancel() } }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) runCatching { cont.resumeWithException(e) }
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) {
                val resumed = runCatching { cont.resume(response) }
                if (resumed.isFailure) response.close()
            } else {
                response.close()
            }
        }
    })
}

internal sealed interface PluginHttpStreamEvent {
    data class Open(
        val status: Int,
        val url: String,
        val redirects: Int,
        val headers: Map<String, String>,
    ) : PluginHttpStreamEvent

    data class Chunk(val data: String) : PluginHttpStreamEvent

    data object End : PluginHttpStreamEvent
}

private fun buildPluginHttpRequest(
    spec: PluginHttpRequestSpec,
    url: HttpUrl,
    method: String,
    headers: Map<String, String>,
    body: ByteArray?,
): Request {
    val contentTypeText = headers.entries
        .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
    val mediaType = contentTypeText?.toMediaTypeOrNull() ?: spec.defaultContentType.toMediaType()
    val bodyRequired = method == "POST" || method == "PUT" || method == "PATCH"
    val requestBody = when {
        method == "GET" || method == "HEAD" -> null
        body != null -> body.toRequestBody(mediaType)
        bodyRequired -> ByteArray(0).toRequestBody(mediaType)
        else -> null
    }
    val builder = Request.Builder().url(url)
    for ((name, value) in headers) {
        if (name.equals("Content-Type", ignoreCase = true)) continue
        if (name.lowercase() in FORBIDDEN_HTTP_HEADERS) continue
        builder.header(name, value)
    }
    builder.method(method, requestBody)
    return builder.build()
}

private suspend fun awaitResponseWithTimeout(call: Call, timeoutMs: Int): Response =
    withTimeout(timeoutMs.toLong()) { awaitResponse(call) }

/**
 * 流式读取响应：timeoutMs 只用于每一跳等待响应头；读完响应头后不再设总超时，
 * 由调用方取消 Job 或关闭运行时终止（Job 完成时取消 Call 以打断阻塞读）。
 * chunk 上限约 8KiB 原始字节；text 按 UTF-8 字符流解码，base64 每块独立编码。
 */
internal suspend fun streamPluginHttp(
    manifest: PluginManifest,
    spec: PluginHttpRequestSpec,
    emit: suspend (PluginHttpStreamEvent) -> Unit,
) {
    var url = spec.url
    var method = spec.method
    val headers = LinkedHashMap(spec.headers)
    var body = spec.bodyBytes
    var redirects = 0
    while (true) {
        val call = STREAM_HTTP_CLIENT.newCall(buildPluginHttpRequest(spec, url, method, headers, body))
        val response = try {
            awaitResponseWithTimeout(call, spec.timeoutMs)
        } catch (t: Throwable) {
            runCatching { call.cancel() }
            throw t
        }
        val location = response.header("Location")
        if (spec.followRedirects && response.code in REDIRECT_CODES && location != null) {
            try {
                if (redirects >= spec.maxRedirects) error("fetch: too many redirects")
                val nextUrl = url.resolve(location) ?: error("fetch: invalid redirect url")
                if (!hasPluginHttpPermission(manifest, nextUrl)) error("fetch: redirect permission denied")
                val sameOrigin = nextUrl.scheme == url.scheme && nextUrl.host == url.host && nextUrl.port == url.port
                if (!sameOrigin) {
                    val drop = headers.keys.filter { it.lowercase() in SENSITIVE_REDIRECT_HEADERS }
                    drop.forEach { headers.remove(it) }
                }
                if (response.code == 303 || ((response.code == 301 || response.code == 302) && method == "POST")) {
                    method = "GET"
                    body = null
                    val drop = headers.keys.filter { it.equals("Content-Type", ignoreCase = true) }
                    drop.forEach { headers.remove(it) }
                }
                url = nextUrl
                redirects++
            } finally {
                response.close()
                runCatching { call.cancel() }
            }
            continue
        }
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            runCatching { call.cancel() }
        }
        try {
            emit(PluginHttpStreamEvent.Open(response.code, url.toString(), redirects, response.headers.toMap()))
            val responseBody = response.body
            if (responseBody != null) {
                if (spec.responseType == "base64") {
                    responseBody.byteStream().use { input ->
                        val buf = ByteArray(8192)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                val encoded = Base64.getEncoder().encodeToString(buf.copyOf(n))
                                emit(PluginHttpStreamEvent.Chunk(encoded))
                            }
                        }
                    }
                } else {
                    InputStreamReader(responseBody.byteStream(), Charsets.UTF_8).use { reader ->
                        val buf = CharArray(4096)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = reader.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                emit(PluginHttpStreamEvent.Chunk(String(buf, 0, n)))
                            }
                        }
                    }
                }
            }
            emit(PluginHttpStreamEvent.End)
        } finally {
            cancelHandle?.dispose()
            runCatching { call.cancel() }
            response.close()
        }
        return
    }
}

internal suspend fun executePluginHttp(manifest: PluginManifest, spec: PluginHttpRequestSpec): JsonObject {
    var url = spec.url
    var method = spec.method
    val headers = LinkedHashMap(spec.headers)
    var body = spec.bodyBytes
    var redirects = 0
    while (true) {
        val contentTypeText = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        val mediaType = contentTypeText?.toMediaTypeOrNull() ?: spec.defaultContentType.toMediaType()
        val bodyRequired = method == "POST" || method == "PUT" || method == "PATCH"
        val requestBody = when {
            method == "GET" || method == "HEAD" -> null
            body != null -> body.toRequestBody(mediaType)
            bodyRequired -> ByteArray(0).toRequestBody(mediaType)
            else -> null
        }
        val builder = Request.Builder().url(url)
        for ((name, value) in headers) {
            if (name.equals("Content-Type", ignoreCase = true)) continue
            if (name.lowercase() in FORBIDDEN_HTTP_HEADERS) continue
            builder.header(name, value)
        }
        builder.method(method, requestBody)
        val call = HTTP_CLIENT.newCall(builder.build())
        try {
            val response = awaitResponse(call)
            response.use { resp ->
                val location = resp.header("Location")
                if (spec.followRedirects && resp.code in REDIRECT_CODES && location != null) {
                    if (redirects >= spec.maxRedirects) error("fetch: too many redirects")
                    val nextUrl = url.resolve(location) ?: error("fetch: invalid redirect url")
                    if (!hasPluginHttpPermission(manifest, nextUrl)) error("fetch: redirect permission denied")
                    val sameOrigin = nextUrl.scheme == url.scheme && nextUrl.host == url.host && nextUrl.port == url.port
                    if (!sameOrigin) {
                        val drop = headers.keys.filter { it.lowercase() in SENSITIVE_REDIRECT_HEADERS }
                        drop.forEach { headers.remove(it) }
                    }
                    if (resp.code == 303 || ((resp.code == 301 || resp.code == 302) && method == "POST")) {
                        method = "GET"
                        body = null
                        val drop = headers.keys.filter { it.equals("Content-Type", ignoreCase = true) }
                        drop.forEach { headers.remove(it) }
                    }
                    url = nextUrl
                    redirects++
                } else {
                    val bodyBytes = resp.body?.let { rb ->
                        rb.byteStream().use { input ->
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_FETCH_BYTES) error("response exceeds 2MB limit")
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        }
                    } ?: ByteArray(0)
                    val headerMap = resp.headers.toMap()
                    return buildJsonObject {
                        put("status", resp.code)
                        put("url", url.toString())
                        put("redirects", redirects)
                        put("headers", JsonObject(headerMap.mapValues { JsonPrimitive(it.value) }))
                        if (spec.responseType == "base64") {
                            put("bodyBase64", Base64.getEncoder().encodeToString(bodyBytes))
                        } else {
                            put("bodyText", String(bodyBytes, Charsets.UTF_8))
                        }
                    }
                }
            }
        } finally {
            runCatching { call.cancel() }
        }
    }
}
