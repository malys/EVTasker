package com.evsuite.tasker.vehicle

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.evsuite.hardware.PhysicalButtonEventDecoder
import com.evsuite.hardware.catalog.ActionType
import com.evsuite.hardware.catalog.ConditionType
import com.evsuite.hardware.catalog.SnapshotKeys
import com.evsuite.tasker.model.Action
import com.evsuite.tasker.model.Condition
import com.evsuite.tasker.model.Rule
import com.evsuite.tasker.model.RuleOutcome
import com.evsuite.tasker.store.HistoryStore
import com.evsuite.tasker.store.RuleStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** One gate, one order: the presses made while the webhook runs do not queue behind it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebhookRepeatTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val press = mapOf(
        SnapshotKeys.KEY_PHYSICAL_BUTTON_EVENT to
            PhysicalButtonEventDecoder.Event(17, PhysicalButtonEventDecoder.Press.LONG).value
    )

    private fun rule(action: Action) = Rule(
        name = "Gate",
        conditions = listOf(Condition(ConditionType.PHYSICAL_BUTTON, number = 17f, text = "LONG")),
        actions = listOf(action)
    )

    /** Presses at [at], and says how many times the rule has fired since the start. */
    private fun firedAfterPress(at: Long): Int {
        RuleCycle.run(context, RuleCycle.PHYSICAL_BUTTON, press, pressedAt = at)
        return HistoryStore(context).getAll().sumOf { run -> run.ruleRuns.count { it.outcome == RuleOutcome.FIRED } }
    }

    @Test fun `a press made while the webhook runs is not a second order`() {
        // Refused before any network access, and not an unsent request: nothing is retried.
        RuleStore(context).save(rule(Action(ActionType.WEBHOOK, text = "http://example.invalid/hook")))
        val first = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        assertEquals(1, firedAfterPress(first))
        assertEquals(1, firedAfterPress(first + 5_000))
        assertEquals(1, firedAfterPress(first + 13_000))
        // Asked again once the first order is over: the driver wants another one.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        assertEquals(2, firedAfterPress(SystemClock.elapsedRealtime()))
    }

    @Test fun `every press counts for a rule without a webhook`() {
        RuleStore(context).save(rule(Action(ActionType.SET_VARIABLE_FLAG, text = "x", flag = true)))
        val first = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        assertEquals(1, firedAfterPress(first))
        assertEquals(2, firedAfterPress(first + 5_000))
    }
}
