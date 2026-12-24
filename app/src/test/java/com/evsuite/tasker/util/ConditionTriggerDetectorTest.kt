package com.evsuite.tasker.util

import com.evsuite.hardware.catalog.ActionType
import com.evsuite.hardware.catalog.ConditionType
import com.evsuite.tasker.model.Action
import com.evsuite.tasker.model.Condition
import com.evsuite.tasker.model.Rule
import com.evsuite.tasker.model.CompareOp
import com.evsuite.tasker.model.RuleTrigger
import com.evsuite.tasker.model.Snapshot
import com.evsuite.hardware.catalog.SnapshotKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConditionTriggerDetectorTest {

    private fun ConditionTriggerDetector.sample(rules: List<Rule>, fix: CarLocation.Fix?) =
        sample(rules, Snapshot(latitude = fix?.latitude, longitude = fix?.longitude))


    private val home = "48.858370,2.294481"
    private val atHome = CarLocation.Fix(48.858370, 2.294481)
    private val away = CarLocation.Fix(48.873800, 2.295000) // ~1.7 km north

    private fun rule(inside: Boolean = true, id: String = "r", point: String = home) = Rule(
        id = id, name = id, trigger = RuleTrigger.LOCATION,
        conditions = listOf(Condition(ConditionType.LOCATION_WITHIN, text = point, number = 200f, flag = inside)),
        actions = listOf(Action(ActionType.SHOW_NOTIFICATION, text = "hi"))
    )

    @Test
    fun `starting inside the zone is a baseline, not an arrival`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        assertEquals(emptyList<String>(), d.sample(listOf(rule()), atHome))
        assertEquals(emptyList<String>(), d.sample(listOf(rule()), atHome))
    }

    @Test
    fun `arriving fires once, and again only after leaving`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        val rules = listOf(rule())
        d.sample(rules, away)
        assertEquals(listOf("r"), d.sample(rules, atHome))
        assertEquals(emptyList<String>(), d.sample(rules, atHome))
        d.sample(rules, away)
        assertEquals(listOf("r"), d.sample(rules, atHome))
    }

    @Test
    fun `a not-near condition fires on leaving`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        val rules = listOf(rule(inside = false))
        d.sample(rules, atHome)
        assertEquals(listOf("r"), d.sample(rules, away))
    }

    @Test
    fun `no fix neither fabricates nor hides a transition`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        val rules = listOf(rule())
        assertTrue(d.sample(rules, null).isEmpty())
        d.sample(rules, away)
        assertTrue(d.sample(rules, null).isEmpty())
        assertEquals(listOf("r"), d.sample(rules, atHome))
    }

    @Test
    fun `only the rule whose place was reached fires`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        val rules = listOf(rule(id = "home"), rule(id = "elsewhere", point = "45.0,5.0"))
        d.sample(rules, away)
        assertEquals(listOf("home"), d.sample(rules, atHome))
    }

    @Test
    fun `moving the place starts a new baseline`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        d.sample(listOf(rule(point = "45.0,5.0")), atHome)
        assertTrue(d.sample(listOf(rule()), atHome).isEmpty())
    }

    @Test
    fun `reset requires a new outside baseline`() {
        val d = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
        d.sample(listOf(rule()), away)
        d.reset()
        assertFalse(d.sample(listOf(rule()), atHome).isNotEmpty())
    }

    // ---------- Drive duration ----------

    private fun pause(minutes: Float = 125f) = Rule(
        id = "pause", name = "pause", trigger = RuleTrigger.DRIVE_TIME,
        conditions = listOf(Condition(ConditionType.DRIVE_DURATION, op = CompareOp.GT, number = minutes)),
        actions = listOf(Action(ActionType.SHOW_NOTIFICATION, text = "break"))
    )

    private fun ConditionTriggerDetector.at(minutes: Int?, rules: List<Rule> = listOf(pause())) =
        sample(rules, Snapshot(readings = minutes?.let { mapOf(SnapshotKeys.KEY_DRIVE_MINUTES to it) } ?: emptyMap()))

    @Test
    fun `the drive duration fires once, when it crosses the threshold`() {
        val d = ConditionTriggerDetector(ConditionType.DRIVE_DURATION)
        assertTrue(d.at(0).isEmpty())
        assertTrue(d.at(125).isEmpty())
        assertEquals(listOf("pause"), d.at(126))
        assertTrue(d.at(127).isEmpty())
        assertTrue(d.at(300).isEmpty())
    }

    @Test
    fun `a service restarted past the threshold does not announce it again`() {
        val d = ConditionTriggerDetector(ConditionType.DRIVE_DURATION)
        assertTrue(d.at(130).isEmpty())
        assertTrue(d.at(131).isEmpty())
    }

    @Test
    fun `an unknown drive start neither fires nor counts as a baseline`() {
        val d = ConditionTriggerDetector(ConditionType.DRIVE_DURATION)
        assertTrue(d.at(null).isEmpty())
        assertTrue(d.at(10).isEmpty())
        assertEquals(listOf("pause"), d.at(126))
    }

    @Test
    fun `a new drive after reset can fire again`() {
        val d = ConditionTriggerDetector(ConditionType.DRIVE_DURATION)
        d.at(0); d.at(126)
        d.reset()
        assertTrue(d.at(0).isEmpty())
        assertEquals(listOf("pause"), d.at(126))
    }

    @Test
    fun `a position condition is not read by the drive-time detector`() {
        val d = ConditionTriggerDetector(ConditionType.DRIVE_DURATION)
        assertTrue(d.sample(listOf(rule()), away).isEmpty())
        assertTrue(d.sample(listOf(rule()), atHome).isEmpty())
    }
}
