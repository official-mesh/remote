// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.officialmesh.remote.databinding.FragmentConsoleBinding

class ConsoleFragment : Fragment() {

    private var _binding: FragmentConsoleBinding? = null
    private val binding get() = _binding!!

    private var consoleMgr: ConsoleMgr? = null
    private var subscribed = false
    private val lines = mutableListOf<ConsoleLine>()
    private lateinit var adapter: ConsoleAdapter
    private var availableCommands: List<CommandItem> = emptyList()

    private val packetListener: (ByteArray) -> Unit = { bytes ->
        requireActivity().runOnUiThread { consoleMgr?.onPacket(bytes) }
    }

    private val main get() = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentConsoleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        adapter = ConsoleAdapter(lines)
        binding.rvConsole.layoutManager = LinearLayoutManager(requireContext()).apply {
            stackFromEnd = true
        }
        binding.rvConsole.adapter = adapter
        // Suppress add/change animations — log-style redraw should be instant.
        binding.rvConsole.itemAnimator = null

        binding.btnSend.setOnClickListener { sendCurrentInput() }
        binding.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCurrentInput(); true
            } else false
        }
        binding.btnSlashPicker.setOnClickListener { showCommandPicker() }

        syncConnectionState()
    }

    private fun sendCurrentInput() {
        val text = binding.etInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        consoleMgr?.sendInput(text)
        binding.etInput.text?.clear()
    }

    private fun showCommandPicker() {
        if (availableCommands.isEmpty()) {
            Toast.makeText(requireContext(), "Commands not loaded yet", Toast.LENGTH_SHORT).show()
            return
        }
        val sheet = BottomSheetDialog(requireContext())
        val view = layoutInflater.inflate(R.layout.dialog_commands, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvCommands)
        rv.layoutManager = LinearLayoutManager(requireContext())
        rv.adapter = CommandAdapter(availableCommands) { item ->
            binding.etInput.setText("/${item.name} ")
            binding.etInput.setSelection(binding.etInput.text?.length ?: 0)
            binding.etInput.requestFocus()
            sheet.dismiss()
        }
        sheet.setContentView(view)
        sheet.show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        tearDownMgr()
        _binding = null
    }

    fun onLinkStateChanged(connected: Boolean) {
        if (_binding == null) return
        syncConnectionState()
    }

    /** Idempotent reconciliation between [subscribed] and [MainActivity.linkUp].
     *  Called on view creation and on actual link state transitions — never on
     *  tab focus changes, so swiping between tabs doesn't trigger a replay. */
    private fun syncConnectionState() {
        val connected = main.linkUp
        when {
            connected && !subscribed -> {
                binding.tvConsoleDisconnected.visibility = View.GONE
                binding.rvConsole.visibility = View.VISIBLE
                binding.inputRow.visibility = View.VISIBLE
                if (lines.isNotEmpty()) {
                    lines.clear()
                    adapter.notifyDataSetChanged()
                }
                val svc = main.proxyService ?: return
                consoleMgr = ConsoleMgr(
                    onEvent = ::handleEvent,
                    sendControl = { json -> svc.sendControl(json) },
                )
                svc.addHookPacketListener(packetListener)
                consoleMgr?.subscribe()
                consoleMgr?.requestCommands()
                subscribed = true
            }
            !connected && subscribed -> {
                tearDownMgr()
                if (lines.isNotEmpty()) {
                    lines.clear()
                    adapter.notifyDataSetChanged()
                }
                availableCommands = emptyList()
                binding.etInput.text?.clear()
                binding.rvConsole.visibility = View.GONE
                binding.inputRow.visibility = View.GONE
                binding.tvConsoleDisconnected.visibility = View.VISIBLE
            }
            !connected -> {
                binding.rvConsole.visibility = View.GONE
                binding.inputRow.visibility = View.GONE
                binding.tvConsoleDisconnected.visibility = View.VISIBLE
            }
            // connected && subscribed → no-op, preserve the live stream
        }
    }

    private fun tearDownMgr() {
        if (!subscribed) return
        runCatching { consoleMgr?.unsubscribe() }
        main.proxyService?.removeHookPacketListener(packetListener)
        consoleMgr = null
        subscribed = false
    }

    private fun handleEvent(event: ConsoleEvent) = requireActivity().runOnUiThread {
        if (_binding == null) return@runOnUiThread
        when (event) {
            is ConsoleEvent.Line -> {
                lines.add(event.line)
                adapter.notifyItemInserted(lines.size - 1)
                binding.rvConsole.scrollToPosition(lines.size - 1)
            }
            is ConsoleEvent.Err -> {
                Toast.makeText(requireContext(), "Console error: ${event.msg}", Toast.LENGTH_SHORT).show()
            }
            is ConsoleEvent.SubscribeAck -> Unit
            is ConsoleEvent.InputAck -> Unit
            is ConsoleEvent.Commands -> {
                availableCommands = event.items
            }
        }
    }
}

class CommandAdapter(
    private val items: List<CommandItem>,
    private val onPick: (CommandItem) -> Unit,
) : RecyclerView.Adapter<CommandAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvCommandName)
        val tvDesc: TextView = view.findViewById(R.id.tvCommandDesc)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_command, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tvName.text = "/${item.name}"
        holder.tvDesc.text = item.description
        holder.itemView.setOnClickListener { onPick(item) }
    }
}

class ConsoleAdapter(
    private val items: List<ConsoleLine>,
) : RecyclerView.Adapter<ConsoleAdapter.VH>() {

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tv: TextView = view as TextView
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_console, parent, false)
        (v as TextView).typeface = Typeface.MONOSPACE
        return VH(v)
    }

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tv.text = item.text
        val ctx = holder.tv.context
        val colorRes = when (item.kind) {
            "mesh_in", "mesh_out" -> R.color.status_connected
            "console_in", "console_out" -> R.color.console_io
            "error" -> R.color.status_error
            "tool" -> R.color.teal_400
            else -> R.color.on_surface_muted
        }
        holder.tv.setTextColor(ContextCompat.getColor(ctx, colorRes))
    }
}
