package com.wow.mictv

import android.view.View
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 冒烟测试：界面能搭起来、刷新循环能跑一次，不做真机音频。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmokeTest {

    @Test
    fun mainActivityBuildsAndRefreshes() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity.findViewById<View>(android.R.id.content))
        // 手动触发一次刷新（正常由 Handler 每 400 ms 调）
        val m = MainActivity::class.java.getDeclaredMethod("refresh")
        m.isAccessible = true
        m.invoke(activity)
        controller.pause().stop().destroy()
    }
}
