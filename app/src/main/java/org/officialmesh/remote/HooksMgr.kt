// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import org.json.JSONObject

data class HookItem(
    val name: String,
    val type: String,
    val enabled: Boolean,
    /** Cron expressions (one or more) — empty if the hook uses 'every' or has no schedule. */
    val cron: List<String> = emptyList(),
    /** Canonical short interval ("30m", "1d", "2w") — null if the hook uses cron or has no schedule. */
    val every: String? = null,
)

sealed class HooksEvent {
    data class ListComplete(val hooks: List<HookItem>) : HooksEvent()
    data class Ack(val name: String, val ok: Boolean) : HooksEvent()
    data class Err(val msg: String) : HooksEvent()
    data class MobileStatus(val active: Boolean, val nid: String = "", val name: String = "") : HooksEvent()
}

class HooksMgr(
    private val onEvent: (HooksEvent) -> Unit,
    /** Delivers raw UTF-8 JSON bytes to meshbot.  MeshbotLink wraps them into the
     *  portnum-357 envelope; we just emit the op payload. */
    private val sendControl: (ByteArray) -> Unit,
) {
    private val pending = mutableListOf<HookItem>()
    private var awaitingList = false
    // Dedupe MobileStatus: meshbot replies to every status_req (including the
    // 20s heartbeat in MeshbotLink), so without this the Hooks tab would re-set
    // the same text every 20s.
    private var lastMobileStatus: HooksEvent.MobileStatus? = null

    fun requestList() {
        awaitingList = true
        pending.clear()
        cmd("""{"op":"list"}""")
    }

    fun requestStatus() = cmd("""{"op":"status_req"}""")

    fun enable(name: String)  = cmd("""{"op":"enable","n":${JSONObject.quote(name)}}""")
    fun disable(name: String) = cmd("""{"op":"disable","n":${JSONObject.quote(name)}}""")
    fun fire(name: String)    = cmd("""{"op":"fire","n":${JSONObject.quote(name)}}""")

    fun setScheduleCron(name: String, exprs: List<String>) {
        val arr = exprs.joinToString(",") { JSONObject.quote(it) }
        cmd("""{"op":"set_schedule","n":${JSONObject.quote(name)},"cron":[$arr]}""")
    }

    fun setScheduleEvery(name: String, every: String) =
        cmd("""{"op":"set_schedule","n":${JSONObject.quote(name)},"every":${JSONObject.quote(every)}}""")

    fun onPacket(jsonBytes: ByteArray) {
        val obj = try {
            JSONObject(String(jsonBytes, Charsets.UTF_8))
        } catch (_: Exception) { return }

        when (obj.optString("op")) {
            "hook" -> if (awaitingList) {
                val cronArr = obj.optJSONArray("cron")
                val cron = if (cronArr != null) List(cronArr.length()) { cronArr.optString(it) }
                           else emptyList()
                val every = obj.optString("every", "").takeIf { it.isNotEmpty() }
                pending.add(HookItem(
                    obj.optString("n"), obj.optString("t"), obj.optBoolean("e"), cron, every
                ))
            }
            "list_end" -> {
                awaitingList = false
                onEvent(HooksEvent.ListComplete(pending.toList()))
                pending.clear()
            }
            "ack"    -> onEvent(HooksEvent.Ack(obj.optString("n"), obj.optBoolean("ok")))
            "err"    -> onEvent(HooksEvent.Err(obj.optString("msg")))
            "status" -> {
                val next = HooksEvent.MobileStatus(
                    obj.optBoolean("mobile_primary"),
                    obj.optString("nid"),
                    obj.optString("name"),
                )
                if (next != lastMobileStatus) {
                    lastMobileStatus = next
                    onEvent(next)
                }
            }
        }
    }

    private fun cmd(json: String) = sendControl(json.toByteArray(Charsets.UTF_8))
}
