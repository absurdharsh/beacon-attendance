package com.beamsync.attendance.bridge

data class AttendeeEntry(
    val studentId: String,
    val firstSeenSecs: Long,
    val lastSeenSecs: Long,
    val bestRssiDbm: Int,
    val checkInCount: Int,
)

/**
 * Direct JNI bridge to the Rust `beamsync_core` shared library (`libbeamsync_core.so`).
 */
object BeamSyncNative {
    init {
        System.loadLibrary("beamsync_core")
    }

    external fun nativeIssueToken(
        secret: ByteArray,
        roomId: String,
        studentId: String,
        deviceId: ByteArray,
        issuedAtSecs: Long,
        nonce: Int,
    ): ByteArray?

    external fun nativeCreateSession(
        roomId: String,
        secret: ByteArray,
        maxAgeSecs: Long,
        rssiThreshold: Int,
    ): Long

    external fun nativeProcessPacket(
        handle: Long,
        packet: ByteArray,
        rssiDbm: Int,
        nowSecs: Long,
    ): String

    external fun nativeGetRoster(handle: Long): String

    external fun nativeDestroySession(handle: Long)

    fun parseRoster(raw: String): List<AttendeeEntry> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 5) return@mapNotNull null
                AttendeeEntry(
                    studentId = parts[0],
                    firstSeenSecs = parts[1].toLongOrNull() ?: 0L,
                    lastSeenSecs = parts[2].toLongOrNull() ?: 0L,
                    bestRssiDbm = parts[3].toIntOrNull() ?: -60,
                    checkInCount = parts[4].toIntOrNull() ?: 1,
                )
            }
            .toList()
    }
}
