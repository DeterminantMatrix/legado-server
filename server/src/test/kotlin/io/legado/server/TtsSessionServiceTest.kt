package io.legado.server

import com.sun.net.httpserver.HttpServer
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readFully
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsSessionServiceTest {

    @Test
    fun `EdgeTtsService Sec-MS-GEC v2 matches reference vectors byte-for-byte`() {
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeTtsService.generateSecMsGec(1700000000.0),
        )
        assertEquals(
            "B538F7BBB3CD8361-E46801D7149FAB338E06D8EE425515989069F4E177D2D6E7B0E7B586BD9F1D86",
            EdgeTtsService.generateSecMsGec(1765000123.0),
        )
    }

    @Test
    fun `EdgeTtsService extracts binary payload and allows single-char text while rejecting punctuation-only`() {
        val header = "Path:audio\r\nContent-Type:audio/mpeg\r\n\r\n".toByteArray(StandardCharsets.UTF_8)
        val payload = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x44, 0xC4.toByte(), 0x11, 0x22)
        val raw = ByteArrayOutputStream().apply {
            write((header.size ushr 8) and 0xFF)
            write(header.size and 0xFF)
            write(header)
            write(payload)
        }.toByteArray()

        assertArrayEquals(payload, EdgeTtsService.extractAudioPayloadFromBinaryMessage(raw))
        assertTrue(EdgeTtsService.hasEffectiveSpeechText("“嗯。”"))
        assertTrue(EdgeTtsService.hasEffectiveSpeechText("好"))
        assertFalse(EdgeTtsService.hasEffectiveSpeechText("……“”。 "))
    }

    @Test
    fun `EdgeTtsService uses configured bridge with pitch and rate for single-char text`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val capturedBody = AtomicReference<String>("")
        val mp3Sample = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x44, 0xC4.toByte(), 0x01, 0x02, 0x03)
        server.createContext("/tts") { exchange ->
            capturedBody.set(String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8))
            exchange.responseHeaders.add("Content-Type", "audio/mpeg")
            exchange.sendResponseHeaders(200, mp3Sample.size.toLong())
            exchange.responseBody.use { it.write(mp3Sample) }
        }
        server.start()
        try {
            val service = EdgeTtsService(
                client = HttpClient.newHttpClient(),
                bridgeUrl = "http://127.0.0.1:${server.address.port}/tts",
            )
            val result = service.synthesize(text = "嗯。", voice = "zh-CN-YunxiNeural", rate = 150, pitch = 15)
            assertArrayEquals(mp3Sample, result)
            val json = Json.parseToJsonElement(capturedBody.get()).jsonObject
            assertEquals("嗯。", json["text"]?.jsonPrimitive?.content)
            assertEquals("zh-CN-YunxiNeural", json["voice"]?.jsonPrimitive?.content)
            assertEquals("+150%", json["rate"]?.jsonPrimitive?.content)
            assertEquals("15", json["pitch_hz"]?.jsonPrimitive?.content)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `HttpTtsService escapes JSON POST body, forwards pitch and enforces concurrentRate`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val lastBody = AtomicReference<String>("")
        val mp3Sample = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x44, 0xC4.toByte(), 0x00, 0x00)
        server.createContext("/post-tts") { exchange ->
            lastBody.set(String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8))
            exchange.responseHeaders.add("Content-Type", "audio/mpeg")
            exchange.sendResponseHeaders(200, mp3Sample.size.toLong())
            exchange.responseBody.use { it.write(mp3Sample) }
        }
        server.start()
        val tempDb = Files.createTempFile("legado-http-tts-test-", ".sqlite")
        val db = Database(DatabaseSpec.sqlite(tempDb.toString()))
        db.initialize("testpass")
        try {
            val service = HttpTtsService(db, HttpClient.newHttpClient())
            val tts = HttpTts(
                id = 101L,
                name = "JSON 源",
                url = "http://127.0.0.1:${server.address.port}/post-tts,{\"method\":\"POST\",\"body\":\"{\\\"text\\\":\\\"{{speakText}}\\\",\\\"pitch\\\":{{speakPitch}},\\\"pitchHz\\\":\\\"{{speakPitchHz}}\\\"}\"}",
                concurrentRate = "120",
            )
            val t0 = System.currentTimeMillis()
            service.synthesize(tts, text = "他说：\"你好\"\n第二行", speed = 1.2, pitch = 1.3)
            val parsed = Json.parseToJsonElement(lastBody.get()).jsonObject
            assertEquals("他说：\"你好\"\n第二行", parsed["text"]?.jsonPrimitive?.content)
            assertEquals("1.3", parsed["pitch"]?.jsonPrimitive?.content)
            assertEquals("+15Hz", parsed["pitchHz"]?.jsonPrimitive?.content)

            service.synthesize(tts, text = "第二句", speed = 1.0, pitch = 1.0)
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("Expected concurrentRate to pace requests (>= 90ms), got ${elapsed}ms", elapsed >= 90L)
        } finally {
            db.close()
            Files.deleteIfExists(tempDb)
            server.stop(0)
        }
    }

    @Test
    fun `session forwards custom mp3 bytes in order and deduplicates chunk ids`() = kotlinx.coroutines.runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val first = "first-mp3".toByteArray(StandardCharsets.UTF_8)
        val calls = AtomicInteger(0)
        server.createContext("/tts") { exchange ->
            calls.incrementAndGet()
            exchange.responseHeaders.add("Content-Type", "audio/mpeg")
            exchange.sendResponseHeaders(200, first.size.toLong())
            exchange.responseBody.use { it.write(first) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val output = ByteChannel(autoFlush = true)
        val session = TtsSession("session-1", "owner-1", EdgeTtsService(HttpClient.newHttpClient()), scope) { }
        val audioJob = scope.launch { session.streamAudio(output) }
        try {
            session.start()
            val request = TtsSessionChunkRequest(
                chunkId = "chunk-1",
                text = "测试内容",
                engine = "custom",
                customUrl = "http://127.0.0.1:${server.address.port}/tts",
            )
            assertTrue(session.append(request))
            assertTrue(session.append(request))
            val preamble = ByteArray(144)
            withTimeout(5_000) { output.readFully(preamble) }
            val received = ByteArray(first.size)
            withTimeout(5_000) { output.readFully(received) }
            assertArrayEquals(first, received)
            assertEquals(1, calls.get())
        } finally {
            session.close("test_done")
            withTimeout(2_000) { audioJob.join() }
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `session accepts custom engine with only httpTtsId, waits for audio attachment, and closes stream cleanly`() =
        kotlinx.coroutines.runBlocking {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val mp3Bytes = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x44, 0xC4.toByte(), 0x10, 0x20, 0x30, 0x40)
            val seenQuery = AtomicReference<String>("")
            server.createContext("/bridge") { exchange ->
                seenQuery.set(exchange.requestURI.rawQuery ?: "")
                exchange.responseHeaders.add("Content-Type", "audio/mpeg")
                exchange.sendResponseHeaders(200, mp3Bytes.size.toLong())
                exchange.responseBody.use { it.write(mp3Bytes) }
            }
            server.start()
            val tempDb = Files.createTempFile("legado-tts-session-id-", ".sqlite")
            val db = Database(DatabaseSpec.sqlite(tempDb.toString()))
            db.initialize("testpass")
            val saved = db.saveHttpTts(
                HttpTts(
                    name = "测试桥接",
                    url = "http://127.0.0.1:${server.address.port}/bridge?pitch={{speakPitch}}&text={{speakText}}",
                ),
            )
            val httpTtsService = HttpTtsService(db, HttpClient.newHttpClient())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val output = ByteChannel(autoFlush = true)
            val session = TtsSession(
                "session-id-only",
                "owner-1",
                EdgeTtsService(HttpClient.newHttpClient()),
                scope,
                { },
                httpTtsService,
            )
            try {
                session.start()
                // 模拟先 append 后附着 /audio 流，验证不会丢失开头帧，且 customUrl 为空时凭 httpTtsId 校验通过
                val accepted = session.append(
                    TtsSessionChunkRequest(
                        chunkId = "chunk-id-1",
                        text = "嗯。",
                        engine = "custom",
                        httpTtsId = saved.id,
                        customUrl = "",
                        pitch = 10,
                    ),
                )
                assertTrue(accepted)
                kotlinx.coroutines.delay(150)
                val audioJob = scope.launch { session.streamAudio(output) }
                val preamble = ByteArray(144)
                withTimeout(5_000) { output.readFully(preamble) }
                val received = ByteArray(mp3Bytes.size)
                withTimeout(5_000) { output.readFully(received) }
                assertArrayEquals(mp3Bytes, received)
                assertTrue(seenQuery.get().contains("pitch=1.2"))

                // close() 必须优雅终止 streamAudio 协程（无需外部 cancel）
                session.close("done")
                withTimeout(2_000) { audioJob.join() }
            } finally {
                session.close("cleanup")
                scope.cancel()
                db.close()
                Files.deleteIfExists(tempDb)
                server.stop(0)
            }
        }

    @Test
    fun `session rejects non-MP3 WAV HTTP TTS with UNSUPPORTED_STREAM_FORMAT signal for blob fallback`() =
        kotlinx.coroutines.runBlocking {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val wavHeader = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte()) + ByteArray(44)
            server.createContext("/wav") { exchange ->
                exchange.responseHeaders.add("Content-Type", "audio/wav")
                exchange.sendResponseHeaders(200, wavHeader.size.toLong())
                exchange.responseBody.use { it.write(wavHeader) }
            }
            server.start()
            val tempDb = Files.createTempFile("legado-tts-wav-", ".sqlite")
            val db = Database(DatabaseSpec.sqlite(tempDb.toString()))
            db.initialize("testpass")
            val saved = db.saveHttpTts(HttpTts(name = "WAV源", url = "http://127.0.0.1:${server.address.port}/wav"))
            val httpTtsService = HttpTtsService(db, HttpClient.newHttpClient())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val eventWriter = java.io.StringWriter()
            val session = TtsSession("session-wav", "owner-1", EdgeTtsService(HttpClient.newHttpClient()), scope, { }, httpTtsService)
            val eventJob = scope.launch { session.streamEvents(eventWriter) }
            try {
                session.start()
                session.append(
                    TtsSessionChunkRequest(
                        chunkId = "chunk-wav",
                        text = "测试 WAV",
                        engine = "custom",
                        httpTtsId = saved.id,
                    ),
                )
                withTimeout(5_000) { eventJob.join() }
                assertTrue(eventWriter.toString().contains("UNSUPPORTED_STREAM_FORMAT:"))
            } finally {
                session.close("cleanup")
                scope.cancel()
                db.close()
                Files.deleteIfExists(tempDb)
                server.stop(0)
            }
        }

    @Test
    fun `session emits chunk_end with durationMs and audioEndMs`() = kotlinx.coroutines.runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mp3Bytes = "test-mp3-bytes".toByteArray(StandardCharsets.UTF_8)
        server.createContext("/tts") { exchange ->
            exchange.responseHeaders.add("Content-Type", "audio/mpeg")
            exchange.sendResponseHeaders(200, mp3Bytes.size.toLong())
            exchange.responseBody.use { it.write(mp3Bytes) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val output = ByteChannel(autoFlush = true)
        val session = TtsSession("session-2", "owner-1", EdgeTtsService(HttpClient.newHttpClient()), scope) { }
        val audioJob = scope.launch { session.streamAudio(output) }
        val eventWriter = java.io.StringWriter()
        val eventJob = scope.launch { session.streamEvents(eventWriter) }
        try {
            session.start()
            val request = TtsSessionChunkRequest(
                chunkId = "chunk-test-meta",
                text = "测试内容元数据",
                engine = "custom",
                customUrl = "http://127.0.0.1:${server.address.port}/tts",
            )
            assertTrue(session.append(request))
            val preamble = ByteArray(144)
            withTimeout(5_000) { output.readFully(preamble) }
            val received = ByteArray(mp3Bytes.size)
            withTimeout(5_000) { output.readFully(received) }
            kotlinx.coroutines.delay(200)
            val eventsOutput = eventWriter.toString()
            assertTrue(eventsOutput.contains("\"chunkId\":\"chunk-test-meta\""))
            assertTrue(eventsOutput.contains("\"type\":\"chunk_end\""))
            assertTrue(eventsOutput.contains("\"durationMs\":"))
            assertTrue(eventsOutput.contains("\"audioEndMs\":"))
        } finally {
            session.close("test_done")
            audioJob.cancelAndJoin()
            eventJob.cancelAndJoin()
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `session supports concurrent or reconnecting audio streams without error`() = kotlinx.coroutines.runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mp3Bytes = "concurrent-stream-data".toByteArray(StandardCharsets.UTF_8)
        server.createContext("/tts") { exchange ->
            exchange.responseHeaders.add("Content-Type", "audio/mpeg")
            exchange.sendResponseHeaders(200, mp3Bytes.size.toLong())
            exchange.responseBody.use { it.write(mp3Bytes) }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val output1 = ByteChannel(autoFlush = true)
        val output2 = ByteChannel(autoFlush = true)
        val session = TtsSession("session-multi", "owner-1", EdgeTtsService(HttpClient.newHttpClient()), scope) { }
        val audioJob1 = scope.launch { session.streamAudio(output1) }
        val audioJob2 = scope.launch { session.streamAudio(output2) }
        try {
            session.start()
            val request = TtsSessionChunkRequest(
                chunkId = "chunk-multi",
                text = "测试多流并发与断连",
                engine = "custom",
                customUrl = "http://127.0.0.1:${server.address.port}/tts",
            )
            assertTrue(session.append(request))
            val preamble1 = ByteArray(144)
            val preamble2 = ByteArray(144)
            withTimeout(5_000) { output1.readFully(preamble1) }
            withTimeout(5_000) { output2.readFully(preamble2) }
            val received1 = ByteArray(mp3Bytes.size)
            val received2 = ByteArray(mp3Bytes.size)
            withTimeout(5_000) { output1.readFully(received1) }
            withTimeout(5_000) { output2.readFully(received2) }
            assertArrayEquals(mp3Bytes, received1)
            assertArrayEquals(mp3Bytes, received2)
        } finally {
            session.close("test_done")
            audioJob1.cancelAndJoin()
            audioJob2.cancelAndJoin()
            scope.cancel()
            server.stop(0)
        }
    }
}
