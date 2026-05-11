// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.app.*
import android.content.Intent
import android.content.SharedPreferences
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import java.util.UUID

private const val PREFS_NAME = "remote"
private const val KEY_REMOTE_ID = "remote_id"

class ProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var link: MeshbotLink? = null
    private var device: DeviceConnection? = null
    private var pump: AttachedDevicePump? = null

    var lastDeviceInfo: DeviceInfo? = null
    /** Multi-listener dispatch for portnum-357 replies so the Hooks and Console
     *  fragments can both observe the stream without clobbering each other. */
    private val hookPacketListeners = java.util.concurrent.CopyOnWriteArrayList<(ByteArray) -> Unit>()

    fun addHookPacketListener(listener: (ByteArray) -> Unit) {
        hookPacketListeners.add(listener)
    }

    fun removeHookPacketListener(listener: (ByteArray) -> Unit) {
        hookPacketListeners.remove(listener)
    }

    var onThemeColor: ((Int?) -> Unit)? = null
    var onLinkStatus: ((String) -> Unit)? = null
    var onDeviceInfo: ((DeviceInfo) -> Unit)? = null
    /** Fires on each `primary` reply: `ours` is true iff meshbot's current primary is
     *  the attached radio belonging to *this* remote. */
    var onPrimaryState: ((ours: Boolean) -> Unit)? = null

    /** Send a portnum-357 control op to meshbot — used by HooksFragment / ConsoleFragment. */
    fun sendControl(json: ByteArray) { link?.sendControl(json) }

    fun setPrimary(ifaceKey: String?) {
        val payload = if (ifaceKey == null)
            """{"op":"set_primary","nid":null}"""
        else
            """{"op":"set_primary","nid":${JSONObject.quote(ifaceKey)}}"""
        link?.sendControl(payload.toByteArray(Charsets.UTF_8))
    }

    fun requestPrimaryState() {
        link?.sendControl("""{"op":"primary_req"}""".toByteArray(Charsets.UTF_8))
    }

    inner class LocalBinder : Binder() {
        val service get() = this@ProxyService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    fun startLink(host: String, port: Int, token: String) {
        detachLink()
        val remoteId = getOrCreateRemoteId()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notification_text)))
        val l = MeshbotLink(host, port, token, remoteId)
        l.onConnected = { welcome ->
            applyTheme(welcome.optJSONObject("theme"))
            onLinkStatus?.invoke("Connected to meshbot")
            updateNotification("Connected to meshbot")
        }
        l.onDisconnected = { reason ->
            onLinkStatus?.invoke(reason?.let { "Disconnected: $it" } ?: "Disconnected")
            updateNotification("Reconnecting…")
        }
        l.onHookReply = { bytes ->
            runCatching {
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                when (obj.optString("op")) {
                    "status", "welcome" -> obj.optJSONObject("theme")?.let { applyTheme(it) }
                    "primary" -> onPrimaryState?.invoke(obj.optBoolean("ours"))
                    else -> Unit
                }
            }
            hookPacketListeners.forEach { it.invoke(bytes) }
        }
        l.onDataFrame = { /* no-op default; replaced by AttachedDevicePump when a device attaches */ }
        link = l
        l.start(scope)
    }

    fun attachDevice(new: DeviceConnection) {
        val l = link ?: return
        detachDevice()
        device = new
        val p = AttachedDevicePump(new, l) { info ->
            lastDeviceInfo = info
            onDeviceInfo?.invoke(info)
            updateNotification("Device: ${info.displayName}")
        }
        pump = p
        p.start(scope)
    }

    fun detachDevice() {
        pump?.stop()
        pump = null
        device = null
        if (lastDeviceInfo != null) {
            lastDeviceInfo = null
        }
    }

    fun stopLink() {
        detachDevice()
        detachLink()
        lastDeviceInfo = null
        // Notify consumers (MainActivity) that we're back to idle. Do NOT null
        // onLinkStatus / onDeviceInfo / onThemeColor — MainActivity installs them
        // once in onServiceConnected, which doesn't fire again while the binding
        // is alive (BIND_AUTO_CREATE). hookPacketListeners is managed by the
        // Hooks/Console fragments via onLinkStateChanged; don't clear it here.
        // Use "Idle" rather than "Disconnected" so the header doesn't flash red
        // on a user-initiated disconnect (MainActivity maps startsWith("Disconnected")
        // to the red ERROR level).
        onLinkStatus?.invoke("Idle")
        onThemeColor?.invoke(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Null the link's own callbacks and stop it. Callbacks are nulled BEFORE stop()
     *  so neither runSession's finally-block nor runLoop's exception path can post
     *  stale status through callbacks whose consumers have already moved on. */
    private fun detachLink() {
        link?.let { l ->
            l.onConnected = null
            l.onDisconnected = null
            l.onHookReply = null
            l.onDataFrame = null
            l.stop()
        }
        link = null
    }

    override fun onDestroy() {
        stopLink()
        scope.cancel()
        super.onDestroy()
    }

    private fun applyTheme(themeObj: JSONObject?) {
        val hex = themeObj?.optString("primary")?.takeIf { it.isNotEmpty() }
        val color = hex?.let { runCatching { android.graphics.Color.parseColor(it) }.getOrNull() }
        onThemeColor?.invoke(color)
    }

    private fun getOrCreateRemoteId(): String {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        prefs.getString(KEY_REMOTE_ID, null)?.let { return it }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_REMOTE_ID, generated).apply()
        return generated
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    companion object {
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "remote"
    }
}
