package app.stremioorigin.phone;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;

public class LicenseActivity extends Activity {
    static final int ACC1 = 0xFF3A1FB8, ACC2 = 0xFF8236C0, RING = 0xFFB39DFF;
    static final int DIM = 0xB3FFFFFF, ERR = 0xFFFF8A8A;
    static final String HOST = "https://f1.gggm1436.workers.dev";

    float dp = 1f;
    EditText box;
    Button btn;
    TextView msg, pill, chk;
    ImageView qr;
    ArrayList<View> forms = new ArrayList<>();
    Handler ui = new Handler(Looper.getMainLooper());
    boolean alive = true, formsShown = true, qrReady, pairing, consumed;
    String sid = "";
    View splashView;

    int px(float v) { return Math.round(v * dp); }

    GradientDrawable rect(int fill, float radius, float stroke, int sc) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(px(radius));
        if (stroke > 0) g.setStroke(Math.max(1, px(stroke)), sc);
        return g;
    }

    GradientDrawable grad(int a, int b, float radius, float stroke, int sc) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{a, b});
        g.setCornerRadius(px(radius));
        if (stroke > 0) g.setStroke(Math.max(1, px(stroke)), sc);
        return g;
    }

    TextView text(String s, float sp, int color, boolean bold, int gravity) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(gravity);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return t;
    }

    <T extends View> T f(T v) { forms.add(v); return v; }

    @Override
    protected void onCreate(Bundle b) {
        try { requestWindowFeature(Window.FEATURE_NO_TITLE); } catch (Exception e) { }
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        boolean wide = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                && getResources().getDisplayMetrics().widthPixels >= px(680);

        FrameLayout root = new FrameLayout(this);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF000000, 0xFF020106, 0xFF0F0640, 0xFF2E1778}));

        View glow = new View(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        gd.setGradientRadius(Math.max(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels) * 0.55f);
        gd.setGradientCenter(0.55f, 0.1f);
        gd.setColors(new int[]{0x2E9B7CF0, 0x00000000});
        glow.setBackground(gd);
        root.addView(glow, new FrameLayout.LayoutParams(-1, -1));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        outer.setGravity(Gravity.CENTER);
        outer.setPadding(px(20), px(32), px(20), px(32));
        scroll.addView(outer, new FrameLayout.LayoutParams(-1, -2));

        /* Main activation card */
        LinearLayout card = f(new LinearLayout(this));
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(px(24), px(28), px(24), px(28));
        card.setBackground(rect(0x66000000, 26, 1.2f, 0x2EFFFFFF));

        ImageView logo = new ImageView(this);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        try {
            int rid = getResources().getIdentifier("splash_mark", "drawable", getPackageName());
            if (rid != 0) logo.setImageResource(rid);
            else logo.setImageDrawable(getPackageManager().getApplicationIcon(getApplicationInfo()));
        } catch (Exception e) { }
        LinearLayout.LayoutParams lpLogo = new LinearLayout.LayoutParams(px(96), px(96));
        lpLogo.bottomMargin = px(14);
        card.addView(logo, lpLogo);

        TextView title = text("تفعيل الاشتراك", 24, Color.WHITE, true, Gravity.CENTER);
        LinearLayout.LayoutParams lpT = new LinearLayout.LayoutParams(-1, -2);
        lpT.bottomMargin = px(8);
        card.addView(title, lpT);

        TextView sub = text("أدخل رمز التفعيل المكون من 20 حرفاً للمتابعة", 14, 0xAAFFFFFF, false, Gravity.CENTER);
        LinearLayout.LayoutParams lpS = new LinearLayout.LayoutParams(-1, -2);
        lpS.bottomMargin = px(22);
        card.addView(sub, lpS);

        box = new EditText(this);
        box.setHint("XXXXX-XXXXX-XXXXX-XXXXX");
        box.setHintTextColor(0x66FFFFFF);
        box.setTextColor(Color.WHITE);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        box.setGravity(Gravity.CENTER);
        box.setSingleLine(true);
        box.setLetterSpacing(0.03f);
        box.setPadding(px(12), px(12), px(12), px(12));
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_DONE);
        StateListDrawable bs = new StateListDrawable();
        bs.addState(new int[]{android.R.attr.state_focused}, rect(0x59000000, 14, 2.2f, RING));
        bs.addState(new int[]{}, rect(0x59000000, 14, 1.2f, 0x2EFFFFFF));
        box.setBackground(bs);
        box.setOnEditorActionListener((v, id, e) -> { go(box.getText().toString()); return true; });
        LinearLayout.LayoutParams lpBox = new LinearLayout.LayoutParams(-1, px(52));
        lpBox.bottomMargin = px(14);
        card.addView(box, lpBox);

        btn = new Button(this);
        btn.setAllCaps(false);
        btn.setText("تفعيل");
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btn.setTextColor(Color.WHITE);
        btn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        btn.setStateListAnimator(null);
        StateListDrawable ps = new StateListDrawable();
        ps.addState(new int[]{-android.R.attr.state_enabled}, grad(0x663A1FB8, 0x668236C0, 14, 0, 0));
        ps.addState(new int[]{android.R.attr.state_focused}, grad(0xFF4A2ACC, 0xFFA042D8, 14, 2, Color.WHITE));
        ps.addState(new int[]{android.R.attr.state_pressed}, grad(0xFF2C1698, 0xFF702AA0, 14, 0, 0));
        ps.addState(new int[]{}, grad(ACC1, ACC2, 14, 0, 0));
        btn.setBackground(ps);
        btn.setOnClickListener(v -> go(box.getText().toString()));
        LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(-1, px(50));
        lpBtn.bottomMargin = px(12);
        card.addView(btn, lpBtn);

        msg = text("", 14, DIM, false, Gravity.CENTER);
        card.addView(msg, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams lpCard = new LinearLayout.LayoutParams(
                wide ? px(380) : -1, -2);
        if (!wide) {
            lpCard.bottomMargin = px(20);
        } else {
            lpCard.leftMargin = px(24);
        }

        /* Optional Wi-Fi QR pairing panel (useful on tablets & second phones) */
        LinearLayout qrBox = f(new LinearLayout(this));
        qrBox.setOrientation(LinearLayout.VERTICAL);
        qrBox.setGravity(Gravity.CENTER_HORIZONTAL);
        qrBox.setPadding(px(18), px(18), px(18), px(18));
        qrBox.setBackground(rect(0x40000000, 22, 1.2f, 0x2EFFFFFF));

        qr = new ImageView(this);
        qr.setBackground(rect(Color.WHITE, 14, 0, 0));
        qr.setPadding(px(10), px(10), px(10), px(10));
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qr.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams lpQr = new LinearLayout.LayoutParams(px(156), px(156));
        lpQr.bottomMargin = px(10);
        qrBox.addView(qr, lpQr);

        TextView qrHint = text("امسح الباركود واكتب الكود من جهاز آخر على نفس الشبكة", 12, DIM, false, Gravity.CENTER);
        LinearLayout.LayoutParams lpQh = new LinearLayout.LayoutParams(-1, -2);
        lpQh.bottomMargin = px(10);
        qrBox.addView(qrHint, lpQh);

        pill = text("رمز التفعيل: ----", 15, Color.WHITE, true, Gravity.CENTER);
        pill.setPadding(px(16), px(8), px(16), px(8));
        pill.setBackground(rect(0xFF040208, 22, 1.5f, 0xFF9B7BF2));
        qrBox.addView(pill, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout.LayoutParams lpQrPanel = new LinearLayout.LayoutParams(
                wide ? px(220) : -1, -2);

        if (wide) {
            outer.addView(qrBox, lpQrPanel);
            outer.addView(card, lpCard);
        } else {
            outer.addView(card, lpCard);
            outer.addView(qrBox, lpQrPanel);
        }

        chk = new TextView(this);
        chk.setText("جارٍ التحقق...");
        chk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        chk.setTextColor(DIM);
        chk.setGravity(Gravity.CENTER);
        chk.setVisibility(View.GONE);
        root.addView(chk, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        setContentView(root);

        String s = LicenseManager.saved(this);
        if (s != null) {
            showForms(false);
            View v = new View(this);
            v.setBackgroundColor(0xFF000000);
            root.addView(v, new FrameLayout.LayoutParams(-1, -1));
            splashView = v;
            go(s);
        } else {
            box.requestFocus();
            startPairing();
        }
    }

    @Override
    protected void onDestroy() {
        alive = false;
        try { if (srv != null) srv.close(); } catch (Exception e) { }
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    void showForms(boolean on) {
        formsShown = on;
        if (on && splashView != null) splashView.setVisibility(View.GONE);
        for (View v : forms) v.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
        if (on && !qrReady) qr.setVisibility(View.INVISIBLE);
        chk.setVisibility(on ? View.GONE : View.VISIBLE);
    }

    void show(String s, int color) {
        msg.setText(s);
        msg.setTextColor(color);
    }

    String norm(String s) {
        StringBuilder b = new StringBuilder();
        for (char ch : s.toUpperCase().toCharArray())
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) b.append(ch);
        if (b.length() == 20)
            return b.substring(0, 5) + "-" + b.substring(5, 10) + "-" + b.substring(10, 15) + "-" + b.substring(15);
        if (b.length() == 12)
            return b.substring(0, 4) + "-" + b.substring(4, 8) + "-" + b.substring(8);
        return null;
    }

    void go(String raw) {
        String c = norm(raw);
        if (c == null) {
            show("أدخل الكود كاملاً (20 حرفاً)", ERR);
            return;
        }
        btn.setEnabled(false);
        show("جارٍ التحقق...", DIM);
        LicenseManager.check(this, c, (ok, err) -> runOnUiThread(() -> {
            if (ok) {
                alive = false;
                next();
            } else {
                btn.setEnabled(true);
                showForms(true);
                show(arabic(err), ERR);
                box.requestFocus();
                if (!pairing) startPairing();
                else if (consumed) { consumed = false; newSession(); }
            }
        }));
    }

    String arabic(String e) {
        if ("invalid".equals(e)) return "الكود غير صحيح";
        if ("other_device".equals(e)) return "هذا الكود مستخدم على جهاز آخر";
        if ("expired".equals(e)) return "انتهى الاشتراك";
        return "تعذّر الاتصال بالخادم، تحقق من الإنترنت";
    }

    void next() {
        Intent n = getIntent().getParcelableExtra("next");
        if (n == null) n = new Intent();
        n.setClass(this, MainActivity.class);
        n.putExtra("lic_ok", true);
        startActivity(n);
        finish();
    }

    java.net.ServerSocket srv;

    String lanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            String best = null;
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> ad = ni.getInetAddresses();
                while (ad.hasMoreElements()) {
                    java.net.InetAddress a = ad.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        String nm = ni.getName();
                        if (best == null || nm.startsWith("wlan") || nm.startsWith("eth")) best = a.getHostAddress();
                    }
                }
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    void startPairing() {
        if (pairing) return;
        pairing = true;
        newSession();
    }

    void newSession() {
        if (!alive || srv != null) return;
        String ip = lanIp();
        if (ip == null) {
            return;
        }
        try {
            srv = new java.net.ServerSocket(0);
        } catch (Exception e) {
            srv = null;
            return;
        }
        byte[] r = new byte[6];
        new java.security.SecureRandom().nextBytes(r);
        StringBuilder tk = new StringBuilder();
        for (byte x : r) tk.append(String.format("%02x", x));
        sid = tk.toString();
        pill.setText("رمز التفعيل: " + sid.substring(0, 4).toUpperCase());
        drawQr("http://" + ip + ":" + srv.getLocalPort() + "/t/" + sid);
        final java.net.ServerSocket ss = srv;
        new Thread(() -> serve(ss)).start();
    }

    void serve(java.net.ServerSocket ss) {
        while (alive) {
            try {
                final java.net.Socket c = ss.accept();
                new Thread(() -> handle(c)).start();
            } catch (Exception e) {
                return;
            }
        }
    }

    void handle(java.net.Socket c) {
        try {
            c.setSoTimeout(5000);
            java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(c.getInputStream(), "UTF-8"));
            String line = in.readLine();
            String l;
            while ((l = in.readLine()) != null && l.length() > 0) { }
            String body = "", type = "text/html; charset=utf-8";
            int st = 404;
            String[] p = line == null ? new String[0] : line.split(" ");
            if (p.length >= 2 && p[0].equals("GET")) {
                String path = p[1], base = "/t/" + sid, set = base + "/set?code=";
                if (path.equals(base)) {
                    st = 200;
                    body = page();
                } else if (path.startsWith(set)) {
                    final String code = java.net.URLDecoder.decode(path.substring(set.length()), "UTF-8");
                    st = 200;
                    body = "ok";
                    type = "text/plain";
                    ui.post(() -> {
                        if (alive) { consumed = true; box.setText(code); go(code); }
                    });
                }
            }
            byte[] b = body.getBytes("UTF-8");
            java.io.OutputStream o = c.getOutputStream();
            o.write(("HTTP/1.1 " + st + (st == 200 ? " OK" : " Not Found") + "\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            o.write(b);
            o.flush();
        } catch (Exception e) {
        } finally {
            try { c.close(); } catch (Exception e) { }
        }
    }

    String page() {
        return "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\">"
            + "<body style=\"font:20px sans-serif;padding:20px;direction:rtl;background:#0c0620;color:#fff\">"
            + "<h3>تفعيل الاشتراك</h3>"
            + "<input id=c placeholder=\"XXXXX-XXXXX-XXXXX-XXXXX\" autocapitalize=characters style=\"width:100%;padding:14px;font-size:22px;direction:ltr;box-sizing:border-box\"><br><br>"
            + "<button onclick=\"G()\" style=\"width:100%;padding:14px;font-size:20px;background:#5a2fe0;color:#fff;border:0;border-radius:12px\">إرسال</button><p id=o></p>"
            + "<script>async function G(){var v=document.getElementById('c').value.trim();"
            + "var r=await fetch('/t/" + sid + "/set?code='+encodeURIComponent(v));"
            + "document.getElementById('o').textContent=r.ok?'تم الإرسال، تابع على الهاتف':'فشل، أعد مسح الباركود'}</script>";
    }

    void drawQr(String s) {
        try {
            java.util.HashMap<com.google.zxing.EncodeHintType, Object> h = new java.util.HashMap<>();
            h.put(com.google.zxing.EncodeHintType.MARGIN, 0);
            com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter()
                    .encode(s, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, h);
            int n = m.getWidth(), k = Math.max(1, 480 / n), w = n * k;
            int[] pix = new int[w * w];
            for (int y = 0; y < w; y++)
                for (int x = 0; x < w; x++)
                    pix[y * w + x] = m.get(x / k, y / k) ? 0xFF111111 : Color.WHITE;
            qr.setImageBitmap(Bitmap.createBitmap(pix, w, w, Bitmap.Config.ARGB_8888));
            qrReady = true;
            qr.setVisibility(formsShown ? View.VISIBLE : View.INVISIBLE);
        } catch (Exception e) { }
    }
}
