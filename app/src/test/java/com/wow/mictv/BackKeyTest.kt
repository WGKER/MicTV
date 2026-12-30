package com.wow.mictv

import android.view.KeyEvent
import android.view.View
import com.wow.tv.mic.MicInfo
import com.wow.tv.mic.MicStats
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 返回键：焦点停在已连接的麦克风行上时，也必须能退出界面。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackKeyTest {

    @Test
    fun backExitsFromMicRow() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        val rebuild = MainActivity::class.java.getDeclaredMethod("rebuildMics", List::class.java)
        rebuild.isAccessible = true
        val stats = MicStats("live", "audio", 120, 120, 40, 0, 0, 0, 0.3, 0, 1)
        rebuild.invoke(activity, listOf(MicInfo("m1", "iPhone", "web", stats)))

        val row = activity.window.decorView.findViewWithTag<View>("mic:m1")
        assertNotNull(row)
        row!!.requestFocus()
        assertTrue("行要能拿到焦点", row.isFocused)

        // 麦克风行不能再吞返回键（以前这里把 ACTION_UP 吃掉，导致返回无效）
        assertFalse(row.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertFalse(row.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))

        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertTrue("返回键要结束界面", activity.isFinishing)

        controller.pause().stop().destroy()
    }
}
