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
            }
            is HooksEvent.Ack -> {
                if (event.ok) {
                    fetchList()
                } else {
                    Toast.makeText(requireContext(), "Action failed for ${event.name}", Toast.LENGTH_SHORT).show()
                }
            }
            is HooksEvent.Err -> {
                if (awaitingList) {
                    awaitingList = false
                    listTimeoutHandler.removeCallbacks(listTimeoutRunnable)
                    showLoading(false)
                }
                Toast.makeText(requireContext(), "Error: ${event.msg}", Toast.LENGTH_SHORT).show()
            }
            is HooksEvent.MobileStatus -> {
                binding.tvMobileStatus.text = if (event.active)
                    "Mobile primary active  (${event.nid})"
                else
                    "Mobile primary inactive"
            }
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
            .setPositiveButton("Save", null)  // wired below so we can suppress dismiss on validation failure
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
                        dlgBinding.tilCron.error = "Each line needs 5 fields: $bad"
                        return@setOnClickListener
                    }
                    mgr.setScheduleCron(item.name, lines)
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun applyScheduleMode(b: DialogHookScheduleBinding, mode: ScheduleMode) {
        when (mode) {
            ScheduleMode.CRON -> {
                b.rbModeCron.isChecked = true
                b.tilCron.isEnabled = true;  b.tilCron.alpha = 1.0f
                b.tilEvery.isEnabled = false; b.tilEvery.alpha = 0.4f
            }
            ScheduleMode.EVERY -> {
                b.rbModeEvery.isChecked = true
                b.tilCron.isEnabled = false; b.tilCron.alpha = 0.4f
                b.tilEvery.isEnabled = true; b.tilEvery.alpha = 1.0f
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

private val EVERY_RE = Regex("^\\d+[smhdw]$")
internal fun isValidEvery(s: String): Boolean = EVERY_RE.matches(s.trim())
internal fun isValidCronLine(s: String): Boolean = s.trim().split(Regex("\\s+")).size == 5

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
        // Long-press edits the schedule. Only meaningful for hooks that
        // already advertise a cron or every — keyword/reactive hooks have
        // no schedule, and an old meshbot won't send schedule fields.
        val editable = item.cron.isNotEmpty() || item.every != null
        holder.itemView.setOnLongClickListener {
            if (editable) { onEditSchedule(item); true } else false
        }
    }
}
