package app.stremioorigin.phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;
import org.json.JSONObject;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class LicenseManager {
  static final String VERIFY = "https://f1.gggm1436.workers.dev/verify";
  public interface Callback { void done(boolean ok, String error); }

  public static String deviceId(Context c) {
    return Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ANDROID_ID);
  }

  static Context appCtx;
  static String iptvExp = "";
  static synchronized void writeInfo() {
    try {
      Context c = appCtx; if (c == null) return;
      long exp = SecureLicenseStore.prefs(c).getLong("exp", 0);
      java.io.File d = new java.io.File(c.getFilesDir(), "data"); d.mkdirs();
      try (java.io.FileOutputStream o = new java.io.FileOutputStream(new java.io.File(d, "license.txt"))) {
        o.write((exp + "\n" + iptvExp + "\n").getBytes("UTF-8"));
      }
    } catch (Exception e) { }
  }
  public static void setIptv(String e) { iptvExp = e == null ? "" : e; writeInfo(); }

  static final String OWNER = "cd9d2302cbe124ad";
  static boolean isOwner(Context c) { return !OWNER.isEmpty() && OWNER.equals(ownerId(c)); }
  static String ownerId(Context c) {
    try {
      byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(String.valueOf(deviceId(c)).getBytes("UTF-8"));
      StringBuilder s = new StringBuilder();
      for (int i = 0; i < 8; i++) s.append(String.format(java.util.Locale.US, "%02x", h[i]));
      return s.toString();
    } catch (Exception e) { return "?"; }
  }

  public static String saved(Context c) {
    AccessGate.attach(c);
    return SecureLicenseStore.prefs(c).getString("code", null);
  }

  /*
   * Replaces the old "trust whatever MainActivity's Intent extra says" gate. This is the one
   * place that decides whether a cached (not-just-verified-this-second) license is good enough to
   * skip LicenseActivity. It is deliberately NOT driven by anything the caller passes in: it reads
   * only from the tamper-evident store below, so an exported-activity / adb / another-app Intent
   * extra can no longer grant access.
   *
   * Audit note on what this does and does not fix: the MAC stops a casual edit of the stored
   * values (root shell, backup/restore, another app with storage access) because recomputing a
   * valid MAC requires the per-install Keystore key. It does NOT stop someone who patches the APK
   * itself and re-signs it -- no on-device check can fully prevent that; TamperCheck (signature
   * pinning) raises that bar separately but can still be removed by a sufficiently motivated
   * attacker who edits the same source. There is no substitute for the server also being the
   * source of truth for anything that actually costs you money (e.g. re-checking server-side on
   * the backend for playback-gated actions), which is outside what a client-only patch can give you.
   */
  public static boolean hasValidLocalSession(Context c) {
    if (OWNER.isEmpty() && android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
      android.widget.Toast.makeText(c, "ID: " + ownerId(c), android.widget.Toast.LENGTH_LONG).show();
    if (isOwner(c)) return true;
    AccessGate.attach(c);
    SharedPreferences p = SecureLicenseStore.prefs(c);
    String code = p.getString("code", null);
    long exp = p.getLong("exp", 0);
    long srvAtOk = p.getLong("last_ok", 0);          /* the SERVER's clock (ms) when the Worker last said yes */
    long lastOkBoot = p.getLong("last_ok_boot", -1);
    String storedMac = p.getString("mac", null);

    if (code == null || exp <= 0 || storedMac == null || srvAtOk <= 0 || lastOkBoot < 0) return false;
    String expected = SecureLicenseStore.mac(c, code, String.valueOf(exp), String.valueOf(srvAtOk), String.valueOf(lastOkBoot));
    if (!SecureLicenseStore.macEquals(expected, storedMac)) return false; // tampered or copied from elsewhere

    /* The server's time now = its time at the last yes + what the monotonic clock counted since. The device date is never read, so
       winding it back gains nothing. After a reboot the monotonic clock starts over: fail closed, the app asks the Worker again. */
    if (p.getInt("boot", -1) != Settings.Global.getInt(c.getContentResolver(), "boot_count", 0)) return false;
    long bootNow = SystemClock.elapsedRealtime();
    if (bootNow < lastOkBoot) return false;
    return srvAtOk + (bootNow - lastOkBoot) < exp;
  }

  /* Asks the access-gate Worker (see AccessGate). Its clock decides when the code runs out and a code bound to another device is
     refused. 401 = refused: no local session is kept. Anything else = no answer: only a session still good on the server's clock gets in. */
  public static void check(Context c, String code, Callback cb) {
    appCtx = c.getApplicationContext();
    AccessGate.attach(appCtx);
    new Thread(() -> {
      boolean ok = false; String err = "network";
      try {
        if (AccessGate.login(appCtx, code)) {
          long exp = AccessGate.expiresAt;
          long srv = AccessGate.serverNow > 0 ? AccessGate.serverNow : System.currentTimeMillis();
          long nowBoot = SystemClock.elapsedRealtime();
          String mac = SecureLicenseStore.mac(appCtx, code, String.valueOf(exp), String.valueOf(srv), String.valueOf(nowBoot));
          SecureLicenseStore.prefs(appCtx).edit()
              .putString("code", code)
              .putLong("exp", exp)
              .putLong("last_ok", srv)
              .putLong("last_ok_boot", nowBoot)
              .putInt("boot", Settings.Global.getInt(appCtx.getContentResolver(), "boot_count", 0))
              .putString("mac", mac)
              .apply();
          ok = true; err = "";
        } else if (AccessGate.lastStatus == 401) {
          err = "denied";
          SecureLicenseStore.prefs(appCtx).edit().remove("exp").remove("mac").apply();
        } else {
          ok = hasValidLocalSession(appCtx);
          err = ok ? "" : "network";
        }
      } catch (Exception e) {
        ok = hasValidLocalSession(appCtx);
        err = ok ? "" : "network";
      }
      writeInfo();
      final boolean fo = ok; final String fe = err;
      new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> cb.done(fo, fe));
    }).start();
  }
}
