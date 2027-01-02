# PingBox TURN credential backend

Separate Render Web Service for PingBox random video calls. This directory is isolated from the Android app, APK build workflow, official static website, and PingBox Admin.

## Render settings

- Runtime: Node
- Root directory: `turnix-backend`
- Build command: `npm install`
- Start command: `npm start`
- Health check: `/healthz`
- Region: Singapore

## Required Render environment variables

- `SUPABASE_URL`: `https://eikxuedspthefwjadagd.supabase.co` (PingBox app's Supabase project)
- `SUPABASE_PUBLISHABLE_KEY`: PingBox app's publishable key
- `TURNIX_API_TOKEN`: project-scoped Turnix API token; server-side only
- `ALLOWED_ORIGINS`: comma-separated trusted browser origins (defaults to the PingBox official website)

The endpoint validates the Supabase access token against Supabase Auth before requesting a fresh 1-hour ICE credential from Turnix. It returns only the temporary ICE server configuration and expiry. It never returns or logs the Turnix API token.

## Endpoint

`POST /api/turn-credentials`

Headers: `Authorization: Bearer <PingBox Supabase access token>`, `Content-Type: application/json`

Optional JSON: `{"room":"random-room-id"}`

Response: `{"iceServers":[...],"expiresAt":"..."}`

The endpoint is rate-limited per authenticated user. Credentials are not cached and responses are marked no-store.
