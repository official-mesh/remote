// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

/**
 * End-to-end test: spin up a fake meshbot listener on a loopback port,
 * point a real [MeshbotLink] at it, and verify hello/welcome + frame I/O.
 */
class MeshbotLinkTest {

    private fun pickPort(): Int {
        val s = ServerSocket()
        s.bind(InetSocketAddress("127.0.0.1", 0))
        val p = s.localPort
        s.close()
        return p
    }

    @Test
    fun `hello and welcome round trip succeeds`() = runBlocking {
        val port = pickPort()
        val server = ServerSocket()
        server.bind(InetSocketAddress("127.0.0.1", port))
        val receivedHello = CompletableDeferred<JSONObject>()
        val welcomeSent = CompletableDeferred<Unit>()

        val serverJob = GlobalScope.launch(Dispatchers.IO) {
            val client = server.accept()
            val inp = client.getInputStream()
            val header = ByteArray(4); inp.read(header)
            val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
            val body = ByteArray(len); var off = 0
            while (off < len) off += inp.read(body, off, len - off)
            val (pn, payload) = parsePeerFrame(body)!!
            assertEquals(357, pn)
            val hello = JSONObject(String(payload, StandardCharsets.UTF_8))
            receivedHello.complete(hello)

            // Send welcome
            val welcome = JSONObject()
                .put("op", "welcome")
                .put("theme", JSONObject().put("primary", "#123456"))
                .toString().toByteArray(StandardCharsets.UTF_8)
            client.getOutputStream().write(buildPeerFrame(357, welcome))
            welcomeSent.complete(Unit)

            // Wait for the test to close us.
            try { inp.read(ByteArray(1)) } catch (_: Exception) {}
        }

        val link = MeshbotLink("127.0.0.1", port, "secret", "remote-1")
        val welcomeArrived = CompletableDeferred<JSONObject>()
        link.onConnected = { w -> welcomeArrived.complete(w) }

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        link.start(scope)

        try {
            val hello = withTimeout(3000) { receivedHello.await() }
            assertEquals("hello", hello.getString("op"))
            assertEquals("secret", hello.getString("token"))
            assertEquals("remote-1", hello.getString("remote_id"))

            withTimeout(3000) { welcomeSent.await() }
            val w = withTimeout(3000) { welcomeArrived.await() }
            assertEquals("welcome", w.getString("op"))
            assertEquals("#123456", w.getJSONObject("theme").getString("primary"))
        } finally {
            link.stop()
            scope.cancel()
            serverJob.cancel()
            server.close()
        }
    }

    @Test
    fun `sendControl delivers portnum 357 frame to server`() = runBlocking {
        val port = pickPort()
        val server = ServerSocket()
        server.bind(InetSocketAddress("127.0.0.1", port))
        val receivedOps = mutableListOf<JSONObject>()
        val gotList = CompletableDeferred<Unit>()

        val serverJob = GlobalScope.launch(Dispatchers.IO) {
            val client = server.accept()
            val inp = client.getInputStream()

            fun readFrame(): Pair<Int, ByteArray>? {
                val header = ByteArray(4); var off = 0
                while (off < 4) {
                    val n = inp.read(header, off, 4 - off); if (n < 0) return null; off += n
                }
                val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                val body = ByteArray(len); off = 0
                while (off < len) {
                    val n = inp.read(body, off, len - off); if (n < 0) return null; off += n
                }
                return parsePeerFrame(body)
            }

            // hello
            readFrame()
            client.getOutputStream().write(
                buildPeerFrame(357, """{"op":"welcome"}""".toByteArray())
            )

            while (true) {
                val f = readFrame() ?: break
                val (pn, pl) = f
                if (pn == 357) {
                    val obj = JSONObject(String(pl, StandardCharsets.UTF_8))
                    receivedOps.add(obj)
                    if (obj.optString("op") == "list") gotList.complete(Unit)
                }
            }
        }

        val link = MeshbotLink("127.0.0.1", port, "t", "r")
        val connected = CompletableDeferred<Unit>()
        link.onConnected = { connected.complete(Unit) }
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        link.start(scope)

        try {
            withTimeout(3000) { connected.await() }
            link.sendControl("""{"op":"list"}""".toByteArray())
            withTimeout(3000) { gotList.await() }
            assertTrue(receivedOps.any { it.optString("op") == "list" })
        } finally {
            link.stop()
            scope.cancel()
            serverJob.cancel()
            server.close()
        }
    }
}
