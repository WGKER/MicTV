package com.wow.mictv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** 开机 / 更新后自动把服务拉起来，可选同时打开大屏界面。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        val wanted = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
        if (action !in wanted) return
        val p = Prefs(ctx)
        if (!p.autoStart) return
        p.userStopped = false
        Log.i("MicTV", "收到 $action，启动麦克风服务")
        MicService.start(ctx)
        if (action != Intent.ACTION_MY_PACKAGE_REPLACED && p.openUiOnBoot) {
            try {
                ctx.startActivity(
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            } catch (e: Exception) {
                // Android 10+ 后台启动界面会被拦，服务已在跑，用户从桌面或通知进入即可
                Log.w("MicTV", "开机打开界面被系统拦截：$e")
            }
        }
    }
}

/** 保活闹钟：服务没在跑就重新拉起（用户明确点过“停止”时不复活）。 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val p = Prefs(ctx)
        if (!p.autoStart || p.userStopped) return
        if (MicRuntime.alive) return
        Log.i("MicTV", "保活检查：服务不在，重新启动")
        MicService.start(ctx)
    }
}
