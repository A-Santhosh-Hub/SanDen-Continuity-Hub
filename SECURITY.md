# Security Policy

## Supported versions

| Version | Supported |
|---|---|
| 2.1.x | ✅ |
| 2.0.x and older | ❌ Please update. These versions have no pairing-key authentication. |

## How SanDen protects you

- **Pairing key:** each device creates a random key on first start. It is stored encrypted: Android Keystore on the phone, Windows DPAPI on the PC. Only devices with the same key can talk to each other.
- **Signed requests:** every request carries an HMAC-SHA256 signature with a timestamp and a one-time nonce. Each peer has to prove it knows the key before it is trusted.
- **Safe transfers:** files are checked with SHA-256 and their names are cleaned. Incomplete files are deleted. Received executables are never auto-run.

## Known limitations

- Content is **not encrypted** on the network. Someone on the same Wi-Fi who captures the traffic can read transferred files and chat messages, but cannot send commands without the key.
- Anyone who has your key, or has seen your pairing QR code, joins your group. If a device is lost, use **Settings → Security → New key**.
- The vault hides files from other apps. It does not encrypt them.

## Reporting a vulnerability

Please **do not open a public issue** for security problems. Use GitHub's **Security → Report a vulnerability** (private advisory) on this repository. Include steps to reproduce and the version you used.
