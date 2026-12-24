package me.rerere.rikkahub.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PluginHttpStreamTest {

    private fun manifest(port: Int) = PluginManifest(
        id = "http_stream_test",
        permissions = listOf("http:http://127.0.0.1:$port"),
    )

    private fun spec(
        port: Int,
        path: String = "/stream",
        responseType: String = "text",
        followRedirects: Boolean = false,
        timeoutMs: Int = 5000,
    ) = PluginHttpRequestSpec(
        url = "http://127.0.0.1:$port$path".toHttpUrlOrNull()!!,
        method = "GET",
        headers = emptyMap(),
        bodyBytes = null,
        followRedirects = followRedirects,
        maxRedirects = 5,
        responseType = responseType,
        defaultContentType = "text/plain; charset=utf-8",
        timeoutMs = timeoutMs,
    )

    private fun readRequest(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
    }

    private suspend fun withServer(
        connections: Int,
        handler: (Socket, Int) -> Unit,
        block: suspend (Int) -> Unit,
    ) {
        val server = ServerSocket(0)
        val worker = thread(isDaemon = true, name = "http-stream-test-server") {
            try {
                repeat(connections) { index ->
                    val socket = server.accept()
                    socket.use {
                        runCatching { handler(it, index) }
                    }
                }
            } catch (_: Throwable) {
                // server closed by test
            }
        }
        try {
            block(server.localPort)
        } finally {
            runCatching { server.close() }
            worker.join(3000)
        }
    }

    private fun Socket.writeHead(status: String, headers: List<String> = emptyList()) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            headers.forEach { append(it).append("\r\n") }
            append("Connection: close\r\n\r\n")
        }
        getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    @Test
    fun `streams utf8 text split mid character and ends`() = runBlocking {
        val expected = "你好，流式 fetch！".repeat(12)
        val bytes = expected.toByteArray(Charsets.UTF_8)
        withServer(1, { socket, _ ->
            readRequest(socket)
            socket.writeHead("200 OK", listOf("Content-Type: text/plain; charset=utf-8"))
            val out = socket.getOutputStream()
            var offset = 0
            while (offset < bytes.size) {
                val n = minOf(5, bytes.size - offset)
                out.write(bytes, offset, n)
                out.flush()
                offset += n
                Thread.sleep(8)
            }
        }) { port ->
            val events = CopyOnWriteArrayList<PluginHttpStreamEvent>()
            streamPluginHttp(manifest(port), spec(port)) { events.add(it) }

            val open = events.first() as PluginHttpStreamEvent.Open
            assertEquals(200, open.status)
            assertEquals(0, open.redirects)
            val chunks = events.filterIsInstance<PluginHttpStreamEvent.Chunk>()
            assertTrue("expected multiple chunks, got ${chunks.size}", chunks.size > 1)
            assertEquals(expected, chunks.joinToString("") { it.data })
            assertTrue(events.last() is PluginHttpStreamEvent.End)
        }
    }

    @Test
    fun `streams binary base64 chunks that decode to original bytes`() = runBlocking {
        val raw = ByteArray(20_000) { (it % 256).toByte() }
        withServer(1, { socket, _ ->
            readRequest(socket)
            socket.writeHead("200 OK", listOf("Content-Type: application/octet-stream"))
            socket.getOutputStream().apply {
                write(raw)
                flush()
            }
        }) { port ->
            val events = CopyOnWriteArrayList<PluginHttpStreamEvent>()
            streamPluginHttp(manifest(port), spec(port, responseType = "base64")) { events.add(it) }

            val chunks = events.filterIsInstance<PluginHttpStreamEvent.Chunk>()
            assertTrue("expected multiple base64 chunks, got ${chunks.size}", chunks.size > 1)
            assertTrue(chunks.all { it.data.isNotEmpty() })
            val decoded = chunks.map { Base64.getDecoder().decode(it.data) }
                .reduce { acc, bytes -> acc + bytes }
            assertTrue(raw.contentEquals(decoded))
            assertTrue(events.last() is PluginHttpStreamEvent.End)
        }
    }

    @Test
    fun `follows redirect and reports final url and count`() = runBlocking {
        withServer(2, { socket, index ->
            readRequest(socket)
            if (index == 0) {
                socket.writeHead("302 Found", listOf("Location: /final"))
            } else {
                socket.writeHead("200 OK", listOf("Content-Type: text/plain; charset=utf-8"))
                socket.getOutputStream().apply {
                    write("redirected".toByteArray())
                    flush()
                }
            }
        }) { port ->
            val events = CopyOnWriteArrayList<PluginHttpStreamEvent>()
            streamPluginHttp(
                manifest(port),
                spec(port, path = "/start", followRedirects = true),
            ) { events.add(it) }

            val open = events.first() as PluginHttpStreamEvent.Open
            assertEquals(200, open.status)
            assertEquals(1, open.redirects)
            assertTrue(open.url.endsWith("/final"))
            val text = events.filterIsInstance<PluginHttpStreamEvent.Chunk>().joinToString("") { it.data }
            assertEquals("redirected", text)
            assertTrue(events.last() is PluginHttpStreamEvent.End)
        }
    }

    @Test
    fun `times out waiting for response headers`() = runBlocking {
        withServer(1, { socket, _ ->
            readRequest(socket)
            Thread.sleep(1500)
            runCatching { socket.writeHead("200 OK") }
        }) { port ->
            val error = runCatching {
                withTimeout(4000) {
                    streamPluginHttp(manifest(port), spec(port, timeoutMs = 1000)) {}
                }
            }.exceptionOrNull()
            assertTrue("expected timeout, got $error", error is TimeoutCancellationException)
        }
    }

    @Test
    fun `cancel stops an infinite stream without end event`() = runBlocking {
        withServer(1, { socket, _ ->
            readRequest(socket)
            socket.writeHead("200 OK", listOf("Content-Type: text/plain; charset=utf-8"))
            val out = socket.getOutputStream()
            repeat(200) { i ->
                out.write("tick:$i\n".toByteArray())
                out.flush()
                Thread.sleep(40)
            }
        }) { port ->
            val opened = CountDownLatch(1)
            val firstChunk = CountDownLatch(1)
            val ended = AtomicInteger(0)
            val job = launch(Dispatchers.Default) {
                streamPluginHttp(manifest(port), spec(port)) { event ->
                    when (event) {
                        is PluginHttpStreamEvent.Open -> opened.countDown()
                        is PluginHttpStreamEvent.Chunk -> firstChunk.countDown()
                        PluginHttpStreamEvent.End -> ended.incrementAndGet()
                    }
                }
            }
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            assertTrue(firstChunk.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertFalse(ended.get() > 0)
        }
    }
}
