package com.beamsync.attendance.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid

/**
 * Runs the teacher's phone as a BLE Peripheral + GATT Server.
 *
 * Incoming token writes on [BleConstants.TOKEN_CHAR_UUID] are forwarded to [onTokenReceived]
 * so the UniFFI `SessionManager` can verify and deduplicate them in its Rust HashMap.
 */
@SuppressLint("MissingPermission")
class TeacherBeacon(
    private val context: Context,
    private val onTokenReceived: (packet: ByteArray, rssiDbm: Int) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            onStatus("Teacher beacon advertising active")
        }

        override fun onStartFailure(errorCode: Int) {
            onStatus("Beacon advertise failed: code $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (characteristic.uuid == BleConstants.TOKEN_CHAR_UUID && value != null) {
                // GATT server doesn't expose per-packet RSSI directly; -60 dBm represents connected range.
                onTokenReceived(value, -60)
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            } else if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }
    }

    fun start() {
        val adapter = bluetoothManager.adapter ?: run {
            onStatus("Bluetooth adapter unavailable")
            return
        }

        gattServer = bluetoothManager.openGattServer(context, gattCallback)?.apply {
            val service = BluetoothGattService(
                BleConstants.SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY,
            )
            val tokenChar = BluetoothGattCharacteristic(
                BleConstants.TOKEN_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            service.addCharacteristic(tokenChar)
            addService(service)
        }

        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            onStatus("BLE peripheral advertising not supported or Bluetooth is off")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()

        advertiser?.startAdvertising(settings, data, advertiseCallback)
    }

    fun stop() {
        advertiser?.stopAdvertising(advertiseCallback)
        gattServer?.close()
        advertiser = null
        gattServer = null
        onStatus("Teacher beacon stopped")
    }
}
