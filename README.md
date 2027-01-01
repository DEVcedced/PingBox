# PingBox

PingBox is a cloud-backed media vault, messaging, and group-sharing Android app powered by Supabase.

## Android APK
GitHub Actions publishes a non-debuggable Android release-variant APK on every push to `main` at the latest GitHub Release. The APK retains PingBox's established signing identity so existing installations can update in place.

The in-app **Menu → Check for updates** action checks official GitHub release metadata and opens the matching release page. Users download the APK and confirm installation in Android's system installer. PingBox does not request `REQUEST_INSTALL_PACKAGES` or install APKs itself. Distribution remains a direct sideload and is not Google Play-certified; Play Protect may still independently evaluate the APK.

## Backend
- Supabase Auth handles account creation, email verification, sign-in, and password recovery.
- Private media is stored in the `pingbox-media` bucket under each authenticated user's ID.
- Row Level Security enforces owner-only uploads and private metadata access.
- Conversations, group membership, messages, reactions, and notifications are stored in Supabase.
- Shared-vault links are served by the `pingbox-public-share` Edge Function. The public landing page does not reveal media; the in-app media endpoint requires a valid signed-in user session.
- The Android app accepts `pingbox://share?token=...` deep links so a recipient can install PingBox, sign in or create an account, and continue to the shared vault.

## Client configuration
The Android client contains only the Supabase project URL and publishable key. Never add the Supabase service-role key or any secret key to client code or this repository.

## Operational notes
Configure Auth email templates, SMTP, allowed redirect URLs, and rate limits in the Supabase dashboard before production rollout. Keep database migrations and this repository synchronized. Test authentication, media upload/download, direct messages, group membership, share revocation, and deep links with separate user accounts and physical Android devices before a public store release.
