package com.quicktex.app.server

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * TeX 引擎部署器（首次启动时把 assets/tex 解压到应用私有目录）。
 *
 * 目录结构：
 * ```
 * filesDir/tex/
 *   ├── bin/pdftex, dvisvgm
 *   ├── lib 下的 .so 文件（LD_LIBRARY_PATH）
 *   ├── texmf-dist/       （texmf 树）
 *   └── pdflatex.fmt      （首次使用时生成）
 * ```
 */
object TexDeployer {

    private const val TAG = "TexDeployer"
    private const val VERSION_MARKER = "tex_deploy_version"
    /** 当 assets/tex 内容升级时 +1，触发重新解压 */
    private const val ASSET_VERSION = "1"

    /** 部署目录（每次调用都返回同一个） */
    fun texDir(ctx: Context): File = File(ctx.filesDir, "tex")

    /** 原生库目录（pdftex / dvisvgm 以 lib*.so 形式放在这里，Android 10+ 才能执行） */
    fun nativeLibDir(ctx: Context): String = ctx.applicationInfo.nativeLibraryDir

    /** 是否已部署 */
    fun isDeployed(ctx: Context): Boolean {
        val dir = texDir(ctx)
        val pref = ctx.getSharedPreferences("tex_deploy", Context.MODE_PRIVATE)
        return pref.getString(VERSION_MARKER, null) == ASSET_VERSION &&
            File(dir, "texmf-dist").exists()
    }

    /**
     * 部署（阻塞，应在后台线程调用）。
     * @param onProgress 进度回调（0..1）
     * @return 是否成功
     */
    fun deploy(ctx: Context, onProgress: ((Float) -> Unit)? = null): Boolean {
        if (isDeployed(ctx)) return true
        val dir = texDir(ctx)
        try {
            dir.mkdirs()
            Log.i(TAG, "开始部署 TeX 资源到 ${dir.absolutePath}")

            // 1) 解压 assets/tex/** 到 dir
            val total = countAssets(ctx, "tex")
            var done = 0
            copyAssets(ctx, "tex", dir) {
                done++
                onProgress?.invoke(if (total > 0) done.toFloat() / total else 0f)
            }

            // 3) 把 texmf.cnf 里的 @TEXMFROOT@ 替换成实际路径
            val cnf = File(dir, "texmf-dist/web2c/texmf.cnf")
            if (cnf.exists()) {
                val txt = cnf.readText(Charsets.UTF_8).replace("@TEXMFROOT@", dir.absolutePath)
                cnf.writeText(txt, Charsets.UTF_8)
            }

            // 4) 生成 pdflatex.fmt（若未生成过）
            if (!File(dir, "pdflatex.fmt").exists()) {
                Log.i(TAG, "生成 pdflatex.fmt …")
                if (!makeFormat(ctx)) {
                    Log.e(TAG, "生成 pdflatex.fmt 失败")
                    return false
                }
            }

            ctx.getSharedPreferences("tex_deploy", Context.MODE_PRIVATE)
                .edit().putString(VERSION_MARKER, ASSET_VERSION).apply()
            Log.i(TAG, "TeX 部署完成 ✅")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "TeX 部署失败", e)
            return false
        }
    }

    private fun copyAssets(ctx: Context, assetPath: String, target: File, onFile: () -> Unit) {
        val list = ctx.assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            // 是文件
            val out = File(target, File(assetPath).name)
            out.parentFile?.mkdirs()
            ctx.assets.open(assetPath).use { ins ->
                FileOutputStream(out).use { outs -> ins.copyTo(outs) }
            }
            onFile()
            return
        }
        for (name in list) {
            val child = "$assetPath/$name"
            val sub = ctx.assets.list(child)
            if (sub.isNullOrEmpty()) {
                val out = File(target, name)
                out.parentFile?.mkdirs()
                ctx.assets.open(child).use { ins ->
                    FileOutputStream(out).use { outs -> ins.copyTo(outs) }
                }
                onFile()
            } else {
                val subDir = File(target, name)
                subDir.mkdirs()
                copyAssets(ctx, child, subDir, onFile)
            }
        }
    }

    private fun countAssets(ctx: Context, assetPath: String): Int {
        var n = 0
        val list = ctx.assets.list(assetPath) ?: return 0
        for (name in list) {
            val child = "$assetPath/$name"
            val sub = ctx.assets.list(child)
            if (sub.isNullOrEmpty()) n++ else n += countAssets(ctx, child)
        }
        return n
    }

    /** 生成 pdflatex.fmt（<2 秒，用已解压的 pdftex） */
    private fun makeFormat(ctx: Context): Boolean {
        val dir = texDir(ctx)
        return try {
            val env = mapOf(
                "LD_LIBRARY_PATH" to nativeLibDir(ctx),
                "TEXMFCNF" to File(dir, "texmf-dist/web2c").absolutePath,
                "TEXMFROOT" to dir.absolutePath,
                "TEXMFDIST" to File(dir, "texmf-dist").absolutePath,
                "TEXMF" to File(dir, "texmf-dist").absolutePath,
                "TEXINPUTS" to File(dir, "texmf-dist/tex").absolutePath + "//:"
            )
            val pb = ProcessBuilder(
                File(nativeLibDir(ctx), "libpdflatex.so").absolutePath,
                "-ini", "-etex",
                "-jobname=pdflatex", "-progname=pdflatex",
                "-interaction=nonstopmode",
                "\\input latex.ltx"
            )
            pb.directory(dir)
            pb.environment().putAll(env)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
            val done = p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) { p.destroyForcibly(); return false }
            val fmtFile = File(dir, "pdflatex.fmt")
            val ok = p.exitValue() == 0 && fmtFile.exists()
            if (!ok) {
                Log.e(TAG, "pdftex 输出(exit=${p.exitValue()}): ${out.takeLast(400)}")
                Log.e(TAG, "dir 内容: " + dir.listFiles()?.joinToString { "${it.name}(${it.length()})" })
            }
            ok
        } catch (e: Exception) {
            Log.e(TAG, "makeFormat 失败", e)
            false
        }
    }
}
