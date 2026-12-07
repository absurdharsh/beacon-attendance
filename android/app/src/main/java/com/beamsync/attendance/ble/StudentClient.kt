package com.beamsync.attendance.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid

/**
 * Runs the student's phone as a BLE Central: scans for [BleConstants.SERVICE_UUID],
 * connects to the teacher's GATT server, and writes the signed attendance token.
 */
@SuppressLint("MissingPermission")
class StudentClient(
    private val context: Context,
    private val onStatus: (String) -> Unit,
) {
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private var scanner: BluetoothLeScanner? = null
    private var activeGatt: BluetoothGatt? = null
    private var pendingToken: ByteArray? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            onStatus("Found teacher beacon (RSSI ${result.rssi} dBm), connecting...")
            stopScan()
            activeGatt?.close()
            activeGatt = result.device.connectGatt(
                context,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE,
            )
        }

        override fun onScanFailed(errorCode: Int) {
            onStatus("BLE scan failed: code $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                onStatus("BLE connection failed (status $status)")
                gatt.close()
                activeGatt = null
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Negotiate >23B MTU so 30-50B signed tokens fit in a single GATT write.
                if (!gatt.requestMtu(247)) {
                    gatt.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                gatt.close()
                activeGatt = null
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val char = gatt.getService(BleConstants.SERVICE_UUID)
                ?.getCharacteristic(BleConstants.TOKEN_CHAR_UUID)
            val payload = pendingToken
            if (char == null || payload == null) {
                onStatus("Beacon service missing token characteristic")
                gatt.disconnect()
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    char,
                    payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                )
            } else {
                @Suppress("DEPRECATION")
                char.value = payload
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                onStatus("Attendance token delivered!")
            } else {
                onStatus("Token write failed: status $status")
            }
            gatt.disconnect()
        }
    }

    fun sendToken(tokenBytes: ByteArray) {
        val adapter = bluetoothManager.adapter ?: run {
            onStatus("Bluetooth adapter unavailable")
            return
        }
        pendingToken = tokenBytes
        scanner = adapter.bluetoothLeScanner

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        onStatus("Scanning for teacher beacon...")
        scanner?.startScan(listOf(filter), settings, scanCallback)
    }

    fun stopScan() {
        scanner?.stopScan(scanCallback)
        scanner = null
    }

    fun close() {
        stopScan()
        activeGatt?.close()
        activeGatt = null
    }
}
