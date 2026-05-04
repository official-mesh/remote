// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.bluetooth.*
import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.UUID

private const val TAG = "Remote/BLE"

// Meshtastic BLE GATT identifiers. Defined on the device side in
// `meshtastic/firmware/src/BluetoothCommon.h` (`MESH_SERVICE_UUID`, `TORADIO_UUID`,
// `FROMRADIO_UUID`, `FROMNUM_UUID`). Keep in sync with firmware; a mismatch surfaces
// as "Meshtastic service not found" at connect time.
private val SERVICE_UUID   = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
private val TORADIO_UUID   = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
private val FROMRADIO_UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
private val FROMNUM_UUID   = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
// Bluetooth SIG standard Client Characteristic Configuration Descriptor — enables notifications.
private val CCCD_UUID      = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

private const val START1: Byte = 0x94.toByte()
private const val START2: Byte = 0xc3.toByte()
private const val HEADER_LEN = 4

class BleConnection(
    context: Context,
    address: String,
) : DeviceConnection {

    private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
    private var gatt: BluetoothGatt? = null
    private val connectLatch = CompletableDeferred<Unit>()

    // Single-token semaphore: only one BLE operation in flight at a time.
    // Android BLE silently drops ops issued while another is pending.
    private val bleGate = Channel<Unit>(1).also { it.trySend(Unit) }
    private val bleScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Ack for the current in-flight TORADIO write; set before issuing, cleared in callback.
    // Volatile because the setter (write()) runs on the caller's coroutine while the clearer
    // (onCharacteristicWrite) runs on a binder thread; bleGate sequences access, but the
    // annotation documents the cross-thread handoff explicitly.
    @Volatile private var writeAck: CompletableDeferred<Unit>? = null


    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d(TAG, "Connected — requesting MTU 512")
                g.requestMtu(512)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "Disconnected (status=$status)")
                inbound.close()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "onMtuChanged mtu=$mtu status=$status — discovering services")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.d(TAG, "onServicesDiscovered status=$status")
            val service = g.getService(SERVICE_UUID)
            if (service == null) {
                Log.e(TAG, "Meshtastic service not found. Discovered services:")
                g.services.forEach { Log.e(TAG, "  service: ${it.uuid}") }
                connectLatch.completeExceptionally(Exception("Meshtastic service not found"))
                return
            }
            Log.d(TAG, "Service found. Characteristics:")
            service.characteristics.forEach {
                Log.d(TAG, "  char: ${it.uuid} props=0x${it.properties.toString(16)} writeType=${it.writeType}")
            }

            val fromNum = service.getCharacteristic(FROMNUM_UUID)
            if (fromNum == null) {
                Log.e(TAG, "FROMNUM not found — characteristics listed above")
                connectLatch.completeExceptionally(Exception("FROMNUM characteristic not found"))
                return
            }
            g.setCharacteristicNotification(fromNum, true)
            val cccd = fromNum.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
                Log.d(TAG, "Writing CCCD to enable notifications")
            } else {
                Log.w(TAG, "CCCD descriptor not found — completing without it")
                connectLatch.complete(Unit)
                bleScope.launch { drainFromRadio(g) }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            Log.d(TAG, "onDescriptorWrite status=$status uuid=${d.uuid}")
            connectLatch.complete(Unit)
            // Drain any packets the device buffered before we subscribed.
            bleScope.launch { drainFromRadio(g) }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int,
        ) {
            Log.d(TAG, "onCharacteristicWrite status=$status uuid=${c.uuid}")
            val ack = writeAck
            writeAck = null
            ack?.complete(Unit)
            bleGate.trySend(Unit) // release gate
        }

        // API 33+ — preferred on Android 13+
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            Log.d(TAG, "onCharacteristicChanged (new) uuid=${c.uuid} len=${value.size}")
            if (c.uuid == FROMNUM_UUID) bleScope.launch { drainFromRadio(g) }
        }

        // Legacy — kept for older ROMs
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            Log.d(TAG, "onCharacteristicChanged (legacy) uuid=${c.uuid}")
            if (c.uuid == FROMNUM_UUID) bleScope.launch { drainFromRadio(g) }
        }

        // API 33+
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            Log.d(TAG, "onCharacteristicRead (new) uuid=${c.uuid} status=$status len=${value.size}")
            if (c.uuid != FROMRADIO_UUID) { bleGate.trySend(Unit); return }
            handleFromRadio(g, if (status == 0) value else ByteArray(0))
        }

        // Legacy
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val value = c.value ?: ByteArray(0)
            Log.d(TAG, "onCharacteristicRead (legacy) uuid=${c.uuid} status=$status len=${value.size}")
            if (c.uuid != FROMRADIO_UUID) { bleGate.trySend(Unit); return }
            handleFromRadio(g, if (status == 0) value else ByteArray(0))
        }
    }

    init {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        Log.d(TAG, "Connecting to $address")
        gatt = adapter.getRemoteDevice(address).connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    // Central handler for every FROMRADIO read result (called from both callback signatures).
    private fun handleFromRadio(g: BluetoothGatt, value: ByteArray) {
        if (value.isEmpty()) { Log.d(TAG, "FROMRADIO empty — drain done"); bleGate.trySend(Unit); return }
        enqueueFrame(value)
        continueRead(g) // gate stays held; loop until empty
    }

    private fun enqueueFrame(payload: ByteArray) {
        val frame = ByteArray(HEADER_LEN + payload.size)
        frame[0] = START1; frame[1] = START2
        frame[2] = (payload.size shr 8).toByte()
        frame[3] = payload.size.toByte()
        payload.copyInto(frame, HEADER_LEN)
        inbound.trySend(frame)
    }

    // Issue a read while already holding the gate (called from onCharacteristicRead).
    private fun continueRead(g: BluetoothGatt) {
        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(FROMRADIO_UUID)
        if (ch == null) { bleGate.trySend(Unit); return }
        if (!g.readCharacteristic(ch)) {
            Log.w(TAG, "readCharacteristic returned false — releasing gate")
            bleGate.trySend(Unit)
        }
    }

    // Acquire the gate and start a FROMRADIO drain loop.
    private suspend fun drainFromRadio(g: BluetoothGatt) {
        bleGate.receive() // acquire
        continueRead(g)   // gate held until continueRead chain hits empty packet
    }

    suspend fun awaitConnected() {
        Log.d(TAG, "Awaiting GATT ready…")
        connectLatch.await()
        Log.d(TAG, "GATT ready")
    }

    override suspend fun awaitReady() = connectLatch.await()

    private var pendingFrame: ByteArray? = null
    private var pendingOffset = 0

    override suspend fun read(buf: ByteArray): Int? {
        if (pendingFrame == null) {
            pendingFrame = try { inbound.receive() } catch (_: Exception) { return null }
            pendingOffset = 0
        }
        val frame = pendingFrame!!
        val toCopy = minOf(frame.size - pendingOffset, buf.size)
        frame.copyInto(buf, 0, pendingOffset, pendingOffset + toCopy)
        pendingOffset += toCopy
        if (pendingOffset >= frame.size) pendingFrame = null
        return toCopy
    }

    override suspend fun write(buf: ByteArray, len: Int) {
        if (len <= HEADER_LEN) return
        val payload = buf.copyOfRange(HEADER_LEN, len)
        Log.d(TAG, "Writing ${payload.size} bytes to TORADIO")
        val g = gatt ?: return
        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(TORADIO_UUID) ?: return

        bleGate.receive() // wait for gate
        val ack = CompletableDeferred<Unit>()
        writeAck = ack

        Log.d(TAG, "writeCharacteristic TORADIO ${payload.size} bytes writeType=${ch.writeType} props=0x${ch.properties.toString(16)}")
        val ok = withContext(Dispatchers.Main) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = payload
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        }
        if (!ok) {
            Log.w(TAG, "writeCharacteristic returned false — releasing gate")
            writeAck = null
            bleGate.trySend(Unit)
            return
        }
        ack.await() // wait for onCharacteristicWrite; gate released there

        // Firmware only sends FROMNUM notifications in STATE_SEND_PACKETS — during the config
        // handshake it is silent.  Poll FROMRADIO immediately after every write so the handshake
        // doesn't stall waiting for a notification that will never come.
        val gForDrain = gatt ?: return
        bleScope.launch { drainFromRadio(gForDrain) }
    }

    override fun close() {
        Log.d(TAG, "close()")
        inbound.close()
        bleScope.cancel()
        runCatching { gatt?.close() }
        gatt = null
    }
}
