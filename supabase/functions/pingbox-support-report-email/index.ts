import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const REPORT_TO = "cedrickdavebausinbajar0@gmail.com";
const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      ...corsHeaders,
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
    },
  });
}
function asText(value: unknown, maxLength = 12000): string {
  return String(value ?? "").slice(0, maxLength);
}
function base64Utf8(value: string): string {
  const bytes = new TextEncoder().encode(value);
  let binary = "";
  for (let offset = 0; offset < bytes.length; offset += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(offset, Math.min(offset + 0x8000, bytes.length)));
  }
  return btoa(binary);
}
function base64UrlUtf8(value: string): string {
  return base64Utf8(value).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}
function wrapBase64(value: string): string {
  return value.match(/.{1,76}/g)?.join("\r\n") ?? "";
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "Method not allowed." }, 405);

  let admin: any = null;
  let claimedReportId = "";
  let claimedUserId = "";

  try {
    const authorization = req.headers.get("Authorization") || "";
    const token = authorization.match(/^Bearer\s+(.+)$/i)?.[1];
    if (!token) return json({ error: "Sign in before sending a report notification." }, 401);

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    if (!supabaseUrl || !serviceKey) throw new Error("Supabase server configuration is missing.");

    admin = createClient(supabaseUrl, serviceKey, {
      auth: { persistSession: false, autoRefreshToken: false },
    });
    const { data: authData, error: authError } = await admin.auth.getUser(token);
    if (authError || !authData?.user?.id) {
      return json({ error: "Your sign-in session could not be verified." }, 401);
    }

    const body = await req.json().catch(() => null);
    const reportId = typeof body?.report_id === "string" ? body.report_id : "";
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(reportId)) {
      return json({ error: "Invalid report reference." }, 400);
    }

    const sender = Deno.env.get("PINGBOX_REPORT_FROM") || "";
    const clientId = Deno.env.get("GMAIL_CLIENT_ID") || "";
    const clientSecret = Deno.env.get("GMAIL_CLIENT_SECRET") || "";
    const refreshToken = Deno.env.get("GMAIL_REFRESH_TOKEN") || "";
    if (!sender || !/^[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}$/i.test(sender)
        || !clientId || !clientSecret || !refreshToken) {
      return json({
        error: "Gmail delivery is not configured. Add GMAIL_CLIENT_ID, GMAIL_CLIENT_SECRET, GMAIL_REFRESH_TOKEN, and PINGBOX_REPORT_FROM to Supabase Edge Function secrets.",
      }, 503);
    }

    const { data: report, error: reportError } = await admin.from("support_reports")
      .select("id,user_id,category,title,description,steps_to_reproduce,app_version,platform,device_info,app_screen,diagnostics,created_at,email_sent_at,email_sending_at")
      .eq("id", reportId).eq("user_id", authData.user.id).maybeSingle();
    if (reportError) {
      console.error("Support report lookup failed", reportError);
      return json({ error: "The saved report could not be loaded for email notification." }, 500);
    }
    if (!report) return json({ error: "Report not found for this account." }, 404);
    if (report.email_sent_at) return json({ email_sent: true, already_sent: true });

    const staleBefore = new Date(Date.now() - 10 * 60 * 1000).toISOString();
    const claimedAt = new Date().toISOString();
    const { data: claim, error: claimError } = await admin.from("support_reports")
      .update({ email_sending_at: claimedAt })
      .eq("id", report.id)
      .eq("user_id", authData.user.id)
      .is("email_sent_at", null)
      .or("email_sending_at.is.null,email_sending_at.lt." + staleBefore)
      .select("id")
      .maybeSingle();
    if (claimError) {
      console.error("Support report email claim failed", claimError);
      return json({ error: "The email notification could not be safely queued." }, 500);
    }
    if (!claim) return json({ email_sent: false, in_progress: true }, 202);
    claimedReportId = report.id;
    claimedUserId = authData.user.id;

    const diagnostics = Array.isArray(report.diagnostics)
      ? report.diagnostics.slice(-10).map((item: unknown) => asText(item, 500)).join("\n")
      : "None";
    const created = new Date(report.created_at).toISOString();
    const userEmail = authData.user.email || "Not available";
    const textBody = [
      "New PingBox support report",
      "",
      "Category: " + asText(report.category, 80),
      "Title: " + asText(report.title, 200),
      "Submitted: " + created,
      "Account email: " + asText(userEmail, 254),
      "User ID: " + report.user_id,
      "App version: " + asText(report.app_version, 100),
      "Platform: " + asText(report.platform, 100),
      "Screen: " + asText(report.app_screen, 200),
      "",
      "Description:",
      asText(report.description, 12000),
      "",
      "Steps to reproduce:",
      asText(report.steps_to_reproduce || "Not provided", 8000),
      "",
      "Device information:",
      asText(report.device_info || "Not available", 2000),
      "",
      "Recent diagnostics:",
      diagnostics || "None",
      "",
      "Report ID: " + report.id,
    ].join("\n");

    const form = new URLSearchParams({
      client_id: clientId,
      client_secret: clientSecret,
      refresh_token: refreshToken,
      grant_type: "refresh_token",
    });
    const tokenResponse = await fetch("https://oauth2.googleapis.com/token", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: form,
      signal: AbortSignal.timeout(15000),
    });
    if (!tokenResponse.ok) {
      console.error("Gmail OAuth token refresh failed", { status: tokenResponse.status });
      await admin.from("support_reports").update({ email_sending_at: null })
        .eq("id", report.id).eq("user_id", authData.user.id).is("email_sent_at", null);
      claimedReportId = "";
      return json({ error: "Gmail authorization failed. Check the OAuth client and refresh-token secrets." }, 502);
    }
    const tokenData = await tokenResponse.json().catch(() => ({}));
    const accessToken = typeof tokenData.access_token === "string" ? tokenData.access_token : "";
    if (!accessToken) {
      await admin.from("support_reports").update({ email_sending_at: null })
        .eq("id", report.id).eq("user_id", authData.user.id).is("email_sent_at", null);
      claimedReportId = "";
      return json({ error: "Gmail did not provide an access token." }, 502);
    }

    const subjectText = "[PingBox " + asText(report.category, 40).toUpperCase() + "] " + asText(report.title, 100);
    const subject = "=?UTF-8?B?" + base64Utf8(subjectText) + "?=";
    const message = [
      "From: " + sender,
      "To: " + REPORT_TO,
      "Subject: " + subject,
      "Date: " + new Date().toUTCString(),
      "MIME-Version: 1.0",
      "Content-Type: text/plain; charset=UTF-8",
      "Content-Transfer-Encoding: base64",
      "",
      wrapBase64(base64Utf8(textBody)),
    ].join("\r\n");

    const mailResponse = await fetch("https://gmail.googleapis.com/gmail/v1/users/me/messages/send", {
      method: "POST",
      headers: {
        "Authorization": "Bearer " + accessToken,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ raw: base64UrlUtf8(message) }),
      signal: AbortSignal.timeout(20000),
    });
    if (!mailResponse.ok) {
      console.error("Gmail API rejected PingBox support notification", { status: mailResponse.status });
      await admin.from("support_reports").update({ email_sending_at: null })
        .eq("id", report.id).eq("user_id", authData.user.id).is("email_sent_at", null);
      claimedReportId = "";
      return json({ error: "The report was saved, but Gmail could not send the notification. Check the Gmail API and OAuth authorization." }, 502);
    }

    const sentAt = new Date().toISOString();
    const { error: markError } = await admin.from("support_reports")
      .update({ email_sent_at: sentAt, email_sending_at: null })
      .eq("id", report.id).eq("user_id", authData.user.id).is("email_sent_at", null);
    claimedReportId = "";
    if (markError) {
      console.error("Gmail sent but the report delivery marker could not be saved", markError);
      return json({ email_sent: true, delivery_marker_saved: false });
    }
    return json({ email_sent: true, delivery_marker_saved: true });
  } catch (error) {
    if (admin && claimedReportId && claimedUserId) {
      await admin.from("support_reports").update({ email_sending_at: null })
        .eq("id", claimedReportId).eq("user_id", claimedUserId).is("email_sent_at", null);
    }
    console.error("pingbox-support-report-email failed", error);
    return json({ error: "Unable to deliver the support email notification." }, 500);
  }
});