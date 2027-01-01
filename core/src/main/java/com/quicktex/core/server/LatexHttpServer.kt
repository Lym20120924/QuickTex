package com.quicktex.core.server

import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地 LaTeX 渲染服务器（纯 Kotlin，无第三方依赖）。
 *
 * 监听 127.0.0.1:port，提供 REST 接口：
 *
 *  - `GET  /`                     → 说明页（HTML）
 *  - `GET  /health`               → `{"ok":true,"engine":"..."}`
 *  - `POST /render`               → body = LaTeX 源码；返回 SVG（Content-Type: image/svg+xml）
 *       可选 query：`?inline=1`（行内公式）、`?format=png`（返回 PNG）
 *  - `POST /render.svg`           → 同上，强制 SVG
 *  - `POST /render.png`           → 同上，强制 PNG
 *  - `GET  /status`               → 引擎状态 JSON
 *
 * 只绑定 127.0.0.1（本机回环），不对外暴露。
 */
class LatexHttpServer(
    private val engine: LatexRenderEngine,
    private val portRange: IntRange = 18080..18099
) {

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private var pool: ExecutorService? = null

    /** 实际监听的端口（start 之后有效） */
    var port: Int = -1
        private set

    /** 最后一次启动错误（诊断用） */
    var lastErr: String = ""
        private set

    val isRunning: Boolean get() = running.get()

    /**
     * 在 portRange 里找一个空闲端口启动。
     * @return 是否启动成功
     */
    fun start(): Boolean {
        if (running.get()) return true
        val ss = try {
            findFree()
        } catch (e: IOException) {
            return false
        } ?: return false
        serverSocket = ss
        port = ss.localPort
        running.set(true)
        pool = Executors.newFixedThreadPool(4)
        Thread({
            acceptLoop(ss)
        }, "latex-http-accept").apply { isDaemon = true }.start()
        return true
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (e: IOException) { /* ignore */ }
        serverSocket = null
        pool?.shutdownNow()
        pool = null
        port = -1
    }

    private fun findFree(): ServerSocket? {
        for (p in portRange) {
            try {
                val s = ServerSocket(p, 8, InetAddress.getByName("127.0.0.1"))
                return s
            } catch (e: Exception) {
                lastErr = "${p}: $e"
                // 端口被占用 → 试下一个（含 SecurityException）
            }
        }
        return null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val sock = try {
                ss.accept()
            } catch (e: IOException) {
                break
            }
            pool?.submit { handle(sock) }
        }
    }

    // ---------- 请求处理 ----------

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 15000
            val input = sock.getInputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                respondError(sock, 400, "Bad request")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))

            // 读 headers（找 Content-Length）
            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                }
            }

            val body: ByteArray = if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var off = 0
                while (off < contentLength) {
                    val n = input.read(buf, off, contentLength - off)
                    if (n < 0) break
                    off += n
                }
                buf
            } else ByteArray(0)

            when {
                method == "GET" && path == "/" -> respondHtml(sock, INDEX_HTML)
                method == "GET" && path == "/health" -> respondJson(sock, 200,
                    """{"ok":true,"engine":"${engine.javaClass.simpleName}","available":${engine.available}}""")
                method == "GET" && path == "/status" -> respondJson(sock, 200,
                    """{"running":true,"port":$port,"available":${engine.available},"lastOutput":"${
                        (engine as? ProcessLatexEngine)?.lastOutput?.replace("\"","'")?.replace("\n"," ") ?: ""
                    }","failStage":"${(engine as? ProcessLatexEngine)?.failStage ?: ""}"}""")
                method == "POST" && path.startsWith("/render") -> {
                    val wantPng = path.endsWith(".png") || query["format"] == "png"
                    val inline = query["inline"] == "1" || query["inline"] == "true"
                    val latex = String(body, Charsets.UTF_8).trim()
                    if (latex.isEmpty()) {
                        respondError(sock, 400, "empty latex body")
                    } else if (!engine.available) {
                        respondError(sock, 503, "engine not available")
                    } else if (wantPng) {
                        val png = engine.renderPng(latex, inline)
                        if (png == null) respondError(sock, 500, "render failed")
                        else respondBytes(sock, 200, "image/png", png)
                    } else {
                        val svg = engine.renderSvg(latex, inline)
                        if (svg == null) respondError(sock, 500, "render failed")
                        else respondBytes(sock, 200, "image/svg+xml; charset=utf-8", svg.toByteArray(Charsets.UTF_8))
                    }
                }
                else -> respondError(sock, 404, "not found: $path")
            }
        } catch (e: Exception) {
            try { respondError(sock, 500, e.message ?: "internal error") } catch (_: Exception) {}
        } finally {
            try { sock.close() } catch (_: IOException) {}
        }
    }

    // ---------- 工具 ----------

    private fun readLine(input: java.io.InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code) sb.append(b.toChar())
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        return q.split('&').mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i < 0) kv to "" else kv.substring(0, i) to kv.substring(i + 1)
        }.toMap()
    }

    private fun respondBytes(sock: Socket, code: Int, contentType: String, data: ByteArray) {
        val out = BufferedOutputStream(sock.getOutputStream())
        val head = "HTTP/1.1 $code ${statusText(code)}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${data.size}\r\n" +
            "Connection: close\r\n" +
            "Access-Control-Allow-Origin: *\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(data)
        out.flush()
    }

    private fun respondHtml(sock: Socket, html: String) =
        respondBytes(sock, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))

    private fun respondJson(sock: Socket, code: Int, json: String) =
        respondBytes(sock, code, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))

    private fun respondError(sock: Socket, code: Int, msg: String) =
        respondJson(sock, code, """{"ok":false,"error":"${msg.replace("\"", "'")}"}""")

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found";
        405 -> "Method Not Allowed"; 500 -> "Internal Server Error";
        503 -> "Service Unavailable"; else -> "OK"
    }

    companion object {
        private val INDEX_HTML = """
<!doctype html>
<html><head><meta charset="utf-8"><title>QuickTex LaTeX Server</title>
<style>body{font-family:system-ui,sans-serif;max-width:760px;margin:32px auto;padding:0 16px;line-height:1.6}
code{background:#f2f2f2;padding:2px 6px;border-radius:4px}
pre{background:#f6f6f6;padding:12px;border-radius:8px;overflow:auto}</style></head>
<body>
<h1>QuickTex LaTeX 渲染服务器</h1>
<p>本地渲染服务已启动。接口：</p>
<ul>
<li><code>GET /health</code> → 引擎状态</li>
<li><code>POST /render</code> → SVGs（body = LaTeX 源码）</li>
<li><code>POST /render.png?inline=1</code> → PNG</li>
<li><code>POST /render.svg</code> → 强制 SVG</li>
</ul>
<pre>curl -X POST --data '\frac{a}{b}' http://127.0.0.1:PORT/render -o out.svg</pre>
<p>仅监听 127.0.0.1（本机回环），不对外暴露。</p>
</body></html>
""".trimIndent()
    }
}
