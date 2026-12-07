package com.beamsync.attendance.ble

import java.util.UUID

/** Shared BLE service and characteristic UUIDs used by both Android and Desktop BeamSync nodes. */
object BleConstants {
    val SERVICE_UUID: UUID = UUID.fromString("7e570001-b3a0-4e9b-9c12-beaa00000001")
    val TOKEN_CHAR_UUID: UUID = UUID.fromString("7e570002-b3a0-4e9b-9c12-beaa00000002")
}
