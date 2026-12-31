package com.evsuite.tasker.vehicle

import android.content.Context
import com.evsuite.hardware.AppLogger
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.catalog.ActionType
import com.evsuite.hardware.catalog.ConditionType
import com.evsuite.hardware.saic.SaicWeather
import com.evsuite.tasker.engine.RuleEngine
import com.evsuite.tasker.engine.Variables
import com.evsuite.tasker.store.HistoryStore
import com.evsuite.tasker.store.RuleStore
import com.evsuite.tasker.store.DriverStore
import com.evsuite.tasker.store.VariableStore
import com.evsuite.tasker.model.Action
import com.evsuite.tasker.model.EngineRun
import com.evsuite.tasker.model.Rule
import com.evsuite.tasker.model.RuleTrigger
import com.evsuite.tasker.util.BtDevices
import com.evsuite.tasker.util.CarLocation
import com.evsuite.tasker.util.WallClock
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * Bluetooth devices currently connected to the vehicle.
 *
 * Two sources, unioned: the ACL_CONNECTED/DISCONNECTED transitions the vehicle service
 * observes while it runs, and a direct query of the stack ([BtDevices.connected]). Neither
 * is sufficient alone — the broadcasts miss every device already connected when the service
 * started, and the query needs a hidden API that a non-platform build cannot reach.
 */
object BtTracker {
    private val macs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun add(mac: String) { macs.add(mac) }
    fun remove(mac: String) { macs.remove(mac) }
    fun observed(): Set<String> = macs.toSet()

    fun snapshot(context: Context): Set<String> = observed() + BtDevices.connected(context)
}

/**
 * Which of the connected devices are actually **in** the car.
 *
 * Bluetooth reaches through a wall: a phone left in the house connects to a car parked in
 * front of it, and every "when I arrive" rule fires on the driveway. Nothing in the stack
 * measures distance, so the car measures it instead — a device still connected after the
 * car has driven [MOVING_KMH] went with it, and one that stayed behind has dropped off by
 * then. Sampled while the car moves ([sample]), intersected so that a device leaving the
 * link at any point during the drive leaves the set for good.
 *
 * That answer is the accurate one, and it is also the one that does not exist yet at
 * ignition — which is when most rules run. Reporting UNAVAILABLE there made the condition
 * look broken: on a car whose speed is unreadable it never resolved at all, and on every
 * other one it stayed unanswerable for the first minute of every drive.
 *
 * So before the car has moved, [onboard] falls back to the device the head unit has itself
 * made active ([BtDevices.activeHandsFree]) — the phone it routes calls and media through.
 * That is the closest thing the platform offers to "the strongest link", and unlike a plain
 * connection it is a choice the car made among the phones in range. Null is still returned
 * when even that is unknowable, so "unreadable ≠ absent" continues to hold.
 */
object BtOnboard {

    /** Above walking pace and above GPS-less speed noise: the car has left the driveway. */
    private const val MOVING_KMH = 10f

    @Volatile
    private var driven: Set<String>? = null

    fun sample(context: Context) {
        val speed = EVHardware.getVehicleSpeedKmh() ?: return
        if (speed < MOVING_KMH) return
        val connected = BtTracker.snapshot(context)
        driven = driven?.intersect(connected) ?: connected
    }

    /**
     * The on-board set, best source first. Null only when nothing can be said at all.
     *
     * The active device is intersected with what is actually connected: the stack keeps
     * naming the last active phone for a while after it has gone, and a MAC that is no
     * longer linked is not on board.
     */
    fun onboard(context: Context): Set<String>? {
        driven?.let { return it }
        if (!BtDevices.isAvailable(context)) return null
        val active = BtDevices.activeHandsFree(context) ?: return null
        return active.intersect(BtTracker.snapshot(context))
    }

    /** The drive is over; the next one has its own passengers. */
    fun reset() { driven = null }
}

/**
 * Delivers the outcome of a cycle to whatever screen is watching.
 *
 * The manual test runs in a service, so the Rules screen has no return value to show. It
 * used to say "test running" and nothing else, which left the user to open the History tab
 * to find out what happened — for a button whose whole purpose is to answer that question.
 *
 * A listener rather than a broadcast: same process, one observer at a time, and nothing to
 * unregister at the wrong moment beyond clearing the field.
 */
object CycleReporter {

    @Volatile
    var listener: ((EngineRun) -> Unit)? = null

    fun publish(run: EngineRun) {
        listener?.invoke(run)
    }
}

/**
 * One rule-evaluation pass, shared by vehicle triggers and the manual "Test now".
 *
 * Reads the vehicle directly ([VehicleReader]) and applies actions directly
 * ([DirectExecutor]); EVProfile is used only if present, only for the profile action.
 */
object RuleCycle {

    private const val TAG = "EVTasker.Cycle"

    /** A manual test ignores the trigger, but addresses only the rule selected by the user. */
    const val MANUAL = "MANUAL"
    const val PHYSICAL_BUTTON = "PHYSICAL_BUTTON"

    /**
     * What a rule may have to wait for before it can be evaluated, and for how long at most.
     *
     * Past its wait a rule runs anyway, and the history shows it not evaluable (`CLOCK_UNSET`,
     * no fix) or on the branch the inputs pointed to, rather than leaving no trace. Only the
     * evaluation waits: the actions still go through the standstill gate when they run, and a
     * refusal then is final like any other.
     */
    internal enum class Input(val waitMs: Long) {
        /** The RTC default, until the network or GPS corrects it. Waited for at any time. */
        CLOCK(5 * 60_000L),

        /**
         * A slow boot links the phone after the ignition cycle has run (2026-10-17). 45 s, not
         * 20: on 2026-11-24 the profile rule twice fell to its "else" at 16:07 and 17:37 with
         * the phone linking later; the delay itself was not logged, so this is a knob.
         */
        BLUETOOTH(45_000L),

        /**
         * CP-100. A rule naming several phones ranks them by its cases, top first, as MG4Link
         * ranks its phones: when a lower one linked first, the higher one is given this long
         * to join before the rule picks, so two phones in the car always give the same driver.
         */
        PHONE_PRIORITY(10_000L),

        /** A cold receiver: the gate button found no fix for 20 s after boot (2026-10-16). */
        LOCATION(60_000L),

        /**
         * The head unit's weather service binds after the ignition cycle at a real boot: on
         * 2026-12-24 (twice) and 2026-12-25 the weather rule came out not evaluable at every
         * start, the query finding no service. Waited for until it is bound. A knob.
         */
        WEATHER(90_000L),
    }

    private const val INPUT_POLL_MS = 2_000L

    /**
     * Bluetooth and position are waited for only this long after the head unit booted. Later,
     * no phone means no phone and no fix means no fix, and a rule must not sit on them.
     */
    private const val BOOT_WINDOW_MS = 3 * 60_000L

    private val BT_CONDITIONS = setOf(
        ConditionType.BT_DEVICE_CONNECTED, ConditionType.ANY_BT_CONNECTED,
        ConditionType.BT_DEVICE_ONBOARD, ConditionType.BT_DEVICE_HANDSFREE,
    )

    /** The Bluetooth conditions that name one phone by its address. */
    private val NAMED_BT_CONDITIONS = setOf(
        ConditionType.BT_DEVICE_CONNECTED, ConditionType.BT_DEVICE_ONBOARD, ConditionType.BT_DEVICE_HANDSFREE,
    )

    private val VARIABLE_CONDITIONS = setOf(ConditionType.VARIABLE_FLAG, ConditionType.VARIABLE_NUMBER)

    /** Held cycles, so a button pressed four times while the GPS warms up fires once. */
    private val waiting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** When the last webhook of each rule that may have reached its server ended. Under [run]'s lock. */
    private val webhookEnded = HashMap<String, Long>()

    // A P cycle can still be closing glass when ignition-off arrives. Keep whole cycles,
    // not just individual writes, atomic against every other trigger.
    @Synchronized
    fun run(
        context: Context,
        trigger: String,
        eventReadings: Map<String, Any> = emptyMap(),
        ruleId: String? = null,
        /** The rules held back by [waitForInputs], run once it is over. */
        waited: Set<String>? = null,
        /** When the button was pressed, on the boot clock: a press can wait here for the lock. */
        pressedAt: Long? = null
    ) {
        // A variable not kept lasts one ignition. Here rather than in the service so the held
        // re-run of the same ignition ([waited]) does not wipe what its first pass set.
        if (trigger == RuleTrigger.IGNITION_ON.name && waited == null) {
            VariableStore.clearCycle(context)
            // The driver too (CP-098): a drive no rule names is "unknown", not the last driver.
            DriverStore.clear(context)
            // A held run abandoned with the last ignition must not strip this one's actions.
            early.clear()
        }
        val all = RuleStore(context).getAll()
        // Rules wired to a different event are not "skipped", they were never addressed: the
        // history would otherwise fill with a line per rule per ignition saying nothing.
        var rules = when (trigger) {
            MANUAL -> all.filter { it.id == ruleId }
            PHYSICAL_BUTTON -> all.filter { it.hasPhysicalButtonCondition }
            // A position event belongs to the one rule whose place it is: its neighbours are
            // not arriving anywhere, so [ruleId] narrows a trigger cycle too when given.
            else -> all.filter {
                !it.hasPhysicalButtonCondition && it.firesOn.name == trigger &&
                    (ruleId == null || it.id == ruleId)
            }
        }
        if (waited != null) {
            rules = rules.filter { it.id in waited }.map { rule -> early.remove(rule.id)?.let { without(rule, it) } ?: rule }
        }
        if (rules.isEmpty()) {
            AppLogger.i(TAG, "no rules for $trigger (${all.size} total) — skipped")
            return
        }
        if (pressedAt != null) {
            // Pressed again while the order was on its way: the same request, not a second one.
            // On 2026-12-31 a slow gate webhook got every press queued behind it, five orders in 32 s.
            val (repeated, fresh) = rules.partition { pressedAt < (webhookEnded[it.id] ?: 0L) }
            if (repeated.isNotEmpty()) {
                AppLogger.i(TAG, "pressed while the webhook was running — ${repeated.size} $trigger rule(s) not repeated")
            }
            rules = fresh
            if (rules.isEmpty()) return
        }
        // A manual test answers now, inputs or not: the user is looking at the result.
        if (trigger != MANUAL && waited == null) {
            val app = context.applicationContext
            val held = rules.associateWith { rule -> inputsRead(rule).filter { missing(app, it, trigger, listOf(rule)) } }
                .filterValues { it.isNotEmpty() }
            // A rule waiting only for a higher-ranked phone already has a linked one, so every
            // case can be decided now; what all of them do, the "else" included, runs at once
            // instead of after the wait (2026-11-27: regen 2 waited 10 s in every Profil case).
            val ahead = held.filterValues { it.toSet() == setOf(Input.PHONE_PRIORITY) }.keys
                .associate { it.id to commonActions(it) }.filterValues { it.isNotEmpty() }
            early.putAll(ahead)
            val aheadRules = held.keys.filter { it.id in ahead }
                .map { Rule(id = it.id, name = it.name, trigger = it.trigger, actions = ahead.getValue(it.id)) }
            if (aheadRules.isNotEmpty()) evaluate(context, trigger, eventReadings, aheadRules)
            if (held.isNotEmpty()) {
                waitForInputs(app, trigger, eventReadings, held.keys.toList(), held.values.flatten().toSet())
            }
            rules = rules - held.keys
            if (rules.isEmpty()) return
        }
        // The weather query can take ~10 s (5 s and a retry) when the service is slow: rules that
        // read it go in a pass of their own, after the others, so "cold → heated wheel" does not
        // wait on a forecast (2026-11-26: the wheel came 2.2 s late behind a 2 s query).
        val (slow, fast) = rules.partition(::readsWeather)
        for (pass in listOf(fast, slow)) if (pass.isNotEmpty()) evaluate(context, trigger, eventReadings, pass)
    }

    /** The actions held rules already ran ahead of their wait, so the late run skips them. */
    private val early = java.util.concurrent.ConcurrentHashMap<String, List<Action>>()

    /**
     * The actions every case of [rule] runs, "else" included, or none when it has no "else"
     * (no match then runs nothing). Never a wait or a question: those order what follows.
     */
    internal fun commonActions(rule: Rule): List<Action> {
        if (rule.otherwise.isEmpty()) return emptyList()
        val cases = rule.branches.map { it.actions } + listOf(rule.otherwise)
        return cases.first().distinct()
            .filter { it.type != ActionType.DELAY && it.type != ActionType.ASK_CONFIRM }
            .filter { action -> cases.all { action in it } }
    }

    /** [rule] with each of [ran] taken out once from every case. */
    internal fun without(rule: Rule, ran: List<Action>): Rule {
        fun strip(actions: List<Action>) = actions.toMutableList().apply { ran.forEach { remove(it) } }.toList()
        return rule.copy(
            actions = strip(rule.actions),
            elseIf = rule.elseIf?.map { it.copy(actions = strip(it.actions)) },
            elseActions = rule.elseActions?.let(::strip),
        )
    }

    internal fun readsWeather(rule: Rule): Boolean =
        rule.branches.any { branch -> branch.conditions.any { it.type == ConditionType.WEATHER_NOW } }

    private fun evaluate(context: Context, trigger: String, eventReadings: Map<String, Any>, rules: List<Rule>) {
        val startedAt = System.currentTimeMillis()
        // Bound only when a rule of this pass can use it: at boot the bind cold-starts EVProfile
        // and waits up to 8 s, ahead of every action — including the ones that never need it.
        val profileBridge =
            if (rules.any(::usesProfileBridge)) ProfileBridge(context).takeIf { it.connect() } else null
        try {
            val snapshotStartedAt = System.currentTimeMillis()
            // Only what these rules read. A pass with no weather condition must not pay for
            // a weather query before running the ignition actions it was started for.
            val wanted = rules.flatMap { rule -> rule.branches }
                .flatMap { branch -> branch.conditions }
                .mapNotNull { it.type.snapshotKey }
                .toSet()
            val baseSnapshot = VehicleReader.read(
                context = context,
                wanted = wanted,
                btMacs = BtTracker.snapshot(context),
                btAvailable = BtDevices.isAvailable(context),
                btOnboardMacs = BtOnboard.onboard(context),
                btHandsFreeMacs = BtDevices.activeHandsFree(context),
                fix = CarLocation.lastKnown(context)
            )
            val snapshot = baseSnapshot.copy(
                readings = baseSnapshot.readings + eventReadings,
                variables = VariableStore.all(context) + Variables.sun(
                    baseSnapshot.latitude, baseSnapshot.longitude, baseSnapshot.clockSet,
                    baseSnapshot.localDate, baseSnapshot.minutesOfDay,
                    java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
                )
            )
            val snapshotMs = System.currentTimeMillis() - snapshotStartedAt
            val result = RuleEngine(
                DirectExecutor(context, profileBridge),
                // A manual test shows what the rule would set without setting it: the next real
                // cycle must not read a value nobody drove into.
                onVariableSet = { name, value, keep ->
                    if (trigger != MANUAL) VariableStore.set(context, name, value, keep)
                }
            ).run(rules, snapshot, trigger, System.currentTimeMillis())
            for (run in result.ruleRuns) {
                if (run.actionResults.any { it.actionType == ActionType.WEBHOOK && (it.ok || !it.retriable) }) {
                    webhookEnded[run.ruleId] = SystemClock.elapsedRealtime()
                }
            }
            HistoryStore(context).append(result)
            // A write refused because the car was moving is tried once at the next standstill
            // of the same drive (owner decision, 2026-10-18); see [DeferredWrites].
            DeferredWrites.offer(context, result, rules)
            // Timed, because "the car must stay responsive" is a claim that needs a number.
            // The line lands in the log and therefore in every exported and shared report.
            AppLogger.i(
                TAG,
                "cycle $trigger — ${result.ruleRuns.size} rules evaluated in " +
                    "${System.currentTimeMillis() - startedAt} ms " +
                    "(snapshot ${snapshotMs} ms)"
            )
            CycleReporter.publish(result)
        } finally {
            profileBridge?.disconnect()
        }
    }

    /** Whether any case of [rule], the "else" included, has an action that goes through EVProfile. */
    internal fun usesProfileBridge(rule: Rule): Boolean =
        (rule.branches.flatMap { it.actions } + rule.otherwise).any {
            it.type == ActionType.APPLY_PROFILE || it.type == ActionType.SHOW_PROFILE_PICKER
        }

    /** What any case of [rule], "else if" ones included, reads that can be late at boot. */
    internal fun inputsRead(rule: Rule): Set<Input> =
        rule.branches.flatMap { it.conditions }.flatMapTo(mutableSetOf()) {
            // The sun needs the date and the place: same wait as the clock and the position.
            val named = if (it.type in VARIABLE_CONDITIONS) it.text else null
            val sun = listOfNotNull(it.ref, named).any { name -> Variables.normalize(name) in Variables.PREDEFINED }
            when {
                sun -> listOf(Input.CLOCK, Input.LOCATION)
                it.type in WallClock.CONDITIONS -> listOf(Input.CLOCK)
                it.type in BT_CONDITIONS ->
                    if (phonePriority(rule).size > 1) listOf(Input.BLUETOOTH, Input.PHONE_PRIORITY)
                    else listOf(Input.BLUETOOTH)
                it.type == ConditionType.LOCATION_WITHIN -> listOf(Input.LOCATION)
                it.type == ConditionType.WEATHER_NOW -> listOf(Input.WEATHER)
                else -> emptyList()
            }
        }

    /** CP-100. The phones [rule] names, in priority order: its cases top to bottom. */
    internal fun phonePriority(rule: Rule): List<String> =
        rule.branches.flatMap { it.conditions }
            .filter { it.type in NAMED_BT_CONDITIONS && it.flag && it.text.isNotBlank() }
            .map { it.text.trim().uppercase() }
            .distinct()

    /** Whether a phone ranked above every connected one in [priority] may still join. */
    internal fun higherPhoneMissing(priority: List<String>, connected: Set<String>): Boolean =
        priority.indexOfFirst { it in connected } > 0

    /** Every phone the car reports linked, by any of the three readings the conditions use. */
    private fun linkedPhones(context: Context): Set<String> =
        (BtTracker.snapshot(context) + BtDevices.activeHandsFree(context).orEmpty() +
            BtOnboard.onboard(context).orEmpty()).mapTo(mutableSetOf()) { it.uppercase() }

    /** No phone [rules] name is linked, or no device at all when they name none. */
    private fun phoneAbsent(context: Context, rules: Collection<Rule>): Boolean =
        phoneAbsent(rules.flatMap(::phonePriority), linkedPhones(context))

    internal fun phoneAbsent(named: List<String>, linked: Set<String>): Boolean =
        if (named.isEmpty()) linked.isEmpty() else named.none { it in linked }

    private fun missing(context: Context, input: Input, trigger: String, rules: Collection<Rule>): Boolean {
        val booting = SystemClock.elapsedRealtime() < BOOT_WINDOW_MS
        return when (input) {
            Input.CLOCK -> !WallClock.isSet()
            // At ignition only: a phone missing at P or at a button press is simply not there.
            // CP-100: a rule naming phones waits for one of them, not for any device at all — a
            // watch or the other driver's phone linking first used to end the wait.
            Input.BLUETOOTH -> booting && trigger == RuleTrigger.IGNITION_ON.name && phoneAbsent(context, rules)
            Input.PHONE_PRIORITY -> booting && trigger == RuleTrigger.IGNITION_ON.name && run {
                val linked = linkedPhones(context)
                rules.any { higherPhoneMissing(phonePriority(it), linked) }
            }
            Input.LOCATION -> booting && CarLocation.lastKnown(context) == null
            Input.WEATHER -> booting && !SaicWeather.isAvailable
        }
    }

    /**
     * Runs [ruleIds] again once [inputs] are there, or once each has been waited for long enough.
     *
     * At boot the clock reads 2019-01-01 until the network or GPS corrects it, the phone links
     * seconds after the ignition cycle and the GPS has no fix yet. Rules that read one of those
     * wait for it; the others ran already and are not held up. Abandoned if the ignition changes
     * meanwhile: a start-of-drive rule must not fire after the drive is over. Waits on elapsed
     * time, because the wall clock is precisely what jumps.
     */
    private fun waitForInputs(
        context: Context,
        trigger: String,
        eventReadings: Map<String, Any>,
        heldRules: List<Rule>,
        inputs: Set<Input>,
    ) {
        val ruleIds = heldRules.map { it.id }.toSet()
        val key = "$trigger ${ruleIds.sorted()} $eventReadings"
        if (!waiting.add(key)) {
            AppLogger.i(TAG, "$trigger already waiting for ${inputs.joinToString()} — repeat dropped")
            return
        }
        val ignition = EVHardware.getCurrentIgnitionState()
        AppLogger.i(TAG, "waiting for ${inputs.joinToString()} — ${ruleIds.size} $trigger rule(s) held")
        thread(name = "mg4-tasker-input-wait") {
            try {
                val start = SystemClock.elapsedRealtime()
                fun late() = inputs.filter {
                    missing(context, it, trigger, heldRules) && SystemClock.elapsedRealtime() - start < it.waitMs
                }
                while (late().isNotEmpty()) Thread.sleep(INPUT_POLL_MS)
                val waitedS = (SystemClock.elapsedRealtime() - start) / 1000
                if (EVHardware.getCurrentIgnitionState() != ignition) {
                    AppLogger.i(TAG, "ignition changed during the ${waitedS} s wait — $trigger rules dropped")
                    return@thread
                }
                val still = inputs.filter { missing(context, it, trigger, heldRules) }
                AppLogger.i(TAG, "after ${waitedS} s, ${if (still.isEmpty()) "inputs ready" else "still missing ${still.joinToString()}"} — running held $trigger rules")
                run(context, trigger, eventReadings, waited = ruleIds)
                if (Input.BLUETOOTH in still) {
                    // Free the key first: a fresh ignition must not be "repeat dropped" behind this.
                    waiting.remove(key)
                    rerunOnLateLink(context, trigger, eventReadings, heldRules, ignition, start)
                }
            } finally {
                waiting.remove(key)
            }
        }
    }

    /**
     * The phone linked after the Bluetooth wait gave up: on 2026-11-29 it took 6 min after boot,
     * and Profil had already run its "else". The held rules that read Bluetooth run once more when
     * a phone they name links, within [LATE_LINK_MS] of the wait's start and the same ignition.
     * Writes still pass the standstill gate, which defers them to the next stop when moving.
     */
    private fun rerunOnLateLink(
        context: Context,
        trigger: String,
        eventReadings: Map<String, Any>,
        heldRules: List<Rule>,
        ignition: Int,
        start: Long,
    ) {
        val btRules = heldRules.filter { Input.BLUETOOTH in inputsRead(it) }
        if (btRules.isEmpty()) return
        while (SystemClock.elapsedRealtime() - start < LATE_LINK_MS) {
            Thread.sleep(INPUT_POLL_MS)
            if (EVHardware.getCurrentIgnitionState() != ignition) return
            if (phoneAbsent(context, btRules)) continue
            val waitedS = (SystemClock.elapsedRealtime() - start) / 1000
            AppLogger.i(TAG, "phone linked ${waitedS} s after ignition — running ${btRules.size} held $trigger rule(s) again")
            run(context, trigger, eventReadings, waited = btRules.map { it.id }.toSet())
            return
        }
        AppLogger.i(TAG, "no phone linked within ${LATE_LINK_MS / 60_000} min — held $trigger rules stay on their first result")
    }

    private const val LATE_LINK_MS = 10 * 60_000L
}
