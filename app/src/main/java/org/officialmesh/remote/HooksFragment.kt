// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.os.*
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.officialmesh.remote.databinding.DialogHookScheduleBinding
import org.officialmesh.remote.databinding.FragmentHooksBinding

class HooksFragment : Fragment() {

    private var _binding: FragmentHooksBinding? = null
    private val binding get() = _binding!!

    private var hooksMgr: HooksMgr? = null
    private var attached = false
    private val hooks = mutableListOf<HookItem>()
    private lateinit var adapter: HooksAdapter
    private val listTimeoutHandler = Handler(Looper.getMainLooper())
    private val listTimeoutRunnable = Runnable { showListError() }
    private val LIST_TIMEOUT_MS = 3_000L
    private var awaitingList = false

    private val packetListener: (ByteArray) -> Unit = { bytes ->
        requireActivity().runOnUiThread { hooksMgr?.onPacket(bytes) }
    }

    /** Outstanding [showScheduleDialog] save awaiting an ack/err and a
     *  list-refresh confirmation from meshbot.  We hold the dialog open until
     *  the device state observed via [HooksEvent.ListComplete] matches the
     *  exact schedule we sent — meshbot's ack carries no request-id, so a
     *  late ack from a previous timed-out attempt cannot be told apart from
     *  the current attempt's ack on the wire.  Confirming via the
     *  authoritative list state instead of trusting the ack avoids
     *  dismissing the dialog while the user's edit is still in flight. */
    private data class PendingSchedule(
        val dialog: AlertDialog,
        val binding: DialogHookScheduleBinding,
        val hookName: String,
        /** Exactly one of [expectedCron] / [expectedEvery] is non-null,
         *  matching the mode the user picked in the dialog. */
        val expectedCron: List<String>?,
        val expectedEvery: String?,
    )
    private var pendingSchedule: PendingSchedule? = null
    private val pendingScheduleTimeoutRunnable = Runnable { onPendingScheduleTimeout() }
    /** Cover at minimum: meshbot ack RTT + a full list round-trip + a small
     *  margin for a single re-fetch after an inconclusive list. */
    private val PENDING_SCHEDULE_TIMEOUT_MS = 12_000L

    private val main get() = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHooksBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = HooksAdapter(
            items = hooks,
            onToggle = { item -> if (item.enabled) hooksMgr?.disable(item.name) else hooksMgr?.enable(item.name) },
            onFire = { item -> hooksMgr?.fire(item.name) },
            onEditSchedule = { item -> showScheduleDialog(item) },
        )
        binding.rvHooks.layoutManager = LinearLayoutManager(requireContext())
        binding.rvHooks.adapter = adapter
        // Suppress change animations — a full refresh shouldn't flash.
        binding.rvHooks.itemAnimator = null
        binding.btnRetryHooks.setOnClickListener { fetchList() }

        syncConnectionState()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        tearDownMgr()
        listTimeoutHandler.removeCallbacks(listTimeoutRunnable)
        listTimeoutHandler.removeCallbacks(pendingScheduleTimeoutRunnable)
        pendingSchedule?.dialog?.dismiss()
        pendingSchedule = null
        _binding = null
    }

    fun onLinkStateChanged(connected: Boolean) {
        if (_binding == null) return
        syncConnectionState()
    }

    /** Idempotent reconciliation between [attached] and [MainActivity.linkUp].
     *  Only triggers fetchList on the transition into connected state so tab
     *  swipes don't clear the list. */
    private fun syncConnectionState() {
        val connected = main.linkUp
        when {
            connected && !attached -> {
                binding.tvHooksDisconnected.visibility = View.GONE
                binding.hooksContent.visibility = View.VISIBLE
                val svc = main.proxyService ?: return
                hooksMgr = HooksMgr(
                    onEvent = ::handleEvent,
                    sendControl = { json -> svc.sendControl(json) },
                )
                svc.addHookPacketListener(packetListener)
                attached = true
                fetchList()
                hooksMgr?.requestStatus()
            }
            !connected && attached -> {
                tearDownMgr()
                if (hooks.isNotEmpty()) {
                    hooks.clear()
                    adapter.notifyDataSetChanged()
                }
                binding.hooksContent.visibility = View.GONE
                binding.tvHooksDisconnected.visibility = View.VISIBLE
            }
            !connected -> {
                binding.hooksContent.visibility = View.GONE
                binding.tvHooksDisconnected.visibility = View.VISIBLE
            }
            // connected && attached → no-op, preserve the current list
        }
    }

    private fun tearDownMgr() {
        if (!attached) return
        main.proxyService?.removeHookPacketListener(packetListener)
        hooksMgr = null
        awaitingList = false
        attached = false
    }

    private fun fetchList() {
        val mgr = hooksMgr ?: return
        awaitingList = true
        showLoading(true)
        listTimeoutHandler.removeCallbacks(listTimeoutRunnable)
        listTimeoutHandler.postDelayed(listTimeoutRunnable, LIST_TIMEOUT_MS)
        mgr.requestList()
    }

    private fun showListError() {
        awaitingList = false
        binding.progressHooks.visibility = View.GONE
        binding.rvHooks.visibility = View.GONE
        binding.errorHooks.visibility = View.VISIBLE
    }

    private fun handleEvent(event: HooksEvent) = requireActivity().runOnUiThread {
        if (_binding == null) return@runOnUiThread
        when (event) {
            is HooksEvent.ListComplete -> {
                awaitingList = false
                listTimeoutHandler.removeCallbacks(listTimeoutRunnable)
                showLoading(false)
                hooks.clear()
                hooks.addAll(event.hooks)
                adapter.notifyDataSetChanged()
                maybeConfirmPendingFromList()
            }
            is HooksEvent.Ack -> {
                val pending = pendingSchedule
                val matchesPending = pending != null && pending.hookName == event.name
                if (event.ok) {
                    // Don't dismiss yet — the ack alone can't be tied to a
                    // specific attempt.  A subsequent ListComplete reveals the
                    // device state that's actually persisted; we dismiss only
                    // when that state matches the schedule we sent.
                    if (matchesPending) {
                        listTimeoutHandler.removeCallbacks(pendingScheduleTimeoutRunnable)
                        listTimeoutHandler.postDelayed(pendingScheduleTimeoutRunnable, PENDING_SCHEDULE_TIMEOUT_MS)
                    }
                    fetchList()
                } else {
                    if (matchesPending) {
                        rearmPendingSchedule(pending!!, "meshbot rejected this schedule")
                    } else {
                        Toast.makeText(requireContext(), "Action failed for ${event.name}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            is HooksEvent.Err -> {
                if (awaitingList) {
                    awaitingList = false
                    listTimeoutHandler.removeCallbacks(listTimeoutRunnable)
                    showLoading(false)
                }
                val pending = pendingSchedule
                if (pending != null) {
                    rearmPendingSchedule(pending, event.msg.ifEmpty { "Error" })
                } else {
                    Toast.makeText(requireContext(), "Error: ${event.msg}", Toast.LENGTH_SHORT).show()
                }
            }
            is HooksEvent.MobileStatus -> {
                binding.tvMobileStatus.text = if (event.active)
                    "Mobile primary active  (${event.nid})"
                else
                    "Mobile primary inactive"
            }
        }
    }

    /** After every successful list refresh, see whether the freshly-loaded
     *  hook state confirms the schedule we sent.  When it does, the dialog
     *  dismisses; when it doesn't, we keep the dialog pending and let the
     *  pending-schedule timer cap the wait — a stale late ack from a previous
     *  attempt can't dismiss the dialog while the device's stored schedule
     *  still differs from what the user asked for. */
    private fun maybeConfirmPendingFromList() {
        val pending = pendingSchedule ?: return
        val item = hooks.firstOrNull { it.name == pending.hookName } ?: return
        if (hookMatchesPending(item, pending.expectedCron, pending.expectedEvery)) {
            clearPendingSchedule(dismiss = true)
        }
    }

    private fun showLoading(loading: Boolean) {
        binding.progressHooks.visibility = if (loading) View.VISIBLE else View.GONE
        binding.rvHooks.visibility = if (loading) View.GONE else View.VISIBLE
        binding.errorHooks.visibility = View.GONE
    }

    private fun showScheduleDialog(item: HookItem) {
        val mgr = hooksMgr ?: return
        val dlgBinding = DialogHookScheduleBinding.inflate(layoutInflater)

        val startMode = if (item.every != null) ScheduleMode.EVERY else ScheduleMode.CRON
        dlgBinding.editCron.setText(item.cron.joinToString("\n"))
        dlgBinding.editEvery.setText(item.every ?: "")
        applyScheduleMode(dlgBinding, startMode)
        dlgBinding.rgScheduleMode.setOnCheckedChangeListener { _, checkedId ->
            applyScheduleMode(
                dlgBinding,
                if (checkedId == R.id.rbModeEvery) ScheduleMode.EVERY else ScheduleMode.CRON,
            )
        }

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Edit schedule — ${item.name}")
            .setView(dlgBinding.root)
            .setPositiveButton("Save", null)  // wired below so we can hold the dialog open until meshbot acks
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dlgBinding.tilCron.error = null
                dlgBinding.tilEvery.error = null
                if (dlgBinding.rbModeEvery.isChecked) {
                    val every = dlgBinding.editEvery.text?.toString()?.trim().orEmpty()
                    if (!isValidEvery(every)) {
                        dlgBinding.tilEvery.error = "Use 30s, 5m, 2h, 1d, 2w…"
                        return@setOnClickListener
                    }
                    armPendingSchedule(dialog, dlgBinding, item.name, expectedCron = null, expectedEvery = every)
                    mgr.setScheduleEvery(item.name, every)
                } else {
                    val lines = dlgBinding.editCron.text?.toString().orEmpty()
                        .split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                    if (lines.isEmpty()) {
                        dlgBinding.tilCron.error = "At least one expression"
                        return@setOnClickListener
                    }
                    val bad = lines.firstOrNull { !isValidCronLine(it) }
                    if (bad != null) {
                        dlgBinding.tilCron.error = "Each line needs 5 whitespace-separated fields. Got: $bad"
                        return@setOnClickListener
                    }
                    armPendingSchedule(dialog, dlgBinding, item.name, expectedCron = lines, expectedEvery = null)
                    mgr.setScheduleCron(item.name, lines)
                }
            }
        }
        dialog.setOnDismissListener {
            // Defensive: if the dialog is dismissed by some other path (e.g. back
            // button) while we have it marked pending, drop the pending state so
            // a late ack/err doesn't try to mutate a dead view.
            val pending = pendingSchedule
            if (pending != null && pending.dialog === dialog) clearPendingSchedule(dismiss = false)
        }
        dialog.show()
    }

    /** Mark the dialog as awaiting an ack and a list-confirmation that the
     *  device's stored schedule matches what we sent.  Disables both action
     *  buttons and starts a [PENDING_SCHEDULE_TIMEOUT_MS] safety timer. */
    private fun armPendingSchedule(
        dialog: AlertDialog,
        dlgBinding: DialogHookScheduleBinding,
        hookName: String,
        expectedCron: List<String>?,
        expectedEvery: String?,
    ) {
        pendingSchedule = PendingSchedule(dialog, dlgBinding, hookName, expectedCron, expectedEvery)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = false
            text = "Saving…"
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
        listTimeoutHandler.removeCallbacks(pendingScheduleTimeoutRunnable)
        listTimeoutHandler.postDelayed(pendingScheduleTimeoutRunnable, PENDING_SCHEDULE_TIMEOUT_MS)
    }

    /** Restore the dialog to its editable state and surface [errorMsg] inline
     *  on whichever input the user was editing. */
    private fun rearmPendingSchedule(pending: PendingSchedule, errorMsg: String) {
        listTimeoutHandler.removeCallbacks(pendingScheduleTimeoutRunnable)
        pending.dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = true
            text = "Save"
        }
        pending.dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
        val til = if (pending.binding.rbModeEvery.isChecked) pending.binding.tilEvery
                  else pending.binding.tilCron
        til.error = errorMsg
        pendingSchedule = null
    }

    private fun clearPendingSchedule(dismiss: Boolean) {
        listTimeoutHandler.removeCallbacks(pendingScheduleTimeoutRunnable)
        val pending = pendingSchedule ?: return
        pendingSchedule = null
        if (dismiss) pending.dialog.dismiss()
    }

    private fun onPendingScheduleTimeout() {
        val pending = pendingSchedule ?: return
        // Distinguish "no ack at all" from "ack came back but the list refresh
        // never showed the schedule we sent".  The second case usually means
        // a stale late ack confirmed a previous attempt while ours is still in
        // flight, or meshbot's persistence quietly diverged from what we sent.
        val item = hooks.firstOrNull { it.name == pending.hookName }
        val msg = if (item != null && !hookMatchesPending(item, pending.expectedCron, pending.expectedEvery)) {
            "Couldn't confirm the new schedule on meshbot — try again"
        } else {
            "No reply from meshbot — try again"
        }
        rearmPendingSchedule(pending, msg)
    }

    private fun applyScheduleMode(b: DialogHookScheduleBinding, mode: ScheduleMode) {
        when (mode) {
            ScheduleMode.CRON -> {
                b.rbModeCron.isChecked = true
                b.tilCron.isEnabled = true
                b.tilCron.alpha = 1.0f
                b.tilEvery.isEnabled = false
                b.tilEvery.alpha = 0.4f
            }
            ScheduleMode.EVERY -> {
                b.rbModeEvery.isChecked = true
                b.tilCron.isEnabled = false
                b.tilCron.alpha = 0.4f
                b.tilEvery.isEnabled = true
                b.tilEvery.alpha = 1.0f
            }
        }
    }

    private enum class ScheduleMode { CRON, EVERY }
}

internal fun scheduleSubtitle(item: HookItem): String = when {
    item.every != null     -> "${item.type} · every ${item.every}"
    item.cron.isNotEmpty() -> "${item.type} · ${item.cron.joinToString(", ")}"
    else                   -> item.type
}

// Reject zero-magnitude intervals at the client; the meshbot side would
// reject them anyway and the dialog hint never shows a leading-zero example.
private val EVERY_RE = Regex("^[1-9]\\d*[smhdw]$")
internal fun isValidEvery(s: String): Boolean = EVERY_RE.matches(s.trim())
internal fun isValidCronLine(s: String): Boolean = s.trim().split(Regex("\\s+")).size == 5

/** True when [item]'s persisted schedule matches the schedule the user sent.
 *  Strict on both fields: when the user picked EVERY, the item must carry
 *  exactly that interval AND no cron lines; when the user picked CRON, the
 *  item must carry exactly that cron list AND no every interval.  Strict
 *  matching means a stale persisted opposite-mode schedule never confirms a
 *  newly-sent schedule. */
internal fun hookMatchesPending(
    item: HookItem,
    expectedCron: List<String>?,
    expectedEvery: String?,
): Boolean = when {
    expectedEvery != null -> item.every == expectedEvery && item.cron.isEmpty()
    expectedCron != null  -> item.cron == expectedCron && item.every == null
    else                  -> false
}

class HooksAdapter(
    private val items: List<HookItem>,
    private val onToggle: (HookItem) -> Unit,
    private val onFire: (HookItem) -> Unit,
    private val onEditSchedule: (HookItem) -> Unit,
) : RecyclerView.Adapter<HooksAdapter.VH>() {

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvHookName)
        val tvType: TextView = view.findViewById(R.id.tvHookType)
        val swEnabled: Switch = view.findViewById(R.id.swHookEnabled)
        val btnFire: Button = view.findViewById(R.id.btnHookFire)
        val btnEdit: Button = view.findViewById(R.id.btnHookEdit)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_hook, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tvName.text = item.name
        holder.tvType.text = scheduleSubtitle(item)
        holder.swEnabled.setOnCheckedChangeListener(null)
        holder.swEnabled.isChecked = item.enabled
        holder.swEnabled.setOnCheckedChangeListener { _, _ -> onToggle(item) }
        holder.btnFire.setOnClickListener { onFire(item) }
        // Edit is only meaningful for scheduled hooks — keyword/reactive hooks
        // have no schedule, and an old meshbot won't send schedule fields. The
        // long-press is kept as an accelerator on top of the visible button.
        val editable = item.cron.isNotEmpty() || item.every != null
        holder.btnEdit.visibility = if (editable) View.VISIBLE else View.GONE
        holder.btnEdit.setOnClickListener { if (editable) onEditSchedule(item) }
        holder.itemView.setOnLongClickListener {
            if (editable) { onEditSchedule(item); true } else false
        }
    }
}
