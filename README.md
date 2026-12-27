# IPP OIDC

Native Android `PrintService` (Kotlin) for remote CUPS and standard RFC 8011 IPP servers secured
with OAuth 2.0 / OIDC Bearer tokens.

## Features

- Works over Wi-Fi, LTE, and 5G without Wi-Fi-only transport restrictions.
- Uses standard Android/OkHttp TLS verification with the system CA truststore.
- Discovers OIDC endpoints automatically via RFC 9728 (`/.well-known/oauth-protected-resource`)
  and `/.well-known/openid-configuration` (with RFC 8414 fallback).
- Signs in with OAuth 2.0 Authorization Code + PKCE (`S256`) in Chrome Custom Tabs,
  so Android Credential Manager and passkeys work natively.
- Optionally discovers print servers advertised on the local network via mDNS (`_ipp-oidc._tcp.`),
  using their public `https://` URL so printing keeps working off Wi-Fi.
- Stores tokens encrypted with Android Keystore AES-256-GCM
  and refreshes expired access tokens automatically with serialized refresh locking.
- Schedules a dynamic WorkManager keepalive (`OneTimeWorkRequest`) at 50% of the refresh token's
  remaining lifetime (clamped between 1 hour and 14 days, or 7 days for opaque tokens) and posts a
  sign-in alert notification if a session is revoked or expires.
- Attaches `Authorization: Bearer <token>` to every IPP request.
- Pure Kotlin IPP 2.0 binary codec supporting multi-queue CUPS servers (`CUPS-Get-Printers`,
  `/printers/<queue>`, `/jobs/<id>`) as well as standalone RFC 8011 IPP servers (`/ipp/print` or a
  custom printer path using `Get-Printer-Attributes`, `Print-Job`, `Get-Job-Attributes`, and
  `Cancel-Job`).
- Shows real ink/supply levels (including multi-color cartridge gradients) and `printer-state-reasons`
  alerts in the app and via Android's Print picker info button.

## Server requirements

Your HTTPS print server should provide:

1. RFC 9728 metadata at `GET /.well-known/oauth-protected-resource`:
   ```json
   {
     "resource": "https://print.example.com",
     "authorization_servers": ["https://auth.example.com/application/o/print-oidc/"],
     "scopes_supported": ["openid", "profile", "email", "offline_access"],
     "bearer_methods_supported": ["header"],
     "client_id": "print-oidc"
   }
   ```
   If `client_id` is omitted from metadata, you can enter it manually under **Advanced** in the app.
2. A public PKCE OIDC client on your authorization server with:
   - Redirect URI: `ippoidc://oauth/callback`
   - Grant types: `authorization_code`, `refresh_token`
   - Scopes: `openid`, `profile`, `email`, `offline_access`
3. A reverse proxy in front of CUPS or an IPP server that validates `Authorization: Bearer <jwt>`,
   strips the `Authorization` header, and forwards IPP requests upstream (with `Host: localhost`
   when proxying to CUPS).

## Optional LAN discovery (mDNS / Avahi)

While **IPP OIDC** is open, it browses `_ipp-oidc._tcp.` on the local network.
Any advertised service with a public `https://` `url` TXT record appears under
**Discovered on local network** for one-tap setup (services without an `https://` `url` or pointing
at `.local` hostnames are ignored so printing continues working on cellular data).

Example Avahi service file (`/etc/avahi/services/ipp-oidc.service`):

```xml
<?xml version="1.0" standalone="no"?>
<!DOCTYPE service-group SYSTEM "avahi-service.dtd">
<service-group>
  <name>Home Print</name>
  <service>
    <type>_ipp-oidc._tcp</type>
    <port>443</port>
    <txt-record>url=https://print.example.com</txt-record>
  </service>
</service-group>
```

## Building and testing

### With Nix

```sh
nix develop
./gradlew testDebugUnitTest lintDebug assembleDebug
```

### With a local Android SDK

Ensure JDK 21 and Android SDK platform 36 / build-tools 35.0.0 are installed
with `ANDROID_HOME` set, then run:

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Installing on a phone

### From Google Play (Closed Testing)

While **IPP OIDC** completes Google Play's closed testing phase before full Play Store launch,
anyone can join and install it directly from Google Play:

1. Join the public testers group (1 click):
   https://groups.google.com/g/ipp-oidc-testers
2. Opt in to the closed test on the web:
   https://play.google.com/apps/testing/family.full.ippoidc
3. Install **IPP OIDC** from Google Play:
   https://play.google.com/store/apps/details?id=family.full.ippoidc

### From source (ADB)

Connect over USB or wireless ADB (inside `nix develop` for `adb`):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### First-time setup

1. Open **IPP OIDC**, pick a discovered LAN server or enter your HTTPS server URL, and tap
   **Sign in with SSO**.
2. Complete passkey/OIDC login in Chrome Custom Tabs and confirm your printer queues appear.
3. Tap **Print Settings** (or open Android Settings -> Connected devices -> Connection preferences ->
   Printing) and enable **IPP OIDC**.

## Releasing & Google Play

Release builds enable R8 code shrinking (`isMinifyEnabled = true`) and resource shrinking
(`isShrinkResources = true`), and read signing credentials and version overrides from environment
variables or Gradle properties (`SIGNING_KEYSTORE_PATH`, `SIGNING_KEYSTORE_PASSWORD`,
`SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`, `APP_VERSION_CODE`, `APP_VERSION_NAME`).

### 1. Create an upload keystore

```sh
keytool -genkeypair -v \
  -keystore ipp-oidc-upload.jks \
  -storetype PKCS12 \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias ipp-oidc
```

Keep `ipp-oidc-upload.jks` backed up securely outside git and encode it for GitHub Actions:

```sh
base64 -w0 ipp-oidc-upload.jks
```

### 2. Configure GitHub repository secrets and variables

Add Actions secrets in **Settings -> Secrets and variables -> Actions -> Secrets**:

- `SIGNING_KEYSTORE_BASE64`: single-line base64 output of `ipp-oidc-upload.jks`
- `SIGNING_KEYSTORE_PASSWORD`: keystore password
- `SIGNING_KEY_ALIAS`: key alias (for example, `ipp-oidc`)
- `SIGNING_KEY_PASSWORD`: key password (for PKCS12 keystores, same as `SIGNING_KEYSTORE_PASSWORD`)

For keyless Google Play auto-publishing via Workload Identity Federation,
add Actions variables in **Settings -> Secrets and variables -> Actions -> Variables**:

- `GOOGLE_PLAY_WORKLOAD_IDENTITY_PROVIDER`: full GCP provider resource name
  (`projects/<PROJECT_NUMBER>/locations/global/workloadIdentityPools/<POOL>/providers/<PROVIDER>`)
- `GOOGLE_PLAY_SERVICE_ACCOUNT`: GCP service account email granted **Releases** permissions in
  Play Console and `roles/iam.workloadIdentityUser` for the pool principal
- `GOOGLE_PLAY_RELEASE_STATUS` *(optional)*: defaults to `draft` while the app is in Play
  Console's **Draft** state; set to `completed` once the app leaves Draft status

### 3. Tag a release and publish to Play Console

Push a `v*` tag (for example, `git tag v0.1.0 && git push origin v0.1.0`) or trigger the
**Release** workflow manually.
The workflow runs unit tests, `lintRelease`, `bundleRelease`, and `assembleRelease`, attaching
`IPP-OIDC-<version>.aab`, `IPP-OIDC-<version>.apk`, and `IPP-OIDC-<version>-mapping.txt` to the
GitHub Release and workflow artifacts.

For the **first** release of a new Play Console app, upload `IPP-OIDC-<version>.aab` manually under
**Testing -> Internal testing -> Create new release** (with Privacy Policy URL
`https://github.com/CarsonF/ipp-oidc-android/blob/main/PRIVACY.md`).

Once `GOOGLE_PLAY_WORKLOAD_IDENTITY_PROVIDER` and `GOOGLE_PLAY_SERVICE_ACCOUNT` are set,
subsequent `v*` tags authenticate via `google-github-actions/auth` and upload `.aab` and
`mapping.txt` automatically to the **Internal testing** track.
