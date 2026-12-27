package com.freesmoothvideo.app.home

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.freesmoothvideo.app.R
import com.freesmoothvideo.app.player.PlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** The first screen, with a stand-in for the phone's own file picker. */
class HomeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun playsThePickedFile() {
        val video = Uri.parse("content://${instrumentation.context.packageName}.videos/small.mp4")
        val picker = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent) =
                if (intent.action == Intent.ACTION_OPEN_DOCUMENT) ActivityResult(Activity.RESULT_OK, Intent().setData(video)) else null
        }
        val player = ActivityMonitor(PlayerActivity::class.java.name, null, false)
        instrumentation.addMonitor(picker)
        instrumentation.addMonitor(player)
        try {
            ActivityScenario.launch(HomeActivity::class.java).use {
                click(instrumentation.targetContext.getString(R.string.home_files))
                val opened = player.waitForActivityWithTimeout(30_000)
                assertNotNull("The player did not open", opened)
                assertEquals(video, opened.intent.data)
                instrumentation.runOnMainSync { opened.finish() }
            }
        } finally {
            instrumentation.removeMonitor(picker)
            instrumentation.removeMonitor(player)
        }
    }

    private fun click(text: String) {
        repeat(100) {
            var node = find(instrumentation.uiAutomation.rootInActiveWindow, text)
            while (node != null && !node.isClickable) node = node.parent
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            Thread.sleep(200)
        }
        throw AssertionError("There is no button \"$text\"")
    }

    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null || node.text?.toString() == text) return node
        return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it), text) }
    }
}
