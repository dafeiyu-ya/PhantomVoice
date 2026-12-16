package com.phantomvoice.app.mcp

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 极轻量本机回环 HTTP/1.1 服务端（严格仅绑定 `127.0.0.1`，零第三方依赖）：
 * - 专供 [McpProtocolRouter] 提供本地 Streamable HTTP MCP 接入；
 * - 请求体上限 512 KB，连接读超时 15 秒，安全且极低内存占用。
 */
class LocalMcpHttpServer(
    private val port: Int,
    private val router: McpProtocolRouter,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLimiter = Semaphore(permits = MAX_CONCURRENT_CONNECTIONS)
    private val queuedConnections = AtomicInteger(0)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile
    private var closed = false
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptJob: Job? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun start() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(loopback, port), 16)
        } catch (t: Throwable) {
            runCatching { ss.close() }
            throw t
        }
        serverSocket = ss
        acceptJob = scope.launch {
            while (isActive && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (t: Throwable) {
                    if (!ss.isClosed) {
                        Log.w(TAG, "accept error: ${t.message}")
                    }
                    break
                }
                if (queuedConnections.incrementAndGet() > MAX_QUEUED_CONNECTIONS) {
                    queuedConnections.decrementAndGet()
                    runCatching {
                        client.use { s ->
                            s.soTimeout = 1000
                            writeHttpResponse(
                                s.getOutputStream(),
                                McpHttpResponse(
                                    statusCode = 503,
                                    statusText = "Service Unavailable",
                                    headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                                    body = """{"jsonrpc":"2.0","id":null,"error":{"code":-32005,"message":"Server busy: too many queued connections"}}""",
                                ),
                            )
                        }
                    }
                    continue
                }
                activeSockets.add(client)
                if (closed) {
                    activeSockets.remove(client)
                    runCatching { client.close() }
                    queuedConnections.decrementAndGet()
                    break
                }
                launch {
                    try {
                        connectionLimiter.withPermit {
                            handleConnection(client)
                        }
                    } finally {
                        activeSockets.remove(client)
                        runCatching { client.close() }
                        queuedConnections.decrementAndGet()
                    }
                }
            }
        }
    }

    private suspend fun handleConnection(socket: Socket) {
        socket.use { s ->
            s.soTimeout = SOCKET_READ_TIMEOUT_MS
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()
            val req = try {
                readHttpRequest(input)
            } catch (_: SocketTimeoutException) {
                return
            } catch (_: BadRequestException) {
                runCatching {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            statusCode = 400,
                            statusText = "Bad Request",
                            headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                            body = """{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"Malformed HTTP request"}}""",
                        ),
                    )
                }
                return
            } catch (_: PayloadTooLargeException) {
                runCatching {
                    writeHttpResponse(
                        output,
                        McpHttpResponse(
                            statusCode = 413,
                            statusText = "Payload Too Large",
                            headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                            body = """{"jsonrpc":"2.0","id":null,"error":{"code":-32000,"message":"Payload too large"}}""",
                        ),
                    )
                }
                return
            } catch (_: Throwable) {
                return
            } ?: return

            val response = try {
                router.handle(req)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                McpHttpResponse(
                    statusCode = 500,
                    statusText = "Internal Server Error",
                    headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                    body = """{"jsonrpc":"2.0","id":null,"error":{"code":-32603,"message":"Internal error"}}""",
                )
            }
            runCatching { writeHttpResponse(output, response) }
        }
    }

    private fun readHttpRequest(input: BufferedInputStream): McpHttpRequest? {
        val requestLine = readAsciiLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].trim()
        val path = parts[1].trim()

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            // 未收到头尾空行即遇连接 EOF 说明客户端半途断开，直接中止而不按完整请求路由执行
            val line = readAsciiLine(input) ?: return null
            if (line.isEmpty()) break
            headerCount++
            if (headerCount > MAX_HEADERS) throw PayloadTooLargeException("Too many headers")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        val transferEncoding = headers.entries.firstOrNull {
            it.key.equals("transfer-encoding", ignoreCase = true)
        }?.value.orEmpty()

        val bodyBytes = if (transferEncoding.contains("chunked", ignoreCase = true)) {
            readChunkedBody(input)
        } else {
            val contentLengthHeader = headers.entries.firstOrNull {
                it.key.equals("content-length", ignoreCase = true)
            }?.value?.trim()
            val contentLength = if (contentLengthHeader == null) {
                0
            } else {
                val parsed = contentLengthHeader.toLongOrNull()
                    ?: throw BadRequestException("Invalid Content-Length: $contentLengthHeader")
                if (parsed < 0L) {
                    throw BadRequestException("Negative Content-Length: $parsed")
                }
                if (parsed > MAX_BODY_BYTES.toLong()) {
                    throw PayloadTooLargeException("Request body exceeds $MAX_BODY_BYTES bytes")
                }
                parsed.toInt()
            }
            readExactBytes(input, contentLength)
        }

        return McpHttpRequest(
            method = method,
            path = path,
            headers = headers,
            body = bodyBytes.toString(Charsets.UTF_8),
        )
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (gotAny) out.toString(Charsets.ISO_8859_1) else null
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= MAX_LINE_BYTES) throw PayloadTooLargeException("Header line too long")
                out.write(b)
            }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n <= 0) {
                throw java.io.EOFException("Truncated HTTP body: expected $length bytes, got $offset")
            }
            offset += n
        }
        return buf
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val rawLine = readAsciiLine(input)
                ?: throw BadRequestException("Unexpected EOF in chunked body")
            val sizeLine = rawLine.substringBefore(';').trim()
            if (sizeLine.isEmpty()) {
                throw BadRequestException("Empty chunk size line")
            }
            val chunkSizeLong = sizeLine.toLongOrNull(16)
                ?: throw BadRequestException("Invalid chunk size: $sizeLine")
            if (chunkSizeLong < 0L) {
                throw PayloadTooLargeException("Negative chunk size")
            }
            if (chunkSizeLong == 0L) {
                // 跳过可能的 trailer 空行（限制行数防止恶意无限 trailer 攻击）
                var trailerLines = 0
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                    trailerLines++
                    if (trailerLines > MAX_HEADERS) {
                        throw PayloadTooLargeException("Too many chunk trailers")
                    }
                }
                break
            }
            val remaining = (MAX_BODY_BYTES - out.size()).toLong()
            if (chunkSizeLong > remaining) {
                throw PayloadTooLargeException("Chunked body exceeds $MAX_BODY_BYTES bytes")
            }
            val chunk = readExactBytes(input, chunkSizeLong.toInt())
            out.write(chunk)
            val crlf = readAsciiLine(input)
            if (crlf == null || crlf.isNotEmpty()) {
                throw BadRequestException("Malformed chunk terminator")
            }
        }
        return out.toByteArray()
    }

    private fun writeHttpResponse(output: OutputStream, response: McpHttpResponse) {
        val bodyBytes = response.body.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(response.statusCode).append(' ').append(response.statusText).append("\r\n")
        for ((k, v) in response.headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (bodyBytes.isNotEmpty()) {
            output.write(bodyBytes)
        }
        output.flush()
    }

    override fun close() {
        closed = true
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        // 主动关闭阻塞在 input.read() 或排队等待信号量的全部活跃客户端 socket，确保零挂起立即停服
        activeSockets.forEach { socket ->
            runCatching { socket.close() }
        }
        activeSockets.clear()
        scope.cancel()
    }

    private class BadRequestException(message: String) : Exception(message)

    private class PayloadTooLargeException(message: String) : Exception(message)

    companion object {
        private const val TAG = "PhantomVoice.McpHttp"
        private const val SOCKET_READ_TIMEOUT_MS = 15_000
        private const val MAX_CONCURRENT_CONNECTIONS = 16
        private const val MAX_QUEUED_CONNECTIONS = 32
        private const val MAX_BODY_BYTES = 512 * 1024
        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_HEADERS = 64
    }
}
