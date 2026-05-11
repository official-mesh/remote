// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.hardware.usb.UsbDeviceConnection
import com.hoho.android.usbserial.driver.UsbSerialPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class UsbSerialConnection(
    private val port: UsbSerialPort,
    private val connection: UsbDeviceConnection,
) : DeviceConnection {

    init {
        port.open(connection)
        port.setParameters(921600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
    }

    override suspend fun read(buf: ByteArray): Int? = withContext(Dispatchers.IO) {
        try {
            val n = port.read(buf, READ_TIMEOUT_MS)
            if (n <= 0) null else n
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun write(buf: ByteArray, len: Int) = withContext(Dispatchers.IO) {
        port.write(buf.copyOf(len), WRITE_TIMEOUT_MS)
    }

    override fun close() {
        runCatching { port.close() }
        runCatching { connection.close() }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 200
        private const val WRITE_TIMEOUT_MS = 2000
    }
}
