# AttendBeacon

Offline-first Bluetooth Low Energy (BLE) classroom attendance system built with a shared Rust core (`beamsync-core`), an Android Jetpack Compose app, and a Linux BlueZ desktop runner.

## Install Android App from GitHub

1. On your Android phone, open the direct APK download link:
   - **[Download app-debug.apk](https://github.com/absurdharsh/beacon-attendance/raw/main/android/app/build/outputs/apk/debug/app-debug.apk)**
2. Tap the downloaded file and allow **Install unknown apps** if prompted.

Or install over USB with ADB:
```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

## Laptop Teacher Beacon (Linux)

```bash
teacher beacon
```
(Or `cargo run -p beamsync-desktop -- teacher --room CS101 --secret room-secret`.)
