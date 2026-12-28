const API = "https://api.subdl.com/api/v1/subtitles";

// "4K-A+ - Mad Max: Fury Road (2015)" -> "mad max: fury road"
export function clean(name) {
  return name
    .replace(/^\s*(\[[^\]]*\]\s*)+/, "")
    .replace(/^\s*[A-Z0-9+]{1,6}(-[A-Z0-9+]+)*(\s*\|\s*|\s+-\s+)/, "")
    .replace(/[\[(][^\])]*[\])]/g, " ")
    .replace(/\s+/g, " ").trim().toLowerCase();
}

const json = (o) => new Response(JSON.stringify(o), { headers: { "content-type": "application/json; charset=utf-8" } });

async function search(url, env) {
  const name = clean(url.searchParams.get("name") || "");
  if (!name) return json({ files: [] });
  const s = url.searchParams.get("s"), e = url.searchParams.get("e"), year = url.searchParams.get("year");
  const q = new URLSearchParams({ film_name: name, languages: "AR", type: s && e ? "tv" : "movie" });
  if (s && e) { q.set("season_number", s); q.set("episode_number", e); }
  else if (year) q.set("year", year);
  const key = "subdl:" + q.toString();
  let files = await env.SUBS.get(key, "json");
  if (!files) {
    q.set("api_key", env.SUBDL_API_KEY);
    const r = await fetch(`${API}?${q}`);
    const d = r.ok ? await r.json() : null;
    if (!d || !d.status) return json({ files: [] });
    files = (d.subtitles || [])
      .map((x) => String(x.url || "").split("?")[0].match(/^\/subtitle\/([A-Za-z0-9._-]+\.zip)$/)?.[1])
      .filter(Boolean).slice(0, 4);
    await env.SUBS.put(key, JSON.stringify(files), { expirationTtl: files.length ? 604800 : 21600 });
  }
  return json({ files });
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/search") return search(url, env);
    return new Response("not found", { status: 404 });
  },
};
