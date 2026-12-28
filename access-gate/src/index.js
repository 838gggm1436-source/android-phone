/* access-gate: Cloudflare Worker. Every decision is made here; the app holds only the user's code and a short-lived token.
   Routes: POST /auth (code + deviceId -> token) · GET /content (Bearer token -> content)
           POST /admin/create, POST /admin/revoke (Bearer ADMIN_KEY)
   KV (binding CODES): "c:<sha256 of the code>" -> record · "content:main" -> the JSON the app is served.
   Secrets: TOKEN_SECRET, ADMIN_KEY (wrangler secret put). */

const TOKEN_TTL_MS = 60 * 60 * 1000;                 /* a token lives one hour */
const ALPHA = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";    /* 32 symbols: no I, O, 0, 1 */
const enc = new TextEncoder(), dec = new TextDecoder();

const json = (o, status = 200) => new Response(JSON.stringify(o), { status, headers: { "content-type": "application/json", "cache-control": "no-store" } });
const deny = () => json({ error: "denied" }, 401);   /* one answer for every refusal: it says nothing about why */

const b64u = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const unb64u = (s) => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));

async function sha256Hex(s) {
  const d = await crypto.subtle.digest("SHA-256", enc.encode(s));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
async function safeEq(a, b) {   /* compares two secrets without leaking where they differ */
  const [x, y] = await Promise.all([sha256Hex(a), sha256Hex(b)]);
  let d = 0; for (let i = 0; i < x.length; i++) d |= x.charCodeAt(i) ^ y.charCodeAt(i);
  return d === 0;
}
const hmacKey = (secret, use) => crypto.subtle.importKey("raw", enc.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, [use]);

async function signToken(env, payload) {
  const body = b64u(enc.encode(JSON.stringify(payload)));
  const sig = await crypto.subtle.sign("HMAC", await hmacKey(env.TOKEN_SECRET, "sign"), enc.encode(body));
  return body + "." + b64u(sig);
}
async function readToken(env, token) {   /* the payload if the signature is good and it has not expired, else null */
  const parts = String(token || "").split(".");
  if (parts.length !== 2) return null;
  try {
    const ok = await crypto.subtle.verify("HMAC", await hmacKey(env.TOKEN_SECRET, "verify"), unb64u(parts[1]), enc.encode(parts[0]));
    if (!ok) return null;
    const p = JSON.parse(dec.decode(unb64u(parts[0])));
    return p.exp > Date.now() / 1000 ? p : null;
  } catch { return null; }
}

const normCode = (c) => String(c || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
function newCode() {   /* 20 symbols of 5 bits = 100 bits: guessing is pointless */
  const r = crypto.getRandomValues(new Uint8Array(20));
  return [...r].map((b) => ALPHA[b % 32]).join("").match(/.{5}/g).join("-");
}
const bearer = (req) => (req.headers.get("Authorization") || "").replace(/^Bearer /, "");

/* the record of a code is valid only if it exists, is not revoked, is bound to this device and has not run out (server clock) */
async function liveRecord(env, id, deviceHash) {
  const raw = await env.CODES.get("c:" + id);
  if (!raw) return null;
  const r = JSON.parse(raw);
  if (r.revoked || Date.now() > (r.expiresAt ?? Infinity) || (deviceHash && r.deviceHash !== deviceHash)) return null;
  return r;
}

async function auth(req, env) {
  let b; try { b = await req.json(); } catch { return deny(); }
  const code = normCode(b.code), dev = String(b.deviceId || "");
  if (code.length !== 20 || !/^[A-Za-z0-9-]{16,64}$/.test(dev)) return deny();
  const id = await sha256Hex(code), dh = await sha256Hex(dev), now = Date.now();
  const raw = await env.CODES.get("c:" + id);
  if (!raw) return deny();
  const r = JSON.parse(raw);
  if (r.revoked) return deny();
  if (!r.activatedAt) {   /* first use: the clock starts and the code is tied to this device */
    r.activatedAt = now; r.expiresAt = now + r.days * 86400000; r.deviceHash = dh;
    await env.CODES.put("c:" + id, JSON.stringify(r));
  } else if (r.deviceHash !== dh) return deny();
  if (now > r.expiresAt) return deny();
  const exp = Math.floor(Math.min(now + TOKEN_TTL_MS, r.expiresAt) / 1000);
  return json({ token: await signToken(env, { id, dh, exp }), exp, expiresAt: r.expiresAt, now });   /* now: the server's clock, ms */
}

async function content(req, env) {
  const p = await readToken(env, bearer(req));
  if (!p || !(await liveRecord(env, p.id, p.dh))) return deny();   /* re-checked each time: a revoked code stops at once */
  return new Response((await env.CODES.get("content:main")) ?? "{}", { headers: { "content-type": "application/json", "cache-control": "no-store" } });
}

async function admin(req, env, path) {
  if (!env.ADMIN_KEY || !(await safeEq(bearer(req), env.ADMIN_KEY))) return deny();
  const b = await req.json().catch(() => ({}));
  if (path === "/admin/create") {
    const days = Math.min(Math.max(parseInt(b.days) || 30, 1), 365), code = newCode();
    await env.CODES.put("c:" + (await sha256Hex(normCode(code))), JSON.stringify({ days, createdAt: Date.now(), activatedAt: null, expiresAt: null, deviceHash: null, revoked: false }));
    return json({ code, days });   /* the only time the code is seen: only its hash is kept */
  }
  if (path === "/admin/revoke") {
    const key = "c:" + (await sha256Hex(normCode(b.code)));
    const raw = await env.CODES.get(key);
    if (!raw) return json({ ok: false }, 404);
    const r = JSON.parse(raw); r.revoked = true;
    await env.CODES.put(key, JSON.stringify(r));
    return json({ ok: true });
  }
  return deny();
}

/* ---- /sync: finds the commentary's time shift from loudness envelopes (never sound). Needs Workers Paid: the free plan's 10 ms CPU is too little. ---- */
const HOP_MS = 20, NF = 3, FAST_BS = 0.30, FAST_Z = 8.0, FAST_R = 2.0;
const SYNC_MAX_BODY = 300000, SYNC_MAX_HOPS = 6000, SYNC_LO_MIN = -30000, SYNC_HI_MAX = 120000;

function decEnv(s) {   /* base64 of int16 little-endian; value = q / 3000 - 10 */
  if (typeof s !== "string") return null;
  let bin; try { bin = atob(s); } catch { return null; }
  const n = bin.length >> 1;
  if ((bin.length & 1) === 1 || n < 1 || n > SYNC_MAX_HOPS) return null;
  const u = new Uint8Array(bin.length);
  for (let i = 0; i < u.length; i++) u[i] = bin.charCodeAt(i);
  const dv = new DataView(u.buffer), x = new Float32Array(n);
  for (let i = 0; i < n; i++) x[i] = dv.getInt16(2 * i, true) / 3000 - 10;
  return x;
}

function hp(x, k) {   /* the envelope minus its own moving average (k hops each side): events stand out, the level does not matter */
  const n = x.length, ps = new Float64Array(n + 1), y = new Float32Array(n);
  for (let i = 0; i < n; i++) ps[i + 1] = ps[i] + x[i];
  for (let i = 0; i < n; i++) { const a = Math.max(0, i - k), b = Math.min(n - 1, i + k); y[i] = x[i] - (ps[b + 1] - ps[a]) / (b - a + 1); }
  return y;
}

function measure({ c, m, off, lo, hi, cEnd, mEnd }) {
  const cc = c.map((x, f) => hp(x, f === 0 ? 150 : 25)), mm = m.map((x, f) => hp(x, f === 0 ? 150 : 25));
  const cl = cc[0].length, ml = mm[0].length;
  const W = cl >= 2000 ? 400 : 250;   /* short sound: shorter windows, so that three of them fit */
  const cBase = cEnd - cl, mBase = mEnd - ml;
  const kMin = Math.ceil((lo - off) / HOP_MS), kMax = Math.floor((hi - off) / HOP_MS), nk = kMax - kMin + 1;
  const nW = Math.min(10, Math.trunc((cl - 50) / W));
  if (nk <= 0 || nW < 3) return { ok: false, why: "weak" };
  const p1 = [], p2 = [];
  for (let f = 0; f < NF; f++) {
    const s1 = new Float64Array(ml + 1), s2 = new Float64Array(ml + 1);
    for (let i = 0; i < ml; i++) { const v = mm[f][i]; s1[i + 1] = s1[i] + v; s2[i + 1] = s2[i] + v * v; }
    p1.push(s1); p2.push(s2);
  }
  const sum = [new Float64Array(nk), new Float64Array(nk)], cnt = [new Int32Array(nk), new Int32Array(nk)], a = new Float32Array(W);
  for (let w = 0; w < nW; w++) {
    const s = cl - (w + 1) * W, par = w & 1;
    if (s < 0) break;
    for (let f = 0; f < NF; f++) {
      const cf = cc[f], mf = mm[f];
      let mean = 0, sa = 0;
      for (let i = 0; i < W; i++) mean += cf[s + i];
      mean /= W;
      for (let i = 0; i < W; i++) { a[i] = cf[s + i] - mean; sa += a[i] * a[i]; }
      if (sa < 0.3) continue;
      sa = Math.sqrt(sa);
      for (let ki = 0; ki < nk; ki++) {
        const j = cBase + s - (kMin + ki) - mBase;
        if (j < 0 || j > ml - W) continue;
        const sb = p1[f][j + W] - p1[f][j], vr = p2[f][j + W] - p2[f][j] - sb * sb / W;
        if (vr < 1e-6) continue;
        let sab = 0;
        for (let i = 0; i < W; i++) sab += a[i] * mf[j + i];
        sum[par][ki] += sab / (sa * Math.sqrt(vr));
        cnt[par][ki]++;
      }
    }
  }
  let maxCnt = 0;
  for (let ki = 0; ki < nk; ki++) maxCnt = Math.max(maxCnt, cnt[0][ki] + cnt[1][ki]);
  if (maxCnt === 0) return { ok: false, why: "weak" };
  const score = new Float64Array(nk);
  let mean = 0, sq = 0, nv = 0, best = -1;
  for (let ki = 0; ki < nk; ki++) {
    const n = cnt[0][ki] + cnt[1][ki];
    if (n > 0 && n >= (maxCnt >> 1)) {
      score[ki] = (sum[0][ki] + sum[1][ki]) / n * Math.sqrt(n / maxCnt);
      mean += score[ki]; sq += score[ki] * score[ki]; nv++;
      if (best < 0 || score[ki] > score[best]) best = ki;
    } else score[ki] = -9;
  }
  if (nv < 50 || best < 0) return { ok: false, why: "weak" };
  mean /= nv;
  const std = Math.sqrt(Math.max(1e-9, sq / nv - mean * mean));
  let second = 0;
  for (let ki = 0; ki < nk; ki++) if (Math.abs(ki - best) > 25 && score[ki] > second) second = score[ki];
  const bs = score[best], z = (bs - mean) / std;
  let hA = 0, hB = 0;
  for (let ki = Math.max(0, best - 2); ki <= Math.min(nk - 1, best + 2); ki++) {
    if (cnt[0][ki] > 0) hA = Math.max(hA, sum[0][ki] / cnt[0][ki]);
    if (cnt[1][ki] > 0) hB = Math.max(hB, sum[1][ki] / cnt[1][ki]);
  }
  const lagMs = off + (kMin + best) * HOP_MS;
  const info = `best ${bs.toFixed(3)} (${lagMs.toFixed(0)} ms) second ${second.toFixed(3)} z ${z.toFixed(1)} halves ${hA.toFixed(3)}/${hB.toFixed(3)} windows ${nW}`;
  if (bs < 0.08 || z < 4.5 || bs < 1.3 * second) {
    const r = second > 0 ? Math.min(99, bs / second) : 99;
    return { ok: false, info, why: `W b${bs.toFixed(2)} z${z.toFixed(1)} r${r.toFixed(1)} L${(lagMs / 1000).toFixed(0)} h${hA.toFixed(2)}/${hB.toFixed(2)}` };
  }
  if (hA < 0.4 * bs || hB < 0.4 * bs) return { ok: false, info, why: "inconsistent" };
  let frac = 0;
  if (best > 0 && best < nk - 1 && score[best - 1] > -9 && score[best + 1] > -9) {
    const y0 = score[best - 1], y1 = score[best], y2 = score[best + 1], den = y0 - 2 * y1 + y2;
    if (den < -1e-9) frac = Math.max(-0.5, Math.min(0.5, 0.5 * (y0 - y2) / den));
  }
  const strong = bs >= FAST_BS && z >= FAST_Z && bs >= FAST_R * second && hA >= 0.6 * bs && hB >= 0.6 * bs;
  return { ok: true, d: off + (kMin + best + frac) * HOP_MS, strong, info };
}

async function syncRoute(req, env) {
  const p = await readToken(env, bearer(req));
  if (!p || !(await liveRecord(env, p.id, p.dh))) return deny();   /* same check as /content: a revoked code stops at once */
  if (+(req.headers.get("content-length") || 0) > SYNC_MAX_BODY) return json({ ok: false, why: "toobig" }, 413);
  let b; try { b = await req.json(); } catch { return json({ ok: false, why: "bad" }, 400); }
  const three = (arr) => (Array.isArray(arr) && arr.length === NF ? arr.map(decEnv) : null);
  const c = three(b.c), m = three(b.m);
  const bad = !c || !m || c.some((x) => !x || x.length !== c[0].length) || m.some((x) => !x || x.length !== m[0].length)
    || ![b.off, b.lo, b.hi].every(Number.isFinite) || !Number.isInteger(b.cEnd) || !Number.isInteger(b.mEnd);
  if (bad) return json({ ok: false, why: "bad" }, 400);
  return json(measure({ c, m, off: b.off, lo: Math.max(SYNC_LO_MIN, b.lo), hi: Math.min(SYNC_HI_MAX, b.hi), cEnd: b.cEnd, mEnd: b.mEnd }));
}

export default {
  async fetch(req, env) {
    try {
      const path = new URL(req.url).pathname;
      if (req.method === "POST" && path === "/auth") return await auth(req, env);
      if (req.method === "GET" && path === "/content") return await content(req, env);
      if (req.method === "POST" && path === "/sync") return await syncRoute(req, env);
      if (req.method === "POST" && path.startsWith("/admin/")) return await admin(req, env, path);
      return deny();
    } catch { return json({ error: "error" }, 500); }
  },
};
