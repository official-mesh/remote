// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

interface DeviceConnection {
    /** Blocking read — returns bytes read from the device, or null on error/close. */
    suspend fun read(buf: ByteArray): Int?

    /** Write bytes to the device. */
    suspend fun write(buf: ByteArray, len: Int)

    fun close()

    /** Suspend until the device is ready to accept writes. Default: no-op (sync devices). */
    suspend fun awaitReady() {}
}
