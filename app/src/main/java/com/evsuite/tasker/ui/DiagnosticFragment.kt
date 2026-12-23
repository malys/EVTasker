package com.evsuite.tasker.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.evsuite.hardware.GlassCalibration
import com.evsuite.hardware.GlassEvidence
import com.evsuite.hardware.GlassMotion
import com.evsuite.hardware.GlassProbe
import com.evsuite.hardware.catalog.ActionType
import com.evsuite.hardware.catalog.ConditionType
import com.evsuite.hardware.catalog.ValueKind
import com.evsuite.hardware.probe.VendorSurfaceProbe
import com.evsuite.hardware.probe.VendorSurfaceRules
import com.evsuite.hardware.saic.SaicVehicleControl
import com.evsuite.tasker.R
import com.evsuite.tasker.bridge.BridgeContract
import com.evsuite.tasker.databinding.FragmentDiagnosticBinding
import com.evsuite.tasker.databinding.ItemDiagnosticBinding
import com.evsuite.tasker.databinding.ItemDiagnosticHeaderBinding
import com.evsuite.tasker.debug.DebugReport
import com.evsuite.tasker.debug.DiagnosticProbe
import com.evsuite.tasker.debug.Diagnostics
import com.evsuite.tasker.debug.SurfaceCaptures
import com.evsuite.tasker.store.SupportChecker
import com.evsuite.tasker.store.SupportStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date
import java.text.DateFormatSymbols
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * What EVTasker can actually do on THIS vehicle, right now.
 *
 * The catalogue is wider than any single firmware, and several things outside the catalogue
 * also stop a rule: the vehicle service not running, notifications silenced, no speech
 * engine, the standstill gate closed because speed is unreadable. Every one of those used to
 * surface only as "my rule does not work".
 *
 * So the screen reports one verdict per condition and per action, produced by [Diagnostics]
 * from the same evaluator and the same pre-write checks the engine uses — an entry marked OK
 * here is one the engine will not refuse. The whole picture, plus the rules, the history, the
 * log and any crash, exports to a file for debugging off the car.
 */
class DiagnosticFragment : Fragment() {

    private var _binding: FragmentDiagnosticBinding? = null
    private val binding get() = _binding!!

    /** Kept so Export writes the picture the user is looking at, not a second, different one. */
    private var report: DiagnosticProbe.Report? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?): View {
        _binding = FragmentDiagnosticBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.diagList.layoutManager = LinearLayoutManager(requireContext())
        binding.refreshButton.setOnClickListener { load() }
        binding.exportButton.setOnClickListener { export() }
        binding.checkSupportButton.setOnClickListener { checkSupport() }
        binding.glassProbeButton.setOnClickListener { confirmGlassProbe() }
        binding.glassCalibrateButton.setOnClickListener { pickGlassCalibration() }
        binding.surfaceBeforeButton.setOnClickListener { captureSurface(before = true) }
        binding.surfaceAfterButton.setOnClickListener { captureSurface(before = false) }
        binding.surfaceAfterButton.isEnabled = SurfaceCaptures.before != null
        load()
        showSupport()
        showGlass()
    }

    /** Shows the stored support summary; the check itself runs off the main thread. */
    private fun showSupport() {
        val ctx = requireContext()
        val conds = SupportStore.supportedConditions(ctx)
        if (conds == null) {
            binding.supportStatus.setText(R.string.diag_support_never)
            return
        }
        val acts = SupportStore.supportedActions(ctx) ?: emptySet()
        val gen = SupportStore.lastCheck(ctx)?.gen ?: getString(R.string.diag_support_unknown)
        binding.supportStatus.text =
            getString(R.string.diag_support_summary, conds.size, acts.size) +
                " · " + getString(R.string.diag_support_gen, gen)
    }

    private fun checkSupport() {
        binding.supportStatus.setText(R.string.diag_support_checking)
        val appCtx = requireContext().applicationContext
        thread(name = "mg4-tasker-support-check") {
            SupportChecker.refresh(appCtx)
            // The cache is one of the things the diagnostic judges, so the whole probe is
            // re-run: leaving the screen contradicting the cache it just rewrote is exactly
            // the kind of mismatch this screen exists to remove.
            val fresh = DiagnosticProbe.run(appCtx)
            Handler(Looper.getMainLooper()).post {
                if (_binding != null) { showSupport(); render(fresh) }
            }
        }
    }

    // ── The glass ────────────────────────────────────────────────────────────
    //
    // Which of the eight commands raises a window is written down nowhere, no head-unit
    // application sends one, and the vendor service reports success whatever it is given —
    // so the window actions ship refused (ActionType.writeProven). That is a statement about
    // what the project knows, and it can only ever be settled on a car. This is the car.

    private fun showGlass() {
        val proof = GlassEvidence.proof
        binding.glassStatus.text = if (proof == null) {
            getString(R.string.diag_glass_unknown)
        } else {
            getString(
                R.string.diag_glass_proven,
                proof.openCommand,
                proof.closeCommand,
                DateFormat.getDateInstance(DateFormat.MEDIUM)
                    .format(Date(proof.observedAtMillis))
            )
        }
        // Once proven there is nothing left to probe; what is left is the way back out, for a
        // proof that turns out to be wrong on this car.
        binding.glassProbeButton.setText(
            if (proof == null) R.string.diag_glass_probe else R.string.diag_glass_forget
        )

        // Calibration moves the glass with the probed commands, so it waits for the proof.
        binding.glassCalibrateButton.isEnabled = proof != null
        val set = SaicVehicleControl.Window.entries.mapNotNull { w ->
            GlassCalibration.get(w)?.let { (open, close) ->
                getString(R.string.diag_glass_calibration_entry, getString(glassName(w)), seconds(open), seconds(close))
            }
        }
        binding.glassCalibrationStatus.text = if (set.isEmpty()) {
            getString(R.string.diag_glass_calibration_default, seconds(GlassCalibration.DEFAULT_MS))
        } else {
            getString(R.string.diag_glass_calibration_set, set.joinToString("; "))
        }
    }

    private fun seconds(ms: Long) = "%.1f".format(ms / 1000.0)

    private fun glassName(w: SaicVehicleControl.Window): Int = when (w) {
        SaicVehicleControl.Window.DRIVER -> com.evsuite.hardware.R.string.act_window_driver
        SaicVehicleControl.Window.PASSENGER -> com.evsuite.hardware.R.string.act_window_passenger
        SaicVehicleControl.Window.REAR_LEFT -> com.evsuite.hardware.R.string.act_window_rear_left
        SaicVehicleControl.Window.REAR_RIGHT -> com.evsuite.hardware.R.string.act_window_rear_right
    }

    // ── Window travel times (CR-055) ─────────────────────────────────────────
    //
    // The driver opens a closed window from here and taps the moment it stops, then the same
    // for closing. The glass moves only while GlassMotion keeps pulsing, so every way out —
    // a tap, "Stop", the car moving, 15 s passing, the app dying — stops it where it is.

    private fun pickGlassCalibration() {
        val windows = SaicVehicleControl.Window.entries
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.diag_glass_cal_pick_title)
            .setItems(windows.map { getString(glassName(it)) }.toTypedArray()) { _, which ->
                confirmCalibrationStep(windows[which], open = true)
            }
            .setNeutralButton(R.string.diag_glass_cal_reset) { _, _ ->
                GlassCalibration.clear(requireContext())
                showGlass()
            }
            .setNegativeButton(R.string.editor_cancel, null)
            .show()
    }

    private fun confirmCalibrationStep(w: SaicVehicleControl.Window, open: Boolean) {
        val name = getString(glassName(w))
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(if (open) R.string.diag_glass_cal_open_title else R.string.diag_glass_cal_close_title, name))
            .setMessage(if (open) R.string.diag_glass_cal_open_msg else R.string.diag_glass_cal_close_msg)
            .setNegativeButton(R.string.editor_cancel, null)
            .setPositiveButton(R.string.diag_glass_cal_start) { _, _ -> runCalibrationStep(w, open) }
            .show()
    }

    private fun runCalibrationStep(w: SaicVehicleControl.Window, open: Boolean) {
        val appCtx = requireContext().applicationContext
        val reached = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val running = MaterialAlertDialogBuilder(requireContext())
            .setMessage(if (open) R.string.diag_glass_cal_running_open else R.string.diag_glass_cal_running_close)
            .setCancelable(false)
            .setPositiveButton(if (open) R.string.diag_glass_cal_stop_open else R.string.diag_glass_cal_stop_close) { _, _ ->
                reached.set(true)
            }
            .setNegativeButton(R.string.diag_glass_cal_abort) { _, _ -> aborted.set(true) }
            .show()
        thread(name = "mg4-tasker-glass-calibration") {
            val ms = GlassMotion.measure(w, open) { reached.get() || aborted.get() }
            val recorded = ms != null && reached.get() && !aborted.get()
            if (recorded) GlassCalibration.record(appCtx, w, open, ms!!)
            Handler(Looper.getMainLooper()).post {
                // Still up when the move ended on its own: the gate refused or 15 s passed.
                runCatching { if (running.isShowing) running.dismiss() }
                if (_binding == null) return@post
                showGlass()
                when {
                    aborted.get() -> Unit
                    !recorded -> MaterialAlertDialogBuilder(requireContext())
                        .setMessage(R.string.diag_glass_cal_failed)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    open -> confirmCalibrationStep(w, open = false)
                    else -> {
                        val (o, c) = GlassCalibration.get(w) ?: return@post
                        MaterialAlertDialogBuilder(requireContext())
                            .setMessage(getString(R.string.diag_glass_cal_done, getString(glassName(w)), seconds(o), seconds(c)))
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
            }
        }
    }

    /**
     * The window moves on its own for about a minute, so this asks first — and says what to
     * check before it does, because the danger is a hand on the glass, not a wrong setting.
     */
    private fun confirmGlassProbe() {
        if (GlassEvidence.proof != null) {
            GlassEvidence.clear(requireContext())
            showGlass()
            load()
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.diag_glass_warn_title)
            .setMessage(R.string.diag_glass_warn)
            .setNegativeButton(R.string.editor_cancel, null)
            .setPositiveButton(R.string.diag_glass_warn_go) { _, _ -> runGlassProbe() }
            .show()
    }

    private fun runGlassProbe() {
        binding.glassStatus.setText(R.string.diag_glass_running)
        binding.glassProbeButton.isEnabled = false
        val appCtx = requireContext().applicationContext
        // Two commands, a few seconds of travel each, twice: blocking work that has no
        // business anywhere near the main thread.
        thread(name = "mg4-tasker-glass-probe") {
            val result = GlassProbe.run(SaicVehicleControl.Window.DRIVER)
            if (result.proven) {
                GlassEvidence.record(appCtx, result.openCommand!!, result.closeCommand!!)
            }
            Handler(Looper.getMainLooper()).post {
                if (_binding == null) return@post
                binding.glassProbeButton.isEnabled = true
                showGlass()
                showGlassResult(result)
                // The verdict for five actions just changed; the list under it must not keep
                // saying otherwise.
                if (result.proven) load()
            }
        }
    }

    private fun showGlassResult(result: GlassProbe.Result) {
        val body = when {
            result.proven -> getString(
                R.string.diag_glass_result_proven, result.openCommand, result.closeCommand
            )
            result.refusal == GlassProbe.Refusal.NOT_STOPPED ->
                getString(R.string.diag_glass_result_not_stopped)
            result.refusal == GlassProbe.Refusal.IGNITION_NOT_RUN ->
                getString(R.string.diag_glass_result_ignition)
            result.refusal == GlassProbe.Refusal.UNREADABLE ->
                getString(R.string.diag_glass_result_unreadable)
            result.refusal == GlassProbe.Refusal.ONE_DIRECTION_ONLY -> getString(
                R.string.diag_glass_result_one_way,
                result.openCommand?.let { getString(R.string.diag_glass_result_open, it) }
                    ?: getString(R.string.diag_glass_result_close, result.closeCommand ?: -1)
            )
            else -> getString(R.string.diag_glass_result_nothing)
        }
        // Every command with what the glass did, so a probe that found nothing still leaves
        // something to read rather than a bare "no".
        val steps = result.attempts.joinToString(", ") { "${it.command}: ${it.before}→${it.after}%" }
        val message = buildString {
            append(body)
            if (steps.isNotEmpty()) {
                append("\n\n")
                append(getString(R.string.diag_glass_result_steps, steps))
            }
            // A window left open outranks the verdict: it is the one thing here the driver
            // has to act on before walking away.
            if (result.attempts.isNotEmpty() && !result.restored) {
                append("\n\n")
                append(getString(R.string.diag_glass_result_left_open))
            }
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.diag_glass_result_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ── Vendor surface (CR-045, CR-046) ──────────────────────────────────────
    //
    // Read everything, let the driver flip one setting on the car's own screen, read again:
    // the export lists what changed. Getters only — VendorSurfaceRules refuses every setter.

    private fun captureSurface(before: Boolean) {
        binding.surfaceStatus.setText(R.string.diag_surface_running)
        binding.surfaceBeforeButton.isEnabled = false
        binding.surfaceAfterButton.isEnabled = false
        // Up to VendorSurfaceProbe.BUDGET_MS of binder reads.
        thread(name = "mg4-tasker-surface") {
            // A throw on this thread would take the app down; a failed capture is a value too.
            val values = runCatching { VendorSurfaceProbe.capture() }
                .getOrElse { mapOf("capture" to "ERR ${it.javaClass.simpleName}") }
            if (before) {
                SurfaceCaptures.before = values
                SurfaceCaptures.after = null
            } else {
                SurfaceCaptures.after = values
            }
            val changed = SurfaceCaptures.before?.let { VendorSurfaceRules.diff(it, values).size } ?: 0
            Handler(Looper.getMainLooper()).post {
                if (_binding == null) return@post
                binding.surfaceBeforeButton.isEnabled = true
                binding.surfaceAfterButton.isEnabled = true
                binding.surfaceStatus.text =
                    if (before) getString(R.string.diag_surface_before_done, values.size)
                    else getString(R.string.diag_surface_after_done, values.size, changed)
            }
        }
    }

    private fun load() {
        binding.summaryStatus.setText(R.string.diag_reading)
        binding.bridgeHint.visibility = View.GONE
        binding.exportButton.isEnabled = false

        // The probe blocks: reflection, system properties, and a bind to EVProfile with a
        // timeout. Never on the main thread.
        val appCtx = requireContext().applicationContext
        thread(name = "mg4-tasker-diag") {
            val fresh = DiagnosticProbe.run(appCtx)
            Handler(Looper.getMainLooper()).post { if (_binding != null) render(fresh) }
        }
    }

    private fun render(fresh: DiagnosticProbe.Report) {
        report = fresh
        binding.exportButton.isEnabled = true

        // The report keeps every catalogue entry, the screen shows the ones the user can
        // pick: a duplicate the picker never offers ([CatalogVisibility]) would otherwise
        // appear here as a second radio and a second call entry.
        val actions = fresh.actions.filterNot {
            ActionType.valueOf(it.name) in CatalogVisibility.hiddenActions
        }
        // Counted from the rows actually listed, so the summary and the list cannot
        // disagree over an entry that is not on screen.
        val blockedActions = actions.count { !it.ok }
        val blocked = fresh.blockedConditions + blockedActions
        binding.summaryStatus.text =
            if (blocked == 0) getString(R.string.diag_summary_ok)
            else getString(R.string.diag_summary_blocked, fresh.blockedConditions, blockedActions)
        binding.summaryStatus.setTextColor(color(blocked == 0))

        binding.bridgeHint.visibility =
            if (fresh.capabilities.vehicleLayerReady) View.GONE else View.VISIBLE

        val rows = buildList {
            add(Row.Header(getString(R.string.diag_section_env)))
            fresh.environment.forEach { add(Row.Item(envLabel(it.id), envValue(it), it.ok)) }

            add(Row.Header(getString(R.string.diag_section_conditions)))
            fresh.conditions.forEach { entry ->
                val type = ConditionType.valueOf(entry.name)
                add(Row.Item(getString(type.labelRes), conditionValue(type, entry), entry.ok))
            }

            add(Row.Header(getString(R.string.diag_section_actions)))
            actions.forEach { entry ->
                val type = ActionType.valueOf(entry.name)
                add(Row.Item(actionLabel(type), actionValue(entry), entry.ok))
            }
        }
        binding.diagList.adapter = Adapter(rows)
    }

    // -------------------------------------------------------------------------
    // Export
    // -------------------------------------------------------------------------

    private fun export() {
        val shown = report ?: return
        StorageBrowserDialog.stickOrPickFolder(requireContext(), R.string.rules_export_pick) { dir ->
            val appCtx = requireContext().applicationContext
            // Rules, history and the log are all read while building the file: keep the
            // whole thing off the main thread.
            thread(name = "mg4-tasker-diag-export") {
                val file = DebugReport.export(appCtx, shown, dir)
                Handler(Looper.getMainLooper()).post {
                    if (_binding == null) return@post
                    Toast.makeText(
                        requireContext(),
                        if (file == null) getString(R.string.diag_export_failed)
                        else getString(R.string.diag_export_ok, file.absolutePath),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Rendering
    // -------------------------------------------------------------------------

    private val Diagnostics.Entry.ok get() = status == Diagnostics.Status.OK

    private fun envLabel(id: DiagnosticProbe.Env): String = getString(
        when (id) {
            DiagnosticProbe.Env.VEHICLE_LAYER -> R.string.diag_env_layer
            DiagnosticProbe.Env.VEHICLE_SERVICE -> R.string.diag_env_service
            DiagnosticProbe.Env.AUTOMATION -> R.string.diag_env_automation
            DiagnosticProbe.Env.NOTIFICATIONS -> R.string.diag_env_notifications
            DiagnosticProbe.Env.STANDSTILL_GATE -> R.string.diag_env_gate
            DiagnosticProbe.Env.SUPPORT_CACHE -> R.string.diag_env_cache
            DiagnosticProbe.Env.EVPROFILE -> R.string.diag_env_evprofile
            DiagnosticProbe.Env.TTS -> R.string.diag_env_tts
            DiagnosticProbe.Env.BLUETOOTH -> R.string.diag_env_bluetooth
            DiagnosticProbe.Env.VENDOR_SERVICES -> R.string.diag_env_vendor
            DiagnosticProbe.Env.MESSAGING -> R.string.diag_env_messaging
            DiagnosticProbe.Env.LOCATION -> R.string.diag_env_location
            DiagnosticProbe.Env.WRITE_THRESHOLD -> R.string.diag_env_threshold
            DiagnosticProbe.Env.GLASS_AND_LOCKS -> R.string.diag_env_glass
            DiagnosticProbe.Env.EXTERIOR_LIGHTS -> R.string.diag_env_lights
            DiagnosticProbe.Env.FRONT_DOORS -> R.string.diag_env_doors
            DiagnosticProbe.Env.CLIMATE_ZONES -> R.string.diag_env_climate_zones
            DiagnosticProbe.Env.RADIO_STATE -> R.string.diag_env_radio_state
            DiagnosticProbe.Env.OEM_SCREENS -> R.string.diag_env_oem_screens
            DiagnosticProbe.Env.POWER_CYCLE -> R.string.diag_env_power_cycle
        }
    )

    private fun envValue(check: DiagnosticProbe.EnvCheck): String {
        // The connected MACs are the value, not a decoration: comparing them with the one a
        // rule names is the whole point of the row.
        if (check.id == DiagnosticProbe.Env.BLUETOOTH) {
            return if (!check.ok) getString(R.string.diag_bt_off) else check.detail
        }
        // These three carry their answer in the detail — a bound-service list, a position,
        // a speed. Mapping them to a yes/no string would throw away what makes them useful.
        if (check.id in DETAIL_ROWS) return check.detail
        return getString(envValueRes(check))
    }

    private fun envValueRes(check: DiagnosticProbe.EnvCheck): Int = (
        when (check.id) {
            DiagnosticProbe.Env.VEHICLE_LAYER ->
                if (check.ok) R.string.diag_state_ready else R.string.diag_state_not_ready
            DiagnosticProbe.Env.VEHICLE_SERVICE ->
                if (check.ok) R.string.diag_state_running else R.string.diag_state_stopped
            DiagnosticProbe.Env.AUTOMATION, DiagnosticProbe.Env.NOTIFICATIONS ->
                if (check.ok) R.string.value_enabled else R.string.value_disabled
            DiagnosticProbe.Env.STANDSTILL_GATE -> gateLabel(check.detail)
            DiagnosticProbe.Env.SUPPORT_CACHE ->
                if (check.ok) R.string.diag_cache_ok else R.string.diag_cache_stale
            // EVProfile is reported, never judged: absent is the normal, supported case.
            DiagnosticProbe.Env.EVPROFILE ->
                if (check.detail == DiagnosticProbe.EVPROFILE_INSTALLED) R.string.diag_installed
                else R.string.diag_absent
            DiagnosticProbe.Env.TTS ->
                if (check.ok) R.string.diag_installed else R.string.diag_absent
            // Rendered by envValue() from the detail — never reached.
            DiagnosticProbe.Env.BLUETOOTH,
            DiagnosticProbe.Env.VENDOR_SERVICES,
            DiagnosticProbe.Env.MESSAGING,
            DiagnosticProbe.Env.LOCATION,
            DiagnosticProbe.Env.WRITE_THRESHOLD,
            DiagnosticProbe.Env.GLASS_AND_LOCKS,
            DiagnosticProbe.Env.EXTERIOR_LIGHTS,
            DiagnosticProbe.Env.FRONT_DOORS,
            DiagnosticProbe.Env.CLIMATE_ZONES,
            DiagnosticProbe.Env.RADIO_STATE,
            DiagnosticProbe.Env.OEM_SCREENS,
            DiagnosticProbe.Env.POWER_CYCLE -> R.string.diag_bt_off
        }
    )

    private fun gateLabel(verdict: String) = when (verdict) {
        BridgeContract.VERDICT_ALLOWED -> R.string.verdict_allowed
        BridgeContract.VERDICT_MOVING -> R.string.verdict_moving
        else -> R.string.verdict_unknown_speed
    }

    private fun conditionValue(type: ConditionType, entry: Diagnostics.Entry): String {
        if (!entry.ok) return reason(entry)
        val raw = entry.value ?: return getString(R.string.diag_state_ready)
        val text = when {
            type == ConditionType.TIME_OF_DAY ->
                (raw as? Int)?.let { "%02d:%02d".format(it / 60, it % 60) }
            type == ConditionType.DAY_OF_WEEK ->
                (raw as? Int)?.let { DateFormatSymbols().weekdays.getOrNull(it) }
            type == ConditionType.ANY_BT_CONNECTED ->
                getString(if (raw == true) R.string.diag_value_yes else R.string.diag_value_no)
            type == ConditionType.BT_DEVICE_CONNECTED ||
                type == ConditionType.BT_DEVICE_ONBOARD ||
                type == ConditionType.BT_DEVICE_HANDSFREE ->
                (raw as? String)?.ifBlank { getString(R.string.diag_value_none) }
            type.spec.kind == ValueKind.BOOL ->
                getString(if (raw == true) R.string.value_enabled else R.string.value_disabled)
            type.spec.kind == ValueKind.NUMBER -> {
                val unit = type.spec.unitRes.takeIf { it != 0 }?.let { " " + getString(it) } ?: ""
                "$raw$unit"
            }
            type.spec.kind == ValueKind.ENUM -> enumLabel(type, raw)
            else -> raw.toString()
        } ?: raw.toString()
        return text + hiddenSuffix(entry)
    }

    /**
     * The raw code is kept next to the label: an unexpected integer is the sign of a firmware
     * that does not use the same values, which is exactly what someone comes here to find.
     */
    private fun enumLabel(type: ConditionType, raw: Any): String? {
        if (raw is String) return raw
        val value = raw as? Int ?: return null
        val label = type.spec.options.firstOrNull { it.value == value }?.let { getString(it.labelRes) }
        return if (label != null) "$label ($value)" else value.toString()
    }

    /** Same wording as the picker: tuning a station also switches the source to the radio. */
    private fun actionLabel(type: ActionType): String =
        if (type == ActionType.TUNE_RADIO) getString(R.string.editor_tune_and_play_radio)
        else getString(type.labelRes)

    private fun actionValue(entry: Diagnostics.Entry): String =
        if (entry.ok) getString(R.string.diag_action_ready) + hiddenSuffix(entry) else reason(entry)

    /** Usable but not offered in the editor: only an imported rule can still reach it. */
    private fun hiddenSuffix(entry: Diagnostics.Entry): String =
        if (entry.hidden) " · " + getString(R.string.diag_hidden) else ""

    private fun reason(entry: Diagnostics.Entry): String = getString(
        when (entry.reason) {
            Diagnostics.Reason.NOT_READABLE -> R.string.diag_reason_not_readable
            Diagnostics.Reason.BLUETOOTH_OFF -> R.string.diag_reason_bluetooth_off
            Diagnostics.Reason.NO_VENDOR_SERVICE -> R.string.diag_reason_vendor
            Diagnostics.Reason.NO_MESSAGING_PHONE -> R.string.diag_reason_no_messaging
            Diagnostics.Reason.NO_MESSAGING_PROFILE -> R.string.diag_reason_no_messaging_profile
            Diagnostics.Reason.NO_NAVIGATION_APP -> R.string.diag_reason_no_navigation
            Diagnostics.Reason.NO_LOCATION -> R.string.diag_reason_no_location
            Diagnostics.Reason.WEATHER_UNANSWERED -> R.string.diag_reason_weather_unanswered
            Diagnostics.Reason.CLOCK_UNSET -> R.string.diag_reason_clock_unset
            Diagnostics.Reason.NOT_DRIVEN_YET -> R.string.diag_reason_not_driven_yet
            Diagnostics.Reason.NO_HANDSFREE_INFO -> R.string.diag_reason_no_handsfree
            Diagnostics.Reason.LAYER_NOT_READY -> R.string.diag_reason_layer
            Diagnostics.Reason.GATE_MOVING -> R.string.verdict_moving
            Diagnostics.Reason.GATE_UNKNOWN_SPEED -> R.string.verdict_unknown_speed
            Diagnostics.Reason.UNSUPPORTED_FIRMWARE -> R.string.diag_reason_firmware
            Diagnostics.Reason.WRITE_UNPROVEN -> R.string.diag_reason_write_unproven
            Diagnostics.Reason.NO_EVPROFILE -> R.string.diag_reason_no_evprofile
            Diagnostics.Reason.EVPROFILE_UNREACHABLE -> R.string.verdict_no_bridge
            Diagnostics.Reason.NO_TTS_ENGINE -> R.string.diag_reason_no_tts
            Diagnostics.Reason.NOTIFICATIONS_OFF -> R.string.diag_reason_notifications
            Diagnostics.Reason.NONE -> R.string.diag_action_ready
        }
    )

    private fun color(ok: Boolean) =
        ContextCompat.getColor(requireContext(), if (ok) R.color.ev_ok else R.color.ev_error)

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    // -------------------------------------------------------------------------

    private sealed interface Row {
        data class Header(val title: String) : Row
        data class Item(val label: String, val value: String, val ok: Boolean) : Row
    }

    private inner class Adapter(private val rows: List<Row>) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        inner class HeaderHolder(val binding: ItemDiagnosticHeaderBinding) :
            RecyclerView.ViewHolder(binding.root)

        inner class ItemHolder(val binding: ItemDiagnosticBinding) :
            RecyclerView.ViewHolder(binding.root)

        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) =
            if (rows[position] is Row.Header) TYPE_HEADER else TYPE_ITEM

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                HeaderHolder(ItemDiagnosticHeaderBinding.inflate(inflater, parent, false))
            } else {
                ItemHolder(ItemDiagnosticBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> (holder as HeaderHolder).binding.diagHeader.text = row.title
                is Row.Item -> (holder as ItemHolder).binding.let {
                    it.diagLabel.text = row.label
                    it.diagValue.text = row.value
                    // Colour is never the only carrier: the value text always says what happened.
                    it.diagValue.setTextColor(color(row.ok))
                }
            }
        }
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ITEM = 1

        /** Environment rows whose value is the detail string itself. */
        val DETAIL_ROWS = setOf(
            DiagnosticProbe.Env.VENDOR_SERVICES,
            // The phone's name, or why there is none: a yes/no would not say which phone
            // would carry the message.
            DiagnosticProbe.Env.MESSAGING,
            DiagnosticProbe.Env.LOCATION,
            DiagnosticProbe.Env.WRITE_THRESHOLD,
            DiagnosticProbe.Env.GLASS_AND_LOCKS,
            DiagnosticProbe.Env.EXTERIOR_LIGHTS,
            DiagnosticProbe.Env.FRONT_DOORS,
            DiagnosticProbe.Env.CLIMATE_ZONES,
            DiagnosticProbe.Env.RADIO_STATE,
            DiagnosticProbe.Env.OEM_SCREENS,
            DiagnosticProbe.Env.POWER_CYCLE,
        )
    }
}
