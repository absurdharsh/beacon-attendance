package com.beamsync.attendance

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.beamsync.attendance.ble.StudentClient
import com.beamsync.attendance.ble.TeacherBeacon
import com.beamsync.attendance.bridge.AttendeeEntry
import com.beamsync.attendance.bridge.BeamSyncNative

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
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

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
    var studentId by remember { mutableStateOf("stu-01") }
    var status by remember { mutableStateOf("Ready") }

    var sessionHandle by remember { mutableLongStateOf(0L) }
    var beaconActive by remember { mutableStateOf(false) }
    var roster by remember { mutableStateOf<List<AttendeeEntry>>(emptyList()) }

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
            OutlinedTextField(
                value = studentId,
                onValueChange = { studentId = it.trim() },
                label = { Text("Student ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    val nowSecs = System.currentTimeMillis() / 1000L
                    val nonce = (System.nanoTime() and 0x7fffffffL).toInt()
                    val token = BeamSyncNative.nativeIssueToken(
                        secret.encodeToByteArray(),
                        roomId,
                        studentId,
                        nowSecs,
                        nonce,
                    )
                    if (token == null) {
                        status = "Failed to generate token (check Room/Student ID)"
                    } else {
                        studentClient.sendToken(token)
                    }
                },
                enabled = hasPermissions && roomId.isNotEmpty() && studentId.isNotEmpty(),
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
