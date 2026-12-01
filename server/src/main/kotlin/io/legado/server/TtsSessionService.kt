package io.legado.server

import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

class UnsupportedStreamAudioFormatException(message: String) : IllegalArgumentException(message)

class TtsSessionService(
    private val edgeTts: EdgeTtsService,
    private val httpTtsService: HttpTtsService? = null,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, TtsSession>()
    private val reaper = scope.launch {
        while (isActive) {
            delay(REAPER_INTERVAL_MS)
            val now = System.currentTimeMillis()
            sessions.values.toList().forEach { session ->
                if (session.shouldExpire(now)) session.close("idle_timeout")
            }
        }
    }

    fun create(ownerId: String): TtsSessionInfo {
        val id = UUID.randomUUID().toString()
        val session = TtsSession(id, ownerId, edgeTts, scope, { removed -> sessions.remove(removed.sessionId, removed) }, httpTtsService)
        sessions[id] = session
        session.start()
        return TtsSessionInfo(id, "/api/tts/session/$id/audio", "/api/tts/session/$id/events")
    }

    fun get(sessionId: String, ownerId: String): TtsSession? =
        sessions[sessionId]?.takeIf { it.ownerId == ownerId && !it.isClosed() }

    fun remove(session: TtsSession) {
        if (sessions.remove(session.sessionId, session)) session.close("removed")
    }

    override fun close() {
        sessions.values.toList().forEach { it.close("application_stopped") }
        sessions.clear()
        reaper.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    companion object {
        private const val REAPER_INTERVAL_MS = 30_000L
    }
}

class TtsSession(
    val sessionId: String,
    val ownerId: String,
    private val edgeTts: EdgeTtsService,
    private val parentScope: CoroutineScope,
    private val onClosed: (TtsSession) -> Unit,
) : AutoCloseable {
    internal var httpTtsService: HttpTtsService? = null
    internal var firstAudioWaitMs: Long = DEFAULT_FIRST_AUDIO_WAIT_MS
    internal var sseKeepaliveIntervalMs: Long = DEFAULT_SSE_KEEPALIVE_INTERVAL_MS

    constructor(
        sessionId: String,
        ownerId: String,
        edgeTts: EdgeTtsService,
        parentScope: CoroutineScope,
        onClosed: (TtsSession) -> Unit,
        httpTtsService: HttpTtsService?,
    ) : this(sessionId, ownerId, edgeTts, parentScope, onClosed) {
        this.httpTtsService = httpTtsService
    }

    private val createdAt = System.currentTimeMillis()
    private val lastActivityAt = AtomicLong(createdAt)
    private val chunks = Channel<TtsSessionChunkRequest>(48)
    // 扩大 replay/buffer 容量，避免移动端短时重连或 Range 探针丢开头音频帧
    private val audio = MutableSharedFlow<ByteArray>(replay = 64, extraBufferCapacity = 256)
    private val events = MutableSharedFlow<TtsSessionEvent>(replay = 32, extraBufferCapacity = 64)
    private val closed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val activeAudioStreams = AtomicInteger(0)
    private val firstAudioAttached = CompletableDeferred<Unit>()
    private val acceptedIds = LinkedHashSet<String>()
    private val lock = Any()
    private var worker: Job? = null
    private var audioCursorMs = 0L

    fun start() {
        worker = parentScope.launch {
            try {
                for (chunk in chunks) {
                    while (paused.get() && isActive && !closed.get()) delay(100)
                    if (!isActive || closed.get()) break
                    process(chunk)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                fail(error.message ?: "TTS 合成失败")
            }
        }
    }

    fun append(request: TtsSessionChunkRequest): Boolean {
        validate(request)
        if (closed.get()) return false
        touch()
        synchronized(lock) {
            if (acceptedIds.contains(request.chunkId)) return true
            if (acceptedIds.size >= 512) acceptedIds.remove(acceptedIds.first())
            acceptedIds.add(request.chunkId)
        }
        val result = chunks.trySend(request)
        if (result.isFailure) {
            synchronized(lock) { acceptedIds.remove(request.chunkId) }
            return false
        }
        return true
    }

    fun pause() {
        if (closed.get()) return
        touch()
        paused.set(true)
        events.tryEmit(TtsSessionEvent("paused", sessionId))
    }

    fun resume() {
        if (closed.get()) return
        touch()
        paused.set(false)
        events.tryEmit(TtsSessionEvent("resumed", sessionId))
    }

    suspend fun streamAudio(output: ByteWriteChannel) {
        activeAudioStreams.incrementAndGet()
        firstAudioAttached.complete(Unit)
        touch()
        try {
            if (closed.get()) return
            output.writeFully(MP3_SILENCE_PREAMBLE)
            output.flush()
            audio
                .takeWhile { bytes -> bytes.isNotEmpty() && !closed.get() }
                .collect { bytes ->
                    touch()
                    output.writeFully(bytes)
                    output.flush()
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // 客户端断开（例如 Range 探针或网络切换），保留会话以便续播
        } finally {
            activeAudioStreams.decrementAndGet()
        }
    }

    suspend fun streamEvents(writer: java.io.Writer) {
        touch()
        val writerLock = Any()
        coroutineScope {
            val keepaliveJob = launch {
                while (isActive && !closed.get()) {
                    delay(sseKeepaliveIntervalMs)
                    if (closed.get()) break
                    try {
                        synchronized(writerLock) {
                            writer.write(": keepalive\n\n")
                            writer.flush()
                        }
                        touch()
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
            try {
                events
                    .takeWhile { event ->
                        touch()
                        val eventName = if (event.type == "error") "tts_error" else event.type
                        synchronized(writerLock) {
                            writer.write("event: $eventName\ndata: ${Json.encodeToString(event)}\n\n")
                            writer.flush()
                        }
                        event.type !in TERMINAL_EVENTS
                    }
                    .collect()
            } finally {
                keepaliveJob.cancel()
            }
        }
    }

    fun isClosed(): Boolean = closed.get()

    fun shouldExpire(now: Long): Boolean =
        (!closed.get() && now - createdAt > MAX_LIFETIME_MS) ||
            (!closed.get() && activeAudioStreams.get() <= 0 && now - lastActivityAt.get() > IDLE_TIMEOUT_MS)

    override fun close() {
        close("stopped")
    }

    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        firstAudioAttached.complete(Unit)
        chunks.close()
        worker?.cancel()
        // 发送空字节哨兵，立即唤醒并优雅结束所有挂起的 streamAudio 协程
        audio.tryEmit(AUDIO_EOF)
        events.tryEmit(TtsSessionEvent("stopped", sessionId, message = reason))
        onClosed(this)
    }

    private suspend fun emitAudioChunk(bytes: ByteArray) {
        if (bytes.isEmpty() || closed.get()) return
        if (!firstAudioAttached.isCompleted && firstAudioWaitMs > 0L) {
            withTimeoutOrNull(firstAudioWaitMs) { firstAudioAttached.await() }
        }
        if (!closed.get()) {
            audio.emit(bytes)
        }
    }

    private suspend fun process(chunk: TtsSessionChunkRequest) {
        events.tryEmit(
            TtsSessionEvent(
                type = "chunk_start",
                sessionId = sessionId,
                chunkId = chunk.chunkId,
                chapterIndex = chunk.chapterIndex,
                paragraphIndex = chunk.paragraphIndex,
            )
        )
        try {
            val audioStats = if (chunk.httpTtsId != null || chunk.engine == "http") {
                streamHttpTts(chunk)
            } else if (chunk.engine == "custom") {
                streamCustom(chunk)
            } else {
                streamEdge(chunk)
            }
            audioCursorMs += audioStats.durationMs
            events.tryEmit(
                TtsSessionEvent(
                    type = "chunk_end",
                    sessionId = sessionId,
                    chunkId = chunk.chunkId,
                    chapterIndex = chunk.chapterIndex,
                    paragraphIndex = chunk.paragraphIndex,
                    audioEndMs = audioCursorMs,
                    durationMs = audioStats.durationMs,
                )
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fail(error.message ?: "TTS 合成失败", chunk)
        }
    }

    private suspend fun streamEdge(chunk: TtsSessionChunkRequest): AudioStreamStats {
        return streamBlockingAudio { callback ->
            edgeTts.synthesizeStream(
                text = chunk.text,
                voice = chunk.voice.ifBlank { "zh-CN-XiaoxiaoNeural" },
                rate = chunk.rate,
                pitch = chunk.pitch,
                onAudio = callback,
            )
        }
    }

    private suspend fun streamHttpTts(chunk: TtsSessionChunkRequest): AudioStreamStats {
        val service = httpTtsService
            ?: throw IllegalStateException("HttpTtsService 未配置")
        val speedMultiplier = (1.0 + chunk.rate / 100.0).coerceIn(0.2, 4.0)
        val pitchMultiplier = (1.0 + chunk.pitch / 50.0).coerceIn(0.5, 1.5)
        val (contentType, bytes) = if (chunk.httpTtsId != null) {
            service.synthesizeById(
                id = chunk.httpTtsId,
                text = chunk.text,
                speed = speedMultiplier,
                voice = chunk.voice,
                pitch = pitchMultiplier,
            )
        } else if (!chunk.customUrl.isNullOrBlank()) {
            val tts = HttpTts(
                id = 0L,
                name = "custom",
                url = chunk.customUrl,
                header = chunk.customHeader,
            )
            service.synthesize(
                tts = tts,
                text = chunk.text,
                speed = speedMultiplier,
                voice = chunk.voice,
                pitch = pitchMultiplier,
            )
        } else {
            throw IllegalArgumentException("缺少 HTTP TTS 参数或 ID")
        }

        if (bytes.isNotEmpty() && !isStreamableMp3(contentType, bytes)) {
            throw UnsupportedStreamAudioFormatException("UNSUPPORTED_STREAM_FORMAT:音源返回 $contentType 非 MP3 流，将自动切换单句播放模式")
        }

        emitAudioChunk(bytes)
        val estimator = Mp3DurationEstimator()
        estimator.add(bytes)
        val d = estimator.durationMs()
        val durationMs = if (d > 0) d else service.estimateDurationMs(bytes, chunk.text)
        return AudioStreamStats(bytes.size.toLong(), durationMs)
    }

    private suspend fun streamCustom(chunk: TtsSessionChunkRequest): AudioStreamStats {
        return streamBlockingAudio { callback ->
            edgeTts.synthesizeCustomStream(chunk, onAudio = callback)
        }
    }

    private suspend fun streamBlockingAudio(block: (BlockingAudioCallback) -> Unit): AudioStreamStats {
        val queue = ArrayBlockingQueue<ByteArray>(32)
        val end = ByteArray(0)
        var byteCount = 0L
        val durationEstimator = Mp3DurationEstimator()
        coroutineScope {
            val producer = async(Dispatchers.IO) {
                try {
                    runInterruptible { block { bytes -> queue.put(bytes) } }
                } finally {
                    queue.offer(end)
                }
            }
            try {
                while (true) {
                    val bytes = withContext(Dispatchers.IO) { queue.poll(250, TimeUnit.MILLISECONDS) }
                    if (bytes == null) {
                        if (producer.isCompleted && queue.isEmpty()) break
                        continue
                    }
                    if (bytes === end) break
                    byteCount += bytes.size
                    durationEstimator.add(bytes)
                    emitAudioChunk(bytes)
                }
                producer.await()
            } finally {
                if (!producer.isCompleted) producer.cancel()
            }
        }
        return AudioStreamStats(byteCount, durationEstimator.durationMs())
    }

    private fun validate(request: TtsSessionChunkRequest) {
        require(request.chunkId.isNotBlank()) { "chunkId 不能为空" }
        require(request.text.trim().isNotEmpty()) { "朗读文本不能为空" }
        require(request.text.length <= 20_000) { "朗读文本过长" }
        require(request.engine in setOf("edge", "custom", "http")) { "在线 TTS 引擎不受支持" }
        if (request.engine == "custom" || request.engine == "http") {
            require(request.httpTtsId != null || !request.customUrl.isNullOrBlank()) {
                "缺少 HTTP TTS 配置或 customUrl"
            }
        }
    }

    private fun isStreamableMp3(contentType: String, bytes: ByteArray): Boolean {
        val normalizedCt = contentType.substringBefore(';').trim().lowercase()
        if (bytes.size >= 4) {
            // 显式拒绝 WAV / OGG / FLAC 等容器格式直接拼进 MP3 流
            val isWav = bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            val isOgg = bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
                bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
            val isFlac = bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
                bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
            if (isWav || isOgg || isFlac) return false
            val isId3 = bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
            val isSync = (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xE0) == 0xE0
            if (isId3 || isSync) return true
        }
        return normalizedCt in setOf("audio/mpeg", "audio/mp3", "application/octet-stream", "")
    }

    private fun touch() {
        lastActivityAt.set(System.currentTimeMillis())
    }

    private fun fail(message: String, chunk: TtsSessionChunkRequest? = null) {
        events.tryEmit(
            TtsSessionEvent(
                type = "error",
                sessionId = sessionId,
                chunkId = chunk?.chunkId,
                chapterIndex = chunk?.chapterIndex ?: -1,
                paragraphIndex = chunk?.paragraphIndex ?: -1,
                message = message,
            )
        )
        close("tts_failed")
    }

    companion object {
        private val TERMINAL_EVENTS = setOf("stopped", "error")
        private val AUDIO_EOF = ByteArray(0)
        private const val DEFAULT_FIRST_AUDIO_WAIT_MS = 8_000L
        private const val DEFAULT_SSE_KEEPALIVE_INTERVAL_MS = 25_000L
        private const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L
        private const val MAX_LIFETIME_MS = 6 * 60 * 60 * 1000L
        private val MP3_SILENCE_PREAMBLE = byteArrayOf(
            0xFF.toByte(), 0xF3.toByte(), 0x64.toByte(), 0xC4.toByte(), 0x00, 0x00, 0x00, 0x03,
            0x48, 0x00, 0x00, 0x00, 0x00, 0x4C, 0x41, 0x4D,
            0x45, 0x55, 0x55, 0x55, 0x13, 0x94.toByte(), 0x62, 0x04,
            0x0C, 0x77, 0x26, 0x00, 0x56, 0xF7.toByte(), 0x3C, 0x9A.toByte(),
            0x7E, 0xEC.toByte(), 0xFB.toByte(), 0xBB.toByte(), 0xD3.toByte(), 0x08, 0x13, 0x4F,
            0xC1.toByte(), 0x84.toByte(), 0x10, 0xCB.toByte(), 0x21, 0x11, 0x1B, 0x98.toByte(),
            0x71, 0x7E, 0xEE.toByte(), 0x78, 0x71, 0x61, 0x00, 0xCD.toByte(),
            0xDF.toByte(), 0x44, 0x00, 0x20, 0x02, 0xD1.toByte(), 0x3E, 0x51,
            0x1E, 0x84.toByte(), 0xE7.toByte(), 0xB9.toByte(), 0x3B, 0xD0.toByte(), 0xEE.toByte(), 0x80.toByte(),
            0x09, 0xE8.toByte(), 0x88.toByte(), 0x5D, 0x38, 0x94.toByte(), 0xFA.toByte(), 0xFA.toByte(),
            0x1F, 0xC4.toByte(), 0xAF.toByte(), 0xA4.toByte(), 0x2F, 0xCE.toByte(), 0x13, 0x90.toByte(),
            0x73, 0x4F, 0xAF.toByte(), 0x1D, 0xF2.toByte(), 0xE0.toByte(), 0x44, 0xA2.toByte(),
            0x38, 0x5A, 0x28, 0x1B, 0xD3.toByte(), 0xDD.toByte(), 0xDF.toByte(), 0x42,
            0xF2.toByte(), 0x73, 0x44, 0xA6.toByte(), 0xE7.toByte(), 0x97.toByte(), 0x00, 0x15,
            0xF8.toByte(), 0x00, 0x4F, 0xD1.toByte(), 0x7E, 0x8A.toByte(), 0xEE.toByte(), 0x1C,
            0xC2.toByte(), 0x11, 0x07, 0x17, 0x11, 0x04, 0x5D, 0xC1.toByte(),
            0x00, 0x08, 0xF7.toByte(), 0x73, 0x89.toByte(), 0x5C, 0xE8.toByte(), 0x19,
            0x96.toByte(), 0xE0.toByte(), 0x62, 0xF8.toByte(), 0x00, 0x85.toByte(), 0x5C, 0x20
        )
    }
}

private typealias BlockingAudioCallback = (ByteArray) -> Unit

private data class AudioStreamStats(
    val byteCount: Long,
    val durationMs: Long,
)

private class Mp3DurationEstimator {
    private var pending = ByteArray(0)
    private var durationMs = 0L

    fun add(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val combined = ByteArray(pending.size + bytes.size)
        pending.copyInto(combined)
        bytes.copyInto(combined, pending.size)
        var offset = 0
        while (offset + 4 <= combined.size) {
            if (combined[offset] == 'I'.code.toByte() &&
                combined[offset + 1] == 'D'.code.toByte() &&
                combined[offset + 2] == '3'.code.toByte() &&
                offset + 10 <= combined.size
            ) {
                val tagSize = synchsafeInt(combined, offset + 6)
                if (offset + 10 + tagSize > combined.size) break
                offset += 10 + tagSize
                continue
            }

            val header = parseHeader(combined, offset)
            if (header == null) {
                offset++
                continue
            }
            if (offset + header.frameLength > combined.size) break
            durationMs += header.samplesPerFrame * 1_000L / header.sampleRate
            offset += header.frameLength
        }
        pending = if (offset == combined.size) ByteArray(0) else combined.copyOfRange(offset, combined.size)
    }

    fun durationMs(): Long = durationMs

    private fun parseHeader(data: ByteArray, offset: Int): Mp3Frame? {
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val version = (b1 shr 3) and 0x03
        val layer = (b1 shr 1) and 0x03
        if (version == 1 || layer != 1) return null
        val bitrateIndex = (b2 shr 4) and 0x0F
        val sampleRateIndex = (b2 shr 2) and 0x03
        if (bitrateIndex == 0 || bitrateIndex == 15 || sampleRateIndex == 3) return null
        val bitrate = if (version == 3) MPEG1_LAYER3_BITRATES[bitrateIndex] else MPEG2_LAYER3_BITRATES[bitrateIndex]
        val sampleRate = when (version) {
            3 -> MPEG1_SAMPLE_RATES[sampleRateIndex]
            2 -> MPEG2_SAMPLE_RATES[sampleRateIndex]
            else -> MPEG25_SAMPLE_RATES[sampleRateIndex]
        }
        val padding = (b2 shr 1) and 0x01
        val frameLength = if (version == 3) 144 * bitrate * 1_000 / sampleRate + padding else 72 * bitrate * 1_000 / sampleRate + padding
        if (frameLength <= 4) return null
        return Mp3Frame(frameLength, if (version == 3) 1_152 else 576, sampleRate)
    }

    private fun synchsafeInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)

    private data class Mp3Frame(val frameLength: Int, val samplesPerFrame: Int, val sampleRate: Int)

    companion object {
        private val MPEG1_LAYER3_BITRATES = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        private val MPEG2_LAYER3_BITRATES = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 0, 0, 0)
        private val MPEG1_SAMPLE_RATES = intArrayOf(44_100, 48_000, 32_000)
        private val MPEG2_SAMPLE_RATES = intArrayOf(22_050, 24_000, 16_000)
        private val MPEG25_SAMPLE_RATES = intArrayOf(11_025, 12_000, 8_000)
    }
}
