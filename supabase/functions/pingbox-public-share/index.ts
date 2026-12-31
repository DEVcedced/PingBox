import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const SHARE_PAGE_URL = "https://raw.githack.com/DEVcedced/PingBox/ba5d70539fa013c744ebe56d21bcca31158cb0ab/share.html";
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
};

const plain = (body: string, status = 200) => new Response(body, {
  status,
  headers: { ...cors, "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" },
});
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), {
  status,
  headers: { ...cors, "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
});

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

    const isJson = url.searchParams.get("format") === "json";
    if (!isJson) {
      const destination = new URL(SHARE_PAGE_URL);
      destination.hash = "token=" + encodeURIComponent(token);
      return new Response(null, {
        status: 302,
        headers: {
          ...cors,
          "Location": destination.toString(),
          "Cache-Control": "no-store, max-age=0",
          "Referrer-Policy": "no-referrer",
          "X-PingBox-Share-Route": "external-html-host-v18",
        },
      });
    }

    const bearer = (req.headers.get("Authorization") || "").match(/^Bearer\s+(.+)$/i)?.[1];
    if (!share.public_link) {
      if (!bearer) return json({ error: "Sign in to PingBox to open this private share." }, 401);
      const { data: auth, error: authError } = await admin.auth.getUser(bearer);
      if (authError || !auth?.user || share.recipient_id !== auth.user.id) {
        return json({ error: "This private share is not available to this account." }, 404);
      }
    }

    let mediaQuery = admin.from("media_items")
      .select("id,file_name,content_type,byte_size,object_path,created_at")
      .eq("owner_id", share.owner_id);
    if (share.media_id) mediaQuery = mediaQuery.eq("id", share.media_id);
    const { data: media, error: mediaError } = await mediaQuery.order("created_at", { ascending: false });
    if (mediaError) {
      console.error("PingBox shared media lookup failed", mediaError);
      return json({ error: "The shared files could not be loaded right now." }, 503);
    }

    const items = (await Promise.all((media || []).map(async (item: any) => {
      const ttl = share.can_download ? 3600 : 300;
      const { data, error } = await admin.storage.from("pingbox-media").createSignedUrl(item.object_path, ttl);
      if (error || !data?.signedUrl) {
        console.error("PingBox signed URL creation failed", { media_id: item.id, error });
        return null;
      }
      return {
        id: item.id,
        name: item.file_name,
        content_type: item.content_type,
        byte_size: item.byte_size,
        created_at: item.created_at,
        url: data.signedUrl,
        can_download: share.can_download,
      };
    }))).filter(Boolean);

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