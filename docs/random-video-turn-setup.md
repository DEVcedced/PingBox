# Random Video TURN setup

The Random Video feature uses Cloudflare Realtime TURN with short-lived credentials. The TURN key secret must never be placed in Android assets, JavaScript, GitHub source, or the APK.

## 1. Create a TURN key

1. Open the [Cloudflare dashboard](https://dash.cloudflare.com/).
2. Go to **Realtime > TURN Server**.
3. Create a production TURN key.
4. Copy both the key ID and the secret immediately. Cloudflare only shows the secret at creation time.

Cloudflare's TURN service includes a shared 1,000 GB/month free allowance before usage charges; check the current billing page before enabling production traffic.

## 2. Add secrets to the original PingBox Supabase project

In Supabase project `eikxuedspthefwjadagd`, open **Edge Functions > Secrets** and add:

- `CLOUDFLARE_TURN_KEY_ID` = the Cloudflare TURN key ID
- `CLOUDFLARE_TURN_KEY_SECRET` = the Cloudflare TURN key secret

Do not send these values in chat or commit them to GitHub. Do not add them to the separate PingBox Admin project.

## 3. Verify

The deployed `random-video-turn` Edge Function requires a valid Supabase user JWT. It generates six-hour TURN credentials and returns them with `Cache-Control: no-store`. The long-lived Cloudflare key stays server-side.

Until both secrets are configured, the app falls back to STUN-only connectivity. That fallback can work on some networks, but cannot provide reliable worldwide connectivity behind restrictive NATs/firewalls.

## 4. Production gate

Before merging or publishing an APK, test two signed-in accounts on separate mobile networks, confirm ICE relay candidates are gathered, and verify Next/End/report/block flows. The current 18+ prompt is self-attestation only, not verified age assurance.
