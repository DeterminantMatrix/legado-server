package io.legado.server

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HttpTtsService(
    private val database: Database,
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
    private val jsSandbox: JsSandbox = JsSandbox(),
) {
    private val rateLimiters = ConcurrentHashMap<String, RateLimiterBucket>()

    companion object {
        private val PLACEHOLDER_REGEX = Regex("""\{\{([\s\S]*?)\}\}""")
        private const val MAX_AUDIO_BYTES = 30 * 1024 * 1024 // 30 MB
    }

    private data class ParsedUrlOptions(
        val url: String,
        val method: String?,
        val body: String?,
        val headers: Map<String, String>,
    )

    internal data class RateLimitSpec(
        val maxRequests: Int,
        val windowMs: Long,
    )

    private class RateLimiterBucket {
        val timestamps = ArrayDeque<Long>()
    }

    /** 解析 Legado concurrentRate 格式：支持纯毫秒间隔（如 "1000"）或次数/窗口（如 "2/1000"）。 */
    internal fun parseConcurrentRate(raw: String?): RateLimitSpec? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "0") return null
        return if (trimmed.contains("/")) {
            val parts = trimmed.split("/", limit = 2)
            val count = parts[0].trim().toIntOrNull() ?: return null
            val window = parts[1].trim().toLongOrNull() ?: return null
            if (count <= 0 || window <= 0L) null else RateLimitSpec(count, window)
        } else {
            val interval = trimmed.toLongOrNull() ?: return null
            if (interval <= 0L) null else RateLimitSpec(1, interval)
        }
    }

    private fun acquireRateLimitSlot(bucketKey: String, rawConcurrentRate: String?) {
        val spec = parseConcurrentRate(rawConcurrentRate) ?: return
        val bucket = rateLimiters.computeIfAbsent(bucketKey) { RateLimiterBucket() }
        while (true) {
            var sleepMs = 0L
            synchronized(bucket) {
                val now = System.currentTimeMillis()
                while (bucket.timestamps.isNotEmpty() && now - bucket.timestamps.first() >= spec.windowMs) {
                    bucket.timestamps.removeFirst()
                }
                if (bucket.timestamps.size < spec.maxRequests) {
                    bucket.timestamps.addLast(now)
                    return
                }
                val oldest = bucket.timestamps.first()
                sleepMs = (spec.windowMs - (now - oldest)).coerceAtLeast(1L)
            }
            Thread.sleep(sleepMs)
        }
    }

    private fun splitUrlOptions(rawUrl: String): ParsedUrlOptions {
        val trimmed = rawUrl.trim()
        val jsonStart = trimmed.indexOf(",{")
        if (jsonStart < 0) {
            return ParsedUrlOptions(url = trimmed, method = null, body = null, headers = emptyMap())
        }
        val targetUrl = trimmed.substring(0, jsonStart).trim()
        val optionsText = trimmed.substring(jsonStart + 1).trim()
        val optionsObject = runCatching {
            Json.parseToJsonElement(optionsText).jsonObject
        }.getOrNull() ?: return ParsedUrlOptions(url = targetUrl, method = null, body = null, headers = emptyMap())

        val method = optionsObject["method"]?.jsonPrimitive?.content?.uppercase()
        val body = optionsObject["body"]?.let {
            if (it is JsonPrimitive) it.content else it.toString()
        }
        val headers = mutableMapOf<String, String>()
        optionsObject["headers"]?.let { hElement ->
            if (hElement is JsonObject) {
                for ((k, v) in hElement) {
                    headers[k] = if (v is JsonPrimitive) v.content else v.toString()
                }
            }
        }
        return ParsedUrlOptions(url = targetUrl, method = method, body = body, headers = headers)
    }

    fun renderTemplate(
        template: String,
        bindings: Map<String, Any?>,
        urlEncodeRawVars: Boolean = false,
        jsonEscapeRawVars: Boolean = false,
    ): String {
        if (!template.contains("{{")) return template
        return PLACEHOLDER_REGEX.replace(template) { match ->
            val expr = match.groupValues[1].trim()
            if (expr.isEmpty()) return@replace ""

            when (expr) {
                "speakText" -> {
                    val raw = bindings["speakText"]?.toString() ?: ""
                    when {
                        urlEncodeRawVars -> URLEncoder.encode(raw, StandardCharsets.UTF_8)
                        jsonEscapeRawVars -> EdgeTtsService.escapeJsonValue(raw)
                        else -> raw
                    }
                }
                "speakSpeed" -> (bindings["speakSpeed"] ?: 1.0).toString()
                "speakRate" -> (bindings["speakRate"] ?: 0).toString()
                "speakVoice" -> {
                    val raw = bindings["speakVoice"]?.toString() ?: ""
                    when {
                        urlEncodeRawVars -> URLEncoder.encode(raw, StandardCharsets.UTF_8)
                        jsonEscapeRawVars -> EdgeTtsService.escapeJsonValue(raw)
                        else -> raw
                    }
                }
                "speakPitch" -> (bindings["speakPitch"] ?: 1.0).toString()
                "speakPitchHz" -> {
                    val raw = bindings["speakPitchHz"]?.toString() ?: "+0Hz"
                    if (urlEncodeRawVars) URLEncoder.encode(raw, StandardCharsets.UTF_8) else raw
                }
                else -> {
                    val evalResult = runCatching {
                        jsSandbox.eval(expr, bindings)
                    }.getOrNull()
                    evalResult ?: ""
                }
            }
        }
    }

    fun synthesizeById(
        id: Long,
        text: String,
        speed: Double = 1.0,
        voice: String = "",
        pitch: Double = 1.0,
        timeoutSeconds: Long = 15,
    ): Pair<String, ByteArray> {
        val tts = database.getHttpTts(id)
            ?: throw IllegalArgumentException("未找到 ID 为 $id 的自定义 HTTP TTS 配置")
        return synthesize(tts, text, speed, voice, pitch, timeoutSeconds)
    }

    fun synthesize(
        tts: HttpTts,
        text: String,
        speed: Double = 1.0,
        voice: String = "",
        pitch: Double = 1.0,
        timeoutSeconds: Long = 15,
    ): Pair<String, ByteArray> {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return Pair("audio/mpeg", ByteArray(0))

        val bucketKey = if (tts.id > 0L) "id:${tts.id}" else "url:${tts.url.hashCode()}"
        acquireRateLimitSlot(bucketKey, tts.concurrentRate)

        val options = splitUrlOptions(tts.url)
        val ratePercent = ((speed - 1.0) * 100.0).roundToInt().coerceIn(-50, 200)
        val pitchHz = ((pitch - 1.0) * 50.0).roundToInt().coerceIn(-50, 50)
        val pitchHzStr = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"
        val bindings = mapOf(
            "speakText" to cleanText,
            "speakSpeed" to speed,
            "speakRate" to ratePercent,
            "speakVoice" to voice,
            "speakPitch" to pitch,
            "speakPitchHz" to pitchHzStr,
        )

        val resolvedUrl = renderTemplate(options.url, bindings, urlEncodeRawVars = true)
        if (!resolvedUrl.startsWith("http://", ignoreCase = true) &&
            !resolvedUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw IllegalArgumentException("HTTP TTS URL 格式无效: $resolvedUrl")
        }

        val method = options.method ?: if (options.body != null) "POST" else "GET"
        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(resolvedUrl))
            .timeout(Duration.ofSeconds(timeoutSeconds))

        val mergedHeaders = mutableMapOf<String, String>()
        options.headers.forEach { (k, v) ->
            mergedHeaders[k] = renderTemplate(v, bindings, urlEncodeRawVars = false)
        }

        tts.header?.takeIf { it.isNotBlank() }?.let { rawHeader ->
            runCatching {
                val headerObj = Json.parseToJsonElement(rawHeader).jsonObject
                for ((k, v) in headerObj) {
                    val rawVal = if (v is JsonPrimitive) v.content else v.toString()
                    mergedHeaders[k] = renderTemplate(rawVal, bindings, urlEncodeRawVars = false)
                }
            }
        }

        for ((k, v) in mergedHeaders) {
            if (k.equals("Host", ignoreCase = true) || k.equals("Content-Length", ignoreCase = true)) continue
            reqBuilder.header(k, v)
        }

        if (method == "POST") {
            val rawBody = options.body ?: ""
            val headerContentType = mergedHeaders.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            val isJsonBody = (headerContentType?.contains("json", ignoreCase = true) == true) ||
                rawBody.trimStart().let { it.startsWith("{") || it.startsWith("[") }
            val resolvedBody = renderTemplate(
                template = rawBody,
                bindings = bindings,
                urlEncodeRawVars = false,
                jsonEscapeRawVars = isJsonBody,
            )
            if (headerContentType == null) {
                val inferredCt = if (isJsonBody) "application/json; charset=utf-8" else "application/x-www-form-urlencoded; charset=utf-8"
                reqBuilder.header("Content-Type", inferredCt)
            }
            reqBuilder.POST(HttpRequest.BodyPublishers.ofString(resolvedBody, StandardCharsets.UTF_8))
        } else {
            reqBuilder.GET()
        }

        val response = runCatching {
            client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
        }.getOrElse { err ->
            throw RuntimeException("请求 HTTP TTS 接口失败: ${err.message}", err)
        }

        val statusCode = response.statusCode()
        val bodyBytes = response.body() ?: ByteArray(0)

        if (statusCode !in 200..299) {
            val errorMsg = String(bodyBytes.take(300).toByteArray(), StandardCharsets.UTF_8)
            throw RuntimeException("HTTP TTS 返回错误状态码 $statusCode: $errorMsg")
        }

        if (bodyBytes.isEmpty()) {
            throw RuntimeException("HTTP TTS 返回空音频")
        }

        if (bodyBytes.size > MAX_AUDIO_BYTES) {
            throw RuntimeException("HTTP TTS 返回音频超出最大大小限制 (30MB)")
        }

        if (bodyBytes.size < 1024) {
            val preview = String(bodyBytes, StandardCharsets.UTF_8).trim()
            if (preview.startsWith("{") && (preview.contains("\"message\"") || preview.contains("\"error\"")) && !isAudioBytes(bodyBytes)) {
                val errMsg = runCatching {
                    val obj = Json.parseToJsonElement(preview).jsonObject
                    obj["message"]?.jsonPrimitive?.content ?: obj["error"]?.jsonPrimitive?.content
                }.getOrNull()
                if (!errMsg.isNullOrBlank()) {
                    throw RuntimeException("HTTP TTS 错误: $errMsg")
                }
            }
        }

        val respContentType = response.headers().firstValue("Content-Type").orElse(null)
        val finalContentType = if (!respContentType.isNullOrBlank() && !respContentType.contains("text/html")) {
            respContentType
        } else if (!tts.contentType.isNullOrBlank()) {
            tts.contentType
        } else {
            detectAudioContentType(bodyBytes)
        }

        return Pair(finalContentType, bodyBytes)
    }

    internal fun isAudioBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) return true
        if ((bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xE0) == 0xE0) return true
        if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()) return true
        if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() && bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()) return true
        if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()) return true
        return false
    }

    private fun detectAudioContentType(bytes: ByteArray): String {
        if (bytes.size >= 4) {
            if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()) {
                return "audio/wav"
            }
            if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() && bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()) {
                return "audio/ogg"
            }
            if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()) {
                return "audio/flac"
            }
        }
        return "audio/mpeg"
    }

    /**
     * 估算音频时长 (ms)
     */
    fun estimateDurationMs(bytes: ByteArray, text: String): Long {
        if (bytes.isEmpty()) return 0L
        if (bytes.size > 44 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
        ) {
            val byteRate = ByteBuffer.wrap(bytes, 28, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (byteRate > 0) {
                val dataSize = bytes.size - 44
                return (dataSize.toLong() * 1000L) / byteRate
            }
        }
        return (text.length.coerceAtLeast(1) * 260L).coerceAtLeast(300L)
    }
}
