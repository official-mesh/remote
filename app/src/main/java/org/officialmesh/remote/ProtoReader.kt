// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

data class DeviceInfo(
    val nodeNum: Long = 0,
    val longName: String = "",
    val shortName: String = "",
    val userId: String = "",
) {
    val displayName: String get() = when {
        longName.isNotEmpty() -> longName
        shortName.isNotEmpty() -> shortName
        userId.isNotEmpty() -> userId
        nodeNum != 0L -> "!%08x".format(nodeNum)
        else -> "Unknown"
    }
    val nodeHex: String get() = if (nodeNum != 0L) "!%08x".format(nodeNum) else ""
}

// Minimal protobuf wire-format reader — handles only what we need for device info
// and for the meshbot-remote peer-link frames.
class ProtoReader(private val buf: ByteArray, private var pos: Int = 0) {
    fun hasMore() = pos < buf.size

    fun readVarint(): Long {
        var result = 0L; var shift = 0
        while (pos < buf.size) {
            val b = buf[pos++].toLong() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0L) break
            shift += 7
        }
        return result
    }

    fun readTag(): Pair<Int, Int> {
        val v = readVarint(); return (v ushr 3).toInt() to (v and 7).toInt()
    }

    fun readBytes(): ByteArray {
        val len = readVarint().toInt()
        return buf.copyOfRange(pos, pos + len).also { pos += len }
    }

    fun skipField(wireType: Int) = when (wireType) {
        0 -> { readVarint(); Unit }
        1 -> { pos += 8 }
        2 -> { val l = readVarint().toInt(); pos += l }
        5 -> { pos += 4 }
        else -> { pos = buf.size } // bail
    }
}

// ── Protobuf encoding helpers ────────────────────────────────────────────────

private fun encodeVarint(v: Long): ByteArray {
    val buf = ByteArray(10); var x = v; var i = 0
    do {
        var b = (x and 0x7F).toByte()
        x = x ushr 7
        if (x != 0L) b = (b.toInt() or 0x80).toByte()
        buf[i++] = b
    } while (x != 0L)
    return buf.copyOf(i)
}

private fun encodeTag(field: Int, wire: Int) = encodeVarint(((field.toLong() shl 3) or wire.toLong()))

private fun encodeLen(field: Int, data: ByteArray) =
    encodeTag(field, 2) + encodeVarint(data.size.toLong()) + data

private fun encodeVarField(field: Int, v: Long) = encodeTag(field, 0) + encodeVarint(v)

private const val FRAME_MAGIC_0 = 0x94.toByte()
private const val FRAME_MAGIC_1 = 0xC3.toByte()

private fun wrapFrame(body: ByteArray): ByteArray {
    val len = body.size
    return byteArrayOf(FRAME_MAGIC_0, FRAME_MAGIC_1,
                       (len shr 8).toByte(), (len and 0xFF).toByte()) + body
}

// ── Meshbot-remote peer-link framing ─────────────────────────────────────────

/**
 * Build a peer-link frame: `0x94 0xC3 [len] [ToRadio{packet: MeshPacket{decoded: Data{portnum, payload}}}]`.
 *
 * Used by [MeshbotLink] for both control-plane (portnum 357, JSON) and
 * data-plane (portnum 359, raw protobuf passthrough).
 */
fun buildPeerFrame(portnum: Int, payload: ByteArray): ByteArray {
    val data = encodeVarField(1, portnum.toLong()) + encodeLen(2, payload)  // Data { portnum=1, payload=2 }
    val pkt = encodeLen(4, data)                                            // MeshPacket { decoded=4 }
    val toRadio = encodeLen(1, pkt)                                         // ToRadio { packet=1 }
    return wrapFrame(toRadio)
}

/**
 * Parse the inner ToRadio protobuf of a peer-link frame (already unwrapped
 * past the 4-byte serial header).  Returns (portnum, payload) or null if the
 * shape doesn't match.
 */
fun parsePeerFrame(body: ByteArray): Pair<Int, ByteArray>? {
    val r = ProtoReader(body)
    while (r.hasMore()) {
        val (f, w) = r.readTag()
        if (f == 1 && w == 2) {  // ToRadio.packet (MeshPacket) = field 1
            val pkt = ProtoReader(r.readBytes())
            while (pkt.hasMore()) {
                val (pf, pw) = pkt.readTag()
                if (pf == 4 && pw == 2) {  // MeshPacket.decoded (Data) = field 4
                    val data = ProtoReader(pkt.readBytes())
                    var portnum = -1
                    var payload: ByteArray? = null
                    while (data.hasMore()) {
                        val (df, dw) = data.readTag()
                        when (df) {
                            1 -> portnum = data.readVarint().toInt()
                            2 -> payload = data.readBytes()
                            else -> data.skipField(dw)
                        }
                    }
                    if (portnum >= 0 && payload != null) return portnum to payload
                } else pkt.skipField(pw)
            }
        } else r.skipField(w)
    }
    return null
}

// ── Attached-device helpers (still needed by AttachedDevicePump) ─────────────

/**
 * Build a serial-framed ToRadio { want_config_id=1 }.
 *
 * Sent to a real attached device at ATTACH time so it emits a fresh config dump —
 * used both by the in-app UI (to parse longName/shortName locally) and, once
 * forwarded to meshbot over the peer-link data plane, by meshbot's attached-device
 * interface to populate its own myInfo / nodeDB.
 */
fun buildWantConfigFrame(): ByteArray {
    val toRadio = encodeVarField(3, 1L) // ToRadio.want_config_id (field 3)
    return wrapFrame(toRadio)
}

// Returns (DeviceInfo?, isConfigComplete) from one raw FromRadio protobuf payload.
fun parseFromRadio(bytes: ByteArray): Pair<DeviceInfo?, Boolean> {
    val r = ProtoReader(bytes)
    var nodeNum = 0L; var longName = ""; var shortName = ""; var userId = ""
    var configComplete = false
    while (r.hasMore()) {
        val (field, wt) = r.readTag()
        when (field) {
            3 -> { // my_info: MyNodeInfo { uint32 my_node_num = 1 }
                val sub = ProtoReader(r.readBytes())
                while (sub.hasMore()) {
                    val (f, w) = sub.readTag()
                    if (f == 1 && w == 0) nodeNum = sub.readVarint() else sub.skipField(w)
                }
            }
            4 -> { // node_info: NodeInfo { User user = 2 }
                val sub = ProtoReader(r.readBytes())
                while (sub.hasMore()) {
                    val (f, w) = sub.readTag()
                    if (f == 2 && w == 2) { // user
                        val u = ProtoReader(sub.readBytes())
                        while (u.hasMore()) {
                            val (uf, uw) = u.readTag()
                            when (uf) {
                                1 -> userId    = u.readBytes().decodeToString()
                                2 -> longName  = u.readBytes().decodeToString()
                                3 -> shortName = u.readBytes().decodeToString()
                                else -> u.skipField(uw)
                            }
                        }
                    } else sub.skipField(w)
                }
            }
            7 -> { r.readVarint(); configComplete = true } // config_complete_id
            else -> r.skipField(wt)
        }
    }
    val info = if (nodeNum != 0L || longName.isNotEmpty()) DeviceInfo(nodeNum, longName, shortName, userId) else null
    return info to configComplete
}
