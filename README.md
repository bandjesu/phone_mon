# PhoneMon

PhoneMon records Android screen time, picture-in-picture (PiP) usage, and locked media playback.
It supplements Google Family Link with 5-minute timelines, PiP overlap detection, and locked audio tracking.

## Architecture

```mermaid
flowchart LR
  Phone["Android App (mTLS PKCS#12)"] -->|"HTTPS + Client Cert"| Proxy["Reverse Proxy (Nginx or Caddy)"]
  Proxy -->|"GET/POST /ingest/v1/* + X-Client-Cert-CN"| Server["phonemon-server (127.0.0.1:8080)"]
  Browser["LAN Parent Browser"] -->|"HTTPS (Private LAN)"| Proxy
  Proxy -->|"GET/POST/DELETE / and /api/v1/*"| Server
  Server -->|"SQLite WAL (0600)"| DB["SQLite Database"]
```

PhoneMon runs two components:

1. **Android app (`android/`)**: Collects usage events, PiP window overlays, and locked media playback into a local SQLite queue. It sends JSON batches over HTTPS with a PKCS#12 client certificate.
1. **Go server (`server/`)**: Stores batches in SQLite and serves an embedded web dashboard. It separates public report ingestion (`/ingest/v1/`) from the private dashboard (`/` and `/api/v1/`).

### Detection methods

- **App and screen time**: Uses `UsageStatsManager.queryEvents` for millisecond intervals. The server aggregates intervals into configurable buckets (default 5 minutes).
- **Picture-in-picture**: Uses an `AccessibilityService` with `flagRetrieveInteractiveWindows` and `canRetrieveWindowContent="true"`. Android requires `canRetrieveWindowContent="true"` so the service can read each window root `packageName`. The service inspects window bounds, `packageName`, and PiP flags without traversing child text nodes or reading screen text.
- **Locked media**: Uses a `NotificationListenerService` with `MediaSessionManager`, `PowerManager`, `KeyguardManager`, and `AudioManager`. It records playback while the screen stays locked or unlocked, and labels audio output (`earphones_bt`, `earphones_wired`, `speaker`, or `other`).
- **Wi-Fi hotspot**: Detects hotspot start, stop, and duration through `WIFI_AP_STATE_CHANGED` broadcasts, active tethering network interfaces (`ap0`, `wlan1`, `swlan0`, `softap0`), and system hotspot notifications.
- **Tamper detection and liveness**: The app records a local heartbeat in SQLite on every configured report interval (default 15 minutes, range 15 to 1440 minutes). This runs even while offline. Each heartbeat records Usage Access, Notification Access, Accessibility, and Battery Optimization status, and uploads on the next allowed network connection. The server also records live check-ins on `POST /ingest/v1/report` and `GET /ingest/v1/ping` separately. The dashboard timeline marks each block as **Alive**, **Permissions OFF**, or **No Heartbeat** (offline, force-stopped, or uninstalled) alongside live check-in markers.

## Security model

Place the Go server behind a reverse proxy such as Nginx or Caddy.

1. Expose only `/ingest/v1/` (or your configured `-ingest-prefix`) to the public internet.
1. Require and check a client certificate (mTLS) on `/ingest/v1/`.
1. Forward the verified certificate subject DN or Common Name (CN) in `X-Client-Cert-CN`.
1. Restrict `/` and `/api/v1/` to private LAN IP ranges.
1. Start `phonemon-server` on `127.0.0.1:8080` with `-require-cert-header` enabled (the default).

The server enforces seven core protections:

- **Fail-closed certificate header check**: `-require-cert-header` defaults to `true`. The server rejects ingest requests that omit the certificate header (`401`) or send duplicate headers (`400`).
- **Client certificate CN normalization**: The parser extracts the `CN=` value from bare CN strings, OpenSSL slash-delimited DNs (`/CN=kid-phone-1`), and RFC 2253 comma-delimited DNs (`CN=kid-phone-1,O=Org`).
- **Device ownership binding**: SQLite binds each `device_id` to its first `client_cert_cn`. Ingest requests (`ping`, `pair`, and `report`) for an existing `device_id` with a different `client_cert_cn` fail with HTTP `403`.
- **Same-origin dashboard protection**: `POST`, `DELETE`, `PUT`, and `PATCH` requests to `/api/v1/*` check `Sec-Fetch-Site` (`same-origin` or `none`) and compare `Origin` against `Host` (`403` on mismatch).
- **JSON media type check**: `POST /ingest/v1/pair`, `/api/v1/profiles`, `/api/v1/devices/profile`, and non-empty `/api/v1/pairing/start` requests require `Content-Type: application/json` (`415` otherwise).
- **Browser and cache headers**: All responses set `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, and `Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'`. All JSON responses set `Cache-Control: no-store`.
- **Database file permissions**: `phonemon-server` sets mode `0600` on file-backed SQLite databases and their `-wal` and `-shm` sidecar files, and enables WAL mode and foreign keys.

The Android app enforces four local protections:

- **Hardware-backed signing key**: `DeviceKeyStore` generates a non-extractable ECDSA P-256 key pair inside Android Keystore hardware (StrongBox with TEE fallback). The private key never leaves secure hardware and cannot move to another app. Pairing generates a staging key alias and replaces the active key only after the server accepts pairing.
- **Anti-replay and tamper detection**: Each signed request carries headers (`X-PhoneMon-Device-Id`, `X-PhoneMon-Timestamp`, `X-PhoneMon-Seq`, `X-PhoneMon-Signature`) covering the method, path, device ID, timestamp, sequence number, and SHA-256 body hash. The server rejects invalid signatures (`401`), stale timestamps (`401`), and replayed sequence numbers (`409`), and logs every failure in `tamper_events`.
- **Transport security**: `AndroidManifest.xml` sets `android:usesCleartextTraffic="false"`. `MtlsSslContextBuilder` requires HTTPS with `ConnectionSpec.MODERN_TLS` and disables HTTP redirects. When you import a custom server CA PEM, `MtlsSslContextBuilder` adds it alongside system root CAs.
- **Private key storage and backup exclusion**: `ClientCertStore` writes the `.p12` bundle and optional custom CA PEM file to app-private storage. It encrypts the `.p12` password with an Android Keystore AES-256-GCM key. `AndroidManifest.xml` sets `android:allowBackup="false"`, and `data_extraction_rules.xml` excludes all app domains from cloud backups and device transfers.

## HTTP routes

With the default `-ingest-prefix /ingest/v1`, `phonemon-server` serves eleven routes:

| Route                                  | Exposure            | Behavior                                                                                                                                                          |
| -------------------------------------- | ------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GET /ingest/v1/ping`                  | Public (mTLS proxy) | Checks client cert header, `device_id` ownership (`403` on mismatch), and optional signature (`401`). Records check-ins and returns `200` with `paired_verified`. |
| `POST /ingest/v1/pair`                 | Public (mTLS proxy) | Requires `Content-Type: application/json` (`415`). Consumes one-time token and binds a device ECDSA P-256 key (`200`, `401`, `403`, `409`).                       |
| `POST /ingest/v1/report`               | Public (mTLS proxy) | Checks device signature and monotonic sequence, then stores one JSON batch (max 4 MiB). Returns `200`, `400`, `401`, `403`, `409`, or `413`.                      |
| `GET /api/v1/devices`                  | Private LAN         | Lists registered devices, pairing status, `profile_id`, and latest heartbeat sorted by `last_seen_ms`.                                                            |
| `POST /api/v1/devices/profile`         | Private LAN         | Checks same-origin (`403`) and `Content-Type: application/json` (`415`). Assigns `device_id` to `profile_id`, or unassigns when empty.                            |
| `DELETE /api/v1/devices/pairing`       | Private LAN         | Checks same-origin (`403`). Deletes the stored hardware key for `device_id` so the operator can re-pair the device.                                               |
| `POST /api/v1/pairing/start`           | Private LAN         | Checks same-origin (`403`) and `Content-Type: application/json` (`415`) on non-empty bodies. Generates a 10-minute one-time pairing token.                        |
| `GET /api/v1/tamper`                   | Private LAN         | Lists up to 50 recent rejected signature, replay, and unauthorized pairing or check-in alerts.                                                                    |
| `GET / POST / DELETE /api/v1/profiles` | Private LAN         | Lists, saves (`403` cross-origin, `415` media type), or deletes (`403` cross-origin) child profiles. Deleting unassigns devices and keeps telemetry.              |
| `GET /api/v1/timeline`                 | Private LAN         | Queries `device_id` or `profile_id`, `start_ms`, `end_ms` (\<= 31 days), and optional `bucket_minutes` (1 to 1440, default `5`).                                  |
| `GET /`                                | Private LAN         | Serves the embedded static web dashboard with per-device, per-profile, pairing, and tamper views.                                                                 |

## Build and install the server

Prerequisites: Go 1.26 or newer (`server/go.mod` specifies `go 1.26.0`), and optional `openssl` (only needed if you run `deploy/generate-certs.sh`).

1. Run the installer script (runs Go tests and installs `phonemon-server` to `$PHONEMON_INSTALL_DIR`, default `$HOME/.local/bin`):

   ```bash
   ./install.sh
   ```

1. **Optional (skip if your reverse proxy already has an mTLS CA and client `.p12` certificate):** Generate a private CA and a `.p12` client certificate for each phone:

   ```bash
   ./deploy/generate-certs.sh kid-phone-1 ./certs
   ```

   `client-cn` (default `kid-phone-1`) must start with an alphanumeric character (`^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$`).
   The script fails closed if only one of `phonemon-ca.key` or `phonemon-ca.crt` exists.
   PhoneMon generates the per-device ECDSA P-256 signing key automatically in Android Keystore during pairing, so no other manual certificates are necessary.

1. **Optional:** If you generated a new CA in Step 2, copy `certs/phonemon-ca.crt` to your reverse proxy. Otherwise, use your existing reverse proxy CA and client `.p12` bundle.

1. Configure Nginx using [deploy/nginx-phonemon.conf](deploy/nginx-phonemon.conf) or Caddy using [deploy/Caddyfile](deploy/Caddyfile).

   - **Nginx**: Sets `ssl_verify_client optional`, rejects `$ssl_client_verify != SUCCESS` with `403` on `/ingest/v1/`, forwards `$ssl_client_s_dn` in `X-Client-Cert-CN`, and limits `/` to private LAN subnets.
   - **Caddy**: Configures `client_auth` with `mode verify_if_given`, rejects empty `{tls_client_subject}` with `403` on `/ingest/v1/*`, forwards `{tls_client_subject}` in `X-Client-Cert-CN`, and allows `remote_ip private_ranges` on `/` and `/api/v1/*`.

1. Start the server:

   ```bash
   ~/.local/bin/phonemon-server \
     -listen 127.0.0.1:8080 \
     -db ./phonemon.db \
     -ingest-prefix /ingest/v1 \
     -cert-header X-Client-Cert-CN \
     -require-cert-header=true
   ```

1. Open the dashboard through your LAN reverse proxy (or open `http://127.0.0.1:8080` on the server host).

> [!IMPORTANT]
> When `-listen` uses `127.0.0.1:8080`, remote LAN browsers cannot connect directly to port `8080`.
> Use your LAN reverse proxy for remote LAN access, or bind `-listen` to a LAN IP only on a trusted network.

## Server configuration

CLI flags override environment variables.
`phonemon-server` exits with code `2` on invalid flags, positional arguments, or non-boolean `PHONEMON_REQUIRE_CERT_HEADER` or `PHONEMON_REQUIRE_DEVICE_SIG` values.

| Flag or tool           | Environment variable           | Default            | Purpose                                                          |
| ---------------------- | ------------------------------ | ------------------ | ---------------------------------------------------------------- |
| `-listen`              | `PHONEMON_LISTEN`              | `127.0.0.1:8080`   | TCP listen address for HTTP requests.                            |
| `-db`                  | `PHONEMON_DB`                  | `./phonemon.db`    | Path to the SQLite database file.                                |
| `-ingest-prefix`       | `PHONEMON_INGEST_PREFIX`       | `/ingest/v1`       | URL prefix for `/ping`, `/pair`, and `/report`.                  |
| `-cert-header`         | `PHONEMON_CERT_HEADER`         | `X-Client-Cert-CN` | Header carrying the client certificate CN or DN.                 |
| `-require-cert-header` | `PHONEMON_REQUIRE_CERT_HEADER` | `true`             | Reject ingest requests missing the cert header (fail closed).    |
| `-require-device-sig`  | `PHONEMON_REQUIRE_DEVICE_SIG`  | `true`             | Reject report uploads without a valid paired hardware signature. |
| `install.sh`           | `PHONEMON_INSTALL_DIR`         | `$HOME/.local/bin` | Target directory for the `phonemon-server` binary.               |

## Build and sideload the Android app

Prerequisites: JDK 17 and Android SDK (API 35).
The app targets API 35 with minimum SDK 26.

1. Build the debug APK:

   ```bash
   cd android
   ./gradlew assembleDebug
   ```

1. Copy `android/app/build/outputs/apk/debug/app-debug.apk` and `certs/kid-phone-1.p12` to the phone.

1. In the parent Google Family Link app, temporarily enable **Apps from unknown sources** for the child device.

1. Install `app-debug.apk` on the child phone.

1. Disable **Apps from unknown sources** in Family Link after installation.

1. On Android 13 and newer, allow restricted settings for the sideloaded app:

   1. Open **Settings** > **Apps** > **PhoneMon**.
   1. Tap the three-dot menu in the top-right corner.
   1. Tap **Allow restricted settings** and authenticate.

1. Open PhoneMon and tap each permission button:

   1. Tap **1. Grant Usage Access** and enable access.
   1. Tap **2. Grant Notification Access** and enable access.
   1. Tap **3. Enable Accessibility Service** and enable **PhoneMon PiP Detector**.
   1. Tap **4. Ignore Battery Optimization** and allow unrestricted usage.

1. Enter your HTTPS ingest URL (for example `https://mon.example.com/ingest/v1`), Device ID, Device label, and Report interval in minutes (15 to 1440, default 15).

1. Tap **Save Settings**.

1. Enter the `.p12` password, tap **Import Client Certificate (.p12)**, and select `kid-phone-1.p12`.

1. If your reverse proxy uses a private server CA, tap **Import Custom CA (.pem, optional)** and select the CA file.

1. Delete `kid-phone-1.p12` from the Downloads folder after import.

1. On the LAN dashboard, open **Device Pairing and Security Alerts** and click **Generate One-Time Pairing Token**.

1. Enter that token in PhoneMon and tap **Pair Device (Hardware Key)**.

1. Tap **Test mTLS Connection** to check the client certificate and paired signature.

1. Tap **Sync Now** to send the first signed report.

## Device reliability instructions

Android battery managers can stop background services and drop PiP or locked media events.
Apply the device-specific steps below after setup.

### Google Pixel (stock Android)

1. Open **Settings** > **Apps** > **PhoneMon** > **App battery usage**.
1. Enable **Allow background usage**.
1. Tap the **Allow background usage** label text and select **Unrestricted**.
1. Open **Settings** > **Apps** > **PhoneMon** > **Pause app activity if unused** and turn it **Off**.
1. Open **Settings** > **Battery** > **Adaptive preferences** and check that **Adaptive Battery** does not restrict PhoneMon.

### LineageOS

1. Open **Settings** > **Apps** > **PhoneMon** > **App battery usage** and select **Unrestricted**.
1. Open **Settings** > **Apps** > **PhoneMon** > **Pause app activity if unused** and turn it **Off**.
1. Open **Settings** > **Privacy** > **Trust** (or **Privacy Guard**) and allow PhoneMon background execution.
1. If you run a firewall (such as AFWall+ or NetGuard), allow PhoneMon on Wi-Fi.
1. Also allow PhoneMon on mobile data when you turn off **Upload on unmetered networks only**.

### Xiaomi (MIUI and HyperOS)

Xiaomi devices stop background services and revoke Accessibility services unless you set all five options below:

1. **Enable Autostart**: Open **Settings** > **Apps** > **Manage apps** > **PhoneMon** > **Autostart** (or **Background autostart**) and turn it **On**.
1. **Disable battery saver**: Open **Settings** > **Apps** > **Manage apps** > **PhoneMon** > **Battery saver** and select **No restrictions**.
1. **Lock app in Recents**: Open PhoneMon, open **Recents**, long-press the PhoneMon card, and tap **Lock**.
1. **Disable hibernation**: Open **Settings** > **Apps** > **Manage apps** > **PhoneMon** and turn `Remove permissions if app isn't used` **Off**.
1. **Prevent Accessibility revocation**: Open **Settings** > **Battery** > **Additional features** (gear icon) and set `Clear cache when device is locked` to **Never**.

## Running tests

Run the full test suite (Go `-race` tests, Android JVM unit and mTLS tests, and live binary smoke test):

```bash
./tests.sh
```
