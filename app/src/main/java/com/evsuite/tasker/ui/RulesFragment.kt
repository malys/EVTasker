package com.evsuite.tasker.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.evsuite.tasker.R
import com.evsuite.tasker.databinding.FragmentRulesBinding
import com.evsuite.tasker.model.EngineRun
import com.evsuite.tasker.model.Rule
import com.evsuite.tasker.service.TaskerRunService
import com.evsuite.tasker.store.AppState
import com.evsuite.tasker.store.RuleStore
import com.evsuite.tasker.util.BtDevices
import com.evsuite.tasker.vehicle.CycleReporter

class RulesFragment : Fragment() {

    private var _binding: FragmentRulesBinding? = null
    private val binding get() = _binding!!

    private lateinit var store: RuleStore
    private lateinit var adapter: RuleAdapter
    private var selected: Rule? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?): View {
        _binding = FragmentRulesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        store = RuleStore(requireContext())

        binding.automationSwitch.isChecked = AppState.isAutomationEnabled(requireContext())
        binding.automationSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !AppState.hasCurrentWriteConsent(requireContext())) {
                binding.automationSwitch.isChecked = false
                showWriteConsent()
            } else {
                AppState.setAutomationEnabled(requireContext(), checked)
            }
        }

        adapter = RuleAdapter(
            onSelect = { rule -> selected = rule; refresh() },
            onToggle = { rule, enabled -> store.setEnabled(rule.id, enabled) }
        )
        binding.rulesList.layoutManager = LinearLayoutManager(requireContext())
        binding.rulesList.adapter = adapter

        binding.newRuleButton.setOnClickListener {
            if (store.getAll().size >= RuleStore.MAX_RULES) {
                toast(getString(R.string.rules_quota_reached))
            } else {
                startActivity(RuleEditorActivity.intentForNew(requireContext()))
            }
        }
        binding.editButton.setOnClickListener {
            selected?.let { startActivity(RuleEditorActivity.intentForEdit(requireContext(), it.id)) }
        }
        binding.deleteButton.setOnClickListener { confirmDelete() }
        binding.runNowButton.setOnClickListener { runNow() }
        binding.moveUpButton.setOnClickListener { selected?.let { store.move(it.id, -1); refresh() } }
        binding.moveDownButton.setOnClickListener { selected?.let { store.move(it.id, +1); refresh() } }
    }

    private fun showWriteConsent() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.write_consent_title)
            .setMessage(R.string.write_consent_message)
            .setNegativeButton(R.string.write_consent_cancel, null)
            .setPositiveButton(R.string.write_consent_accept) { _, _ ->
                AppState.acceptCurrentWriteConsent(requireContext())
                AppState.setAutomationEnabled(requireContext(), true)
                binding.automationSwitch.isChecked = true
            }
            .show()
    }

    /**
     * Runs one cycle and shows what it decided.
     *
     * The button used to end at "test running", which answers nothing: the point of testing
     * a rule is to learn whether it would fire. The cycle happens in a service, so the result
     * comes back through [CycleReporter] and lands in a dialog naming every rule and its
     * outcome — including the action verdicts behind a failure, which is where "applied" and
     * "refused, vehicle moving" part company.
     */
    private fun runNow() {
        val rule = selected ?: return
        // A button rule has nothing to test without a press: ask for one, and the test runs on
        // the press the car actually reported — which also shows which button that was.
        if (rule.hasPhysicalButtonCondition) {
            ButtonCapture.show(requireContext(), R.string.button_capture_run) { event ->
                runNow(rule, event.value)
            }
            return
        }
        runNow(rule, null)
    }

    private fun runNow(rule: Rule, buttonEvent: String?) {
        toast(getString(R.string.rules_running))
        val handler = Handler(Looper.getMainLooper())
        CycleReporter.listener = { run ->
            handler.post {
                CycleReporter.listener = null
                if (_binding != null) showRunResult(run)
            }
        }
        // The test reuses the run service: testing a rule must take exactly the
        // vehicle-start path, otherwise the test proves nothing.
        TaskerRunService.start(requireContext(), rule.id, buttonEvent)
    }

    private fun showRunResult(run: EngineRun) {
        val labels = Labels(requireContext(), btNames = BtDevices.bondedNamesByMac(requireContext()))
        val body = if (run.ruleRuns.isEmpty()) {
            getString(R.string.rules_result_none)
        } else {
            run.ruleRuns.joinToString("\n\n") { ruleRun ->
                buildString {
                    append("${ruleRun.ruleName} — ${labels.outcomeLabel(ruleRun)}")
                    // Only for a rule that fired: for the others the outcome is the whole
                    // story, and listing actions nobody attempted would suggest otherwise.
                    ruleRun.actionResults.forEach { append("\n   • " + labels.describe(it)) }
                    if (ruleRun.unavailableConditions.isNotEmpty()) {
                        val names = ruleRun.unavailableConditions.joinToString(", ") {
                            getString(it.labelRes)
                        }
                        append("\n   " + getString(R.string.outcome_unavailable_detail, names))
                    }
                }
            }
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.rules_result_title)
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        // The editor is a separate activity: re-read storage on the way back.
        refresh()
    }

    private fun refresh() {
        val rules = store.getAll()
        // The selected rule may have been deleted or renamed in the editor.
        selected = rules.firstOrNull { it.id == selected?.id }
        adapter.submit(rules, selected?.id)

        val current = selected
        if (current == null) {
            binding.emptyState.visibility = View.VISIBLE
            binding.detailScroll.visibility = View.GONE
            binding.emptyTitle.setText(if (rules.isEmpty()) R.string.rules_empty_title else R.string.rules_select_hint)
            binding.emptyBody.visibility = if (rules.isEmpty()) View.VISIBLE else View.GONE
            return
        }

        binding.emptyState.visibility = View.GONE
        binding.detailScroll.visibility = View.VISIBLE
        val position = rules.indexOf(current)
        binding.moveUpButton.isEnabled = position > 0
        binding.moveDownButton.isEnabled = position < rules.size - 1

        val labels = Labels(requireContext(), btNames = BtDevices.bondedNamesByMac(requireContext()))
        binding.detailName.text = current.name + "  ·  " + getString(
            if (current.hasPhysicalButtonCondition) R.string.history_trigger_button
            else when (current.firesOn) {
                com.evsuite.tasker.model.RuleTrigger.GEAR_PARK -> R.string.editor_trigger_park
                com.evsuite.tasker.model.RuleTrigger.IGNITION_OFF -> R.string.editor_trigger_off
                com.evsuite.tasker.model.RuleTrigger.LOCATION -> R.string.editor_trigger_location
                com.evsuite.tasker.model.RuleTrigger.DRIVE_TIME -> R.string.editor_trigger_drive_time
                else -> R.string.editor_trigger_on
            }
        )
        binding.detailConditions.text = current.conditions.joinToString("\n") { "• " + labels.describe(it) }
        binding.detailActions.text = current.actions.joinToString("\n") { "• " + labels.describe(it) }
        renderOtherCases(current, labels)
    }

    /**
     * The cases after the first: each "else if" under its own heading, then the "else".
     *
     * Listed rather than folded into the WHEN / THEN pair above, because the order is what
     * decides which case wins — reading them top to bottom is reading the rule.
     */
    private fun renderOtherCases(rule: com.evsuite.tasker.model.Rule, labels: Labels) {
        binding.detailCases.removeAllViews()
        val inflater = layoutInflater

        rule.elseIfBranches.forEachIndexed { index, branch ->
            val case = com.evsuite.tasker.databinding.ItemDetailCaseBinding
                .inflate(inflater, binding.detailCases, false)
            case.caseKind.text = getString(R.string.branch_else_if, index + 1)
            case.caseConditions.text =
                branch.conditions.joinToString("\n") { "• " + labels.describe(it) }
            case.caseActions.text =
                branch.actions.joinToString("\n") { "→ " + labels.describe(it) }
            binding.detailCases.addView(case.root)
        }

        if (rule.otherwise.isNotEmpty()) {
            val case = com.evsuite.tasker.databinding.ItemDetailCaseBinding
                .inflate(inflater, binding.detailCases, false)
            case.caseKind.text = getString(R.string.branch_else)
            case.caseConditions.visibility = View.GONE
            case.caseActions.text =
                rule.otherwise.joinToString("\n") { "→ " + labels.describe(it) }
            binding.detailCases.addView(case.root)
        }
    }

    private fun confirmDelete() {
        val rule = selected ?: return
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(getString(R.string.rules_delete_confirm, rule.name))
            .setNegativeButton(R.string.editor_cancel, null)
            .setPositiveButton(R.string.rules_delete) { _, _ ->
                store.delete(rule.id)
                selected = null
                refresh()
            }
            .show()
    }

    private fun toast(message: String) =
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()

    override fun onDestroyView() {
        super.onDestroyView()
        // The listener holds this fragment; a test still running when the screen goes away
        // must not deliver into a dead binding.
        CycleReporter.listener = null
        _binding = null
    }
}
