// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import org.json.JSONObject

data class ConsoleLine(val kind: String, val text: String, val ts: Long)

data class CommandItem(val name: String, val description: String)

sealed class ConsoleEvent {
    data class Line(val line: ConsoleLine) : ConsoleEvent()
    data class Err(val msg: String) : ConsoleEvent()
    object SubscribeAck : ConsoleEvent()
    object InputAck : ConsoleEvent()
    data class Commands(val items: List<CommandItem>) : ConsoleEvent()
}

class ConsoleMgr(
    private val onEvent: (ConsoleEvent) -> Unit,
    /** Delivers raw UTF-8 JSON bytes to meshbot.  MeshbotLink wraps them into the
     *  portnum-357 envelope; we just emit the op payload. */
    private val sendControl: (ByteArray) -> Unit,
) {
    fun subscribe()   = cmd("""{"op":"console_subscribe"}""")
    fun unsubscribe() = cmd("""{"op":"console_unsubscribe"}""")

    fun sendInput(text: String) {
        val obj = JSONObject().put("op", "console_input").put("text", text)
        cmd(obj.toString())
    }

    fun requestCommands() = cmd("""{"op":"commands_req"}""")

    fun onPacket(jsonBytes: ByteArray) {
        val obj = try {
            JSONObject(String(jsonBytes, Charsets.UTF_8))
        } catch (_: Exception) { return }

        when (obj.optString("op")) {
            "console_event" -> onEvent(
                ConsoleEvent.Line(
                    ConsoleLine(
                        kind = obj.optString("t"),
                        text = obj.optString("tx"),
                        ts = obj.optLong("ts"),
                    )
                )
            )
            "ack" -> when (obj.optString("n")) {
                "console" -> onEvent(ConsoleEvent.SubscribeAck)
                "console_input" -> onEvent(ConsoleEvent.InputAck)
            }
            "commands" -> {
                val arr = obj.optJSONArray("items") ?: return
                val list = (0 until arr.length()).map { i ->
                    val it = arr.getJSONObject(i)
                    CommandItem(it.optString("n"), it.optString("d"))
                }
                onEvent(ConsoleEvent.Commands(list))
            }
            "err" -> onEvent(ConsoleEvent.Err(obj.optString("msg")))
        }
    }

    private fun cmd(json: String) = sendControl(json.toByteArray(Charsets.UTF_8))
}
