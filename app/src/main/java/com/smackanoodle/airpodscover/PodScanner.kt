package com.smackanoodle.airpodscover

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context

/**
 * Listens for the case's proximity-pairing adverts. The buds only broadcast for a couple
 * of seconds after the lid opens. Balanced mode (about 1 s of every 4 s) usually catches
 * that, for a fraction of low-latency's power. Low-power mode (hardware-filtered) is
 * used while the screen is on just to notice a case being opened for the popup. Every
 * frame goes to the Rust core, which decides what it means.
 */
class PodScanner(context: Context, private val onChange: () -> Unit) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var running = false
    private var lowPower = false
    private var lastLog = 0L

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)
    }

    private fun handle(result: ScanResult) {
        val data = result.scanRecord?.getManufacturerSpecificData(APPLE_CID) ?: return
        val addr = result.device?.address ?: ""
        val now = System.currentTimeMillis()
        if (now - lastLog > 2000) { // what the case is sending, at most every 2 s
            lastLog = now
            android.util.Log.d("PodScanner", "advert ${addr.takeLast(5)} rssi=${result.rssi} " +
                data.joinToString("") { "%02x".format(it) })
        }
        if (Core.nativeAdvert(data, addr, result.rssi, now)) onChange()
    }

    @SuppressLint("MissingPermission") // checked by MainActivity before start()
    fun start(lowPower: Boolean = false) {
        if (running && lowPower == this.lowPower) return
        if (running) stop()
        this.lowPower = lowPower
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setManufacturerData(APPLE_CID, byteArrayOf(0x07), byteArrayOf(0xFF.toByte()))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        runCatching { scanner.startScan(listOf(filter), settings, callback) }
            .onSuccess { running = true; android.util.Log.d("PodScanner", "scanning, lowPower=$lowPower") }
            .onFailure { android.util.Log.w("PodScanner", "scan failed", it) }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!running) return
        runCatching { adapter?.bluetoothLeScanner?.stopScan(callback) }
        running = false
    }

    companion object {
        const val APPLE_CID = 0x004C
    }
}
