package com.beamsync.attendance.security

import android.content.Context
import android.os.Process

sealed class SecurityStatus {
    data object Allowed : SecurityStatus()
    data class Blocked(val reason: String) : SecurityStatus()
}

object EnvironmentGuard {
    private const val EXPECTED_PACKAGE = "com.beamsync.attendance"
    private const val PER_USER_RANGE = 100000

    fun checkEnvironment(context: Context): SecurityStatus {
        val userId = Process.myUid() / PER_USER_RANGE
        if (userId != 0) {
            return SecurityStatus.Blocked(
                "Multi-user, Dual Apps, or Work Profile environments are not allowed."
            )
        }

        if (context.packageName != EXPECTED_PACKAGE) {
            return SecurityStatus.Blocked(
                "Application package verification failed."
            )
        }

        val filesPath = context.filesDir.absolutePath
        val expectedUserPrefix = "/data/user/0/${context.packageName}"
        val expectedDataPrefix = "/data/data/${context.packageName}"
        val isExpectedPath =
            filesPath == expectedUserPrefix ||
                filesPath.startsWith("$expectedUserPrefix/") ||
                filesPath == expectedDataPrefix ||
                filesPath.startsWith("$expectedDataPrefix/")

        if (!isExpectedPath) {
            return SecurityStatus.Blocked(
                "Virtual space or app cloner environment detected."
            )
        }

        return SecurityStatus.Allowed
    }
}
