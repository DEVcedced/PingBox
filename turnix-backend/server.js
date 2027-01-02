import express from "express";
import cors from "cors";
import rateLimit from "express-rate-limit";

const app = express();
app.disable("x-powered-by");
app.set("trust proxy", 1);
app.use(express.json({ limit: "8kb" }));

const {
  SUPABASE_URL,
  SUPABASE_PUBLISHABLE_KEY,
  TURNIX_API_TOKEN,
  ALLOWED_ORIGINS = "https://pingbox-official-website.onrender.com",
  PORT = 10000
} = process.env;

const required = ["SUPABASE_URL", "SUPABASE_PUBLISHABLE_KEY"];
const missing = required.filter((key) => !process.env[key]);
if (missing.length) {
  console.error("Missing required environment variables:", missing.join(", "));
  process.exit(1);
}

const allowedOrigins = new Set([
  ...ALLOWED_ORIGINS.split(",").map((v) => v.trim()).filter(Boolean),
  "https://appassets.androidplatform.net"
]);
app.use(cors({
  origin(origin, callback) {
    if (!origin || allowedOrigins.has(origin)) return callback(null, true);
    return callback(new Error("Origin not allowed"));
  },
  methods: ["GET", "POST", "OPTIONS"],
  allowedHeaders: ["Authorization", "Content-Type"]
}));

app.get("/healthz", (_req, res) => res.json({ ok: true, service: "pingbox-turnix-backend" }));

const limiter = rateLimit({
  windowMs: 60_000,
  limit: 12,
  standardHeaders: "draft-7",
  legacyHeaders: false,
  keyGenerator: (req) => req.authUserId
});

async function requireSupabaseUser(req, res, next) {
  const header = req.get("authorization") || "";
  const match = header.match(/^Bearer\s+(.+)$/i);
  if (!match) return res.status(401).json({ error: "Sign in to PingBox first." });

  try {
    const response = await fetch(new URL("/auth/v1/user", SUPABASE_URL), {
      headers: {
        apikey: SUPABASE_PUBLISHABLE_KEY,
        Authorization: `Bearer ${match[1]}`
      },
      signal: AbortSignal.timeout(8000)
    });
    if (!response.ok) return res.status(401).json({ error: "Your PingBox session is invalid or expired." });
    const user = await response.json();
    if (!user?.id) return res.status(401).json({ error: "Unable to verify PingBox account." });
    req.authUserId = user.id;
    next();
  } catch (error) {
    console.error("Supabase verification failed:", error.message);
    return res.status(503).json({ error: "Authentication service temporarily unavailable." });
  }
}

app.post("/api/turn-credentials", requireSupabaseUser, limiter, async (req, res) => {
  if (!TURNIX_API_TOKEN) return res.status(503).json({ error: "TURN service is awaiting server-side configuration." });
  try {
    const room = typeof req.body?.room === "string"
      ? req.body.room.replace(/[^a-zA-Z0-9_-]/g, "").slice(0, 64)
      : "";
    const clientIp = (req.ip || "").trim();

    const turnixResponse = await fetch("https://turnix.io/api/v1/credentials/ice", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${TURNIX_API_TOKEN}`,
        "Content-Type": "application/json",
        ...(clientIp ? { "X-TURN-CLIENT-IP": clientIp } : {})
      },
      body: JSON.stringify({ ttl: 3600, ...(room ? { room } : {}) }),
      signal: AbortSignal.timeout(10000)
    });

    const payload = await turnixResponse.json().catch(() => ({}));
    if (!turnixResponse.ok) {
      console.error("Turnix credential request failed:", turnixResponse.status, payload?.error || "unknown");
      return res.status(turnixResponse.status === 429 ? 429 : 502).json({
        error: turnixResponse.status === 429
          ? "TURN usage limit reached. Try again later."
          : "Could not obtain video-call connection credentials."
      });
    }

    if (!Array.isArray(payload.iceServers) || payload.iceServers.length < 2 ||
        !payload.iceServers.every((server) => server && (typeof server.urls === "string" || (Array.isArray(server.urls) && server.urls.length > 0))) ||
        typeof payload.expiresAt !== "string" || Number.isNaN(Date.parse(payload.expiresAt))) {
      console.error("Turnix returned an unexpected credential response.");
      return res.status(502).json({ error: "TURN provider returned an invalid response." });
    }

    res.set("Cache-Control", "no-store, private");
    return res.json({ iceServers: payload.iceServers, expiresAt: payload.expiresAt });
  } catch (error) {
    console.error("TURN credential request error:", error.message);
    return res.status(503).json({ error: "Video-call connection service temporarily unavailable." });
  }
});

app.use((error, _req, res, _next) => {
  if (error.message === "Origin not allowed") return res.status(403).json({ error: "Origin not allowed." });
  console.error("Unhandled request error:", error.message);
  return res.status(400).json({ error: "Invalid request." });
});

app.listen(Number(PORT), "0.0.0.0", () => {
  console.log(`PingBox TURN backend listening on port ${PORT}`);
});
