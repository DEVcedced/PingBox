import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const SHARE_PAGE_URL = "https://pingbox-official-website.onrender.com/share.html";
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
};

const plain = (body: string, status = 200, extra: Record<string, string> = {}) => new Response(body, {
  status,
  headers: {
    ...cors,
    "Content-Type": "text/plain; charset=utf-8",
    "Cache-Control": "no-store",
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
    ...extra,
  },
});
const json = (body: unknown, status = 200, extra: Record<string, string> = {}) => new Response(JSON.stringify(body), {
  status,
  headers: {
    ...cors,
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
    ...extra,
  },
});

async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
}

async function consumeRateLimit(
  admin: ReturnType<typeof createClient>,
  bucketKey: string,
  maxHits: number,
  windowSeconds: number,
): Promise<boolean> {
  const { data, error } = await admin.rpc("pingbox_consume_share_rate_limit", {
    p_bucket_key: bucketKey,
    p_max_hits: maxHits,
    p_window_seconds: windowSeconds,
  });
  if (error) {
    console.error("PingBox share rate limiter failed", error);
    throw new Error("Share protection is temporarily unavailable.");
  }
  return data === true;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "GET") return plain("Method not allowed", 405);
  try {
    const url = new URL(req.url);
    const token = url.searchParams.get("token") || "";
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(token)) {
      return plain("This share link is invalid or has expired.", 404);
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    if (!supabaseUrl || !serviceRoleKey) throw new Error("Supabase server credentials are missing.");
    const admin = createClient(supabaseUrl, serviceRoleKey, {
      auth: { persistSession: false, autoRefreshToken: false },
    });

    // Apply an IP bucket before looking up the token so random UUID probes are throttled too.
    const forwarded = (req.headers.get("x-forwarded-for") || "").split(",").map((value) => value.trim()).filter(Boolean);
    const clientIp = req.headers.get("cf-connecting-ip") || req.headers.get("x-real-ip") || forwarded.at(-1) || "unknown";
    const ipBucket = await sha256Hex("pingbox-share-ip:" + clientIp);
    if (!await consumeRateLimit(admin, ipBucket, 120, 60)) {
      return plain("Too many requests. Please retry shortly.", 429, { "Retry-After": "60" });
    }

    const { data: share, error: shareError } = await admin.from("storage_shares")
      .select("id,owner_id,recipient_id,media_id,public_link,can_download,expires_at")
      .eq("share_token", token)
      .is("revoked_at", null)
      .gt("expires_at", new Date().toISOString())
      .maybeSingle();

    if (shareError) {
      console.error("PingBox share lookup failed", shareError);
      return plain("Unable to verify this share link right now.", 503);
    }
    if (!share) return plain("This share link is invalid, expired, or has been revoked.", 404);

    // A private media share must always identify exactly one media row.
    if (!share.public_link && (!share.recipient_id || !share.media_id)) {
      console.error("PingBox rejected malformed private share", { share_id: share.id });
      return plain("This private share is invalid. Ask the owner to create a new link.", 404);
    }

    const bearer = (req.headers.get("Authorization") || "").match(/^Bearer\s+(.+)$/i)?.[1];
    const analytics = url.searchParams.get("analytics") === "1";
    if (analytics) {
      if (!bearer) return json({ error: "Sign in to view share analytics." }, 401);
      const { data: auth, error: authError } = await admin.auth.getUser(bearer);
      if (authError || !auth?.user || share.owner_id !== auth.user.id) return json({ error: "Only the owner can view these analytics." }, 403);
      const { data: events, error: eventError } = await admin.from("share_link_events").select("event_type,visitor_hash,created_at").eq("share_id", share.id).gte("created_at", new Date(Date.now() - 30 * 86400000).toISOString()).order("created_at", { ascending: true });
      if (eventError) return json({ error: "Analytics are temporarily unavailable." }, 503);
      const counts = { opens: 0, photo_views: 0, video_views: 0, downloads: 0 };
      const daily = new Map<string, number>();
      const visitors = new Set<string>();
      for (const event of events || []) {
        visitors.add(event.visitor_hash);
        if (event.event_type === "open") counts.opens++;
        if (event.event_type === "photo_view") counts.photo_views++;
        if (event.event_type === "video_view") counts.video_views++;
        if (event.event_type === "download") counts.downloads++;
        const day = String(event.created_at).slice(0, 10);
        daily.set(day, (daily.get(day) || 0) + (event.event_type === "open" ? 1 : 0));
      }
      return json({ counts, unique_visitors: visitors.size, daily: Array.from(daily, ([date, opens]) => ({ date, opens })) });
    }
    const eventType = url.searchParams.get("event");
    if (eventType) {
      if (!["photo_view", "video_view", "download"].includes(eventType)) return plain("Invalid event", 400);
      const clientIp = req.headers.get("cf-connecting-ip") || req.headers.get("x-real-ip") || (req.headers.get("x-forwarded-for") || "").split(",").map((v) => v.trim()).filter(Boolean).at(-1) || "unknown";
      const visitorHash = await sha256Hex(serviceRoleKey + ":" + share.id + ":" + clientIp + ":" + (req.headers.get("user-agent") || ""));
      const { error: insertError } = await admin.from("share_link_events").insert({ share_id: share.id, event_type: eventType, visitor_hash: visitorHash });
      return json({ ok: !insertError });
    }
    const isJson = url.searchParams.get("format") === "json";
    if (!isJson) {
      const destination = new URL(SHARE_PAGE_URL);
      destination.searchParams.set("token", token);
      return new Response(null, {
        status: 302,
        headers: {
          ...cors,
          "Location": destination.toString(),
          "Cache-Control": "no-store, max-age=0",
          "Referrer-Policy": "no-referrer",
          "X-PingBox-Share-Route": "external-html-host-v19",
        },
      });
    }

    if (!share.public_link) {
      if (!bearer) return json({ error: "Sign in to PingBox to open this private share." }, 401);
      const { data: auth, error: authError } = await admin.auth.getUser(bearer);
      if (authError || !auth?.user || share.recipient_id !== auth.user.id) {
        return json({ error: "This private share is not available to this account." }, 404);
      }
    }

    if (isJson) {
      const clientIp = req.headers.get("cf-connecting-ip") || req.headers.get("x-real-ip") || (req.headers.get("x-forwarded-for") || "").split(",").map((v) => v.trim()).filter(Boolean).at(-1) || "unknown";
      const visitorHash = await sha256Hex(serviceRoleKey + ":" + share.id + ":" + clientIp + ":" + (req.headers.get("user-agent") || ""));
      const { data: recentOpen, error: recentError } = await admin.from("share_link_events").select("id").eq("share_id", share.id).eq("event_type", "open").eq("visitor_hash", visitorHash).gte("created_at", new Date(Date.now() - 30 * 60 * 1000).toISOString()).limit(1);
      if (!recentError && !recentOpen?.length) {
        const { error: openError } = await admin.from("share_link_events").insert({ share_id: share.id, event_type: "open", visitor_hash: visitorHash });
        if (openError) console.error("PingBox share open event insert failed", openError);
      }
    }

    // Do not let unauthenticated requests exhaust a private recipient's share quota.
    const shareBucket = await sha256Hex("pingbox-share-id:" + share.id);
    if (!await consumeRateLimit(admin, shareBucket, 300, 3600)) {
      return plain("This share link has reached its request limit. Please retry later.", 429, { "Retry-After": "3600" });
    }

    let mediaQuery = admin.from("media_items")
      .select("id,file_name,content_type,byte_size,object_path,created_at")
      .eq("owner_id", share.owner_id);
    if (!share.public_link) {
      // Private grants are always restricted to the exact media_id above.
      mediaQuery = mediaQuery.eq("id", share.media_id);
    } else if (share.media_id) {
      mediaQuery = mediaQuery.eq("id", share.media_id);
    }
    const { data: media, error: mediaError } = await mediaQuery.order("created_at", { ascending: false });
    if (mediaError) {
      console.error("PingBox shared media lookup failed", mediaError);
      return json({ error: "The shared files could not be loaded right now." }, 503);
    }
    if (share.media_id && (!media || media.length !== 1)) {
      return json({ error: "The shared media is no longer available." }, 404);
    }

    // Sign every object in one Storage request instead of one request per file.
    // This avoids N sequential/parallel network round-trips for large shared galleries.
    const mediaRows = media || [];
    const remainingShareSeconds = Math.floor((new Date(share.expires_at).getTime() - Date.now()) / 1000);
    if (remainingShareSeconds <= 0) return plain("This share link is invalid, expired, or has been revoked.", 404);
    const ttl = Math.max(1, Math.min(share.can_download ? 3600 : 300, remainingShareSeconds));
    let signedByPath = new Map<string, string>();
    if (mediaRows.length) {
      const { data: signedRows, error: signedError } = await admin.storage
        .from("pingbox-media")
        .createSignedUrls(mediaRows.map((item: any) => item.object_path), ttl);
      if (signedError) {
        console.error("PingBox batch signed URL creation failed", signedError);
        return json({ error: "The shared files could not be loaded right now." }, 503);
      }
      for (const signed of signedRows || []) {
        if (signed?.path && signed?.signedUrl) signedByPath.set(signed.path, signed.signedUrl);
      }
      if (signedByPath.size !== mediaRows.length) {
        console.error("PingBox batch signed URL response was incomplete", { expected: mediaRows.length, received: signedByPath.size });
        return json({ error: "The shared files could not be loaded right now." }, 503);
      }
    }

    const items = mediaRows.flatMap((item: any) => {
      const signedUrl = signedByPath.get(item.object_path);
      if (!signedUrl) {
        console.error("PingBox signed URL missing", { media_id: item.id });
        return [];
      }
      return [{
        id: item.id,
        name: item.file_name,
        content_type: item.content_type,
        byte_size: item.byte_size,
        created_at: item.created_at,
        url: signedUrl,
        can_download: share.can_download,
      }];
    });

    return json({
      items,
      can_download: share.can_download,
      public_link: share.public_link,
      expires_at: share.expires_at,
      expires_in: Math.max(0, Math.floor((new Date(share.expires_at).getTime() - Date.now()) / 1000)),
    });
  } catch (error) {
    console.error("pingbox-public-share failed", error);
    return plain("Unable to open this shared vault right now.", 500);
  }
});