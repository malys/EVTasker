package com.evsuite.tasker.ui

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import androidx.test.core.app.ApplicationProvider
import com.evsuite.tasker.R
import com.evsuite.tasker.databinding.ActivityConfirmActionBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The question screen in the box the car really gives an app: 1778 x 640 dp at density 1. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w1778dp-h640dp-land-mdpi")
class ConfirmActionLayoutTest {

    @Test
    fun `two large answers stay on screen under a long question`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val b = ActivityConfirmActionBinding.inflate(
            LayoutInflater.from(ContextThemeWrapper(app, R.style.Theme_EVTasker))
        )
        b.confirmQuestion.text = "Open the windows and switch the ventilation on? ".repeat(8)
        b.confirmCountdown.text = app.getString(R.string.confirm_countdown_continue, 30)
        b.root.measure(
            MeasureSpec.makeMeasureSpec(1778, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(640, MeasureSpec.EXACTLY)
        )
        b.root.layout(0, 0, 1778, 640)

        val answers = b.confirmNo.parent as View
        for (button in listOf(b.confirmNo, b.confirmYes)) {
            assertTrue("height ${button.height}", button.height >= 160)
            assertTrue("width ${button.width}", button.width >= 800)
        }
        assertEquals(b.confirmNo.width, b.confirmYes.width)
        assertTrue("answers end at ${answers.bottom}", answers.bottom <= 640)
        assertTrue(b.confirmQuestion.height >= 300)
        assertTrue(b.confirmQuestion.bottom <= b.confirmCountdown.top)
        assertTrue(b.confirmCountdown.bottom <= answers.top)
    }
}
