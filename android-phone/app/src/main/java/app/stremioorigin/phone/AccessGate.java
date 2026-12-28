package app.stremioorigin.phone;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.JSONObject;

/* Access gate client. Every decision is made by the Worker; the app keeps only the user's code (in SecureLicenseStore) and a short-lived token.
   All methods block on the network: call them from a background thread. */
final class AccessGate {
    static final String BASE = "https://access-gate.gggm1436.workers.dev";
    private static String token = "";
    private static long tokenExp = 0;                      /* seconds, the server's clock; only used to decide when to renew */
    static volatile long expiresAt = 0, serverNow = 0;     /* ms, the server's clock, from the last login */
    static volatile int lastStatus = 0;                    /* HTTP status of the last call; -1 = no answer */
    private static Context app;

    static void attach(Context c) { if (app == null && c != null) app = c.getApplicationContext(); }
    private static SharedPreferences sp(Context c) { return c.getSharedPreferences("gate", Context.MODE_PRIVATE); }
    private static String savedCode(Context c) { String s = SecureLicenseStore.prefs(c).getString("code", ""); return s == null ? "" : s; }

    /* ANDROID_ID survives a reinstall, so a reinstall does not lock the code out; a random id is the fallback for boxes without a usable one */
    static synchronized String deviceId(Context c) {
        String a = LicenseManager.deviceId(c);
        if (a != null && a.matches("[A-Za-z0-9-]{16,64}") && !"9774d56d682e549c".equals(a)) return a;
        String d = sp(c).getString("dev", null);
        if (d == null) { d = UUID.randomUUID().toString(); sp(c).edit().putString("dev", d).apply(); }
        return d;
    }

    static boolean hasCode(Context c) { return !savedCode(c).isEmpty(); }

    /* true = the Worker accepted the code and a token is held; false = see lastStatus (401 = refused, anything else = no answer) */
    static synchronized boolean login(Context c, String code) {
        attach(c); lastStatus = -1;
        try {
            JSONObject body = new JSONObject().put("code", code).put("deviceId", deviceId(c));
            String r = call("POST", "/auth", null, body.toString());
            if (r == null) {
                if (lastStatus == 401 && code.equals(savedCode(c))) {
                    SecureLicenseStore.prefs(c).edit().remove("code").apply();
                    sp(c).edit().remove("cache").apply();
                    token = "";
                }
                return false;
            }
            JSONObject j = new JSONObject(r);
            token = j.getString("token"); tokenExp = j.getLong("exp");
            expiresAt = j.getLong("expiresAt"); serverNow = j.optLong("now", 0);
            return true;
        } catch (Exception e) { return false; }
    }

    /* what the app is served; null = no access (no code, refused, expired, or no network) */
    static synchronized String content(Context c) {
        attach(c);
        for (int i = 0; i < 2; i++) {
            if (i == 1 || token.isEmpty() || System.currentTimeMillis() / 1000 > tokenExp - 60) {
                String code = savedCode(c);
                if (code.isEmpty() || !login(c, code)) break;
            }
            String r = call("GET", "/content", token, null);
            if (r != null) { if (LicenseManager.isOwner(c)) sp(c).edit().putString("cache", r).apply(); return r; }
        }
        return LicenseManager.isOwner(c) ? sp(c).getString("cache", null) : null;
    }

    /* POST /sync with the token, one retry after a fresh login; null = no answer (lastStatus 401 = refused) */
    static synchronized String sync(String body) {
        Context c = app;
        if (c == null) { lastStatus = -1; return null; }
        for (int i = 0; i < 2; i++) {
            if (i == 1 || token.isEmpty() || System.currentTimeMillis() / 1000 > tokenExp - 60) {
                String code = savedCode(c);
                if (code.isEmpty()) { lastStatus = 401; return null; }
                if (!login(c, code)) return null;
            }
            String r = call("POST", "/sync", token, body);
            if (r != null || lastStatus != 401) return r;
        }
        return null;
    }

    private static String call(String method, String path, String bearer, String body) {
        HttpURLConnection h = null;
        lastStatus = -1;
        try {
            h = (HttpURLConnection) new URL(BASE + path).openConnection();
            h.setRequestMethod(method); h.setConnectTimeout(8000); h.setReadTimeout(20000);
            if (bearer != null) h.setRequestProperty("Authorization", "Bearer " + bearer);
            if (body != null) {
                h.setDoOutput(true); h.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = h.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            }
            int st = h.getResponseCode(); lastStatus = st;
            if (st != 200) return null;
            try (InputStream in = h.getInputStream(); ByteArrayOutputStream b = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                return b.toString("UTF-8");
            }
        } catch (Exception e) { return null; }
        finally { if (h != null) h.disconnect(); }
    }
}
