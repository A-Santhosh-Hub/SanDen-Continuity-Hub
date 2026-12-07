# SanDen — How It Works (Install, Pair, Use)

SanDen connects your Android phone and Windows PC over your own Wi-Fi. There is no cloud and no account. Every device has a secret **pairing key**, and only devices with the same key can see each other.

---

## 1. What to download

| File | For |
|---|---|
| `SanDen-v2.1.0-release.apk` | Android 8.0 or newer |
| `SanDen-Desktop.exe` | Windows 10/11, 64-bit (portable, nothing to install) |

Everyone downloads the **same** files. There is no password inside them: each device makes its own random key the first time it starts.

---

## 2. First start

### Phone
1. Install the APK. Allow "Install unknown apps" if Android asks.
2. Open **SanDen** and allow **All files access** (needed for the vault folder).
3. The phone creates its own pairing key automatically.

### PC
1. Double-click `SanDen-Desktop.exe`. If SmartScreen appears, click **More info → Run anyway**.
2. Allow access in the Windows Firewall prompt (**Private networks**).
3. The PC creates its own pairing key automatically.

At this point the phone and PC **do not see each other yet**. Their keys are different. This is the security working, not an error.

---

## 3. Pair the phone and the PC (one time only)

### Option A — QR code (easiest)
1. **PC:** open **Devices** → **Pairing key** → **Show QR code for phone**.
2. **Phone:** tap **Scan QR** on the Home screen, then **Scan pairing QR code**. You can also go to **Settings → Security → Scan QR**.
3. Point the camera at the PC screen and tap **Pair**.
4. The phone takes the PC's key and connects to the PC directly. A message says **"Connected to <PC name>"**.
5. On the PC, click **Show QR code** again to hide the code.

### Option B — copy and paste
1. **Phone:** open **Settings → Security → Pairing key** and tap **Copy**. Send it to yourself in any way.
2. **PC:** open **Devices → Pairing key**, paste the key and click **Save key**.

### Add more devices
- **Another phone:** on the first phone tap **Show my QR**. On the new phone tap **Scan QR**.
- **Another PC:** paste the same key into **Devices → Pairing key**.

You only do this once. The key is saved encrypted on each device, and it is kept across restarts and updates.

```
  PC (key A)                            Phone (key B)
     |  1. PC shows QR code  ---------->    |
     |  2. Phone scans it, taps Pair        |  phone now uses key A
     |                                      |
     |<-- 3. "Prove you know key A" ------->|  (both directions)
     |                                      |
     |<= 4. Proof OK: chats + files sync ==>|
```

---

## 4. Everyday use

| You want to | Do this |
|---|---|
| Send text or a link | Type it in the chat (phone **Chat** tab, or the PC window) |
| Send the clipboard | **Clipboard** button. It arrives as a message with a **Copy** button. |
| Send a file to the PC | Phone: **Send File**, or share from any app → **SanDen** |
| Send a file to the phone | PC: drag and drop the file into the chat |
| Find received files | PC: `Downloads\SanDen\`. Phone: the SanDen vault. |
| Private 1-to-1 chat | Pick the device instead of **All Devices** |

**Safety rules built in**
- Program files (`.exe`, `.bat`, `.ps1`, `.lnk`, and so on) are **never opened automatically**. The PC only shows them in Explorer.
- Received files are marked as "downloaded from another computer", so Windows warns before running them.
- Incomplete or corrupted transfers are deleted. They are never saved as if complete.

---

## 5. Several people on the same Wi-Fi (office, home, travelling)

- Each person's devices share one key, and different people have different keys.
- Devices with a different key are **ignored and never shown**. They can't read your chats, download your files or send you anything, even on the same Wi-Fi.
- To share with a colleague on purpose, give them your key. They join your whole group and can see everything you share.
- **Travelling:** your devices keep their key, find each other on the new Wi-Fi, and sync again. Devices you left at home catch up when you are on the same network again. SanDen does not use the internet.

---

## 6. If something doesn't connect

| Problem | Fix |
|---|---|
| Devices never appear | Check that both use the **same key** (compare the first 4 characters) |
| "Pairing key mismatch" | The keys differ: pair again with the QR code |
| Office or guest Wi-Fi | These networks often block devices from talking to each other. Use the phone's hotspot, or a USB cable with **USB Bridge (ADB)** on the PC. |
| Still not found | Phone: Home → **Scan QR** → enter the PC address shown in the PC app (for example `192.168.1.20:54321`) → **Connect** |
| Phone shows "not reachable" after scanning | Allow `SanDen-Desktop.exe` in the Windows Firewall for **Private** networks |
| Wrong clock | Turn on automatic date and time. A clock that is more than 10 minutes wrong is rejected. |

**Lost a device, or someone left the group?** Phone: **Settings → Security → New key**. Then pair your remaining devices again. The old device is locked out.

---

## 7. Tested on (v2.1.0)

Tested with a vivo I2302 phone (Android 16) and a Windows 11 laptop on the same home Wi-Fi.

| Test | Result |
|---|---|
| Phone and PC with different keys | Not shown to each other; every request refused (401) |
| Phone and PC with the same key | Found each other automatically in about 20 seconds |
| Phone and PC show their pairing QR codes | Both QR codes decode to the correct key, address and device name |
| Text: phone → PC and PC → phone | Delivered both ways |
| File: phone → PC (20 MB photo) | Delivered; SHA-256 checksum matches; marked "from another computer" |
| File: PC → phone (15 MB video) | Delivered; SHA-256 checksum matches |
| Corrupted upload (wrong checksum) | Rejected; no partial file left behind |
| Malicious file name (`../../evil.txt`) | Cleaned; saved safely inside the SanDen folder |
| Sharing a private app file into SanDen | Refused with a message; nothing sent |
| Browser companion page | Wrong key refused; right key works |
| Crashes or error logs during tests | None |

Not tested automatically: scanning the QR code with the phone camera, because a person has to point the phone at the screen.

---

## 8. Privacy notes (honest)

- Commands and access are protected by the pairing key, but **file and chat content is not encrypted on the Wi-Fi**. Use networks you trust.
- The QR code and the key are secrets. Don't post screenshots of them.
- The vault hides files from the gallery and other apps; it is not encrypted on the phone.
