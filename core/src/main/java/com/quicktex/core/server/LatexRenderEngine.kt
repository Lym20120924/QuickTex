package com.quicktex.core.server

/**
 * LaTeX 渲染引擎抽象（原生 TeXLive / 其它实现都实现它）。
 *
 * 渲染服务器只负责 HTTP 协议，具体把 LaTeX 变成 SVG/PNG 的事交给引擎。
 */
interface LatexRenderEngine {

    /** 引擎是否可用（二进制是否就绪） */
    val available: Boolean

    /**
     * 把 LaTeX 源码渲染成 SVG 字符串。
     *
     * @param latex  LaTeX 源码（公式或整份文档）
     * @param inline 是否为行内公式（true → 用 $...$ 包裹；false → display）
     * @return SVG 文本；失败返回 null
     */
    fun renderSvg(latex: String, inline: Boolean): String?

    /**
     * 把 LaTeX 源码渲染成 PNG 字节。
     *
     * @return PNG 字节；失败返回 null
     */
    fun renderPng(latex: String, inline: Boolean): ByteArray?
}
