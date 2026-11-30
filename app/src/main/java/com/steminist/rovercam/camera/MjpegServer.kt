package com.steminist.rovercam.camera

import android.content.Context
import android.util.Log
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Server HTTP sederhana untuk mode LOKAL (WiFi sama / hotspot HP / tethering):
 *   /            web viewer (dari folder /web)
 *   /stream      MJPEG multipart, bisa dibuka langsung di browser atau VLC
 *   /snapshot.jpg  satu foto
 *   /status      JSON status rover
 *   /config.js   config web viewer (dibuat dari pengaturan HP)
 */
class MjpegServer(
    private val ctx: Context,
    val port: Int,
    private val hub: FrameHub,
    private val configJs: () -> String,
    private val statusJson: () -> String
) {
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private val sockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    @Volatile var lastError: String? = null; private set

    val viewers: Int get() = hub.hi.clients.get()

    fun start() {
        running = true
        thread(name = "mjpeg-accept", isDaemon = true) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                server = ss
                lastError = null
                while (running) {
                    val s = ss.accept()
                    sockets.add(s)
                    thread(isDaemon = true) { handle(s) }
                }
            } catch (e: IOException) {
                if (running) { lastError = e.message; Log.w(TAG, "server", e) }
            }
        }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: IOException) {}
        sockets.forEach { try { it.close() } catch (_: IOException) {} }
        sockets.clear()
    }

    private fun handle(s: Socket) {
        try {
            s.use {
                s.tcpNoDelay = true
                s.soTimeout = 8000
                val input = s.getInputStream()
                val req = readLine(input) ?: return
                while (true) { val l = readLine(input) ?: break; if (l.isEmpty()) break }
                val path = req.split(" ").getOrNull(1)?.substringBefore("?") ?: "/"
                val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                when (path) {
                    "/", "/index.html" -> asset(out, "index.html", "text/html; charset=utf-8")
                    "/app.js" -> asset(out, "app.js", "application/javascript; charset=utf-8")
                    "/style.css" -> asset(out, "style.css", "text/css; charset=utf-8")
                    "/config.js" -> respond(out, 200, "application/javascript; charset=utf-8", configJs().toByteArray())
                    "/status" -> respond(out, 200, "application/json", statusJson().toByteArray())
                    "/snapshot.jpg" -> snapshot(out)
                    "/stream" -> stream(s, out)
                    else -> respond(out, 404, "text/plain", "not found".toByteArray())
                }
            }
        } catch (_: IOException) {
        } finally { sockets.remove(s) }
    }

    private fun stream(s: Socket, out: OutputStream) {
        hub.hi.clients.incrementAndGet()
        try {
            out.write(("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\nPragma: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
            out.flush()
            s.soTimeout = 0
            var last = hub.hi.currentSeq()
            while (running && !s.isClosed) {
                val f = hub.hi.await(last, 2000) ?: continue
                last = f.first
                val jpg = f.second
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray())
                out.write(jpg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally { hub.hi.clients.decrementAndGet() }
    }

    private fun snapshot(out: OutputStream) {
        hub.hi.clients.incrementAndGet()
        try {
            val f = hub.hi.await(hub.hi.currentSeq(), 2000)?.second ?: hub.hi.latest()
            if (f == null) respond(out, 503, "text/plain", "kamera belum siap".toByteArray())
            else respond(out, 200, "image/jpeg", f)
        } finally { hub.hi.clients.decrementAndGet() }
    }

    private fun asset(out: OutputStream, name: String, type: String) {
        val b = try { ctx.assets.open(name).use { it.readBytes() } } catch (e: IOException) { null }
        if (b == null) respond(out, 404, "text/plain", "asset $name tidak ada".toByteArray())
        else respond(out, 200, type, b)
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val status = when (code) { 200 -> "OK"; 404 -> "Not Found"; else -> "Service Unavailable" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) throw IOException("baris terlalu panjang")
        }
        return sb.toString()
    }

    companion object { private const val TAG = "MjpegServer" }
}
