package com.beamsync.attendance.security

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest

class ErpLockStore(context: Context) {
    private val appContext: Context = context.applicationContext ?: context

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            appContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    @get:JvmName("lockedErpProperty")
    val lockedErp: String?
        get() = getLockedErp()

    fun getLockedErp(): String? = prefs.getString(KEY_LOCKED_ERP, null)

    @Synchronized
    fun lockErp(erp: String): Boolean {
        val normalized = erp.trim()
        if (normalized.isEmpty()) return false
        if (prefs.getString(KEY_LOCKED_ERP, null) != null) {
            return false
        }
        return prefs.edit().putString(KEY_LOCKED_ERP, normalized).commit()
    }

    @SuppressLint("HardwareIds")
    fun getDeviceId8Bytes(context: Context = appContext): ByteArray {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ) ?: "unknown_android_id"
        val material = "$androidId:$DEVICE_ID_SALT".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(material)
        return digest.copyOfRange(0, 8)
    }

    companion object {
        private const val PREFS_NAME = "beamsync_erp_lock_prefs"
        private const val KEY_LOCKED_ERP = "locked_erp"
        private const val DEVICE_ID_SALT = "beamsync_attendance_v1_device_salt"
    }
}
