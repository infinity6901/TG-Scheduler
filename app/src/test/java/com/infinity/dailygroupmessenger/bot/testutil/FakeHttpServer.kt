package com.infinity.dailygroupmessenger.bot.testutil

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Minimal loopback HTTP/1.1 server for unit tests. Built on plain `java.net` because the Android
 * unit-test classpath does not expose `com.sun.net.httpserver`.
 *
 * [handler] receives the 1-based request number and the last path segment (the Bot API method) and
 * returns the status code and JSON body to send.
 */
class FakeHttpServer(private val handler: (hit: Int, method: String) -> Pair<Int, String>) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val counter = AtomicInteger()

    /** Bot API method names (last path segment) of every request received, in order. */
    val methods = ConcurrentLinkedQueue<String>()

    val port: Int get() = server.localPort
    val hitCount: Int get() = counter.get()

    init {
        thread(isDaemon = true, name = "fake-http-accept") {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    thread(isDaemon = true, name = "fake-http-conn") { serve(socket) }
                } catch (_: IOException) {
                    break
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.use {
            try {
                val input = BufferedInputStream(it.getInputStream())
                val requestLine = readLine(input) ?: return
                var contentLength = 0
                while (true) {
                    val line = readLine(input) ?: return
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                repeat(contentLength) { if (input.read() < 0) return }

                val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
                val method = path.substringAfterLast('/')
                methods.add(method)
                val (code, body) = handler(counter.incrementAndGet(), method)
                val bytes = body.toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 $code ${reason(code)}\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                it.getOutputStream().apply {
                    write(head.toByteArray(Charsets.ISO_8859_1))
                    write(bytes)
                    flush()
                }
            } catch (_: IOException) {
                // client went away
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"
        401 -> "Unauthorized"
        409 -> "Conflict"
        429 -> "Too Many Requests"
        else -> "Status"
    }

    override fun close() {
        runCatching { server.close() }
    }
}
