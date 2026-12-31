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


## Supabase cloud storage setup

The cloud-storage schema and Row Level Security (RLS) policies are in
`supabase/pingbox-cloud-storage.sql`.

1. Open the Supabase project dashboard for your project.
2. Open **SQL Editor**, create a new query, and paste the contents of that SQL file.
3. Run the query. It creates the private `pingbox-media` bucket plus profile,
   media metadata, and storage-share tables with owner/recipient access policies.
4. In **Authentication → URL Configuration**, add the app's deployed web URL
   and any web preview URLs you use to the allowed redirect URLs.

The project URL and publishable key are client-side configuration values. Never
put a Supabase secret key or service-role key in the Android app, browser code,
or repository. The SQL migration prepares the backend; it does not by itself
connect the current demo UI or migrate files stored only on a device. Cloud
authentication, upload/download wiring, share-link creation, and APK validation
must be completed before describing the feature as live.
