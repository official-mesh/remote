// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import android.Manifest
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.*
import android.content.res.ColorStateList
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.*
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber
import org.officialmesh.remote.databinding.FragmentConnectBinding
import org.officialmesh.remote.databinding.DialogEndpointBinding

private const val ACTION_USB_PERMISSION = "org.officialmesh.remote.USB_PERMISSION"
private const val PREFS_NAME = "remote"
private const val KEY_HOST = "endpoint_host"
private const val KEY_PORT = "endpoint_port"
private const val KEY_TOKEN = "endpoint_token"

class ConnectFragment : Fragment() {

    private var _binding: FragmentConnectBinding? = null
    private val binding get() = _binding!!

    private val defaultAccentColor: Int by lazy {
        ContextCompat.getColor(requireContext(), R.color.teal_400)
    }

    private val bleMgmtResults = mutableListOf<android.bluetooth.BluetoothDevice>()
    private var usbMgmtDrivers = listOf<UsbSerialDriver>()
    private var mgmtSelectedIndex = 0

    private val isMgmtUsbSelected
        get() = binding.toggleMgmtTransport.checkedButtonId == R.id.btnMgmtUsb

    private val prefs by lazy {
        requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val main get() = requireActivity() as MainActivity

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) {
            if (Manifest.permission.BLUETOOTH_SCAN in granted) scanBleForMgmt()
        } else {
            Toast.makeText(requireContext(), "Permission required", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentConnectBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        refreshEndpointLabel()

        binding.btnToggle.setOnClickListener {
            if (main.linkUp) disconnectLink() else connectLink()
        }

        binding.btnEditEndpoint.setOnClickListener { showEndpointDialog() }

        binding.toggleMgmtTransport.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            if (isMgmtUsbSelected) refreshUsbForMgmt() else {
                bleMgmtResults.clear()
                setMgmtDropdown(listOf("Tap Scan"))
                binding.btnRefreshMgmt.text = "Scan"
            }
        }

        binding.btnRefreshMgmt.setOnClickListener { scanForMgmt() }
        binding.btnAttachDevice.setOnClickListener { attachSelectedDevice() }
        binding.btnDetachDevice.setOnClickListener {
            main.proxyService?.detachDevice()
            binding.tvCurrentDevice.text = "No device attached"
            binding.cardDeviceInfo.visibility = View.GONE
            binding.switchDefaultTarget.setOnCheckedChangeListener(null)
            binding.switchDefaultTarget.isChecked = false
            binding.switchDefaultTarget.isEnabled = false
        }

        // Apply initial state from MainActivity.
        onLinkStatus(main.latestStatus, main.latestStatusLevel)
        binding.btnToggle.text = if (main.linkUp) "DISCONNECT" else "CONNECT"
        showDeviceMgmt(main.linkUp)
        main.latestDeviceInfo?.let { showDeviceInfo(it) }
        applyThemeColor(main.latestThemeColor)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    // ── Public callbacks invoked by MainActivity ────────────────────────────

    fun onLinkStatus(status: String, level: MainActivity.StatusLevel) {
        _binding ?: return
        setStatus(status, level)
        binding.btnToggle.text = if (main.linkUp) "DISCONNECT" else "CONNECT"
        showDeviceMgmt(main.linkUp)
        if (!main.linkUp) {
            binding.cardDeviceInfo.visibility = View.GONE
        }
    }

    fun onDeviceInfo(info: DeviceInfo) {
        _binding ?: return
        showDeviceInfo(info)
    }

    fun onPrimaryState(ours: Boolean) {
        _binding ?: return
        binding.switchDefaultTarget.setOnCheckedChangeListener(null)
        binding.switchDefaultTarget.isChecked = ours
        binding.switchDefaultTarget.setOnCheckedChangeListener(defaultTargetListener)
    }

    fun onThemeColor(color: Int?) {
        _binding ?: return
        applyThemeColor(color)
    }

    // ── Internal helpers ───────────────────────────────────────────────────

    private val defaultTargetListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        val info = main.proxyService?.lastDeviceInfo ?: return@OnCheckedChangeListener
        val key = if (info.nodeHex.isNotEmpty()) "remote:${info.nodeHex}" else null
        main.proxyService?.setPrimary(if (checked) key else null)
    }

    private fun connectLink() {
        val host = prefs.getString(KEY_HOST, "") ?: ""
        val port = prefs.getInt(KEY_PORT, 4404)
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        if (host.isEmpty() || token.isEmpty()) {
            Toast.makeText(requireContext(), "Set the meshbot endpoint first", Toast.LENGTH_LONG).show()
            showEndpointDialog()
            return
        }
        setStatus("Connecting…", MainActivity.StatusLevel.CONNECTING)
        requireContext().startForegroundService(Intent(requireContext(), ProxyService::class.java))
        main.proxyService?.startLink(host, port, token)
    }

    private fun disconnectLink() {
        // stopLink() already calls stopSelf(); no need for an explicit stopService.
        main.proxyService?.stopLink()
        binding.btnToggle.text = "CONNECT"
        binding.cardDeviceInfo.visibility = View.GONE
        showDeviceMgmt(false)
        setStatus(getString(R.string.status_idle), MainActivity.StatusLevel.IDLE)
        applyThemeColor(null)
    }

    private fun showEndpointDialog() {
        val dlgBinding = DialogEndpointBinding.inflate(layoutInflater)
        dlgBinding.editHost.setText(prefs.getString(KEY_HOST, ""))
        dlgBinding.editPort.setText(prefs.getInt(KEY_PORT, 4404).toString())
        dlgBinding.editToken.setText(prefs.getString(KEY_TOKEN, ""))
        AlertDialog.Builder(requireContext())
            .setTitle("Meshbot endpoint")
            .setView(dlgBinding.root)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString(KEY_HOST, dlgBinding.editHost.text.toString().trim())
                    .putInt(KEY_PORT, dlgBinding.editPort.text.toString().toIntOrNull() ?: 4404)
                    .putString(KEY_TOKEN, dlgBinding.editToken.text.toString())
                    .apply()
                refreshEndpointLabel()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshEndpointLabel() {
        val host = prefs.getString(KEY_HOST, "") ?: ""
        val port = prefs.getInt(KEY_PORT, 4404)
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        binding.tvEndpoint.text = when {
            host.isEmpty() -> "(not configured)"
            token.isEmpty() -> "$host:$port  (no token)"
            else -> "$host:$port"
        }
    }

    private fun showDeviceInfo(info: DeviceInfo) {
        binding.tvDeviceName.text = info.displayName
        binding.tvDeviceId.text = info.nodeHex
        binding.cardDeviceInfo.visibility = View.VISIBLE
        binding.tvCurrentDevice.text = info.displayName
        binding.switchDefaultTarget.isEnabled = true
        binding.switchDefaultTarget.setOnCheckedChangeListener(defaultTargetListener)
    }

    private fun showDeviceMgmt(show: Boolean) {
        binding.cardDeviceMgmt.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun scanForMgmt() {
        if (isMgmtUsbSelected) refreshUsbForMgmt() else scanBleForMgmt()
    }

    private fun refreshUsbForMgmt() {
        val usbManager = requireContext().getSystemService(Context.USB_SERVICE) as UsbManager
        usbMgmtDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        val labels = if (usbMgmtDrivers.isEmpty()) listOf("No USB devices")
        else usbMgmtDrivers.map { it.device.productName ?: it.device.deviceName }
        setMgmtDropdown(labels)
        binding.btnRefreshMgmt.text = "Refresh"
    }

    private fun scanBleForMgmt() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            requireContext().checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            )
            return
        }
        bleMgmtResults.clear()
        setMgmtDropdown(listOf("Scanning…"))
        val btManager = requireContext().getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val mgmtScanner = btManager.adapter.bluetoothLeScanner
        val cb = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) {
                requireActivity().runOnUiThread { setMgmtDropdown(listOf("Scan failed (error $errorCode)")) }
            }
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.name == null) return
                if (bleMgmtResults.none { it.address == result.device.address }) {
                    bleMgmtResults.add(result.device)
                    requireActivity().runOnUiThread {
                        setMgmtDropdown(bleMgmtResults.map { it.name ?: it.address })
                    }
                }
            }
        }
        mgmtScanner?.startScan(
            listOf(
                ScanFilter.Builder()
                    .setServiceUuid(android.os.ParcelUuid.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd"))
                    .build()
            ),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            cb
        )
        Handler(Looper.getMainLooper()).postDelayed({
            mgmtScanner?.stopScan(cb)
            requireActivity().runOnUiThread {
                if (bleMgmtResults.isEmpty()) setMgmtDropdown(listOf("No devices found"))
            }
        }, 5000)
    }

    private fun attachSelectedDevice() {
        if (isMgmtUsbSelected) {
            val driver = usbMgmtDrivers.getOrNull(mgmtSelectedIndex) ?: return
            requestUsbPermission(driver.device) {
                val usbManager = requireContext().getSystemService(Context.USB_SERVICE) as UsbManager
                val conn = usbManager.openDevice(driver.device) ?: run {
                    setStatus("Failed to open USB device", MainActivity.StatusLevel.ERROR)
                    return@requestUsbPermission
                }
                val usbConn = UsbSerialConnection(driver.ports[0], conn)
                main.proxyService?.attachDevice(usbConn)
                binding.tvCurrentDevice.text = driver.device.productName ?: driver.device.deviceName
            }
        } else {
            val dev = bleMgmtResults.getOrNull(mgmtSelectedIndex) ?: return
            val conn = BleConnection(requireContext(), dev.address)
            main.proxyService?.attachDevice(conn)
            binding.tvCurrentDevice.text = dev.name ?: dev.address
        }
    }

    private fun setMgmtDropdown(labels: List<String>) {
        mgmtSelectedIndex = 0
        val adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_dropdown_item_1line, labels
        )
        binding.spinnerDeviceMgmt.setAdapter(adapter)
        binding.spinnerDeviceMgmt.setText(labels.firstOrNull() ?: "", false)
        binding.spinnerDeviceMgmt.setOnItemClickListener { _, _, position, _ ->
            mgmtSelectedIndex = position
        }
    }

    private fun applyThemeColor(color: Int?) {
        val c = color ?: defaultAccentColor
        val csl = ColorStateList.valueOf(c)
        binding.tvDeviceName.setTextColor(c)
        binding.btnToggle.backgroundTintList = csl
    }

    private fun setStatus(text: String, level: MainActivity.StatusLevel = MainActivity.StatusLevel.IDLE) {
        binding.tvStatus.text = text
        val colorRes = when (level) {
            MainActivity.StatusLevel.IDLE -> R.color.status_idle
            MainActivity.StatusLevel.CONNECTING -> R.color.status_connecting
            MainActivity.StatusLevel.CONNECTED -> R.color.status_connected
            MainActivity.StatusLevel.ERROR -> R.color.status_error
        }
        binding.statusDot.backgroundTintList =
            ContextCompat.getColorStateList(requireContext(), colorRes)
    }

    private fun requestUsbPermission(device: UsbDevice, onGranted: () -> Unit) {
        val usbManager = requireContext().getSystemService(Context.USB_SERVICE) as UsbManager
        if (usbManager.hasPermission(device)) { onGranted(); return }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                requireContext().unregisterReceiver(this)
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) onGranted()
                else Toast.makeText(context, "USB permission denied", Toast.LENGTH_SHORT).show()
            }
        }
        requireContext().registerReceiver(
            receiver, IntentFilter(ACTION_USB_PERMISSION), Context.RECEIVER_NOT_EXPORTED
        )
        val pi = PendingIntent.getBroadcast(
            requireContext(), 0, Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE
        )
        usbManager.requestPermission(device, pi)
    }
}
