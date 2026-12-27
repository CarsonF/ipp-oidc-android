# IPP OIDC Privacy Policy

IPP OIDC is an open-source Android `PrintService` for printing to your own CUPS or standard IPP
server.

## Data collection

IPP OIDC does not collect, sell, share, or transmit analytics, telemetry, advertising identifiers,
usage metrics, or crash reports to the developer or any third party.

## On-device storage

- Your configured print server URL, discovered OIDC endpoints, and OAuth 2.0 tokens are stored
  solely on your device, encrypted at rest using Android Keystore (AES-256-GCM).
- Android auto-backup is disabled (`android:allowBackup="false"`), so encrypted credentials are not
  backed up to cloud storage by the app.
- Signing out clears stored tokens on the device and attempts best-effort token revocation with
  your OIDC provider when a revocation endpoint is advertised.
- Temporary spooled PDF files created while submitting a print job are stored in the app's private
  cache directory and deleted immediately once the print job completes, fails, or is cancelled.

## Network communications

IPP OIDC communicates exclusively with:

1. The HTTPS print server you configure (for RFC 9728 OAuth metadata and IPP printing requests).
2. The OIDC identity provider advertised by your print server (for PKCE sign-in via Chrome Custom
   Tabs, token exchange, token refresh, and best-effort revocation).
3. Your local network via Android `NsdManager` (mDNS/DNS-SD) while the settings screen is open,
   solely to discover local `_ipp-oidc._tcp.` server advertisements.

## Contact

Questions or issues can be opened at https://github.com/CarsonF/ipp-oidc-android.
