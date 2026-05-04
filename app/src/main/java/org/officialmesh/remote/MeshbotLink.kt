// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.coroutineContext

private const val TAG = "Remote/Link"

// Wire-format version of the JSON control-op vocabulary on portnum 357.
// Bump when an op is renamed, removed, or changes shape.  Adding a new op
// does NOT require a bump — servers that don't know the op simply don't
// emit it.  See meshbot gateways/remote_peer.py for the matching constant.
const val PROTO_VERSION = 1

private val HEARTBEAT_JSON = """{"op":"status_req"}""".toByteArray(Charsets.UTF_8)

/**
 * Outbound TCP client that speaks the meshbot-remote peer protocol.
 *
 * Wire format (both directions): `0x94 0xC3 [len:u16be] [ToRadio bytes]`, where the
 * ToRadio contains a MeshPacket carrying a Data payload on one of two portnums:
 *
 *  - **357** (control): JSON ops. Outbound: hello, dev_connected, dev_disconnected,
 *    list, enable, disable, fire, status_req, set_primary, primary_req,
 *    console_subscribe, console_unsubscribe, console_input, commands_req. Inbound:
 *    welcome, hook, list_end, ack, err, status, primary, console_event, commands.
 *  - **359** (data): raw `FromRadio` / `ToRadio` protobuf passthrough for a locally
 *    attached radio. The handler is installed by [AttachedDevicePump] when a device
 *    is bound to the service; off-device the default handler is a no-op.
 *
 * Connects immediately on start(); reconnects with exponential backoff (1s…30s).
 * Sends a hello with the shared token as the first frame; rejects any welcome whose
 * payload doesn't confirm acceptance.
 */
class MeshbotLink(
    private val host: String,
    private val port: Int,
    private val token: String,
    private val remoteId: String,
) {
    var onConnected: ((welcome: JSONObject) -> Unit)? = null
    var onDisconnected: ((reason: String?) -> Unit)? = null
    var onHookReply: ((ByteArray) -> Unit)? = null
    var onDataFrame: ((ByteArray) -> Unit)? = null

    @Volatile private var socket: Socket? = null
    private val writeLock = Any()
    private var runJob: Job? = null
    @Volatile private var connected = false
    // Set before closeSocket() in stop() so the IO thread can distinguish a
    // user-initiated teardown from a genuine session failure. Without this,
    // the IOException raised by closing the socket out from under runSession()
    // is caught by runLoop's `catch (e: Exception)` and fires onDisconnected,
    // which posts a "Reconnecting…" notification AFTER stopForeground has
    // removed the original — leaving a sticky notification with no service
    // to clear it.
    @Volatile private var stopped = false
    // Dedicated scope for write dispatch so callers (including the main UI thread)
    // can call sendControl / sendData without hitting NetworkOnMainThreadException.
    private val writeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val isConnected: Boolean get() = connected

    fun start(scope: CoroutineScope) {
        stopped = false
        runJob?.cancel()
        runJob = scope.launch(Dispatchers.IO) { runLoop() }
    }

    fun stop() {
        stopped = true
        runJob?.cancel()
        runJob = null
        writeScope.cancel()
        closeSocket()
    }

    /** Send a control-plane (portnum 357) JSON payload. Safe to call from any thread. */
    fun sendControl(json: ByteArray) {
        val frame = buildPeerFrame(357, json)
        writeScope.launch { writeFrameBlocking(frame) }
    }

    /** Send a data-plane (portnum 359) raw-bytes payload. Used by AttachedDevicePump
     *  to forward `FromRadio` frames from a locally-attached device. Any thread. */
    fun sendData(payload: ByteArray) {
        val frame = buildPeerFrame(359, payload)
        writeScope.launch { writeFrameBlocking(frame) }
    }

    private fun writeFrameBlocking(frame: ByteArray) {
        val s = socket ?: return
        try {
            synchronized(writeLock) {
                s.getOutputStream().write(frame)
                s.getOutputStream().flush()
            }
        } catch (e: Exception) {
            Log.d(TAG, "write failed: ${e.javaClass.simpleName}: ${e.message}")
            closeSocket()
        }
    }

    private suspend fun runLoop() {
        var backoffMs = 1_000L
        while (coroutineContext[Job]?.isActive == true) {
            try {
                runSession()
                backoffMs = 1_000L
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "session failed: ${e.message}")
                if (!stopped) onDisconnected?.invoke(e.message)
            }
            if (coroutineContext[Job]?.isActive != true) break
            delay(backoffMs)
            backoffMs = minOf(backoffMs * 2, 30_000L)
        }
    }

    private fun runSession() {
        val s = Socket()
        s.tcpNoDelay = true
        s.keepAlive = true
        // Assign before connect() so a concurrent stop() → closeSocket() can
        // interrupt a blocking connect — otherwise DISCONNECT during the 10s
        // connect window is a no-op for up to 10s.
        socket = s
        try {
            s.connect(InetSocketAddress(host, port), 10_000)
            // Read timeout so a silently-dead socket (wifi drop, NAT evict, peer hang)
            // surfaces as SocketTimeoutException within 45s. readExactly already
            // swallows it into a clean loop exit. Paired with the 20s status_req
            // heartbeat below, so idle links don't reconnect spuriously.
            s.soTimeout = 45_000
            Log.i(TAG, "connected to $host:$port; sending hello")

            val helloJson = """{"op":"hello","remote_id":"${jsonEscape(remoteId)}","version":"1.0","proto_version":$PROTO_VERSION,"token":"${jsonEscape(token)}"}"""
                .toByteArray(Charsets.UTF_8)
            val helloFrame = buildPeerFrame(357, helloJson)
            // Write directly instead of via writeFrame so we can distinguish
            // "socket was null" from "write threw" in logs.
            try {
                synchronized(writeLock) {
                    s.getOutputStream().write(helloFrame)
                    s.getOutputStream().flush()
                }
                Log.i(TAG, "hello sent (${helloFrame.size} bytes)")
            } catch (e: Exception) {
                Log.w(TAG, "hello write failed: ${e.message}")
                throw e
            }

            val inp = s.getInputStream()
            val first = readFrame(inp) ?: throw IOException("connection closed before welcome")
            val (portnum, payload) = first
            if (portnum != 357) throw IOException("unexpected welcome portnum $portnum")
            val welcome = try {
                JSONObject(String(payload, Charsets.UTF_8))
            } catch (e: Exception) {
                throw IOException("malformed welcome JSON: ${e.message}")
            }
            if (welcome.optString("op") != "welcome") {
                throw IOException("expected welcome, got op=${welcome.optString("op")}")
            }
            // Proto-version handshake.  Welcome carries server's proto_version
            // and min_supported; both default to 1 for legacy servers that
            // pre-date this field.  An "error" tag (e.g. "proto_version_too_old")
            // means the server actively rejected this client.
            val serverProto = welcome.optInt("proto_version", 1)
            val serverMin = welcome.optInt("min_supported", 1)
            val errorTag = welcome.optString("error", "")
            if (errorTag.isNotEmpty()) {
                throw IOException(
                    "server rejected hello: $errorTag " +
                        "(server_proto=$serverProto min_supported=$serverMin client_proto=$PROTO_VERSION)"
                )
            }
            if (PROTO_VERSION < serverMin) {
                throw IOException(
                    "client proto_version=$PROTO_VERSION below server min_supported=$serverMin " +
                        "— please update remote"
                )
            }
            if (PROTO_VERSION > serverProto) {
                Log.w(
                    TAG,
                    "client proto_version=$PROTO_VERSION newer than server $serverProto; " +
                        "some features may not work until meshbot is updated"
                )
            }

            connected = true
            if (!stopped) onConnected?.invoke(welcome)
            // App-level heartbeat: elicits a {"op":"status",…} reply from meshbot
            // every 20s, keeping frames flowing so the 45s read timeout only fires
            // on a genuinely dead link.
            val ping = writeScope.launch {
                while (isActive) {
                    delay(20_000)
                    sendControl(HEARTBEAT_JSON)
                }
            }
            try {
                while (!s.isClosed) {
                    val frame = readFrame(inp) ?: break
                    val (pn, pl) = frame
                    when (pn) {
                        357 -> onHookReply?.invoke(pl)
                        359 -> onDataFrame?.invoke(pl)
                        else -> Log.d(TAG, "ignoring frame on portnum $pn (${pl.size}B)")
                    }
                }
            } finally {
                ping.cancel()
                connected = false
                if (!stopped) onDisconnected?.invoke(null)
            }
        } finally {
            closeSocket()
        }
    }

    private fun readFrame(inp: InputStream): Pair<Int, ByteArray>? {
        val header = ByteArray(4)
        if (!readExactly(inp, header, 4)) return null
        if (header[0] != 0x94.toByte() || header[1] != 0xC3.toByte()) {
            Log.w(TAG, "bad framing magic: ${header[0]} ${header[1]}")
            return null
        }
        val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        if (len <= 0 || len > 64 * 1024) return null
        val body = ByteArray(len)
        if (!readExactly(inp, body, len)) return null
        return parsePeerFrame(body)
    }

    private fun readExactly(inp: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = try { inp.read(buf, off, len - off) } catch (_: Exception) { return false }
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun closeSocket() {
        val s = socket ?: return
        socket = null
        try { s.close() } catch (_: Exception) {}
    }

    private fun jsonEscape(s: String): String = buildString {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            in '\u0000'..'\u001f' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
    }
}
