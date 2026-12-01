package io.legado.server

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EdgeTtsService(
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
    private val bridgeUrl: String? = null,
) {
    private val cache = ConcurrentHashMap<String, ByteArray>()
    private val maxCacheSize = 250

    companion object {
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val WSS_BASE_URL = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        private const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
        private const val CHROMIUM_MAJOR_VERSION = "143"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 Safari/537.36 Edg/$CHROMIUM_MAJOR_VERSION.0.0.0"
        private const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val WIN_EPOCH = 11644473600L
        private const val SEC_MS_GEC_VERSION = "1-$CHROMIUM_FULL_VERSION"
        private const val U32_MASK = 0xFFFF_FFFFL

        // 与新版 edge-tts (Sec-MS-GEC v2) 完全对齐的修改版 SHA-256 与 CS64 常量表
        private val SHA256_INITIAL = longArrayOf(
            0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
            0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L,
        )
        private val SHA256_STATE = longArrayOf(
            0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
            0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L,
        )
        private val SHA256_SCHEDULE = longArrayOf(
            0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
            0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
            0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
            0xD258B060L, 0x72766564L,
        )
        private val SHA256_ROUND_CONSTANTS = longArrayOf(
            0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
            0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
            0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
            0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L, 0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
            0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
            0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
            0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
            0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L,
        )
        private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
        private val SHA256_BLOCK_CONSTANTS = SHA256_ROUND_CONSTANTS.copyOf().apply {
            this[14] = SHA256_ADJUSTMENT
        }
        private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80L
        private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0L

        private val CS64_COEFFICIENTS = arrayOf(
            0xE82E91B1L to 0xB32700D0L,
            0x44DE24C6L to 0x88DFF51DL,
            0x3BEB65BCL to 0x29514038L,
            0xC89C5933L to 0xB328CBDFL,
            0x8D1EC211L to 0xD405B4D5L,
            0x314EF5D5L to 0x26E55F3CL,
            0xE92491B1L to 0x607801C6L,
            0xF0A5B9D5L to 0x82B2C1FBL,
            0x06064CF3L to 0xFA51A3DAL,
            0xDA79FA60L to 0x207CC464L,
            0xBED20560L to 0x3C3C74F3L,
            0x89F9C9F8L to 0xD2D14B61L,
            0x35FA38C6L to 0xBB04A2C1L,
            0xCB49E3C6L to 0xC5626167L,
        )
        private const val CS64_FACTOR = 0x82893933L
        private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
        private const val CS64_ADJUSTMENT1 = 0x0B1A0000L

        /** 微软服务端时钟偏移（秒），遇到 403 且响应携带 Date 头时自动校准。 */
        private val clockSkewSeconds = AtomicReference(0.0)

        val DEFAULT_VOICES = listOf(
            TtsVoice("zh-CN-XiaoxiaoNeural", "晓晓 (女声·温暖自然·推荐)", "zh-CN", "Female", "中文普通话", "edge", "适合小说叙述与日常对话"),
            TtsVoice("zh-CN-YunxiNeural", "云希 (男声·沉稳磁性·推荐)", "zh-CN", "Male", "中文普通话", "edge", "适合玄幻、都市小说旁白与对话"),
            TtsVoice("zh-CN-YunjianNeural", "云健 (男声·激情影视解说)", "zh-CN", "Male", "中文普通话", "edge", "影视解说、热血玄幻音色"),
            TtsVoice("zh-CN-XiaoyiNeural", "晓伊 (女声·柔和抒情)", "zh-CN", "Female", "中文普通话", "edge", "抒情、言情、文艺小说"),
            TtsVoice("zh-CN-YunyangNeural", "云扬 (男声·专业新闻播报)", "zh-CN", "Male", "中文普通话", "edge", "专业稳重播音员音色"),
            TtsVoice("zh-CN-liaoning-XiaobeiNeural", "晓北 (东北话·风趣女声)", "zh-CN-liaoning", "Female", "东北话", "edge", "风趣幽默的东北口音"),
            TtsVoice("zh-CN-shaanxi-XiaoniNeural", "晓妮 (陕西话·特色女声)", "zh-CN-shaanxi", "Female", "陕西话", "edge", "地道西北陕西口音"),
            TtsVoice("zh-TW-HsiaoChenNeural", "晓臻 (台湾腔·温柔女声)", "zh-TW", "Female", "台湾国语", "edge", "台湾国语自然女声"),
            TtsVoice("zh-TW-YunJheNeural", "云哲 (台湾腔·清澈男声)", "zh-TW", "Male", "台湾国语", "edge", "台湾国语阳光男声"),
            TtsVoice("zh-HK-HiuMaanNeural", "晓曼 (粤语·自然女声)", "zh-HK", "Female", "粤语", "edge", "标准粤语自然女声"),
            TtsVoice("zh-HK-WanLungNeural", "云龙 (粤语·磁性男声)", "zh-HK", "Male", "粤语", "edge", "标准粤语磁性男声"),
            TtsVoice("en-US-JennyNeural", "Jenny (英文·自然女声)", "en-US", "Female", "English (US)", "edge", "Natural American English Female"),
            TtsVoice("en-US-GuyNeural", "Guy (英文·自然男声)", "en-US", "Male", "English (US)", "edge", "Natural American English Male"),
        )

        /** 生成新版 Sec-MS-GEC v2 令牌（格式 `<16 hex CS64>-<64 hex modified-SHA256>`）。 */
        fun generateSecMsGec(unixTimestampSeconds: Double? = null): String {
            val baseSeconds = unixTimestampSeconds ?: (System.currentTimeMillis() / 1000.0 + clockSkewSeconds.get())
            var ticks = floor(baseSeconds).toLong() + WIN_EPOCH
            ticks -= Math.floorMod(ticks, 300L)
            val fileTimeTicks = ticks * 10_000_000L
            val strToHash = "$fileTimeTicks$TRUSTED_CLIENT_TOKEN".toByteArray(StandardCharsets.US_ASCII)
            val digest = sha256DigestV2(strToHash)
            val (cs0, cs1) = cs64Digest(strToHash, digest)
            val csBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(cs0.toInt())
                .putInt(cs1.toInt())
                .array()
            val csHex = csBuf.joinToString("") { b -> "%02X".format(b) }
            val shaHex = digest.joinToString("") { b -> "%02X".format(b) }
            return "$csHex-$shaHex"
        }

        internal fun adjustClockSkewFromDateHeader(dateHeader: String?): Boolean {
            if (dateHeader.isNullOrBlank()) return false
            val serverEpochSeconds = runCatching {
                ZonedDateTime.parse(dateHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond().toDouble()
            }.getOrNull() ?: return false
            val clientEpochSeconds = System.currentTimeMillis() / 1000.0 + clockSkewSeconds.get()
            clockSkewSeconds.updateAndGet { prev -> prev + (serverEpochSeconds - clientEpochSeconds) }
            return true
        }

        fun generateMuid(): String {
            val bytes = ByteArray(16)
            java.util.concurrent.ThreadLocalRandom.current().nextBytes(bytes)
            return bytes.joinToString("") { b -> "%02X".format(b) }
        }

        /** 解析包含至少 1 个非标点/非空白有效字符的文本，避免吞掉单字对话（如「嗯。」「好。」）。 */
        internal fun hasEffectiveSpeechText(text: String): Boolean {
            val stripped = text.replace(
                Regex("[\\s\\p{Punct}\\u2000-\\u206F\\u2018\\u2019\\u201C\\u201D\\u3000-\\u303F\\uFF00-\\uFFEF]"),
                "",
            )
            return stripped.isNotEmpty()
        }

        /** JSON 字符串内容安全转义（不含首尾引号），防止正文中的引号或换行破坏 POST JSON 模板。 */
        internal fun escapeJsonValue(value: String): String {
            val sb = StringBuilder(value.length + 16)
            for (ch in value) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            return sb.toString()
        }

        /** 从单个完整的 Edge-TTS 二进制 WebSocket 消息中剥离文本头部，返回纯 MP3 音频负载。 */
        internal fun extractAudioPayloadFromBinaryMessage(message: ByteArray): ByteArray {
            if (message.size <= 2) return ByteArray(0)
            val headerLen = ((message[0].toInt() and 0xFF) shl 8) or (message[1].toInt() and 0xFF)
            val payloadStart = 2 + headerLen
            if (payloadStart >= message.size) return ByteArray(0)
            return message.copyOfRange(payloadStart, message.size)
        }

        private fun rotr32(v: Long, n: Int): Long = ((v ushr n) or (v shl (32 - n))) and U32_MASK
        private fun rol16(v: Long): Long = (((v and U32_MASK) shl 16) or ((v and U32_MASK) ushr 16)) and U32_MASK
        private fun sigma0(v: Long): Long = (rotr32(v, 7) xor rotr32(v, 18) xor (v ushr 3)) and U32_MASK
        private fun sigma1(v: Long): Long = (rotr32(v, 17) xor rotr32(v, 19) xor (v ushr 10)) and U32_MASK
        private fun bigSigma0(v: Long): Long = (rotr32(v, 2) xor rotr32(v, 13) xor rotr32(v, 22)) and U32_MASK
        private fun bigSigma1(v: Long): Long = (rotr32(v, 6) xor rotr32(v, 11) xor rotr32(v, 25)) and U32_MASK

        private fun expandSha256Schedule(words: LongArray, firstWord: Int = 16) {
            for (i in firstWord until 64) {
                words[i] = (sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]) and U32_MASK
            }
        }

        private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int = 0): LongArray {
            var a = state[0]
            var b = state[1]
            var c = state[2]
            var d = state[3]
            var e = state[4]
            var f = state[5]
            var g = state[6]
            var h = state[7]
            val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS
            for (i in firstRound until 64) {
                val ch = (g xor (e and (f xor g))) and U32_MASK
                val t1 = (h + bigSigma1(e) + ch + constants[i] + words[i]) and U32_MASK
                val maj = ((a and b) or (c and (a or b))) and U32_MASK
                val t2 = (bigSigma0(a) + maj) and U32_MASK
                h = g
                g = f
                f = e
                e = (d + t1) and U32_MASK
                d = c
                c = b
                b = a
                a = (t1 + t2) and U32_MASK
            }
            return longArrayOf(a, b, c, d, e, f, g, h)
        }

        private fun sha256InitV2(prefix7: ByteArray): LongArray {
            val words = LongArray(64)
            words[14] = (((prefix7[0].toLong() and 0xFF) shl 16) or
                ((prefix7[1].toLong() and 0xFF) shl 8) or
                (prefix7[2].toLong() and 0xFF)) and U32_MASK
            words[15] = (((prefix7[3].toLong() and 0xFF) shl 24) or
                ((prefix7[4].toLong() and 0xFF) shl 16) or
                ((prefix7[5].toLong() and 0xFF) shl 8) or
                (prefix7[6].toLong() and 0xFF)) and U32_MASK
            for (i in 16..29) {
                var value = SHA256_SCHEDULE[i - 16]
                if (i - 2 >= 14) {
                    val s1 = sigma1(words[i - 2])
                    value += if (i == 16) (s1 xor SHA256_SIGMA1_ADJUSTMENT) else s1
                }
                if (i - 7 >= 14) {
                    value += words[i - 7]
                }
                if (i - 15 >= 14) {
                    val s0 = sigma0(words[i - 15])
                    value += if (i == 29) (s0 xor SHA256_SIGMA0_ADJUSTMENT) else s0
                }
                words[i] = value and U32_MASK
            }
            words[30] = (
                sigma1(words[28]) +
                    words[23] +
                    sigma0(words[15]) +
                    words[14] +
                    SHA256_ADJUSTMENT -
                    SHA256_ROUND_CONSTANTS[14]
                ) and U32_MASK
            expandSha256Schedule(words, 31)
            val working = sha256Rounds(SHA256_STATE, words, 14)
            return LongArray(8) { idx -> (SHA256_INITIAL[idx] + working[idx]) and U32_MASK }
        }

        private fun sha256DigestV2(data: ByteArray): ByteArray {
            require(data.size >= 7) { "Token salt must contain at least seven bytes" }
            val totalLength = 57 + data.size
            val zeroPadLen = Math.floorMod(55 - totalLength, 64)
            val tailLen = data.size - 7
            val padded = ByteArray(tailLen + 1 + zeroPadLen + 8)
            System.arraycopy(data, 7, padded, 0, tailLen)
            padded[tailLen] = 0x80.toByte()
            val bitLen = totalLength.toLong() * 8L
            ByteBuffer.wrap(padded, padded.size - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(bitLen)

            var state = sha256InitV2(data.copyOfRange(0, 7))
            val words = LongArray(64)
            var offset = 0
            while (offset < padded.size) {
                for (i in 0 until 16) {
                    val base = offset + i * 4
                    words[i] = (((padded[base].toLong() and 0xFF) shl 24) or
                        ((padded[base + 1].toLong() and 0xFF) shl 16) or
                        ((padded[base + 2].toLong() and 0xFF) shl 8) or
                        (padded[base + 3].toLong() and 0xFF)) and U32_MASK
                }
                expandSha256Schedule(words, 16)
                val working = sha256Rounds(state, words, 0)
                for (i in 0 until 8) {
                    state[i] = (state[i] + working[i]) and U32_MASK
                }
                offset += 64
            }
            val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
            for (word in state) out.putInt(word.toInt())
            return out.array()
        }

        private fun wordsLe4Even(data: ByteArray): LongArray {
            val pad = Math.floorMod(-data.size, 4)
            val padded = ByteArray(data.size + pad)
            System.arraycopy(data, 0, padded, 0, data.size)
            if (padded.isEmpty()) return LongArray(0)
            val count = padded.size / 4
            val evenCount = if (count % 2 == 0) count else count + 1
            val words = LongArray(evenCount)
            val buf = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                words[i] = buf.int.toLong() and U32_MASK
            }
            return words
        }

        private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
            val digestBuf = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
            val keyA = (digestBuf.int.toLong() and U32_MASK) or 1L
            val keyB = (digestBuf.int.toLong() and U32_MASK) or 1L
            val factorA = (keyA * CS64_FACTOR) and U32_MASK
            val factorB = (keyB * CS64_FACTOR) and U32_MASK

            val prefixed = ByteArray(data.size + 1)
            System.arraycopy(data, 0, prefixed, 1, data.size)
            val extraWords = wordsLe4Even(prefixed)

            val total = CS64_COEFFICIENTS.size + extraWords.size
            val terms = LongArray(total)
            val offsets = LongArray(total)
            for (i in CS64_COEFFICIENTS.indices) {
                val (coeff, off) = CS64_COEFFICIENTS[i]
                terms[i] = (coeff * if (i % 2 == 0) factorA else factorB) and U32_MASK
                offsets[i] = off and U32_MASK
            }
            for (i in extraWords.indices) {
                val word = extraWords[i]
                var term = (word * if (i % 2 == 0) keyA else keyB) and U32_MASK
                var off = (rol16(word) * if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL) and U32_MASK
                if (i == 0) {
                    term = (term + (CS64_ADJUSTMENT0 * factorA and U32_MASK)) and U32_MASK
                    off = (off + CS64_ADJUSTMENT1) and U32_MASK
                }
                terms[CS64_COEFFICIENTS.size + i] = term
                offsets[CS64_COEFFICIENTS.size + i] = off
            }

            var swapAcc = 0L
            var swapLast = 0L
            var state = 0L
            var acc = 0L
            var i = 0
            while (i < total) {
                val x = terms[i]
                val y = terms[i + 1]
                var t = rol16((offsets[i] + x) and U32_MASK)
                var q = (t * 0x76F50F34L) and U32_MASK
                swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32_MASK)) and U32_MASK
                t = rol16((offsets[i + 1] + y) and U32_MASK)
                q = (t * 0x1881CE3CL) and U32_MASK
                swapLast = (rol16(q) * 0x35BD1EC9L + q) and U32_MASK
                swapAcc = (swapAcc + swapLast) and U32_MASK

                state = (state * keyA + x) and U32_MASK
                state = (rol16(state) * 0xCF98B111L) and U32_MASK
                state = (rol16(state) * 0x87085B9FL) and U32_MASK
                state = (rol16(state) * 0x12CEB96DL) and U32_MASK
                state = (rol16(state) * 0x257E1D83L) and U32_MASK
                acc = (acc + state) and U32_MASK
                t = (state * keyB + y) and U32_MASK
                t = (rol16(t) * 0xA27416F5L) and U32_MASK
                t = (rol16(t) * 0xD38396FFL) and U32_MASK
                state = (rol16((rol16(t) * 0x7C932B89L) and U32_MASK) * 0xBFA49F69L) and U32_MASK
                acc = (acc + state) and U32_MASK
                i += 2
            }
            return ((swapLast xor state) and U32_MASK) to ((swapAcc xor acc) and U32_MASK)
        }
    }

    fun listVoices(): List<TtsVoice> = DEFAULT_VOICES

    fun synthesize(
        text: String,
        voice: String = "zh-CN-XiaoxiaoNeural",
        rate: Int = 0,
        pitch: Int = 0,
        timeoutSeconds: Long = 15,
    ): ByteArray {
        val cleanText = text.trim()
        if (cleanText.isEmpty() || !hasEffectiveSpeechText(cleanText)) return ByteArray(0)

        val effectiveVoice = voice.ifBlank { "zh-CN-XiaoxiaoNeural" }
        val cacheKey = "$effectiveVoice:$rate:$pitch:$cleanText"
        cache[cacheKey]?.let { return it }

        if (!bridgeUrl.isNullOrBlank()) {
            val bridgeAudio = runCatching {
                synthesizeViaBridge(cleanText, effectiveVoice, rate, pitch, timeoutSeconds)
            }.getOrNull()
            if (bridgeAudio != null && bridgeAudio.isNotEmpty()) {
                putCache(cacheKey, bridgeAudio)
                return bridgeAudio
            }
        }

        val out = ByteArrayOutputStream()
        synthesizeDirectWebSocket(cleanText, effectiveVoice, rate, pitch, timeoutSeconds) { chunk ->
            out.write(chunk)
        }
        val result = out.toByteArray()
        if (result.isNotEmpty()) {
            putCache(cacheKey, result)
        }
        return result
    }

    /**
     * 流式向回调推送 Edge-TTS 合成的 MP3 音频帧，同时维护有界内存缓存。
     * 配置了本地桥接时优先经由桥接合成，桥接异常时自动回退到内置 Edge-TTS v2 直连。
     */
    fun synthesizeStream(
        text: String,
        voice: String = "zh-CN-XiaoxiaoNeural",
        rate: Int = 0,
        pitch: Int = 0,
        timeoutSeconds: Long = 15,
        onAudio: (ByteArray) -> Unit,
    ) {
        val cleanText = text.trim()
        if (cleanText.isEmpty() || !hasEffectiveSpeechText(cleanText)) return

        val effectiveVoice = voice.ifBlank { "zh-CN-XiaoxiaoNeural" }
        val cacheKey = "$effectiveVoice:$rate:$pitch:$cleanText"
        cache[cacheKey]?.let { cached ->
            onAudio(cached)
            return
        }

        if (!bridgeUrl.isNullOrBlank()) {
            val bridgeAudio = runCatching {
                synthesizeViaBridge(cleanText, effectiveVoice, rate, pitch, timeoutSeconds)
            }.getOrNull()
            if (bridgeAudio != null && bridgeAudio.isNotEmpty()) {
                putCache(cacheKey, bridgeAudio)
                onAudio(bridgeAudio)
                return
            }
        }

        val audioBuffer = ByteArrayOutputStream()
        synthesizeDirectWebSocket(cleanText, effectiveVoice, rate, pitch, timeoutSeconds) { chunk ->
            audioBuffer.write(chunk)
            onAudio(chunk)
        }
        val result = audioBuffer.toByteArray()
        if (result.isNotEmpty()) {
            putCache(cacheKey, result)
        }
    }

    private fun synthesizeViaBridge(
        text: String,
        voice: String,
        rate: Int,
        pitch: Int,
        timeoutSeconds: Long,
    ): ByteArray {
        val target = bridgeUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("未配置 Edge-TTS 桥接地址")
        val clampedRate = rate.coerceIn(-50, 200)
        val clampedPitch = pitch.coerceIn(-50, 50)
        val payload = buildJsonObject {
            put("text", JsonPrimitive(text))
            put("voice", JsonPrimitive(voice))
            put("rate", JsonPrimitive(if (clampedRate >= 0) "+$clampedRate%" else "$clampedRate%"))
            put("pitch_hz", JsonPrimitive(clampedPitch))
        }.toString()
        val request = HttpRequest.newBuilder()
            .uri(URI.create(target))
            .timeout(Duration.ofSeconds(timeoutSeconds.coerceAtLeast(15L)))
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val bytes = response.body() ?: ByteArray(0)
        if (response.statusCode() !in 200..299 || bytes.isEmpty()) {
            throw IllegalStateException("Edge-TTS 桥接返回 HTTP ${response.statusCode()}")
        }
        return bytes
    }

    private fun synthesizeDirectWebSocket(
        cleanText: String,
        voice: String,
        rate: Int,
        pitch: Int,
        timeoutSeconds: Long,
        onAudio: (ByteArray) -> Unit,
    ) {
        val clampedRate = rate.coerceIn(-50, 200)
        val clampedPitch = pitch.coerceIn(-50, 50)
        val rateStr = if (clampedRate >= 0) "+$clampedRate%" else "$clampedRate%"
        val pitchStr = if (clampedPitch >= 0) "+${clampedPitch}Hz" else "${clampedPitch}Hz"
        val escapedText = xmlEscape(cleanText)
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='zh-CN'>" +
            "<voice name='$voice'>" +
            "<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>$escapedText</prosody>" +
            "</voice></speak>"

        var attempt = 0
        while (attempt < 2) {
            attempt++
            var emittedBytes = 0
            val future = CompletableFuture<Unit>()
            val binaryAssembly = ByteArrayOutputStream()
            val textAssembly = StringBuilder()

            val listener = object : WebSocket.Listener {
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    textAssembly.append(data)
                    if (last) {
                        val fullText = textAssembly.toString()
                        textAssembly.setLength(0)
                        if (fullText.contains("Path:turn.end")) {
                            future.complete(Unit)
                            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "Done")
                        }
                    }
                    return super.onText(webSocket, data, last)
                }

                override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
                    val fragment = ByteArray(data.remaining())
                    data.get(fragment)
                    if (fragment.isNotEmpty()) {
                        binaryAssembly.write(fragment)
                    }
                    if (last) {
                        val fullMessage = binaryAssembly.toByteArray()
                        binaryAssembly.reset()
                        val audioBytes = extractAudioPayloadFromBinaryMessage(fullMessage)
                        if (audioBytes.isNotEmpty()) {
                            emittedBytes += audioBytes.size
                            onAudio(audioBytes)
                        }
                    }
                    return super.onBinary(webSocket, data, last)
                }

                override fun onError(webSocket: WebSocket, error: Throwable) {
                    future.completeExceptionally(error)
                }

                override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                    if (!future.isDone) future.complete(Unit)
                    return super.onClose(webSocket, statusCode, reason)
                }
            }

            val requestId = UUID.randomUUID().toString().replace("-", "")
            val connectionId = UUID.randomUUID().toString().replace("-", "")
            val secMsGec = generateSecMsGec()
            val muid = generateMuid()
            val wssUrl =
                "$WSS_BASE_URL?TrustedClientToken=$TRUSTED_CLIENT_TOKEN&Sec-MS-GEC=$secMsGec&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION&ConnectionId=$connectionId"
            var ws: WebSocket? = null

            try {
                ws = client.newWebSocketBuilder()
                    .header("User-Agent", USER_AGENT)
                    .header("Origin", ORIGIN)
                    .header("Pragma", "no-cache")
                    .header("Cache-Control", "no-cache")
                    .header("Accept-Encoding", "gzip, deflate, br, zstd")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Cookie", "muid=$muid;")
                    .buildAsync(URI.create(wssUrl), listener)
                    .get(timeoutSeconds, TimeUnit.SECONDS)

                val configMsg = "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}"
                ws.sendText(configMsg, true)
                val ssmlMsg = "X-RequestId:$requestId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "Path:ssml\r\n\r\n" +
                    ssml
                ws.sendText(ssmlMsg, true)
                future.get(timeoutSeconds, TimeUnit.SECONDS)
                return
            } catch (e: Exception) {
                ws?.abort()
                val handshakeErr = findHandshakeException(e)
                if (handshakeErr != null && handshakeErr.response.statusCode() == 403) {
                    val dateHeader = handshakeErr.response.headers().firstValue("Date").orElse(null)
                    adjustClockSkewFromDateHeader(dateHeader)
                }
                if (attempt < 2 && emittedBytes == 0) {
                    Thread.sleep(150)
                    continue
                }
                throw e
            }
        }
    }

    private fun findHandshakeException(error: Throwable): WebSocketHandshakeException? {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is WebSocketHandshakeException) return cur
            cur = if (cur is ExecutionException) cur.cause else cur.cause
        }
        return null
    }

    private fun putCache(cacheKey: String, data: ByteArray) {
        if (cache.size > maxCacheSize) {
            cache.clear()
        }
        cache[cacheKey] = data
    }

    fun synthesizeCustom(request: TtsSpeakRequest, timeoutSeconds: Long = 15): Pair<String, ByteArray> {
        val targetUrl = request.customUrl ?: throw IllegalArgumentException("customUrl is required for custom TTS")
        val cleanText = request.text.trim()
        val voice = request.voice
        val speedMultiplier = (1.0 + request.rate / 100.0).coerceIn(0.2, 4.0)
        val pitchMultiplier = (1.0 + request.pitch / 50.0).coerceIn(0.5, 1.5)

        val resolvedUrl = targetUrl
            .replace("{{speakText}}", URLEncoder.encode(cleanText, StandardCharsets.UTF_8))
            .replace("{{speakVoice}}", URLEncoder.encode(voice, StandardCharsets.UTF_8))
            .replace("{{speakSpeed}}", speedMultiplier.toString())
            .replace("{{speakPitch}}", pitchMultiplier.toString())

        val method = request.customMethod?.uppercase() ?: "GET"
        val reqBuilder = HttpRequest.newBuilder().timeout(Duration.ofSeconds(timeoutSeconds))
        var hasJsonContentType = false

        request.customHeader?.let { headerRaw ->
            runCatching {
                val json = Json.parseToJsonElement(headerRaw).jsonObject
                for ((k, v) in json) {
                    val value = v.jsonPrimitive.content
                    if (k.equals("Content-Type", ignoreCase = true) && value.contains("json", ignoreCase = true)) {
                        hasJsonContentType = true
                    }
                    reqBuilder.header(k, value)
                }
            }
        }

        if (method == "POST") {
            val bodyTemplate = request.customBody ?: ""
            val isJsonBody = hasJsonContentType || bodyTemplate.trimStart().let { it.startsWith("{") || it.startsWith("[") }
            val textReplacement = if (isJsonBody) escapeJsonValue(cleanText) else cleanText
            val voiceReplacement = if (isJsonBody) escapeJsonValue(voice) else voice
            val resolvedBody = bodyTemplate
                .replace("{{speakText}}", textReplacement)
                .replace("{{speakVoice}}", voiceReplacement)
                .replace("{{speakSpeed}}", speedMultiplier.toString())
                .replace("{{speakPitch}}", pitchMultiplier.toString())
            reqBuilder.uri(URI.create(resolvedUrl))
            reqBuilder.POST(HttpRequest.BodyPublishers.ofString(resolvedBody, StandardCharsets.UTF_8))
        } else {
            reqBuilder.uri(URI.create(resolvedUrl))
            reqBuilder.GET()
        }

        val response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
        val bytes = response.body() ?: ByteArray(0)
        if (response.statusCode() !in 200..299) {
            throw IllegalStateException("自定义 TTS 返回 HTTP ${response.statusCode()}")
        }
        val contentType = response.headers().firstValue("Content-Type").orElse("audio/mpeg")
        return Pair(contentType, bytes)
    }

    fun synthesizeCustomStream(
        request: TtsSessionChunkRequest,
        timeoutSeconds: Long = 15,
        onAudio: (ByteArray) -> Unit,
    ): String {
        val targetUrl = request.customUrl ?: throw IllegalArgumentException("customUrl is required for custom TTS")
        val cleanText = request.text.trim()
        val speedMultiplier = (1.0 + request.rate / 100.0).coerceIn(0.2, 4.0)
        val pitchMultiplier = (1.0 + request.pitch / 50.0).coerceIn(0.5, 1.5)
        val resolvedUrl = targetUrl
            .replace("{{speakText}}", URLEncoder.encode(cleanText, StandardCharsets.UTF_8))
            .replace("{{speakVoice}}", URLEncoder.encode(request.voice, StandardCharsets.UTF_8))
            .replace("{{speakSpeed}}", speedMultiplier.toString())
            .replace("{{speakPitch}}", pitchMultiplier.toString())
        val method = request.customMethod?.uppercase() ?: "GET"
        val reqBuilder = HttpRequest.newBuilder().timeout(Duration.ofSeconds(timeoutSeconds))
        var hasJsonContentType = false
        request.customHeader?.let { headerRaw ->
            runCatching {
                val json = Json.parseToJsonElement(headerRaw).jsonObject
                for ((k, v) in json) {
                    val value = v.jsonPrimitive.content
                    if (k.equals("Content-Type", ignoreCase = true) && value.contains("json", ignoreCase = true)) {
                        hasJsonContentType = true
                    }
                    reqBuilder.header(k, value)
                }
            }
        }
        if (method == "POST") {
            val bodyTemplate = request.customBody ?: ""
            val isJsonBody = hasJsonContentType || bodyTemplate.trimStart().let { it.startsWith("{") || it.startsWith("[") }
            val textReplacement = if (isJsonBody) escapeJsonValue(cleanText) else cleanText
            val voiceReplacement = if (isJsonBody) escapeJsonValue(request.voice) else request.voice
            val body = bodyTemplate
                .replace("{{speakText}}", textReplacement)
                .replace("{{speakVoice}}", voiceReplacement)
                .replace("{{speakSpeed}}", speedMultiplier.toString())
                .replace("{{speakPitch}}", pitchMultiplier.toString())
            reqBuilder.uri(URI.create(resolvedUrl))
            reqBuilder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        } else {
            reqBuilder.uri(URI.create(resolvedUrl))
            reqBuilder.GET()
        }

        val response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { input ->
            if (response.statusCode() !in 200..299) {
                throw IllegalStateException("自定义 TTS 返回 HTTP ${response.statusCode()}")
            }
            val contentType = response.headers().firstValue("Content-Type")
                .orElse("audio/mpeg")
                .substringBefore(';')
                .trim()
                .lowercase()
            if (contentType !in setOf("audio/mpeg", "audio/mp3")) {
                throw UnsupportedStreamAudioFormatException("UNSUPPORTED_STREAM_FORMAT:自定义 TTS 返回非 MP3 格式 ($contentType)")
            }
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) onAudio(buffer.copyOf(count))
            }
            return contentType
        }
    }

    private fun xmlEscape(str: String): String {
        return buildString(str.length + 16) {
            for (ch in str) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
    }
}
