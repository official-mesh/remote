// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/**
 * Unit tests for the pure protobuf helpers in ProtoReader.kt.
 * buildPeerFrame / parsePeerFrame carry the meshbot-remote wire format;
 * parseFromRadio is still used by AttachedDevicePump to identify the attached device.
 */
class ProtoReaderTest {

    private fun unframe(frame: ByteArray): ByteArray {
        assertEquals(0x94.toByte(), frame[0])
        assertEquals(0xC3.toByte(), frame[1])
        val len = ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
        assertEquals(len, frame.size - 4)
        return frame.copyOfRange(4, frame.size)
    }

    @Test
    fun `buildPeerFrame and parsePeerFrame round-trip on portnum 357`() {
        val payload = "hello from meshbot-remote".toByteArray(Charsets.UTF_8)
        val frame = buildPeerFrame(357, payload)
        val body = unframe(frame)
        val parsed = parsePeerFrame(body)
        assertNotNull(parsed)
        assertEquals(357, parsed!!.first)
        assertEquals(payload.toList(), parsed.second.toList())
    }

    @Test
    fun `buildPeerFrame and parsePeerFrame round-trip on portnum 359`() {
        val payload = ByteArray(200) { (it % 251).toByte() }
        val frame = buildPeerFrame(359, payload)
        val body = unframe(frame)
        val parsed = parsePeerFrame(body)
        assertNotNull(parsed)
        assertEquals(359, parsed!!.first)
        assertEquals(payload.toList(), parsed.second.toList())
    }

    @Test
    fun `buildPeerFrame handles large random payloads correctly`() {
        val random = Random(7)
        repeat(10) {
            val size = random.nextInt(4000)
            val payload = ByteArray(size).also { random.nextBytes(it) }
            val parsed = parsePeerFrame(unframe(buildPeerFrame(357, payload)))
            assertNotNull(parsed)
            assertEquals(payload.toList(), parsed!!.second.toList())
        }
    }

    @Test
    fun `parsePeerFrame returns null for unrelated protobuf`() {
        // Only a want_config_id field, no packet — parser should return null.
        val raw = buildWantConfigFrame()
        val body = raw.copyOfRange(4, raw.size)
        assertNull(parsePeerFrame(body))
    }

    @Test
    fun `buildWantConfigFrame produces a valid 4-byte-framed ToRadio`() {
        val raw = buildWantConfigFrame()
        assertEquals(0x94.toByte(), raw[0])
        assertEquals(0xC3.toByte(), raw[1])
        val len = ((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)
        assertEquals(len, raw.size - 4)
        // The inner bytes are ToRadio{want_config_id: varint}, which parsePeerFrame
        // (looking for MeshPacket in ToRadio.packet) correctly reports as no packet.
        assertNull(parsePeerFrame(raw.copyOfRange(4, raw.size)))
    }
}
