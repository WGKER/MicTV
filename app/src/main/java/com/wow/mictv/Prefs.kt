package com.wow.mictv

import android.content.Context

/** 应用设置（默认值都在这里，界面和服务共用）。 */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("mictv", Context.MODE_PRIVATE)

    /** 麦克风总音量，100 = 原始电平，上限 150。 */
    var volume: Int
        get() = sp.getInt("volume", 100).coerceIn(0, 150)
        set(v) = sp.edit().putInt("volume", v.coerceIn(0, 150)).apply()

    /** off / low / mid / high。 */
    var reverb: String
        get() = sp.getString("reverb", "mid") ?: "mid"
        set(v) = sp.edit().putString("reverb", v).apply()

    /** 开机自启 + 被杀后拉活。 */
    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", true)
        set(v) = sp.edit().putBoolean("auto_start", v).apply()

    /** 开机后自动打开大屏界面（部分电视系统会拦截后台启动界面，只留通知）。 */
    var openUiOnBoot: Boolean
        get() = sp.getBoolean("open_ui_on_boot", true)
        set(v) = sp.edit().putBoolean("open_ui_on_boot", v).apply()

    /** 用户在通知栏/界面点了“停止”：在再次手动启动之前不要自动拉起。 */
    var userStopped: Boolean
        get() = sp.getBoolean("user_stopped", false)
        set(v) = sp.edit().putBoolean("user_stopped", v).apply()
}
