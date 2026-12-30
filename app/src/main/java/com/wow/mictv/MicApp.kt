package com.wow.mictv

import android.app.Application

class MicApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 进程一起来就把服务带起来（被系统回收后用户再打开桌面图标也能立即恢复）
        if (Prefs(this).autoStart) MicService.start(this)
    }
}
