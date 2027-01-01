package com.quicktex.core.server

import java.io.File

/**
 * 通过**外部进程**调用 TeX 的 Latex 渲染引擎（Android 端 TeXLive 实现）。
 *
 * 流程：LaTeX 源码 → 临时 .tex → pdflatex → PDF → dvisvgm → SVG
 * （可选：pdf2png / pdftoppm 转 PNG）
 *
 * 需要设备上能执行 `pdflatex` 和 `dvisvgm`（例如通过 Termux / 打包进 app 的
 * 原生二进制）。找不到二进制时 [available] 为 false，服务器返回 503。
 */
class ProcessLatexEngine(
    private val workDir: File,
    private val pdfLatex: String = "pdflatex",
    private val dvisvgm: String = "dvisvgm",
    private val pdfToPng: String? = null,
    private val timeoutMs: Long = 20000,
    /** 子进程环境变量（LD_LIBRARY_PATH / TEXMF* 等） */
    private val extraEnv: Map<String, String> = emptyMap()
) : LatexRenderEngine {

    override val available: Boolean
        get() = canExec(pdfLatex) && canExec(dvisvgm)

    private fun newPB(cmd: List<String>, dir: File): ProcessBuilder {
        val pb = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true)
        if (extraEnv.isNotEmpty()) pb.environment().putAll(extraEnv)
        return pb
    }

    private fun canExec(cmd: String): Boolean = try {
        val p = newPB(listOf(cmd, "--version"), workDir).start()
        p.inputStream.readBytes()
        p.waitFor() == 0
    } catch (e: Exception) {
        false
    }

    override fun renderSvg(latex: String, inline: Boolean): String? {
        val dir = File(workDir, "tex_${System.nanoTime()}")
        if (!dir.mkdirs()) return null
        try {
            val tex = buildTex(latex, inline)
            val texFile = File(dir, "input.tex")
            texFile.writeText(tex, Charsets.UTF_8)

            if (!run(listOf(pdfLatex, "-interaction=nonstopmode",
                    "-fmt=pdflatex.fmt", "-progname=pdflatex",
                    "-output-directory=${dir.absolutePath}", texFile.absolutePath), dir)) { failStage = "pdflatex"; return null }

            // pdftex 产 dvi / pdf 兼容；优先 dvi（dvisvgm 原生支持）
            val dvi = File(dir, "input.dvi")
            val pdf = File(dir, "input.pdf")
            val src = when { dvi.exists() -> dvi; pdf.exists() -> pdf; else -> { failStage = "pdf-missing"; return null } }

            val svgArgs = ArrayList<String>()
            svgArgs.add(dvisvgm)
            if (src.name.endsWith(".pdf")) svgArgs.add("--pdf")
            svgArgs.addAll(listOf("--no-fonts", "--exact",
                    "-o", File(dir, "out.svg").absolutePath, src.absolutePath))
            val dvisvgmOk = run(svgArgs, dir)
            if (!dvisvgmOk) { failStage = "dvisvgm"; return null }

            val svg = File(dir, "out.svg")
            if (!svg.exists()) { failStage = "svg-missing"; return null }
            return svg.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        } finally {
            dir.deleteRecursively()
        }
    }

    override fun renderPng(latex: String, inline: Boolean): ByteArray? {
        // 有 pdf2png 工具就转换；否则用 SVG（多数 UI 能显示）
        val svg = renderSvg(latex, inline) ?: return null
        if (pdfToPng == null) return null
        return try {
            val dir = File(workDir, "png_${System.nanoTime()}")
            if (!dir.mkdirs()) return null
            try {
                val texFile = File(dir, "input.tex")
                texFile.writeText(buildTex(latex, inline), Charsets.UTF_8)
                if (!run(listOf(pdfLatex, "-interaction=nonstopmode",
                        "-output-directory=${dir.absolutePath}", texFile.absolutePath), dir)) return null
                val pdf = File(dir, "input.pdf")
                if (!run(listOf(pdfToPng, "-png", "-r", "300",
                        pdf.absolutePath, File(dir, "out").absolutePath), dir)) return null
                val png = File(dir, "out-1.png").takeIf { it.exists() } ?: File(dir, "out.png")
                if (png.exists()) png.readBytes() else null
            } finally {
                dir.deleteRecursively()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 组装完整的 .tex 源：独立页、白底、无页码 */
    private fun buildTex(latex: String, inline: Boolean): String {
        // inline: $...$；display: \[...\]
        val body = if (inline) "\$\\displaystyle $latex\$" else "\\[$latex\\]"
        return """
            |\documentclass[12pt]{article}
            |\usepackage[paperwidth=20cm,paperheight=10cm,margin=2mm]{geometry}
            |\usepackage{amsmath,amssymb,amsfonts}
            |\pagestyle{empty}
            |\begin{document}
            |\noindent
            |$body
            |\end{document}
        """.trimMargin()
    }

    private fun run(cmd: List<String>, dir: File): Boolean {
        return try {
            val pb = newPB(cmd, dir)
            // stdin 重定向到 /dev/null，避免 pdftex 等输入而卡死
            pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            val p = pb.start()
            // 异步读掉输出（避免缓冲区满阻塞），最多等 timeoutMs
            val sb = StringBuilder()
            val reader = Thread {
                try { p.inputStream.readBytes().let { sb.append(String(it)) } } catch (_: Exception) {}
            }.apply { isDaemon = true; start() }
            val done = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!done) { p.destroyForcibly(); return false }
            if (p.exitValue() != 0) {
                lastOutput = sb.toString().takeLast(600)
            }
            return p.exitValue() == 0
        } catch (e: Exception) {
            false
        }
    }

    /** 最后一次失败输出（诊断用） */
    @Volatile var lastOutput: String = ""
        private set

    /** 最后一次失败阶段：pdflatex / dvisvgm / svg-missing / pdf-missing */
    @Volatile var failStage: String = ""
        private set
}
