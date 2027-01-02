import "jsr:@supabase/functions-js/edge-runtime.d.ts";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (req.method !== "POST") {
    return new Response(JSON.stringify({ error: "Method not allowed" }), {
      status: 405,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }

  // Authenticate the caller even if this function is ever deployed with
  // gateway JWT verification disabled. Never issue relay credentials to anon.
  const authorization = req.headers.get("Authorization");
  const supabaseUrl = Deno.env.get("SUPABASE_URL");
  const supabaseAnonKey = Deno.env.get("SUPABASE_ANON_KEY");
  if (!authorization || !/^Bearer\\s+\\S+$/i.test(authorization)) {
    return new Response(JSON.stringify({ error: "Sign in to use video calling." }), {
      status: 401,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }
  if (!supabaseUrl || !supabaseAnonKey) {
    return new Response(JSON.stringify({ error: "Authentication service is not configured." }), {
      status: 503,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }
  try {
    const authCheck = await fetch(`${supabaseUrl.replace(/\\/$/, "")}/auth/v1/user`, {
      headers: { "apikey": supabaseAnonKey, "Authorization": authorization },
    });
    if (!authCheck.ok) {
      return new Response(JSON.stringify({ error: "Your PingBox session is invalid. Please sign in again." }), {
        status: 401,
        headers: { ...corsHeaders, "Content-Type": "application/json" },
      });
    }
  } catch (error) {
    console.error("Supabase caller authentication failed", error);
    return new Response(JSON.stringify({ error: "Could not verify your PingBox session." }), {
      status: 503,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }

  const keyId = Deno.env.get("CLOUDFLARE_TURN_KEY_ID");
  const keySecret = Deno.env.get("CLOUDFLARE_TURN_KEY_SECRET");
  if (!keyId || !keySecret) {
    return new Response(JSON.stringify({ error: "TURN relay is not configured yet." }), {
      status: 503,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }

  try {
    const upstream = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(keyId)}/credentials/generate-ice-servers`,
      {
        method: "POST",
        headers: {
          "Authorization": `Bearer ${keySecret}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ ttl: 21600 }),
      },
    );

    const payload = await upstream.json().catch(() => ({}));
    if (!upstream.ok || !Array.isArray(payload.iceServers) || payload.iceServers.length === 0) {
      console.error("Cloudflare TURN credential request failed", upstream.status);
      return new Response(JSON.stringify({ error: "Could not obtain secure video relay credentials." }), {
        status: 502,
        headers: { ...corsHeaders, "Content-Type": "application/json" },
      });
    }

    return new Response(JSON.stringify({ iceServers: payload.iceServers, expiresIn: 21600 }), {
      headers: {
        ...corsHeaders,
        "Content-Type": "application/json",
        "Cache-Control": "no-store, private",
      },
    });
  } catch (error) {
    console.error("TURN credential service error", error);
    return new Response(JSON.stringify({ error: "Video relay service is temporarily unavailable." }), {
      status: 502,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
    });
  }
});
