package br.geracaoai.baixartg.testhttp

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Servidor HTTP mínimo para testes (os testes unitários do Android não enxergam com.sun.net.httpserver).
 * Mesma forma de uso do HttpServer do JDK: create / createContext / start / stop. Uma requisição por conexão.
 */
class Headers {
    private val m = LinkedHashMap<String, MutableList<String>>()
    fun add(k: String, v: String) { m.getOrPut(k.lowercase()) { ArrayList() } += v }
    fun getFirst(k: String): String? = m[k.lowercase()]?.firstOrNull()
    internal fun all() = m
}

class HttpExchange internal constructor(private val s: Socket, val requestMethod: String, val requestURI: URI, val requestHeaders: Headers) {
    val responseHeaders = Headers()
    private val out = s.getOutputStream()
    val responseBody: OutputStream get() = out
    fun sendResponseHeaders(code: Int, len: Long) {
        val sb = StringBuilder("HTTP/1.1 $code X\r\n")
        responseHeaders.all().forEach { (k, vs) -> vs.forEach { sb.append(k).append(": ").append(it).append("\r\n") } }
        sb.append("Content-Length: ").append(if (len < 0) 0 else len).append("\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray()); out.flush()
    }
    fun close() { try { out.flush() } catch (_: Exception) {}; try { s.close() } catch (_: Exception) {} }
}

class HttpServer private constructor(private val ss: ServerSocket) {
    var executor: ExecutorService = Executors.newFixedThreadPool(16)
    val address: InetSocketAddress get() = InetSocketAddress(ss.inetAddress, ss.localPort)
    private var handler: ((HttpExchange) -> Unit)? = null
    @Volatile private var running = false

    fun createContext(path: String, h: (HttpExchange) -> Unit) { handler = h }

    fun start() {
        running = true
        Thread {
            while (running) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                executor.execute { serve(s) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(s: Socket) {
        try {
            val ins = BufferedInputStream(s.getInputStream())
            fun line(): String? {
                val b = StringBuilder()
                while (true) { val c = ins.read(); if (c < 0) return if (b.isEmpty()) null else b.toString(); if (c == '\n'.code) break; if (c != '\r'.code) b.append(c.toChar()) }
                return b.toString()
            }
            val req = line() ?: run { s.close(); return }
            val parts = req.split(" ")
            val hs = Headers()
            while (true) { val l = line() ?: break; if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) hs.add(l.substring(0, i).trim(), l.substring(i + 1).trim()) }
            val ex = HttpExchange(s, parts.getOrElse(0) { "GET" }, URI(parts.getOrElse(1) { "/" }), hs)
            handler?.invoke(ex)
        } catch (_: Exception) {
        } finally { try { s.close() } catch (_: Exception) {} }
    }

    fun stop(delay: Int) { running = false; try { ss.close() } catch (_: Exception) {}; executor.shutdownNow() }

    companion object {
        fun create(addr: InetSocketAddress, backlog: Int) = HttpServer(ServerSocket(addr.port, backlog, addr.address))
    }
}
