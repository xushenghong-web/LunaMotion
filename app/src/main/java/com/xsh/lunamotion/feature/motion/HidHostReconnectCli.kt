// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.motion

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Looper
import kotlin.system.exitProcess

/**
 * Root-executed `app_process` entry point bundled inside the same APK that
 * triggers `BluetoothDevice.connect()` (`IBluetooth.connectAllEnabledProfiles`)
 * to re-attach a bonded headset's Classic Bluetooth HID profile (`HID_HOST`)
 * after ear-removal / idle sleep drops HID while A2DP/HFP stays connected.
 *
 * Uses `IBluetooth` Binder directly rather than `Context.bindService`, because
 * standalone `app_process` has no ActivityManager ProcessRecord.
 */
object HidHostReconnectCli {

    private const val EXIT_OK = 0
    private const val EXIT_BAD_ARGS = 1
    private const val EXIT_NO_ADAPTER = 3
    private const val EXIT_CONNECT_FAILED = 4
    private const val BT_STATUS_SUCCESS = 0

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) exitProcess(EXIT_BAD_ARGS)
        val code = triggerConnectAllEnabledProfiles(args[0])
        exitProcess(code)
    }

    @Suppress("ReturnCount") // reflection guard chain for standalone root CLI
    private fun triggerConnectAllEnabledProfiles(mac: String): Int {
        initBluetoothServiceManager()
        val adapter = obtainBluetoothAdapter() ?: return EXIT_NO_ADAPTER
        if (!adapter.isEnabled) return EXIT_NO_ADAPTER
        val device = adapter.getRemoteDevice(mac)
        return invokeDeviceConnect(device)
    }

    /** Standalone `app_process` skips ZygoteInit's mainline registration. */
    private fun initBluetoothServiceManager() {
        try {
            val initClass = Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
            val mgrClass = Class.forName("android.os.BluetoothServiceManager")
            val ctor = mgrClass.getDeclaredConstructor().apply { isAccessible = true }
            val mgr = ctor.newInstance()
            initClass.getMethod("setBluetoothServiceManager", mgrClass).invoke(null, mgr)
        } catch (_: ReflectiveOperationException) {
            // Already initialized or pre-Android-13 ROM without BluetoothServiceManager.
        }
    }

    private fun obtainBluetoothAdapter(): BluetoothAdapter? = try {
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = activityThreadClass.getMethod("systemMain").invoke(null)
        val context = activityThreadClass.getMethod("getSystemContext").invoke(thread) as? Context
        val manager = context?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    } catch (_: ReflectiveOperationException) {
        null
    }

    private fun invokeDeviceConnect(device: BluetoothDevice): Int = try {
        val method = device.javaClass.getMethod("connect")
        val result = method.invoke(device)
        val ok = when (result) {
            is Int -> result == BT_STATUS_SUCCESS
            is Boolean -> result
            else -> false
        }
        if (ok) EXIT_OK else EXIT_CONNECT_FAILED
    } catch (_: ReflectiveOperationException) {
        EXIT_CONNECT_FAILED
    }
}
