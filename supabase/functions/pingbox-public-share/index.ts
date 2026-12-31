import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const PROJECT_URL = "https://eikxuedspthefwjadagd.supabase.co";
const PAGE_BUCKET = "pingbox-share-pages";
const PAGE_FILE = "share.html";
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
const esc = (v: unknown) => String(v ?? "").replace(/[&<>"']/g, c => ({
  "&":"&amp;", "<":"&lt;", ">":"&gt;", '"':"&quot;", "'":"&#39;"
}[c]!));

const STATIC_HTML = '<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="theme-color" content="#101713"><meta name="robots" content="noindex,nofollow"><meta name="referrer" content="no-referrer"><meta http-equiv="Content-Security-Policy" content="default-src &#39;none&#39;; script-src &#39;unsafe-inline&#39;; style-src &#39;unsafe-inline&#39;; connect-src https://eikxuedspthefwjadagd.supabase.co; img-src https: data:; media-src https:; base-uri &#39;none&#39;; form-action &#39;none&#39;"><title>Shared with you · PingBox</title><style>*{box-sizing:border-box}body{margin:0;min-height:100vh;background:radial-gradient(ellipse at 50% 0,#30442a 0,transparent 48%),#101713;color:#f2f4ed;font:15px system-ui,-apple-system,sans-serif;padding:20px}.wrap{max-width:1000px;margin:auto}.head{text-align:center;padding:32px 8px 25px}.mark{width:54px;height:54px;border-radius:18px;background:#c8f169;color:#172014;display:grid;place-items:center;font-size:29px;font-weight:900;margin:0 auto 15px}.eyebrow{color:#c8f169;font-size:10px;font-weight:850;letter-spacing:.18em}.head h1{font-size:clamp(28px,6vw,42px);letter-spacing:-.06em;margin:12px 0}.muted{color:#aab6aa;font-size:13px;line-height:1.7}.btn{display:inline-block;background:#c8f169;color:#172014;text-decoration:none;font-weight:850;padding:13px 18px;border-radius:12px;margin-top:10px}.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(100%,230px),1fr));gap:14px}.item{min-width:0;background:#18221c;border:1px solid #354638;border-radius:17px;padding:12px}.item img,.item video{width:100%;max-height:330px;object-fit:contain;border-radius:10px;background:#080d09}.item audio{width:100%;margin:35px 0}.file{height:150px;display:grid;place-items:center;color:#c8f169;background:#263329;border-radius:10px;font-weight:850}.item b{display:block;font-size:12px;overflow-wrap:anywhere;margin:12px 0 5px}.item small{display:block;color:#9ca99e;font-size:10px}.download{display:inline-block;color:#c8f169;font-size:11px;font-weight:850;text-decoration:none;margin-top:12px}.viewonly{display:inline-block;color:#9ca99e;font-size:11px;margin-top:12px}.state{border:1px dashed #405043;border-radius:15px;padding:35px;text-align:center;color:#aab6aa;line-height:1.7}.foot{text-align:center;color:#829083;font-size:11px;line-height:1.7;margin:28px 0}</style></head><body><main class="wrap"><header class="head"><div class="mark">P</div><div class="eyebrow">PINGBOX · SHARED STORAGE</div><h1>Someone shared their vault with you.</h1><p class="muted" id="status">Loading shared files securely…</p><a class="btn" id="app" href="#">Open in PingBox ↗</a></header><section class="grid" id="grid"><div class="state">Connecting to PingBox…</div></section><footer class="foot" id="foot">Your own PingBox storage stays private.</footer></main><script>(async function(){const API="https://eikxuedspthefwjadagd.supabase.co/functions/v1/pingbox-public-share";const p=new URLSearchParams(location.search);const token=p.get("token")||"";const status=document.getElementById("status");const grid=document.getElementById("grid");const app=document.getElementById("app");const foot=document.getElementById("foot");app.href="pingbox://share?token="+encodeURIComponent(token);function state(message){grid.replaceChildren();const box=document.createElement("div");box.className="state";box.textContent=message;grid.appendChild(box)}function mb(n){return (Number(n||0)/1048576).toFixed(1)+" MB"}if(!token){status.textContent="This share link is missing its token.";state("This share link is invalid.");return}try{const res=await fetch(API+"?token="+encodeURIComponent(token)+"&format=json",{method:"GET",cache:"no-store",headers:{Accept:"application/json"}});let data={};try{data=await res.json()}catch(_){}if(res.status===401){status.textContent="This is a private PingBox share.";state("Open PingBox and sign in with the account this share was sent to, then open the link again.");return}if(!res.ok){status.textContent="This share is unavailable.";state(data.error||"This link is invalid, expired, or has been revoked by its owner.");return}const items=Array.isArray(data.items)?data.items:[];status.textContent="View the shared files below. Your own PingBox storage stays private.";grid.replaceChildren();if(!items.length){state("This shared vault has no available files right now.");}for(const item of items){const card=document.createElement("article");card.className="item";const type=String(item.content_type||"").toLowerCase();let preview;if(type.startsWith("image/")){preview=document.createElement("img");preview.src=item.url;preview.alt=String(item.name||"Shared image");preview.loading="lazy";}else if(type.startsWith("video/")){preview=document.createElement("video");preview.src=item.url;preview.controls=true;preview.playsInline=true;preview.preload="metadata";}else if(type.startsWith("audio/")){preview=document.createElement("audio");preview.src=item.url;preview.controls=true;preview.preload="metadata";}else{preview=document.createElement("div");preview.className="file";preview.textContent="FILE";}card.appendChild(preview);const name=document.createElement("b");name.textContent=String(item.name||"Untitled file");card.appendChild(name);const size=document.createElement("small");size.textContent=mb(item.byte_size);card.appendChild(size);if(item.can_download){const link=document.createElement("a");link.className="download";link.href=item.url;link.target="_blank";link.rel="noopener noreferrer";link.textContent="Open / download";card.appendChild(link);}else{const label=document.createElement("span");label.className="viewonly";label.textContent="View only";card.appendChild(label);}grid.appendChild(card);}if(data.expires_at){const expiry=new Date(data.expires_at);foot.textContent="This secure link expires "+expiry.toLocaleString()+" and can be revoked by its owner. Shared privately with PingBox.";}else{foot.textContent="Shared securely with PingBox. Your own storage remains private.";}}catch(e){status.textContent="Unable to connect to PingBox.";state("Check your internet connection and open this share link again.");console.error("PingBox share page",e);}})();</script></body></html>';

let staticPagePromise: Promise<string> | null = null;

async function getStaticPageUrl(admin: ReturnType<typeof createClient>): Promise<string> {
  if (!staticPagePromise) {
    staticPagePromise = (async () => {
      const { data: buckets, error: listError } = await admin.storage.listBuckets();
      if (listError) throw listError;
      const bucket = (buckets || []).find((b: any) => b.name === PAGE_BUCKET);
      if (!bucket) {
        const { error: createError } = await admin.storage.createBucket(PAGE_BUCKET, {
          public: true,
          fileSizeLimit: 1024 * 1024,
          allowedMimeTypes: ["text/html"],
        });
        if (createError && !String(createError.message || "").toLowerCase().includes("already exists")) {
          throw createError;
        }
      } else if (bucket.public !== true) {
        throw new Error("The PingBox share-pages bucket exists but is not public; refusing to change its access settings.");
      }
      const htmlBlob = new Blob([STATIC_HTML], { type: "text/html; charset=utf-8" });
      const { error: uploadError } = await admin.storage.from(PAGE_BUCKET).upload(PAGE_FILE, htmlBlob, {
        contentType: "text/html; charset=utf-8",
        cacheControl: "300",
        upsert: true,
      });
      if (uploadError) throw uploadError;
      return admin.storage.from(PAGE_BUCKET).getPublicUrl(PAGE_FILE).data.publicUrl;
    })();
  }
  try {
    return await staticPagePromise;
  } catch (error) {
    staticPagePromise = null;
    throw error;
  }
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
    const bearer = (req.headers.get("Authorization") || "").match(/^Bearer\s+(.+)$/i)?.[1];
    if (!share.public_link) {
      if (!bearer) return json({ error: "Sign in to PingBox to open this private share." }, 401);
      const { data: auth, error: authError } = await admin.auth.getUser(bearer);
      if (authError || !auth?.user || share.recipient_id !== auth.user.id) {
        return json({ error: "This private share is not available to this account." }, 404);
      }
    }

    if (!isJson) {
      const pageUrl = await getStaticPageUrl(admin);
      const destination = new URL(pageUrl);
      destination.searchParams.set("token", token);
      return new Response(null, {
        status: 302,
        headers: {
          ...cors,
          "Location": destination.toString(),
          "Cache-Control": "no-store, max-age=0",
          "Referrer-Policy": "no-referrer",
          "X-PingBox-Share-Route": "static-storage-html-v17",
        },
      });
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