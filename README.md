# PingBox

PingBox — Media Vault & Chat. Responsive web app and Android WebView wrapper.

## Demo
Open `index.html` in a browser. Demo sign-in uses local device storage; uploaded media remains local to the current browser/device. This is a front-end demo, not a cloud chat or encrypted vault service.

## Android APK
GitHub Actions builds a debug APK on every push to `main`. The Android wrapper supports the system media picker (including multi-select), Android back navigation, and WebView state restoration. The app content is bundled locally in the APK.

Download the latest build from the Actions tab under the `PingBox-debug-apk` artifact.

## Limitations
- Accounts and demo messages are not backed by a server and are not shared across devices.
- No end-to-end encryption, remote backup, push notifications, or real-time messaging backend is implemented.
- The debug APK is for testing; a Play Store release needs a separately configured signing key and release build.
