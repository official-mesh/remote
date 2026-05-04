// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayoutMediator
import org.officialmesh.remote.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    var proxyService: ProxyService? = null
        private set

    var linkUp = false
        private set

    var latestStatus: String = ""
        private set
    var latestStatusLevel: StatusLevel = StatusLevel.IDLE
        private set
    var latestDeviceInfo: DeviceInfo? = null
        private set
    var latestThemeColor: Int? = null
        private set

    enum class StatusLevel { IDLE, CONNECTING, CONNECTED, ERROR }

    private val pagerAdapter by lazy { MainPagerAdapter(this) }

    private val startupPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* ignore */ }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = (binder as ProxyService.LocalBinder).service
            proxyService = svc
            svc.onThemeColor = { color ->
                runOnUiThread {
                    latestThemeColor = color
                    connectFragment()?.onThemeColor(color)
                }
            }
            svc.onLinkStatus = { status ->
                runOnUiThread {
                    val level = when {
                        status.startsWith("Connected") -> StatusLevel.CONNECTED
                        status.startsWith("Disconnected") -> StatusLevel.ERROR
                        status.startsWith("Idle") -> StatusLevel.IDLE
                        else -> StatusLevel.CONNECTING
                    }
                    latestStatus = status
                    latestStatusLevel = level
                    val wasUp = linkUp
                    linkUp = status.startsWith("Connected")
                    updateHeaderStatus(status, level)
                    connectFragment()?.onLinkStatus(status, level)
                    if (wasUp != linkUp) {
                        hooksFragment()?.onLinkStateChanged(linkUp)
                        consoleFragment()?.onLinkStateChanged(linkUp)
                    }
                }
            }
            svc.onDeviceInfo = { info ->
                runOnUiThread {
                    latestDeviceInfo = info
                    connectFragment()?.onDeviceInfo(info)
                    svc.requestPrimaryState()
                }
            }
            svc.onPrimaryState = { ours ->
                runOnUiThread { connectFragment()?.onPrimaryState(ours) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            proxyService = null
            runOnUiThread { connectFragment()?.onThemeColor(null) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.viewPager.adapter = pagerAdapter
        // Keep all 3 fragments alive so their callbacks remain connected.
        binding.viewPager.offscreenPageLimit = 2

        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, position ->
            tab.text = when (position) {
                0 -> "Connect"
                1 -> "Hooks"
                2 -> "Console"
                else -> ""
            }
        }.attach()

        bindService(Intent(this, ProxyService::class.java), serviceConnection, BIND_AUTO_CREATE)

        requestStartupPermissions()
    }

    override fun onDestroy() {
        unbindService(serviceConnection)
        super.onDestroy()
    }

    /** Ask for the runtime permissions the app needs up front. BLUETOOTH_CONNECT in
     *  particular is required for ProxyService.startForeground(connectedDevice) to
     *  succeed on Android 14+ — without it, tapping CONNECT crashes before the link
     *  is even attempted. */
    private fun requestStartupPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed += android.Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) needed += android.Manifest.permission.BLUETOOTH_CONNECT
            if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) needed += android.Manifest.permission.BLUETOOTH_SCAN
        }
        if (needed.isNotEmpty()) startupPermissionLauncher.launch(needed.toTypedArray())
    }

    private fun updateHeaderStatus(text: String, level: StatusLevel) {
        binding.tvHeaderStatus.text = text
        val colorRes = when (level) {
            StatusLevel.IDLE -> R.color.status_idle
            StatusLevel.CONNECTING -> R.color.status_connecting
            StatusLevel.CONNECTED -> R.color.status_connected
            StatusLevel.ERROR -> R.color.status_error
        }
        binding.tvHeaderStatus.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun fragmentAt(position: Int): Fragment? =
        supportFragmentManager.findFragmentByTag("f$position")

    private fun connectFragment() = fragmentAt(0) as? ConnectFragment
    private fun hooksFragment() = fragmentAt(1) as? HooksFragment
    private fun consoleFragment() = fragmentAt(2) as? ConsoleFragment
}

private class MainPagerAdapter(activity: FragmentActivity) : FragmentStateAdapter(activity) {
    override fun getItemCount(): Int = 3

    override fun createFragment(position: Int): Fragment = when (position) {
        0 -> ConnectFragment()
        1 -> HooksFragment()
        2 -> ConsoleFragment()
        else -> throw IllegalStateException("unexpected position $position")
    }
}
