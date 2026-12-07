<div align="center">

# 🔴 SanDen

### Phone ⇄ PC sharing over your own Wi-Fi. No cloud, no account.

Send text, links, clipboard and large files between your Android phone and Windows PC.
SanDen also includes a private vault on Android.

[![Release](https://img.shields.io/badge/release-v2.1.0-c62828?style=flat)](../../releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=flat&logo=android&logoColor=white)](#-android-app)
[![Windows](https://img.shields.io/badge/Windows-10%20%7C%2011-0078d6?style=flat&logo=windows&logoColor=white)](#-windows-app)
[![Kotlin](https://img.shields.io/badge/Kotlin-Compose-7f52ff?style=flat&logo=kotlin&logoColor=white)](SanDen)
[![.NET](https://img.shields.io/badge/.NET%2010-WPF-512bd4?style=flat&logo=dotnet&logoColor=white)](SanDen-Windows)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg?style=flat)](LICENSE)

**[⬇️ Download](../../releases/latest)** · **[📖 User guide](docs/WORKFLOW.md)** · **[🔐 Security](SECURITY.md)** · **[📝 Changelog](docs/SECURITY_CHANGELOG.md)**

</div>

---

## ✨ Features

| | |
|---|---|
| 📡 **Local only** | Devices talk directly over your Wi-Fi (or USB). Nothing goes through the internet. |
| 🔑 **Pairing key** | Each install creates its own random key. Only devices with the same key can see each other. |
| 📷 **QR pairing** | The PC shows a QR code and the phone scans it. Pairing is done in seconds, with nothing to type. |
| 💬 **Chat & clipboard** | Send text, links, code and clipboard to all devices or to one device privately. |
| 📁 **Big files** | Multi-GB transfers, checked with SHA-256. Broken transfers are thrown away and never saved. |
| 🔄 **Catch-up sync** | Devices that were offline receive the messages and files they missed when they reconnect. |
| 🙈 **Private vault** | On Android, vault files are hidden from the gallery and other media apps. |
| 🌐 **Browser access** | Any device on the LAN can use the companion web page after logging in with the key. |

## ⬇️ Download

Get the latest files from the **[Releases page](../../releases/latest)**:

| File | Platform |
|---|---|
| `SanDen-v2.1.0-release.apk` | Android 8.0 or newer |
| `SanDen-Desktop.exe` | Windows 10/11 64-bit. Portable, nothing to install. |

Everyone downloads the same files. **No password is built in.** Each device makes its own key the first time it starts.

## 🚀 Quick start

1. **Install** the APK on your phone and run `SanDen-Desktop.exe` on your PC.
   Allow *All files access* on the phone. Allow *Private networks* in the Windows Firewall prompt.
2. **PC:** open **Devices → Pairing key → Show QR code for phone**.
3. **Phone:** tap **Scan QR → Scan pairing QR code**, point the camera at the PC screen, then tap **Pair**.
4. Done. Chat, clipboard and files now sync between the two devices.

```
  PC (key A)  ── shows QR ──▶  Phone scans → now uses key A
       ◀──── "prove you know key A" (both ways) ────▶
       ◀════════ chats & files sync ════════▶
```

The full step-by-step guide, with troubleshooting, is in **[docs/WORKFLOW.md](docs/WORKFLOW.md)** ([PDF](docs/WORKFLOW.pdf)).

## 🛠️ Build from source

```
SanDen/            Android Studio project (Kotlin, Jetpack Compose, Hilt, Room, Media3)
SanDen-Windows/    Visual Studio solution (.NET 10, WPF)
docs/              User guide and security changelog
```

### 🤖 Android app
**Needs:** Android Studio (Ladybug 2024.2 or newer, with its bundled JDK 17/21).

1. Open **Android Studio → File → Open** and select the **`SanDen`** folder. Open that folder, not the repo root.
2. Wait for **Gradle sync**. Android Studio downloads Gradle 8.9 and all libraries, and creates `local.properties` with your SDK path.
3. Plug in a phone with USB debugging on, or start an emulator. Press **▶ Run**.

From the command line:
```bash
cd SanDen
./gradlew assembleDebug          # debug APK -> app/build/outputs/apk/debug/
./gradlew testDebugUnitTest      # unit tests
./gradlew assembleRelease        # release APK; unsigned unless you add your own keystore
```

To produce a **signed release APK**, use your own keystore. Copy [`local.properties.example`](local.properties.example) into `SanDen/local.properties` and fill it in, or set the `SANDEN_KEYSTORE_FILE`, `SANDEN_KEYSTORE_PASSWORD`, `SANDEN_KEY_ALIAS` and `SANDEN_KEY_PASSWORD` environment variables. Never commit a keystore or its passwords.

### 🪟 Windows app
**Needs:** the [.NET 10 SDK](https://dotnet.microsoft.com/download), or Visual Studio 2022/2026 with the *.NET desktop development* workload.

- **Visual Studio:** open `SanDen-Windows/SanDen.Windows.sln` and press **F5**. NuGet packages restore automatically.
- **Portable exe:** double-click `SanDen-Windows/Publish-Portable.bat`. This creates `SanDen-Windows/Publish/SanDen-Desktop.exe`.

From the command line:
```powershell
cd SanDen-Windows
dotnet run --project SanDen.Desktop
```

## 🔐 Security in short

- Every request between devices is signed with **HMAC-SHA256** using the pairing key. Each side also has to prove it knows the key before it is trusted. Replayed and wrongly-timed requests are rejected.
- Devices with a different key are ignored. People on the same office Wi-Fi do not see each other.
- Received program files (`.exe`, `.bat`, `.ps1`, …) are never opened automatically. On Windows, received files are marked as downloaded from another computer.
- **Limitation:** file and chat content is authenticated but **not encrypted** on the network. Use networks you trust.

Details: [SECURITY.md](SECURITY.md) · [docs/SECURITY_CHANGELOG.md](docs/SECURITY_CHANGELOG.md)

## 📄 License

[MIT](LICENSE) © SanStudio. See [sanstudio-hub.github.io/in](https://sanstudio-hub.github.io/in/).
