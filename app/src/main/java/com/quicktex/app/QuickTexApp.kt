package com.quicktex.app

import android.app.Application
import android.util.Log
import com.quicktex.app.server.LatexServerManager

/**
 * QuickTex 应用入口。
 *
 * 启动时在后台线程自动部署 TeX 资源并启动本地 LaTeX 渲染服务器
 * （127.0.0.1:18080+），此后 app 内可直接用 HTTP 接口渲染 LaTeX。
 */
class QuickTexApp : Application() {

    override fun onCreate() {
        super.onCreate()
        Log.i("QuickTexApp", "应用启动，准备本地 LaTeX 渲染服务器 …")
        LatexServerManager.start(this)
    }

    override fun onTerminate() {
        LatexServerManager.stop()
        super.onTerminate()
    }
}
