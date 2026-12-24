package com.evsuite.tasker.util

import com.evsuite.hardware.catalog.ConditionType
import com.evsuite.tasker.engine.ConditionEvaluator
import com.evsuite.tasker.model.ConditionOutcome
import com.evsuite.tasker.model.Rule
import com.evsuite.tasker.model.Snapshot

/**
 * Detects a condition of one [type] turning true, for the triggers that fire mid-drive: "near
 * a place" for the position trigger, "drive duration" for the driving-time one.
 *
 * Same contract as [ParkTriggerDetector], per condition: the first readable sample is a
 * silent baseline (a drive that starts at home must not "arrive" there, and a service
 * restarted two hours into a drive must not announce the two hours again), an unreadable one
 * changes nothing, and only a confirmed false → true transition fires. The key carries the
 * condition's own settings, so editing one starts a fresh baseline instead of comparing
 * against the old one.
 */
class ConditionTriggerDetector(private val type: ConditionType) {
    private val lastMatch = HashMap<String, Boolean>()

    /** @return the ids of [rules] one of whose [type] conditions has just turned true. */
    fun sample(rules: List<Rule>, snapshot: Snapshot): List<String> {
        val seen = HashSet<String>()
        val fired = rules.filter { rule ->
            rule.branches.flatMap { it.conditions }
                .filter { it.type == type }
                .mapIndexed { i, c ->
                    val key = "${rule.id}#$i#${c.op}#${c.text}#${c.number}#${c.flag}#${c.ref}"
                    seen += key
                    when (ConditionEvaluator.evaluate(c, snapshot)) {
                        ConditionOutcome.UNAVAILABLE -> false
                        ConditionOutcome.MATCH -> lastMatch.put(key, true) == false
                        else -> { lastMatch[key] = false; false }
                    }
                }
                .any { it }
        }.map { it.id }
        lastMatch.keys.retainAll(seen)
        return fired
    }

    fun reset() {
        lastMatch.clear()
    }
}
