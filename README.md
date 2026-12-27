# PassPrint

Native Android `PrintService` (Kotlin) for remote CUPS/IPP servers secured with OAuth 2.0 / OIDC
Bearer tokens.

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
- Attaches `Authorization: Bearer <token>` to every IPP request
  (`/`, `/printers/<queue>`, and `/jobs/<id>`).
- Pure Kotlin IPP 2.0 binary codec supporting `CUPS-Get-Printers`, `Get-Printer-Attributes`,
  `Print-Job` (`application/pdf`), `Get-Job-Attributes`, and `Cancel-Job`.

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
   - Redirect URI: `passprint://oauth/callback`
   - Grant types: `authorization_code`, `refresh_token`
   - Scopes: `openid`, `profile`, `email`, `offline_access`
3. A reverse proxy in front of CUPS that validates `Authorization: Bearer <jwt>`,
   strips the `Authorization` header, and forwards IPP requests to CUPS with `Host: localhost`.

## Optional LAN discovery (mDNS / Avahi)

While **PassPrint** is open, it browses `_ipp-oidc._tcp.` on the local network.
Any advertised service with a public `https://` `url` TXT record appears under
**Discovered on local network** for one-tap setup (services without an `https://` `url` or pointing
at `.local` hostnames are ignored so printing continues working on cellular data).

Example Avahi service file (`/etc/avahi/services/passprint.service`):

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

Connect over USB or wireless ADB (inside `nix develop` for `adb`):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then:

1. Open **PassPrint**, pick a discovered LAN server or enter your HTTPS server URL, and tap
   **Sign in with SSO**.
2. Complete passkey/OIDC login in Chrome Custom Tabs and confirm your CUPS queues appear.
3. Tap **Print Settings** (or open Android Settings -> Connected devices -> Connection preferences ->
   Printing) and enable **PassPrint**.

## Releasing & Google Play

Release builds enable R8 code shrinking (`isMinifyEnabled = true`) and resource shrinking
(`isShrinkResources = true`), and read signing credentials and version overrides from environment
variables or Gradle properties (`PASSPRINT_KEYSTORE_PATH`, `PASSPRINT_KEYSTORE_PASSWORD`,
`PASSPRINT_KEY_ALIAS`, `PASSPRINT_KEY_PASSWORD`, `PASSPRINT_VERSION_CODE`,
`PASSPRINT_VERSION_NAME`).

### 1. Create an upload keystore

```sh
keytool -genkeypair -v \
  -keystore passprint-upload.jks \
  -storetype PKCS12 \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias passprint
```

Keep `passprint-upload.jks` backed up securely outside git and encode it for GitHub Actions:

```sh
base64 -w0 passprint-upload.jks
```

### 2. Configure GitHub repository secrets

Add four Actions secrets in **Settings -> Secrets and variables -> Actions**:

- `PASSPRINT_KEYSTORE_BASE64`: single-line base64 output of `passprint-upload.jks`
- `PASSPRINT_KEYSTORE_PASSWORD`: keystore password
- `PASSPRINT_KEY_ALIAS`: key alias (for example, `passprint`)
- `PASSPRINT_KEY_PASSWORD`: key password (for PKCS12 keystores, same as `PASSPRINT_KEYSTORE_PASSWORD`)

### 3. Tag a release and upload to Play Console

Push a `v*` tag (for example, `git tag v0.1.0 && git push origin v0.1.0`) or trigger the
**Release** workflow manually.
The workflow runs unit tests, `lintRelease`, `bundleRelease`, and `assembleRelease`, attaching
`PassPrint-<version>.aab`, `PassPrint-<version>.apk`, and `PassPrint-<version>-mapping.txt` to the
GitHub Release and workflow artifacts.

In Google Play Console (**Testing -> Internal testing -> Create new release**):

1. Upload `PassPrint-<version>.aab`.
2. Optionally upload `PassPrint-<version>-mapping.txt` as the R8 deobfuscation file for the release.
3. Set the app's Privacy Policy URL to `PRIVACY.md` in this repository.

