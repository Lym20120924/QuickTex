package com.quicktex.app.server

import android.content.Context
import android.util.Log
import com.quicktex.core.server.LatexHttpServer
import com.quicktex.core.server.LatexRenderEngine
import com.quicktex.core.server.ProcessLatexEngine
import java.io.File

/**
 * 本地 LaTeX 渲染服务器的单例管理器。
 *
 * 应用启动时调用 [start]：
 *  1. 后台线程部署 TeX 资源（首次）
 *  2. 启动本地 HTTP 服务器（127.0.0.1:18080+）
 *
 * App 内其它地方可用 [isRunning] / [port] / [baseUrl] 访问。
 */
object LatexServerManager {

    private const val TAG = "LatexServer"

    @Volatile private var server: LatexHttpServer? = null
    @Volatile private var engine: LatexRenderEngine? = null
    @Volatile private var preparing = false
    @Volatile private var ready = false
    @Volatile private var lastError: String? = null

    val isRunning: Boolean get() = server?.isRunning == true && ready
    val port: Int get() = server?.port ?: -1
    val baseUrl: String get() = if (port > 0) "http://127.0.0.1:$port" else ""
    val error: String? get() = lastError
    val engineAvailable: Boolean get() = engine?.available == true

    /**
     * 启动（幂等）。在后台线程做部署 + 启动服务器。
     */
    fun start(ctx: Context) {
        if (server?.isRunning == true || preparing) return
        preparing = true
        lastError = null
        Thread({
            try {
                val app = ctx.applicationContext
                // 1) 部署 TeX 资源
                if (!TexDeployer.isDeployed(app)) {
                    Log.i(TAG, "首次启动：部署 TeX 资源 …")
                    val ok = TexDeployer.deploy(app)
                    if (!ok) {
                        lastError = "TeX 资源部署失败"
                        Log.e(TAG, lastError!!)
                    }
                }
                val dir = TexDeployer.texDir(app)
                val libDir = TexDeployer.nativeLibDir(app)
                // 2) 创建引擎（二进制来自 nativeLibraryDir）
                val eng = ProcessLatexEngine(
                    workDir = File(app.cacheDir, "texwork").apply { mkdirs() },
                    pdfLatex = File(libDir, "libpdflatex.so").absolutePath,
                    dvisvgm = File(libDir, "libdvisvgm2.so").absolutePath,
                    extraEnv = mapOf(
                        "LD_LIBRARY_PATH" to libDir,
                        "TEXMFROOT" to dir.absolutePath,
                        "TEXMFDIST" to File(dir, "texmf-dist").absolutePath,
                        "TEXMF" to File(dir, "texmf-dist").absolutePath,
                        "TEXMFCNF" to File(dir, "texmf-dist/web2c").absolutePath,
                        "TEXINPUTS" to File(dir, "texmf-dist/tex").absolutePath + "//:",
                        "TEXFORMATS" to (dir.absolutePath)
                    )
                )
                engine = eng
                // 3) 起服务器
                val srv = LatexHttpServer(eng)
                if (srv.start()) {
                    server = srv
                    ready = true
                    Log.i(TAG, "✅ 本地渲染服务器已启动: ${baseUrl}")
                } else {
                    lastError = "服务器启动失败：${srv.lastErr}"
                    Log.e(TAG, lastError!!)
                }
            } catch (e: Exception) {
                lastError = e.message ?: "未知错误"
                Log.e(TAG, "启动失败", e)
            } finally {
                preparing = false
            }
        }, "latex-server-start").start()
    }

    fun stop() {
        server?.stop()
        server = null
        ready = false
    }
}
