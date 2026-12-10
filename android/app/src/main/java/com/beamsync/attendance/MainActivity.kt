package com.beamsync.attendance

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.beamsync.attendance.ble.StudentClient
import com.beamsync.attendance.ble.TeacherBeacon
import com.beamsync.attendance.bridge.AttendeeEntry
import com.beamsync.attendance.bridge.BeamSyncNative
import com.beamsync.attendance.ocr.IdErpExtractor
import com.beamsync.attendance.security.EnvironmentGuard
import com.beamsync.attendance.security.ErpLockStore
import com.beamsync.attendance.security.SecurityStatus
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BeamSyncScreen()
                }
            }
        }
    }
}

private enum class AppRole {
    TEACHER,
    STUDENT,
}

@Composable
fun BeamSyncScreen() {
    val context = LocalContext.current
    val securityStatus = remember { EnvironmentGuard.checkEnvironment(context) }

    if (securityStatus is SecurityStatus.Blocked) {
        BlockedEnvironmentScreen(reason = securityStatus.reason)
        return
    }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val coroutineScope = rememberCoroutineScope()
    val erpLockStore = remember { ErpLockStore(context) }

    val requiredPerms = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    var hasPermissions by remember {
        mutableStateOf(
            requiredPerms.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            },
        )
    }

    var role by remember { mutableStateOf(AppRole.STUDENT) }
    var roomId by remember { mutableStateOf("CS101") }
    var secret by remember { mutableStateOf("room-secret") }
    var lockedErp by remember { mutableStateOf(erpLockStore.getLockedErp()) }
    var pendingErp by remember { mutableStateOf<String?>(null) }
    var isExtractingErp by remember { mutableStateOf(false) }
    var showDevManualErp by remember { mutableStateOf(false) }
    var manualErpInput by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Ready") }

    var sessionHandle by remember { mutableLongStateOf(0L) }
    var beaconActive by remember { mutableStateOf(false) }
    var roster by remember { mutableStateOf<List<AttendeeEntry>>(emptyList()) }

    var pendingPhotoUri by remember { mutableStateOf<Uri?>(null) }

    fun handleIdUri(uri: Uri) {
        isExtractingErp = true
        status = "Scanning ID for ERP..."
        coroutineScope.launch {
            val result = IdErpExtractor.extractErpFromUri(context, uri)
            isExtractingErp = false
            result.onSuccess { detected ->
                pendingErp = detected
                status = "Detected ERP: $detected"
            }.onFailure { err ->
                status = "OCR failed: ${err.message ?: "Could not detect ERP"}"
            }
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { success ->
        val uri = pendingPhotoUri
        if (success && uri != null) {
            handleIdUri(uri)
        } else {
            status = "ID photo capture cancelled"
        }
    }

    fun launchCameraCapture() {
        val photoFile = File(context.cacheDir, "id_capture_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            photoFile,
        )
        pendingPhotoUri = uri
        takePictureLauncher.launch(uri)
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            status = "Camera permission denied"
        }
    }

    val pickDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            handleIdUri(uri)
        }
    }

    val teacherBeacon = remember {
        TeacherBeacon(
            context = context,
            onTokenReceived = { packet, rssi ->
                mainHandler.post {
                    val handle = sessionHandle
                    if (handle == 0L) {
                        status = "Ignored packet: no active session"
                        return@post
                    }
                    val nowSecs = System.currentTimeMillis() / 1000L
                    val result = BeamSyncNative.nativeProcessPacket(handle, packet, rssi, nowSecs)
                    status = result
                    roster = BeamSyncNative.parseRoster(BeamSyncNative.nativeGetRoster(handle))
                }
            },
            onStatus = { msg -> mainHandler.post { status = msg } },
        )
    }

    val studentClient = remember {
        StudentClient(
            context = context,
            onStatus = { msg -> mainHandler.post { status = msg } },
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasPermissions = results.values.all { it }
        status = if (hasPermissions) "BLE permissions granted" else "BLE permissions denied"
    }

    DisposableEffect(Unit) {
        onDispose {
            teacherBeacon.stop()
            studentClient.close()
            if (sessionHandle != 0L) {
                BeamSyncNative.nativeDestroySession(sessionHandle)
                sessionHandle = 0L
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "AttendBeacon",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )

        if (!hasPermissions) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Bluetooth permission is needed to advertise or scan.")
                    Button(onClick = { permissionLauncher.launch(requiredPerms) }) {
                        Text("Allow Bluetooth")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (role == AppRole.STUDENT) {
                Button(
                    onClick = { role = AppRole.STUDENT },
                    modifier = Modifier.weight(1f),
                ) { Text("Student") }
                OutlinedButton(
                    onClick = { role = AppRole.TEACHER },
                    modifier = Modifier.weight(1f),
                ) { Text("Teacher") }
            } else {
                OutlinedButton(
                    onClick = { role = AppRole.STUDENT },
                    modifier = Modifier.weight(1f),
                ) { Text("Student") }
                Button(
                    onClick = { role = AppRole.TEACHER },
                    modifier = Modifier.weight(1f),
                ) { Text("Teacher") }
            }
        }

        OutlinedTextField(
            value = roomId,
            onValueChange = { roomId = it.trim() },
            label = { Text("Room ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text("Session Key") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        if (role == AppRole.STUDENT) {
            val currentLockedErp = lockedErp
            if (currentLockedErp == null) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Verify & Lock Your Student ID",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Scan your college ID card once to permanently bind your ERP to this device.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    val camGranted = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.CAMERA,
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (camGranted) {
                                        launchCameraCapture()
                                    } else {
                                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                                enabled = !isExtractingErp,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Take ID Photo")
                            }
                            OutlinedButton(
                                onClick = {
                                    pickDocumentLauncher.launch(arrayOf("image/*", "application/pdf"))
                                },
                                enabled = !isExtractingErp,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Upload ID Image or PDF")
                            }
                        }

                        TextButton(
                            onClick = { showDevManualErp = !showDevManualErp },
                        ) {
                            Text(if (showDevManualErp) "Hide Dev: Manual ERP" else "Dev: Manual ERP")
                        }

                        if (showDevManualErp) {
                            OutlinedTextField(
                                value = manualErpInput,
                                onValueChange = { manualErpInput = it },
                                label = { Text("Manual ERP (Dev)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                onClick = {
                                    val trimmed = manualErpInput.trim()
                                    if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) {
                                        status = "Enter a valid non-blank ERP without control characters"
                                    } else if (erpLockStore.lockErp(trimmed)) {
                                        lockedErp = erpLockStore.getLockedErp()
                                        showDevManualErp = false
                                        manualErpInput = ""
                                        pendingErp = null
                                        status = "ERP locked permanently: $lockedErp"
                                    } else {
                                        status = "Could not lock ERP (already locked or invalid)"
                                    }
                                },
                                enabled = manualErpInput.isNotBlank(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Lock Manual ERP")
                            }
                        }
                    }
                }

                val candidateErp = pendingErp
                if (candidateErp != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Detected ERP: $candidateErp — Lock permanently?",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = {
                                        if (erpLockStore.lockErp(candidateErp)) {
                                            lockedErp = erpLockStore.getLockedErp()
                                            pendingErp = null
                                            status = "ERP locked permanently: $lockedErp"
                                        } else {
                                            status = "Could not lock ERP (already locked or invalid)"
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Confirm & Lock")
                                }
                                OutlinedButton(
                                    onClick = {
                                        pendingErp = null
                                        status = "Cancelled; scan or upload ID again"
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Retry")
                                }
                            }
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = currentLockedErp,
                    onValueChange = {},
                    readOnly = true,
                    enabled = false,
                    label = { Text("Student ERP (Locked)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Button(
                onClick = {
                    val erp = lockedErp ?: return@Button
                    val nowSecs = System.currentTimeMillis() / 1000L
                    val nonce = (System.nanoTime() and 0x7fffffffL).toInt()
                    val deviceId = erpLockStore.getDeviceId8Bytes(context)
                    val token = BeamSyncNative.nativeIssueToken(
                        secret = secret.encodeToByteArray(),
                        roomId = roomId,
                        studentId = erp,
                        deviceId = deviceId,
                        issuedAtSecs = nowSecs,
                        nonce = nonce,
                    )
                    if (token == null) {
                        status = "Failed to generate token (check Room/ERP)"
                    } else {
                        studentClient.sendToken(token)
                    }
                },
                enabled = hasPermissions && roomId.isNotEmpty() && lockedErp != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Check In Now")
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (sessionHandle != 0L) {
                            BeamSyncNative.nativeDestroySession(sessionHandle)
                        }
                        sessionHandle = BeamSyncNative.nativeCreateSession(
                            roomId = roomId,
                            secret = secret.encodeToByteArray(),
                            maxAgeSecs = 120L,
                            rssiThreshold = -85,
                        )
                        roster = emptyList()
                        teacherBeacon.start()
                        beaconActive = true
                    },
                    enabled = hasPermissions && !beaconActive && roomId.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Start Beacon")
                }

                FilledTonalButton(
                    onClick = {
                        teacherBeacon.stop()
                        beaconActive = false
                    },
                    enabled = beaconActive,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Stop")
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Checked In (${roster.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            HorizontalDivider()

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(roster, key = { it.studentId }) { entry ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(entry.studentId, fontWeight = FontWeight.Medium)
                            Text("pings: ${entry.checkInCount} · ${entry.bestRssiDbm} dBm")
                        }
                    }
                }
            }
        }

        Text(
            text = status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BlockedEnvironmentScreen(reason: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
            ),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Environment Blocked",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = "Dual, cloned, work-profile, or mirror apps are not allowed. Check-in and beacon features are disabled.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = "Details: $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}
