package app.stremioorigin.phone;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.util.Arrays;

/* Auto-Sync v2: the commentary's time shift found by listening. Both players feed three loudness envelopes (total, low band,
   high band; one value per HOP_MS) into a Tap. The shift is Ac - Am + lag * HOP_MS; the lag comes from normalised
   cross-correlation averaged over up to 10 windows of 8 s and all three features, accepted only when the peak clearly stands
   out of the noise floor, beats the second peak and both halves of the windows agree. Tries at 40 s, 70 s, 100 s of sound. */
@OptIn(markerClass = UnstableApi.class)
final class AutoSync {
    static final int HOP_MS = 20, HIST = 8500, SNAPMAX = 6000, W = 400, NF = 3;
    /* a peak this clear is accepted at once, without a second try that agrees (see "[autosync] best" in the log to tune) */
    static final double FAST_BS = 0.30, FAST_Z = 8.0, FAST_R = 2.0;
    static volatile boolean lastStrong;
    static volatile boolean quiet;   /* a look started by a stop of the channel: it shows no state and fails silently */
    static volatile double rangeLo = Double.NaN, rangeHi = Double.NaN;   /* the shifts looked for (ms); NaN: all */
    static final int STALL_MIN_MS = 400, STALL_GUESS_MAX_MS = 15000;
    static final Tap chan = new Tap(), comm = new Tap();
    static volatile int state, serial, resultMs;   /* state: 0 idle, 1 syncing, 2 synced, 3 failed */
    static volatile String reason = "";
    private static volatile int gen;

    static String stateLine() { return state + "\t" + resultMs + "\t" + serial + "\t" + (reason.isEmpty() ? "-" : reason); }

    static final class Snap { float[][] env; int len; long end, epoch; double anchor, spread; }

    private static float lg(double e) { return (float) Math.log(Math.sqrt(e) / 32768.0 + 1e-4); }

    static final class Tap {
        private final float[][] env = new float[NF][HIST];
        private long idx, epoch; private int rate, ch, frameLen = 960, accN, na;
        private double accT, accL, accH, lp, prev, lpA = 0.02;
        private double lp2, x1, x2, y1, y2, b0, a1, a2; private final double[] floor = new double[15]; private long nf, lastFeed; volatile int stalls;
        private final double[] anch = new double[200];
        private static int sm(byte[] b, int p, int k) { return (short) ((b[p + 2 * k + 1] << 8) | (b[p + 2 * k] & 0xff)); }
        synchronized void reset() { idx = 0; accN = 0; accT = accL = accH = 0; lp = prev = 0; na = 0; epoch++; lp2 = x1 = x2 = y1 = y2 = 0; nf = 0; lastFeed = 0; stalls = 0; }
        synchronized long epoch() { return epoch; }
        synchronized int len() { return (int) Math.min(idx, SNAPMAX); }
        /* 16-bit PCM, interleaved; n bytes at b[off] */
        synchronized void feed(byte[] b, int off, int n, int r, int c) {
            if (r != rate || c != ch) { rate = r; ch = c; frameLen = Math.max(1, r * HOP_MS / 1000); lpA = 1 - Math.exp(-2 * Math.PI * 100.0 / r); double w0 = 2 * Math.PI * Math.min(3800.0, r * 0.4) / r, al = Math.sin(w0) / 8, a0 = 1 + al; b0 = al / a0; a1 = -2 * Math.cos(w0) / a0; a2 = (1 - al) / a0; reset(); }
            long now = android.os.SystemClock.elapsedRealtime(); if (lastFeed != 0 && now - lastFeed > 700) stalls++; lastFeed = now;
            int step = c * 2, end = off + n - n % step;
            for (int p = off; p < end; p += step) {
                double m;
                if (c >= 6) m = 0.5 * (sm(b, p, 0) + sm(b, p, 1)) + 0.5 * sm(b, p, 2) + 0.2 * (sm(b, p, 4) + sm(b, p, 5));   /* 5.1 / 7.1: L R C and the rears, LFE left out */
                else { int s = 0; for (int k = 0; k < c; k++) s += sm(b, p, k); m = (double) s / c; }
                
                lp += lpA * (m - lp); lp2 += lpA * (lp - lp2); double bp = b0 * (m - x2) - a1 * y1 - a2 * y2; x2 = x1; x1 = m; y2 = y1; y1 = bp;
                accT += m * m; accL += lp2 * lp2; accH += bp * bp;
                if (++accN >= frameLen) {
                    int i = (int) (idx % HIST); floor[(int) (nf++ % floor.length)] = accT / accN; double mn = floor[0]; for (int q = 1; q < Math.min(nf, floor.length); q++) mn = Math.min(mn, floor[q]); env[0][i] = lg(mn); env[1][i] = lg(accL / accN); env[2][i] = lg(accH / accN);
                    idx++; accT = accL = accH = 0; accN = 0; }
            }
            anch[na++ % anch.length] = android.os.SystemClock.elapsedRealtime() - (double) idx * HOP_MS;
        }
        synchronized Snap snap() {
            int n = Math.min(na, anch.length); if (idx == 0 || n < 20) return null;
            int len = (int) Math.min(idx, SNAPMAX); Snap s = new Snap(); s.len = len; s.env = new float[NF][len];
            for (int f = 0; f < NF; f++) for (int i = 0; i < len; i++) s.env[f][i] = env[f][(int) ((idx - len + i) % HIST)];
            s.end = idx; s.epoch = epoch;
            double[] a = Arrays.copyOf(anch, n); Arrays.sort(a); s.anchor = a[n / 2];
            double[] d = new double[n]; for (int i = 0; i < n; i++) d[i] = Math.abs(a[i] - s.anchor); Arrays.sort(d); s.spread = d[n / 2] * 1.4826;
            return s;
        }
    }

    /* the channel's sound passes through unchanged; only its envelopes are read (16-bit PCM: a passed-through stream never gets here) */
    static final class TapProcessor extends BaseAudioProcessor {
        private final Tap tap; private int rate = 48000, ch = 2; private byte[] buf = new byte[0];
        TapProcessor(Tap t) { tap = t; }
        @Override protected AudioProcessor.AudioFormat onConfigure(AudioProcessor.AudioFormat f) throws UnhandledAudioFormatException {
            if (f.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET;
            rate = f.sampleRate; ch = f.channelCount; return f; }
        @Override public void queueInput(ByteBuffer in) {
            int n = in.remaining(); if (n == 0) return; if (buf.length < n) buf = new byte[n];
            in.get(buf, 0, n); tap.feed(buf, 0, n, rate, ch); replaceOutputBuffer(n).put(buf, 0, n).flip(); }
        @Override protected void onFlush() { tap.reset(); }
        @Override protected void onReset() { tap.reset(); buf = new byte[0]; }
    }

    /* The channel stopped for ms (buffering) while it played: its picture is now ms later than before, the commentary kept going. */
    static void onChannelStall(final long ms) {
        if (ms < STALL_MIN_MS) return;
        chan.reset();   /* what the tap kept before the stop is ms off from what comes after it */
        if (Commentary.state() != 2 || state == 1 || Commentary.shiftNow() <= 0) return;
        MainActivity.log("[autosync] the channel stopped " + ms + " ms: measuring, shift kept");
        startQuiet(Double.NaN, Double.NaN);
    }

    static synchronized void start() {
        if (state == 1) return;
        gen++; final int g = gen; quiet = false; rangeLo = rangeHi = Double.NaN; state = 1; reason = "";
        Thread t = new Thread(() -> run(g), "autosync"); t.setPriority(Thread.MIN_PRIORITY); t.setDaemon(true); t.start();
    }
    static synchronized void cancel() { gen++; if (state == 1) state = 0; }
    /* in the background: no state shown, only a clear result is applied; lo..hi (ms) is the shift looked for, NaN = any */
    static synchronized void startQuiet(double lo, double hi) {
        if (state == 1) return;
        gen++; final int g = gen; quiet = true; rangeLo = lo; rangeHi = hi;
        Thread t = new Thread(() -> run(g), "autosync"); t.setPriority(Thread.MIN_PRIORITY); t.setDaemon(true); t.start();
    }

    private static void fail(int g, String why) { if (g != gen) return; MainActivity.log("[autosync] failed: " + why); if (quiet) return; reason = why; state = 3; }

    private static void run(int g) {
        try {
            final int MIN_LEN = 800, CONFIRM = 250;           /* 16 s of sound in both; a confirming look needs 5 s of new sound after the one it agrees with */
            final long NODATA_MS = 25000, GIVEUP_MS = quiet ? 240000 : 150000;
            java.util.List<double[]> seen = new java.util.ArrayList<>();   /* {end, shift}: looks that passed the tests and wait for a second one */
            long t0 = android.os.SystemClock.elapsedRealtime(), lastLook = 0, ec = -1, em = -1;
            String lastWhy = "";
            while (true) {
                if (g != gen) return;
                long now = android.os.SystemClock.elapsedRealtime(), el = now - t0;
                if (Commentary.state() == 3) { fail(g, "nocomm"); return; }
                if (el > NODATA_MS && chan.len() == 0) { fail(g, "nochan"); return; }
                if (el > NODATA_MS && comm.len() == 0) { fail(g, "nocomm"); return; }
                if (el > GIVEUP_MS) { fail(g, lastWhy.equals("nonet") ? "nonet" : lastWhy.equals("unstable") ? "unstable" : lastWhy.isEmpty() ? "timeout" : "weak"); return; }
                if (chan.len() >= MIN_LEN && comm.len() >= MIN_LEN && now - lastLook >= (el < 90000 ? 2000 : 5000)) {
                    lastLook = now;
                    Snap c = chan.snap(), m = comm.snap();
                    if (c != null && m != null) {
                        if (c.epoch != ec || m.epoch != em) { ec = c.epoch; em = m.epoch; seen.clear(); }   /* (the sound started over: what was seen belongs to the old one) */
                        String[] why = { "weak" }; double d;
                        if (c.spread > 200 || m.spread > 200) { why[0] = "unstable"; d = Double.NaN; } else d = measure(c, m, g, why);
                        lastWhy = why[0];
                        if (g != gen) return;
                        if (c.epoch != chan.epoch() || m.epoch != comm.epoch()) { seen.clear(); d = Double.NaN; }   /* (started over during the look: its answer is void) */
                        if (!Double.isNaN(d)) {
                            boolean ok = lastStrong;
                            for (double[] x : seen) if (c.end - x[0] >= CONFIRM && Math.abs(x[1] - d) <= 400) ok = true;
                            if (ok) {
                                if (d < 0 && d > -200) d = 0;
                                if (d < 0) { MainActivity.log("[autosync] commentary is " + (int) -d + " ms behind the picture"); fail(g, "behind"); return; }
                                if (d > DelayLine.MAX_MS) { fail(g, "toolong"); return; }
                                if (quiet && Math.abs(d - Commentary.shiftNow()) < 150) { MainActivity.log("[autosync] after the stop: shift " + Commentary.shiftNow() + " ms confirmed"); return; }
                                resultMs = (int) Math.round(d); Commentary.setDelay(resultMs); serial++; reason = ""; state = 2;
                                MainActivity.log("[autosync] shift " + resultMs + " ms applied after " + (now - t0) / 1000 + " s"); return;
                            }
                            seen.add(new double[] { c.end, d }); if (seen.size() > 60) seen.remove(0);
                            MainActivity.log("[autosync] " + (int) d + " ms looks right, waiting for it to repeat");
                        }
                    }
                }
                Thread.sleep(250);
            }
        } catch (Throwable e) { MainActivity.log("[autosync] error " + e); fail(g, "weak"); }
    }

    /* the shift in ms, or NaN (why[0] says why) */
    private static double measure(Snap c, Snap m, int g, String[] why) {
        lastStrong = false; float[][] cc = new float[NF][], mm = new float[NF][];
        for (int f = 0; f < NF; f++) { cc[f] = hp(c.env[f], f == 0 ? 150 : 25); mm[f] = hp(m.env[f], f == 0 ? 150 : 25); }
        int cl = cc[0].length, ml = mm[0].length;
        final int W = cl >= 2000 ? AutoSync.W : 250;   /* (short sound: shorter windows, so that three of them fit; shadows the constant) */
        long cBase = c.end - cl, mBase = m.end - ml;
        double off = c.anchor - m.anchor;   /* Ac - Am */
        double lo = Double.isNaN(rangeLo) ? -30000.0 : Math.max(-30000.0, rangeLo), hi = Double.isNaN(rangeHi) ? (double) DelayLine.MAX_MS : Math.min((double) DelayLine.MAX_MS, rangeHi);
        int kMin = (int) Math.ceil((lo - off) / HOP_MS), kMax = (int) Math.floor((hi - off) / HOP_MS), nk = kMax - kMin + 1;
        int nW = Math.min(10, (cl - 50) / W);
        if (nk <= 0 || nW < 3) { why[0] = "weak"; return Double.NaN; }
        double[][] p1 = new double[NF][ml + 1], p2 = new double[NF][ml + 1];
        for (int f = 0; f < NF; f++) for (int i = 0; i < ml; i++) { double v = mm[f][i]; p1[f][i + 1] = p1[f][i] + v; p2[f][i + 1] = p2[f][i] + v * v; }
        double[][] sum = new double[2][nk]; int[][] cnt = new int[2][nk]; float[] a = new float[W];
        for (int w = 0; w < nW; w++) {
            int s = cl - (w + 1) * W, par = w & 1; if (s < 0) break;
            for (int f = 0; f < NF; f++) {
                double mean = 0, sa = 0; for (int i = 0; i < W; i++) mean += cc[f][s + i]; mean /= W;
                for (int i = 0; i < W; i++) { a[i] = (float) (cc[f][s + i] - mean); sa += a[i] * a[i]; }
                if (sa < 0.3) continue; sa = Math.sqrt(sa);
                float[] mf = mm[f];
                for (int ki = 0; ki < nk; ki++) {
                    if ((ki & 255) == 0 && g != gen) { why[0] = "cancelled"; return Double.NaN; }
                    long jl = cBase + s - (kMin + ki) - mBase; if (jl < 0 || jl > ml - W) continue; int j = (int) jl;
                    double sb = p1[f][j + W] - p1[f][j], var = p2[f][j + W] - p2[f][j] - sb * sb / W; if (var < 1e-6) continue;
                    double sab = 0; for (int i = 0; i < W; i++) sab += a[i] * mf[j + i];
                    sum[par][ki] += sab / (sa * Math.sqrt(var)); cnt[par][ki]++;
                }
            }
        }
        int maxCnt = 0; for (int ki = 0; ki < nk; ki++) maxCnt = Math.max(maxCnt, cnt[0][ki] + cnt[1][ki]);
        if (maxCnt == 0) { why[0] = "weak"; return Double.NaN; }
        double[] score = new double[nk]; double mean = 0, sq = 0; int nv = 0, best = -1;
        for (int ki = 0; ki < nk; ki++) {
            int n = cnt[0][ki] + cnt[1][ki];
            if (n >= maxCnt / 2 && n > 0) { score[ki] = (sum[0][ki] + sum[1][ki]) / n * Math.sqrt((double) n / maxCnt); mean += score[ki]; sq += score[ki] * score[ki]; nv++; if (best < 0 || score[ki] > score[best]) best = ki; }
            else score[ki] = -9;
        }
        if (nv < 50 || best < 0) { why[0] = "weak"; return Double.NaN; }
        mean /= nv; double std = Math.sqrt(Math.max(1e-9, sq / nv - mean * mean));
        double second = 0; for (int ki = 0; ki < nk; ki++) if (Math.abs(ki - best) > 25 && score[ki] > second) second = score[ki];
        double bs = score[best], z = (bs - mean) / std;
        double hA = 0, hB = 0;
        for (int ki = Math.max(0, best - 2); ki <= Math.min(nk - 1, best + 2); ki++) {
            if (cnt[0][ki] > 0) hA = Math.max(hA, sum[0][ki] / cnt[0][ki]);
            if (cnt[1][ki] > 0) hB = Math.max(hB, sum[1][ki] / cnt[1][ki]);
        }
        MainActivity.log(String.format(java.util.Locale.ROOT, "[autosync] best %.3f (%.0f ms) second %.3f z %.1f halves %.3f/%.3f windows %d", bs, off + (kMin + best) * (double) HOP_MS, second, z, hA, hB, nW));
        if (bs < 0.08 || z < 4.5 || bs < 1.3 * second) { why[0] = String.format(java.util.Locale.ROOT, "W b%.2f z%.1f r%.1f L%.0f h%.2f/%.2f s%d/%d", bs, z, second > 0 ? Math.min(99, bs / second) : 99, (off + (kMin + best) * (double) HOP_MS) / 1000, hA, hB, Math.min(9, chan.stalls), Math.min(99, comm.stalls)); return Double.NaN; }
        if (hA < 0.4 * bs || hB < 0.4 * bs) { why[0] = "inconsistent"; return Double.NaN; }
        double frac = 0;
        if (best > 0 && best < nk - 1 && score[best - 1] > -9 && score[best + 1] > -9) { double y0 = score[best - 1], y1 = score[best], y2 = score[best + 1], den = y0 - 2 * y1 + y2; if (den < -1e-9) frac = Math.max(-0.5, Math.min(0.5, 0.5 * (y0 - y2) / den)); }
        lastStrong = bs >= FAST_BS && z >= FAST_Z && bs >= FAST_R * second && hA >= 0.6 * bs && hB >= 0.6 * bs;
        return off + (kMin + best + frac) * HOP_MS;
    }

    /* the envelope minus its own 1 s moving average: events (a whistle, a roar) stand out, the level does not matter */
    private static float[] hp(float[] x, int k) {
        int n = x.length; double[] ps = new double[n + 1]; for (int i = 0; i < n; i++) ps[i + 1] = ps[i] + x[i];
        float[] y = new float[n];
        for (int i = 0; i < n; i++) { int lo = Math.max(0, i - k), hi = Math.min(n - 1, i + k); y[i] = (float) (x[i] - (ps[hi + 1] - ps[lo]) / (hi - lo + 1)); }
        return y;
    }
}
