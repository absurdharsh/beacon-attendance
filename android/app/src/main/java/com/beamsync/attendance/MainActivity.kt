package com.beamsync.attendance

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.beamsync.attendance.ble.StudentClient
import com.beamsync.attendance.ble.TeacherBeacon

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

@Composable
fun BeamSyncScreen() {
    val context = LocalContext.current
    var roomId by remember { mutableStateOf("CS101") }
    var studentId by remember { mutableStateOf("stu-01") }
    var status by remember { mutableStateOf("Ready") }

    // Once `scripts/build-rust.sh` generates UniFFI bindings, pass packets directly to
    // `SessionManager.processPacket(...)` and issue tokens with `issueToken(...)`.
    val teacherBeacon = remember {
        TeacherBeacon(
            context = context,
            onTokenReceived = { packet, rssi ->
                status = "Received ${packet.size}B token (RSSI $rssi dBm)"
            },
            onStatus = { status = it },
        )
    }
    val studentClient = remember {
        StudentClient(context = context, onStatus = { status = it })
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val granted = results.values.all { it }
        status = if (granted) "BLE permissions granted" else "BLE permissions required"
    }

    DisposableEffect(Unit) {
        onDispose {
            teacherBeacon.stop()
            studentClient.close()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("BeamSync Attendance", style = MaterialTheme.typography.headlineSmall)
        Text("Status: $status", style = MaterialTheme.typography.bodyMedium)

        OutlinedTextField(
            value = roomId,
            onValueChange = { roomId = it },
            label = { Text("Room ID") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = studentId,
            onValueChange = { studentId = it },
            label = { Text("Student ID (Student mode)") },
            modifier = Modifier.fillMaxWidth(),
        )

        Button(onClick = {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            permissionLauncher.launch(perms)
        }) {
            Text("Grant BLE Permissions")
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { teacherBeacon.start() }) {
                Text("Start Teacher Beacon")
            }
            Button(onClick = {
                // Replace with `issueToken(secret, roomId, studentId, nowSecs, nonce)` via UniFFI.
                studentClient.sendToken("$roomId:$studentId".encodeToByteArray())
            }) {
                Text("Check In (Student)")
            }
        }
    }
}
