import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";
const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "authorization, apikey, content-type", "Access-Control-Allow-Methods": "GET, OPTIONS" };
const esc = (s: unknown) => String(s ?? "").replace(/[&<>"']/g, c => ({ "&":"&amp;", "<":"&lt;", ">":"&gt;", '"':"&quot;", "'":"&#39;" }[c]!));
Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "GET") return new Response("Method not allowed", { status: 405, headers: cors });
  try {
    const parsed = new URL(req.url);
    const token = parsed.searchParams.get("token") || "";
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(token)) {
      return new Response("This share link is invalid or has expired.", { status: 404, headers: { ...cors, "Content-Type": "text/plain; charset=utf-8" } });
    }
    const admin = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false, autoRefreshToken: false } });
    const { data: share, error: shareError } = await admin.from("storage_shares").select("id,owner_id,recipient_id,media_id,public_link,can_download").eq("share_token", token).is("revoked_at", null).maybeSingle();
    if (shareError || !share) return new Response("This share link is invalid or has been revoked.", { status: 404, headers: { ...cors, "Content-Type": "text/plain; charset=utf-8" } });
    if (parsed.searchParams.get("format") === "json") {
      const authorization = req.headers.get("Authorization") || "";
      const bearer = authorization.match(/^Bearer\s+(.+)$/i)?.[1];
      if (!bearer) return new Response(JSON.stringify({ error: "Sign in to PingBox to open this shared vault." }), { status: 401, headers: { ...cors, "Content-Type": "application/json" } });
      const { data: authData, error: authError } = await admin.auth.getUser(bearer);
      if (authError || !authData?.user) return new Response(JSON.stringify({ error: "Your PingBox session is invalid or expired. Sign in again." }), { status: 401, headers: { ...cors, "Content-Type": "application/json" } });
      if (!share.public_link && share.recipient_id !== authData.user.id) return new Response(JSON.stringify({ error: "This shared item was not addressed to your PingBox account." }), { status: 404, headers: { ...cors, "Content-Type": "application/json" } });
    }
    if (parsed.searchParams.get("format") !== "json") {
      const deepLink = "pingbox://share?token=" + encodeURIComponent(token);
      const html = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="theme-color" content="#101713"><title>Shared with you · PingBox</title><style>*{box-sizing:border-box}body{margin:0;min-height:100vh;background:radial-gradient(ellipse at 50% 0,#30442a 0,transparent 48%),#101713;color:#f2f4ed;font:15px system-ui,-apple-system,sans-serif;display:grid;place-items:center;padding:22px}.card{width:min(100%,480px);background:#18221c;border:1px solid #354638;border-radius:25px;padding:30px;box-shadow:0 25px 80px #0008;text-align:center}.mark{width:58px;height:58px;border-radius:19px;background:#c8f169;color:#172014;display:grid;place-items:center;font-size:30px;font-weight:900;margin:0 auto 20px}.eyebrow{color:#c8f169;font-size:10px;font-weight:800;letter-spacing:.18em}.card h1{font-size:clamp(29px,7vw,39px);letter-spacing:-.06em;margin:12px 0}.card p{color:#aab6aa;font-size:13px;line-height:1.7}.actions{display:grid;gap:10px;margin-top:25px}.btn{display:block;text-decoration:none;background:#c8f169;color:#182014;font-weight:850;padding:15px;border-radius:13px}.secondary{background:#263329;color:#f2f4ed;border:1px solid #40513e}.note{font-size:11px!important;color:#7f8e80!important;margin-top:22px}</style></head><body><main class="card"><div class="mark">P</div><div class="eyebrow">PINGBOX · SHARED STORAGE</div><h1>Someone shared their vault with you.</h1><p>Install or open PingBox, then sign in or create an account. Your shared media will open inside the app after authentication. The files are not displayed on this public web page.</p><div class="actions"><a class="btn" href="${deepLink}">Open in PingBox ↗</a><a class="btn secondary" href="https://github.com/DEVcedced/PingBox/releases/latest">Get PingBox</a></div><p class="note">After installing, return to this page and tap Open in PingBox. Your own private vault remains separate.</p></main></body></html>`;
      return new Response(html, { status: 200, headers: { ...cors, "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } });
    }
    let mediaQuery = admin.from("media_items").select("id,file_name,content_type,byte_size,object_path,created_at").eq("owner_id", share.owner_id);
    if (share.media_id) mediaQuery = mediaQuery.eq("id", share.media_id);
    const { data: media, error: mediaError } = await mediaQuery.order("created_at", { ascending: false });
    if (mediaError) throw mediaError;
    const items = await Promise.all((media || []).map(async item => {
      const signedUrlTtl = share.can_download ? 3600 : 180;
      const { data, error } = await admin.storage.from("pingbox-media").createSignedUrl(item.object_path, signedUrlTtl);
      if (error || !data?.signedUrl) return null;
      return { id: item.id, name: item.file_name, content_type: item.content_type, byte_size: item.byte_size, created_at: item.created_at, url: data.signedUrl, can_download: share.can_download };
    }));
    const valid = items.filter(Boolean);
    if (parsed.searchParams.get("format") === "json") return new Response(JSON.stringify({ items: valid, expires_in: share.can_download ? 3600 : 180, can_download: share.can_download }), { status: 200, headers: { ...cors, "Content-Type": "application/json" } });
  } catch (_error) {
    return new Response("Unable to open this shared vault right now.", { status: 500, headers: { ...cors, "Content-Type": "text/plain; charset=utf-8" } });
  }
});