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
 * that, for a fraction of low-latency's power, and only while the cover screen is showing. Every frame goes to the Rust core, which decides what it means.
 */
class PodScanner(context: Context, private val onChange: () -> Unit) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var running = false

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)
    }

    private fun handle(result: ScanResult) {
        val data = result.scanRecord?.getManufacturerSpecificData(APPLE_CID) ?: return
        if (Core.nativeAdvert(data, System.currentTimeMillis())) onChange()
    }

    @SuppressLint("MissingPermission") // checked by MainActivity before start()
    fun start() {
        if (running) return
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setManufacturerData(APPLE_CID, byteArrayOf(0x07), byteArrayOf(0xFF.toByte()))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        runCatching { scanner.startScan(listOf(filter), settings, callback) }
            .onSuccess { running = true }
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
