// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

private const val TAG = "Remote/Pump"

/**
 * Bridges a locally-attached radio ([DeviceConnection]) to a [MeshbotLink].
 *
 * Wire-shape recap:
 *  - Device serial wire: `0x94 0xC3 [len:u16be] [FromRadio bytes]` (to device: same header
 *    wraps a ToRadio).
 *  - Remote link data plane (portnum 359): raw FromRadio / ToRadio protobuf bytes — the
 *    outer peer-frame already provides framing so we strip/add the serial header here.
 *
 * Responsibilities:
 *  1. On start, send WANT_CONFIG to the device so it re-emits its config dump.
 *  2. Deframe every serial packet from the device: inspect with [DeviceInfoParser] for
 *     UI purposes, then ship the raw FromRadio bytes to meshbot via [MeshbotLink.sendData].
 *  3. Handle inbound `onDataFrame` (ToRadio bytes from meshbot) by wrapping with the
 *     serial header and writing to the device.
 */
class AttachedDevicePump(
    private val device: DeviceConnection,
    private val link: MeshbotLink,
    private val onDeviceInfo: (DeviceInfo) -> Unit,
) {
    private var readJob: Job? = null
    private var sentDevConnected = false

    fun start(scope: CoroutineScope) {
        // Install the from-meshbot data-frame handler: meshbot -> us -> device.
        link.onDataFrame = { toRadioBytes ->
            val framed = serialFrame(toRadioBytes)
            // device.write is suspend; dispatch to IO.
            scope.launch(Dispatchers.IO) {
                runCatching { device.write(framed, framed.size) }
                    .onFailure { Log.w(TAG, "device write failed: ${it.message}") }
            }
        }
        readJob = scope.launch(Dispatchers.IO) { runLoop() }
    }

    fun stop() {
        link.onDataFrame = null
        readJob?.cancel()
        readJob = null
        if (sentDevConnected) {
            link.sendControl("""{"op":"dev_disconnected"}""".toByteArray(Charsets.UTF_8))
            sentDevConnected = false
        }
        try { device.close() } catch (_: Exception) {}
    }

    private suspend fun runLoop() {
        try {
            device.awaitReady()
        } catch (e: Exception) {
            Log.w(TAG, "device not ready: ${e.message}")
            return
        }

        val wantCfg = buildWantConfigFrame()
        try {
            device.write(wantCfg, wantCfg.size)
        } catch (e: Exception) {
            Log.w(TAG, "WANT_CONFIG write failed: ${e.message}")
            return
        }

        val infoParser = DeviceInfoParser { info ->
            onDeviceInfo(info)
            if (!sentDevConnected) {
                sentDevConnected = true
                val json = """{"op":"dev_connected","nid":"${info.nodeHex}","name":${JSONObject.quote(info.longName)},"short":${JSONObject.quote(info.shortName)},"uid":${JSONObject.quote(info.userId)}}"""
                    .toByteArray(Charsets.UTF_8)
                link.sendControl(json)
            }
        }
        val deframer = SerialDeframer { payload ->
            // Ship every FromRadio frame to meshbot's attached-device iface.
            link.sendData(payload)
        }

        val buf = ByteArray(4096)
        while (coroutineContext[Job]?.isActive == true) {
            val n = try { device.read(buf) } catch (_: Exception) { null }
            if (n == null) break
            infoParser.feed(buf, n)
            deframer.feed(buf, n)
        }
    }
}

/**
 * Wraps a raw protobuf payload in Meshtastic serial framing: `0x94 0xC3 [len:u16be] [payload]`.
 * Used for ToRadio bytes going toward the attached device.
 */
private fun serialFrame(payload: ByteArray): ByteArray {
    val len = payload.size
    val out = ByteArray(4 + len)
    out[0] = 0x94.toByte()
    out[1] = 0xC3.toByte()
    out[2] = (len shr 8).toByte()
    out[3] = (len and 0xFF).toByte()
    payload.copyInto(out, 4)
    return out
}

/**
 * Streams serial-framed bytes from the device and emits each complete frame's inner
 * protobuf payload via [onFrame].  Resilient to partial reads and bad framing: scans
 * for `0x94 0xC3` resync bytes, caps frame length at 4096.
 */
class SerialDeframer(private val onFrame: (ByteArray) -> Unit) {
    private val acc = ByteArray(8192)
    private var accLen = 0

    fun feed(buf: ByteArray, len: Int) {
        val space = acc.size - accLen
        val copy = minOf(len, space)
        buf.copyInto(acc, accLen, 0, copy)
        accLen += copy

        var i = 0
        while (i + 4 <= accLen) {
            if (acc[i] != 0x94.toByte() || acc[i + 1] != 0xc3.toByte()) { i++; continue }
            val pktLen = ((acc[i + 2].toInt() and 0xFF) shl 8) or (acc[i + 3].toInt() and 0xFF)
            if (pktLen <= 0 || pktLen > 4000) { i++; continue }
            if (i + 4 + pktLen > accLen) break  // wait for more bytes
            val payload = acc.copyOfRange(i + 4, i + 4 + pktLen)
            i += 4 + pktLen
            onFrame(payload)
        }
        if (i > 0) { acc.copyInto(acc, 0, i, accLen); accLen -= i }
    }
}

/**
 * Accumulates serial-framed FromRadio bytes until my_node_num + matching User arrive,
 * then fires [onDeviceInfo] once.  Does not wait for config_complete_id — on a busy
 * mesh that can take a long time and we only need enough to populate the UI.
 */
class DeviceInfoParser(private val onDeviceInfo: (DeviceInfo) -> Unit) {
    private val acc = ByteArray(8192)
    private var accLen = 0
    private var done = false
    private var nodeNum = 0L
    private var longName = ""
    private var shortName = ""
    private var userId = ""

    fun feed(buf: ByteArray, len: Int) {
        if (done) return
        val space = acc.size - accLen
        val copy = minOf(len, space)
        buf.copyInto(acc, accLen, 0, copy)
        accLen += copy

        var i = 0
        while (i + 4 <= accLen) {
            if (acc[i] != 0x94.toByte() || acc[i + 1] != 0xc3.toByte()) { i++; continue }
            val pktLen = ((acc[i + 2].toInt() and 0xFF) shl 8) or (acc[i + 3].toInt() and 0xFF)
            if (pktLen <= 0 || pktLen > 4000) { i++; continue }
            if (i + 4 + pktLen > accLen) break
            val payload = acc.copyOfRange(i + 4, i + 4 + pktLen)
            i += 4 + pktLen
            val (info, complete) = parseFromRadio(payload)
            if (info != null) {
                if (info.nodeNum != 0L) nodeNum = info.nodeNum
                if (info.userId.isNotEmpty()) {
                    userId = info.userId
                    longName = info.longName
                    shortName = info.shortName
                }
            }
            val expectedUid = if (nodeNum != 0L) "!%08x".format(nodeNum) else ""
            val haveOurUser = expectedUid.isNotEmpty() && userId == expectedUid
            if ((complete && nodeNum != 0L) || haveOurUser) {
                done = true
                onDeviceInfo(DeviceInfo(nodeNum, longName, shortName, userId))
                break
            }
        }
        if (i > 0) { acc.copyInto(acc, 0, i, accLen); accLen -= i }
    }
}
