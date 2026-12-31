package com.evsuite.tasker.service

import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.evsuite.hardware.AppLogger
import com.evsuite.hardware.EVHardware
import com.evsuite.hardware.PhysicalButtonEventDecoder
import com.evsuite.hardware.VehicleWriteGate
import com.evsuite.tasker.model.RuleTrigger
import com.evsuite.tasker.store.AppState
import com.evsuite.tasker.store.PowerCycleStore
import com.evsuite.tasker.util.BtDevices
import com.evsuite.tasker.util.BtMessaging
import com.evsuite.tasker.util.CarLocation
import com.evsuite.tasker.util.DriveClock
import com.evsuite.tasker.util.ConditionTriggerDetector
import com.evsuite.tasker.util.Notifier
import com.evsuite.tasker.util.ParkTriggerDetector
import com.evsuite.tasker.vehicle.BtOnboard
import com.evsuite.tasker.vehicle.BtTracker
import com.evsuite.tasker.vehicle.DeferredWrites
import com.evsuite.tasker.vehicle.ProfileBridge
import com.evsuite.tasker.vehicle.RuleCycle
import com.evsuite.tasker.vehicle.VendorServices
import com.evsuite.hardware.catalog.ConditionType
import com.evsuite.hardware.catalog.SnapshotKeys
import com.evsuite.hardware.catalog.ValueKind
import com.evsuite.tasker.model.Snapshot
import com.evsuite.tasker.store.RuleStore
import kotlin.concurrent.thread

/**
 * EVTasker's own persistent vehicle service — this is what makes the app independent.
 *
 * It initialises EVHardware, listens for ignition directly (no EVProfile broadcast), and
 * on each RUN evaluates the rules and applies actions straight through EVHardware. It also
 * tracks connected Bluetooth devices for the context conditions.
 *
 * EVProfile is optional. When it is present the service warns once that two apps can write
 * the car (accepted concurrency risk), and the "apply profile" action becomes usable.
 */
class TaskerVehicleService : Service() {

    companion object {
        private const val TAG = "EVTasker.Vehicle"
        private const val TAG_BT = "EVTasker.Bt"
        // Hidden from the SDK: the head unit's own roles (HEADSET_CLIENT, A2DP_SINK), as BtDevices reads.
        private const val ACTION_HFP_CLIENT_STATE = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_A2DP_SINK_STATE = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"

        /** The maker's half stays, enough to tell two phones apart in a bundle; the rest goes. */
        internal fun maskMac(mac: String): String =
            mac.split(':').let { if (it.size == 6) it.take(3).joinToString(":") + ":XX:XX:XX" else "?" }
        /**
         * How often the moving car is asked which phones are still with it.
         *
         * Two binder reads (speed, connected devices) — cheap enough at this pace that the
         * drive is sampled several times before the first junction, and rare enough that a
         * long motorway leg costs nothing measurable.
         */
        private const val ONBOARD_SAMPLE_MS = 15_000L
        /** Gear has no portable push callback on every supported generation. Poll only in RUN. */
        private const val PARK_SAMPLE_MS = 500L
        /**
         * How often position rules are checked while in RUN. At 50 km/h the car covers ~70 m
         * between two looks — inside any radius worth writing — and each look is one cached
         * fix and one read of the rule store, no vehicle binder call.
         */
        private const val LOCATION_SAMPLE_MS = 5_000L
        private const val HARDKEY_ACTION = "com.saic.keyevent.hardkey.report"
        private const val SYSTEMUI_HARDKEY_ACTION = "com.android.systemui.ACTION_HARD_KEY_EVENT"
        const val HARDKEY_PERMISSION = "com.evsuite.tasker.permission.RECEIVE_HARDKEY"

        /**
         * Whether the ignition listener is live, for the diagnostic screen.
         *
         * Read from a flag rather than from ActivityManager: since API 26 the running-service
         * list only ever contains our own services anyway, and a flag set in the lifecycle
         * callbacks cannot report a service the system has already torn down.
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Takes the next presses instead of the rules, while a screen asks the driver to press
         * a button. Read on the main thread, where the receiver runs.
         *
         * A press made to name a button is not a request to run what that button is bound to.
         */
        @Volatile
        var buttonCapture: ((PhysicalButtonEventDecoder.Event) -> Unit)? = null

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TaskerVehicleService::class.java))
        }
    }

    private var ignitionListener: ((Int) -> Unit)? = null
    private var btReceiver: BroadcastReceiver? = null
    private var hardkeyReceiver: BroadcastReceiver? = null
    private val physicalButtons = PhysicalButtonEventDecoder()

    /** Last ignition transition acted on, so a re-asserted state does not re-run a cycle. */
    @Volatile
    private var lastTrigger: RuleTrigger? = null

    private val parkTrigger = ParkTriggerDetector()
    private val locationTrigger = ConditionTriggerDetector(ConditionType.LOCATION_WITHIN)
    private val driveTimeTrigger = ConditionTriggerDetector(ConditionType.DRIVE_DURATION)

    /** Stops an in-flight park sample from scheduling itself again after ignition-off. */
    @Volatile
    private var vehicleRunning = false

    /**
     * Off the main thread: sampling reads the car and the Bluetooth stack over binder, and
     * this service runs in the same process as the UI.
     */
    private val onboardThread = HandlerThread("mg4-tasker-onboard")
    private lateinit var onboardHandler: Handler
    private val onboardSampler = object : Runnable {
        override fun run() {
            BtOnboard.sample(this@TaskerVehicleService)
            // Same watchdog the Bluetooth sampling gets: a GPS subscription placed once at
            // boot dies with a provider that was off at the time, and nothing else would ever
            // ask again — the fix would stay null for the rest of the drive.
            CarLocation.ensureTracking(applicationContext)
            onboardHandler.postDelayed(this, ONBOARD_SAMPLE_MS)
        }
    }

    private val parkSampler = object : Runnable {
        override fun run() {
            if (!vehicleRunning) return
            if (parkTrigger.sample(EVHardware.isVehicleInPark())) {
                runRulesFor(RuleTrigger.GEAR_PARK, "Gear entered P")
            }
            if (vehicleRunning) onboardHandler.postDelayed(this, PARK_SAMPLE_MS)
        }
    }

    /**
     * Shares the park sampler's lifecycle and thread: RUN only, detectors reset at each edge.
     * Position and drive duration are both conditions that turn true mid-drive, read from
     * memory (a cached fix, [DriveClock]) with no vehicle binder call, so one loop serves both.
     */
    private val locationSampler = object : Runnable {
        override fun run() {
            if (!vehicleRunning) return
            val all = RuleStore(this@TaskerVehicleService).getAll().filter {
                it.enabled && !it.hasPhysicalButtonCondition
            }
            val fix = CarLocation.lastKnown(applicationContext)
            val atPlace = Snapshot(latitude = fix?.latitude, longitude = fix?.longitude)
            for (id in locationTrigger.sample(all.filter { it.firesOn == RuleTrigger.LOCATION }, atPlace)) {
                runRulesFor(RuleTrigger.LOCATION, "Position condition turned true", id)
            }
            val drive = Snapshot(
                readings = DriveClock.minutes()?.let { mapOf(SnapshotKeys.KEY_DRIVE_MINUTES to it) }.orEmpty()
            )
            for (id in driveTimeTrigger.sample(all.filter { it.firesOn == RuleTrigger.DRIVE_TIME }, drive)) {
                runRulesFor(RuleTrigger.DRIVE_TIME, "Drive duration condition turned true", id)
            }
            if (vehicleRunning) onboardHandler.postDelayed(this, LOCATION_SAMPLE_MS)
        }
    }

    /** RI-004: proves the head unit is still running, on the sampling thread. No wakelock. */
    private val heartbeat = object : Runnable {
        override fun run() {
            PowerCycleStore.heartbeat(applicationContext)
            onboardHandler.postDelayed(this, PowerCycleStore.HEARTBEAT_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.startInForeground(this)
        AppLogger.i(TAG, "onCreate — initialising vehicle layer")

        // The application context, captured deliberately. `getString` here would resolve on
        // the Service, and messageProvider is a field on a singleton in the shared library —
        // it would hold this Service, and everything it references, for the life of the
        // process. START_STICKY means the Service is destroyed and recreated; each
        // generation would be retained.
        val strings = applicationContext
        VehicleWriteGate.messageProvider = { decision ->
            when (decision) {
                VehicleWriteGate.Decision.REFUSED_MOVING        -> strings.getString(com.evsuite.tasker.R.string.verdict_moving)
                VehicleWriteGate.Decision.REFUSED_UNKNOWN_SPEED -> strings.getString(com.evsuite.tasker.R.string.verdict_unknown_speed)
                VehicleWriteGate.Decision.ALLOWED               -> null
            }
        }
        EVHardware.init(applicationContext)
        // The vendor audio helper is a separate bind, and without it every balance / fader /
        // tone / Bose / 3D / speed-volume write returns false with nothing in the log. It was
        // simply never requested here, which is why those six actions had never once worked
        // from a rule. A no-op on firmware that has no such helper.
        EVHardware.initAudio(applicationContext)
        // The vendor climate/charging/radio/telephony services, bound here so the first
        // ignition cycle already has them.
        VendorServices.connect(applicationContext)
        onboardThread.start()
        onboardHandler = Handler(onboardThread.looper)
        // The Bluetooth profile proxies answer on a callback, so the first question asked of
        // them cannot be answered. Asked for here, they are ready long before the first rule
        // cycle — which is the cycle that decides whose phone is on board.
        BtDevices.warmUp(applicationContext)
        // The message profile answers on the same kind of callback, and the rule that sends a
        // message is as unwilling to wait for it as the one that reads which phone is aboard.
        BtMessaging.warmUp(applicationContext)
        // Position, on the same footing as the Bluetooth proxies: a rule cycle reads a cached
        // fix and cannot wait for a lock, so the cache has to already be full when it runs.
        CarLocation.startTracking(applicationContext)
        registerBtReceiver()
        registerHardkeyReceiver()
        // Before the listener: the first beat after a restart is what closes the previous
        // cycle, and an OFF reported right away belongs to this one.
        heartbeat.run()
        registerIgnitionListener()
        // START_STICKY means this service can be recreated mid-drive. Waiting for the next
        // IGNITION_ON would then leave the whole drive unsampled, and every "phone on board"
        // rule unevaluable until the car had been switched off and on again.
        // IgnitionState, not CarIgnitionItem: getCurrentIgnitionState() answers on the AAOS
        // scale, where 2 means OFF — the very value CarIgnitionItem calls RUN. The mistake
        // was invisible while the property was unreadable on SWI68 and the comparison could
        // only ever be false; now that the reader falls back to Katman5, it would have
        // started sampling on a car that had just been switched off.
        if (EVHardware.getCurrentIgnitionState() == EVHardware.IgnitionState.ON) {
            startOnboardSampling()
            startParkSampling()
        }
        // No "EVProfile is also installed" notification here any more. It fired on every
        // service start on the cars where the two apps are meant to run together, and it said
        // less than the rule editor already does: the profile actions carry the coexistence
        // warning at the moment it matters, when one is picked.
        logEVProfilePresence()
        isRunning = true
    }

    /**
     * Re-asserted on every start, because a permission granted after boot changes what this
     * service may hold. MainActivity starts it again once position is granted: the foreground
     * types are re-declared with `location` in them, and the subscription that fills the fix
     * cache is armed without waiting for the next ignition.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifier.startInForeground(this)
        CarLocation.startTracking(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        ignitionListener?.let { EVHardware.unregisterVehicleConditionListener(it) }
        btReceiver?.let { runCatching { unregisterReceiver(it) } }
        hardkeyReceiver?.let { runCatching { unregisterReceiver(it) } }
        CarLocation.stopTracking(applicationContext)
        vehicleRunning = false
        onboardHandler.removeCallbacks(onboardSampler)
        onboardHandler.removeCallbacks(parkSampler)
        onboardHandler.removeCallbacks(locationSampler)
        onboardHandler.removeCallbacks(heartbeat)
        onboardThread.quitSafely()
    }

    private fun startOnboardSampling() {
        onboardHandler.removeCallbacks(onboardSampler)
        onboardHandler.post(onboardSampler)
    }

    private fun stopOnboardSampling() {
        onboardHandler.removeCallbacks(onboardSampler)
    }

    private fun startParkSampling() {
        if (vehicleRunning) return
        vehicleRunning = true
        onboardHandler.removeCallbacks(parkSampler)
        onboardHandler.removeCallbacks(locationSampler)
        onboardHandler.post {
            parkTrigger.reset()
            locationTrigger.reset()
            driveTimeTrigger.reset()
            if (vehicleRunning) {
                parkSampler.run()
                locationSampler.run()
            }
        }
    }

    private fun stopParkSampling() {
        if (!vehicleRunning) return
        vehicleRunning = false
        onboardHandler.removeCallbacks(parkSampler)
        onboardHandler.removeCallbacks(locationSampler)
        // Keep detector mutation on its sampling thread.
        onboardHandler.post {
            parkTrigger.reset()
            locationTrigger.reset()
            driveTimeTrigger.reset()
        }
    }

    private fun runRulesFor(trigger: RuleTrigger, event: String, ruleId: String? = null) {
        if (AppState.isAutomationEnabled(this)) {
            AppLogger.i(TAG, "$event → evaluating ${trigger.name} rules${ruleId?.let { " ($it)" }.orEmpty()}")
            thread(name = "mg4-tasker-cycle") { RuleCycle.run(this, trigger.name, ruleId = ruleId) }
        } else {
            AppLogger.i(TAG, "$event but automation disabled — ignored")
        }
    }

    /**
     * One listener, both transitions.
     *
     * The stream already carried OFF; the service simply stopped reading at RUN. Acting on
     * the other end costs no second listener, no bind and no polling — which is why the
     * switch-off trigger is free where a geofence or a battery threshold would not be.
     *
     * Repeats are ignored. The vehicle re-asserts its ignition state, and a rule that locked
     * the doors must not run four times because the bus said OFF four times.
     */
    private fun registerIgnitionListener() {
        val listener: (Int) -> Unit = { state ->
            // Park reads exist only while the vehicle is genuinely running. ACC/CRANK are
            // neither a new ignition-rule event nor permission to keep polling the gear.
            if (state == EVHardware.CarIgnitionItem.RUN) startParkSampling()
            else stopParkSampling()

            val trigger = when (state) {
                EVHardware.CarIgnitionItem.RUN -> RuleTrigger.IGNITION_ON
                EVHardware.CarIgnitionItem.OFF -> RuleTrigger.IGNITION_OFF
                else -> null
            }
            if (trigger != null && trigger != lastTrigger) {
                // The first transition this process sees may be a car that was already
                // running when the service restarted: that drive goes on, it does not restart.
                val firstSeen = lastTrigger == null
                lastTrigger = trigger
                // The onboard set is cleared when the next drive starts, not when this one
                // ends: the IGNITION_OFF rules are precisely the ones that want to know
                // whose phone made the trip, and they evaluate on a thread of their own.
                if (trigger == RuleTrigger.IGNITION_ON) {
                    // Same transition, no second listener: the drive's clock starts where the
                    // onboard sampling does.
                    if (!(firstSeen && DriveClock.resume(applicationContext))) {
                        DriveClock.start(applicationContext)
                    }
                    BtOnboard.reset()
                    startOnboardSampling()
                } else {
                    stopOnboardSampling()
                    // A write queued during the drive belongs to that drive.
                    DeferredWrites.clear()
                    PowerCycleStore.ignitionOff(applicationContext)
                    DriveClock.end(applicationContext)
                }
                runRulesFor(trigger, "Ignition $state")
            }
        }
        ignitionListener = listener
        EVHardware.registerVehicleConditionListener(listener)
    }

    private fun registerBtReceiver() {
        btReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val mac = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.address ?: return
                when (intent.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> BtTracker.add(mac)
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> BtTracker.remove(mac)
                }
                // As MG4Link's BluetoothLinkWatch: every link change, timed from boot, so a bundle
                // shows when the phone really came (6 min after boot on 2026-11-29).
                AppLogger.i(TAG_BT, "link ${linkName(intent)} ${maskMac(mac)} at boot + ${SystemClock.elapsedRealtime() / 1000} s")
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(ACTION_HFP_CLIENT_STATE)
            addAction(ACTION_A2DP_SINK_STATE)
        }
        ContextCompat.registerReceiver(this, btReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** "acl up", "hfp-client 2" (BluetoothProfile.STATE_*), and so on. */
    private fun linkName(intent: Intent): String = when (intent.action) {
        BluetoothDevice.ACTION_ACL_CONNECTED -> "acl up"
        BluetoothDevice.ACTION_ACL_DISCONNECTED -> "acl down"
        ACTION_HFP_CLIENT_STATE -> "hfp-client ${intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)}"
        ACTION_A2DP_SINK_STATE -> "a2dp-sink ${intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)}"
        else -> intent.action.orEmpty()
    }

    /** A single press waiting to see whether a second one follows, per button. */
    private val pendingShortPresses = mutableMapOf<Int, Runnable>()

    private val buttonHandler = Handler(Looper.getMainLooper())

    /**
     * Runs the rules a press addresses — after a pause, when a double tap is still possible.
     *
     * The press is released before anyone can know whether a second one is coming, so a
     * double tap necessarily produces a SHORT and then a DOUBLE. Firing both would run the
     * single-press rule every time the driver taps twice, which is not what either rule says.
     *
     * So a SHORT waits out the double-tap window — but **only when a rule is actually armed on
     * that button's double tap**. Delaying every press to serve a rule nobody wrote would make
     * every button in the car feel slow, and the delay is only worth its cost where it prevents
     * a wrong rule from running.
     */
    private fun dispatchButton(event: PhysicalButtonEventDecoder.Event) {
        if (event.press == PhysicalButtonEventDecoder.Press.DOUBLE) {
            pendingShortPresses.remove(event.keyId)?.let { buttonHandler.removeCallbacks(it) }
            runButtonCycle(event)
            return
        }
        if (event.press == PhysicalButtonEventDecoder.Press.SHORT && isDoubleTapArmed(event.keyId)) {
            pendingShortPresses.remove(event.keyId)?.let { buttonHandler.removeCallbacks(it) }
            val pending = Runnable {
                pendingShortPresses.remove(event.keyId)
                runButtonCycle(event)
            }
            pendingShortPresses[event.keyId] = pending
            buttonHandler.postDelayed(pending, PhysicalButtonEventDecoder.DOUBLE_TAP_MS)
            return
        }
        runButtonCycle(event)
    }

    /**
     * Whether any enabled rule waits on a double tap of the key [keyId].
     *
     * Read per press rather than cached: rules change while the service lives, and a stale
     * answer here either delays a press for nothing or defeats a rule the user just wrote.
     */
    private fun isDoubleTapArmed(keyId: Int): Boolean =
        RuleStore(this).getAll().any { rule ->
            rule.enabled && rule.branches.any { branch ->
                branch.conditions.any {
                    it.type.spec.kind == ValueKind.PHYSICAL_BUTTON &&
                        it.text == PhysicalButtonEventDecoder.Press.DOUBLE.name &&
                        it.number.toInt() == keyId
                }
            }
        }

    private fun runButtonCycle(event: PhysicalButtonEventDecoder.Event) {
        val pressedAt = SystemClock.elapsedRealtime()
        thread(name = "mg4-tasker-button-cycle") {
            RuleCycle.run(this, RuleCycle.PHYSICAL_BUTTON, event.readings(), pressedAt = pressedAt)
        }
    }

    /**
     * The R69 OEM apps read these exact extras from this broadcast. The action itself is
     * unprotected, so the receiver requires a signature permission from its sender.
     */
    private fun registerHardkeyReceiver() {
        hardkeyReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val keyCode = intent.getIntExtra("android.intent.extra.hardkey.keycode", -1)
                    .takeIf { it >= 0 }
                    ?: intent.getIntExtra("KEY_CODE", -1).takeIf { it >= 0 }
                    ?: intent.getIntExtra("keycode", -1).takeIf { it >= 0 }
                    ?: intent.getIntExtra("keyCode", -1)
                val down = intent.getBooleanExtra("android.intent.extra.hardkey.down", false) ||
                    intent.getBooleanExtra("DOWN", false) ||
                    intent.getBooleanExtra("down", false)
                val longPress = intent.getBooleanExtra("android.intent.extra.hardkey.longpress", false) ||
                    intent.getBooleanExtra("LONG_PRESS", false) ||
                    intent.getBooleanExtra("longpress", false)
                val source = if (intent.action == SYSTEMUI_HARDKEY_ACTION) {
                    PhysicalButtonEventDecoder.Source.SYSTEM_UI
                } else {
                    PhysicalButtonEventDecoder.Source.HARDKEY_REPORT
                }
                val event = physicalButtons.accept(keyCode, down, longPress, source = source) ?: return
                AppLogger.i(TAG, "Physical button ${event.value} ($source $keyCode)")
                buttonCapture?.let { it(event); return }
                if (AppState.isAutomationEnabled(this@TaskerVehicleService)) dispatchButton(event)
            }
        }
        ContextCompat.registerReceiver(
            this,
            hardkeyReceiver,
            IntentFilter().apply { addAction(HARDKEY_ACTION); addAction(SYSTEMUI_HARDKEY_ACTION) },
            HARDKEY_PERMISSION,
            null,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    /** Kept in the log — the exported debug report still has to say which apps share the car. */
    private fun logEVProfilePresence() {
        val pkg = ProfileBridge.installedPackage(this) ?: return
        AppLogger.i(TAG, "EVProfile present ($pkg) — both apps can write the vehicle")
    }
}
