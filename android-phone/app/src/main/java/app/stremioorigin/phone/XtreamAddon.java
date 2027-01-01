package app.stremioorigin.phone;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/* An Xtream account served as a Stremio addon on 127.0.0.1 (this device only), so everything the app already does with an
   addon works on it with no change of its own: Live TV (the channel hub, zapping, favourites, the preview, failover to the
   next stream) asks for type "tv"; the IPTV tab, the title page and the stream list ask for "movie" and "series".
     /manifest.json                       the account's categories as catalogs: live (up to MAX_CATS; the rest in one "More"),
                                          then the same for films and for series
     /catalog/tv/xt_<cat>.json            its channels                    (at most MAX_CH: the app keeps no more per catalog)
     /catalog/movie/xtm_<cat>.json        its films, newest first          (xtm_more: the categories past the cap)
     /catalog/series/xts_<cat>.json       its series, newest first          (xts_more likewise)
     /catalog/<type>/<xt_|xtm_|xts_>search/search=<word>.json   the app's search page: titles holding the word (the one that starts with it first)
     /meta/tv/xt:<id>.json                one channel
     /meta/movie/xt:m:<id>.json           one film, with its story, genres, cast and picture
     /meta/series/xt:s:<id>.json          one series, with every episode (season, number, title, picture, date)
     /stream/tv/xt:<id>.json              its addresses: the account's preferred format first, the other as the next try
     /stream/movie/xt:m:<id>.json         the film's address (its own container: mp4, mkv ...)
     /stream/series/xt:s:<id>:<season>:<episode>.json   that episode's address
   The id of a channel is "xt:<number>", of a film "xt:m:<number>", of a series "xt:s:<number>", of an episode the series' and
   ":season:episode" after it (as every addon's series are). A panel with no films or no series (or one that refuses to say)
   simply offers none: the channels never wait on them.
   Pure Java (no Android classes) so it runs on a computer in the tests. Never logs a name, a password or an address. */
final class XtreamAddon {
    static final String ID = "org.iptv.xtream", PREFIX = "xt:", MOVIE_PREFIX = "xt:m:", SERIES_PREFIX = "xt:s:";
    /* the subtitle server (the Cloudflare Worker in subs-worker/): put its address here, no "/" at the end */
    static String SUBS_SERVER = "";   /* no longer used */
    /* sharper pictures from Cinemeta (Stremio's own catalog: no key); false keeps the panel's own */
    static boolean ART_ON = true;
    static String CINEMETA = "https://v3-cinemeta.strem.io", METAHUB = "https://images.metahub.space";
    static File ART_CACHE;   /* what was found, kept between runs (null: in memory only) */
    static final int MAX_CATS = 990, MAX_CH = 100000;
    static final long CACHE_MS = 12 * 3600 * 1000L;
    private static final int INFO_KEEP = 200;   /* film and series pages kept at most (each is one request to the panel) */

    static final class Cat { final String id, name; Cat(String id, String name) { this.id = id; this.name = name; } }
    static final class Ch { final String id, name, logo, catId; Ch(String id, String name, String logo, String catId) { this.id = id; this.name = name; this.logo = logo; this.catId = catId; } }
    /* a film or a series, as a catalog lists it (only the first few fields) and as its own page tells it (all of them); "" where the panel did not say */
    static final class Vid {
        String id = "", name = "", image = "", catId = "", ext = "", rating = "", year = "", plot = "", genre = "", backdrop = "", cast = "", director = "", runtime = "", trailer = "", released = "";
        long added;   /* unix seconds, 0 unknown */
    }
    static final class Ep { String id = "", ext = "", title = "", plot = "", thumb = "", released = ""; int season, num; long added; }
    static final class Show { Vid info = new Vid(); List<Ep> eps = new ArrayList<>(); }
    /* a kind's whole list as kept on the device (XtreamCache): a record is read when asked */
    interface Lst { default String stamp() { return ""; } int size(); Vid get(int i); String name(int i); String cat(int i); long added(int i); }
    /* where the account's data comes from (XtreamClient on the device, a fake in the tests) */
    interface Source {
        List<Cat> categories() throws Exception;
        List<Ch> channels(String categoryId) throws Exception;   /* null: every channel of the account */
        String url(String streamId, String ext);
        String ext();                                            /* the preferred format: "m3u8" or "ts" */
        /* films and series: a source that has none leaves these (the account then offers only its channels) */
        default List<Cat> vodCategories() throws Exception { return new ArrayList<>(); }
        default List<Vid> vodStreams(String categoryId) throws Exception { return new ArrayList<>(); }   /* null: every film of the account */
        default Vid vodInfo(String id) throws Exception { return null; }
        default String movieUrl(String id, String ext) { return ""; }
        default List<Cat> seriesCategories() throws Exception { return new ArrayList<>(); }
        default List<Vid> seriesList(String categoryId) throws Exception { return new ArrayList<>(); }  /* null: every series of the account */
        default Show seriesInfo(String id) throws Exception { return null; }
        default String episodeUrl(String episodeId, String ext) { return ""; }
        default Lst vodList(boolean series) { return null; }
        default boolean update(int kind, boolean force) throws Exception { return false; }
        default int loaded(int kind) { return -1; }
    }

    private final Source src; private final boolean hideAdult;
    private ServerSocket server; private volatile boolean running; private java.util.concurrent.ThreadPoolExecutor pool;
    private List<Cat> cats; private long catsAt;
    private List<Cat> vodCats, serCats; private long vodCatsAt, serCatsAt;
    /* each kind's categories as the panel lists them (Raw) and the ones kept once the adult ones are out (Kept): a title whose category is in neither is "loose" and goes to "More" */
    private volatile Set<String> liveRaw, liveKept, vodRaw, vodKept, serRaw, serKept;
    private final Map<String, List<Ch>> chCache = new HashMap<>(); private final Map<String, Long> chAt = new HashMap<>();   /* only for a panel that will not give its whole list at once */
    private final Map<String, List<Vid>> vCache = new HashMap<>(); private final Map<String, Long> vAt = new HashMap<>();   /* key: "m:<cat>" / "s:<cat>" (same) */
    private final Map<String, Vid> vodInfoCache = new HashMap<>(); private final Map<String, Long> vodInfoAt = new HashMap<>();
    private final Map<String, Show> showCache = new HashMap<>(); private final Map<String, Long> showAt = new HashMap<>();

    /* The whole list of a kind, asked of the panel ONCE (a panel answers "every channel" in one go and refuses hundreds of small
       questions), then split by category here. Each kind has its own lock, so a slow list never holds up the others or the manifest. */
    private static final class Snap<T> { final List<T> all; final Map<String, List<T>> by; Snap(List<T> all, Map<String, List<T>> by) { this.all = all; this.by = by; } }
    private static final class Bulk<T> { volatile Snap<T> snap; volatile long at; final Object lock = new Object(); void reset() { snap = null; at = 0; } }
    private interface Fetch<T> { List<T> get() throws Exception; }
    private interface CatOf<T> { String of(T t); }
    private final Bulk<Ch> liveB = new Bulk<Ch>(); private final Bulk<Vid> vodB = new Bulk<Vid>(), serB = new Bulk<Vid>();
    private static final Comparator<Vid> NEWEST = new Comparator<Vid>() { public int compare(Vid a, Vid b) { return a.added == b.added ? 0 : a.added > b.added ? -1 : 1; } };   /* (stable: a panel that gives no date keeps its own order) */
    private <T> Snap<T> bulk(Bulk<T> b, Fetch<T> f, CatOf<T> k, Comparator<T> sort) throws Exception {
        Snap<T> sn = b.snap; if (sn != null && System.currentTimeMillis() - b.at < CACHE_MS) return sn;
        synchronized (b.lock) {
            sn = b.snap; if (sn != null && System.currentTimeMillis() - b.at < CACHE_MS) return sn;
            List<T> got = f.get(); List<T> l = new ArrayList<T>(got == null ? Collections.<T>emptyList() : got); if (sort != null) Collections.sort(l, sort);
            Map<String, List<T>> m = new HashMap<String, List<T>>();
            for (T t : l) { String c = k.of(t); if (c == null) c = ""; List<T> x = m.get(c); if (x == null) { x = new ArrayList<T>(); m.put(c, x); } x.add(t); }
            sn = new Snap<T>(l, m); b.snap = sn; b.at = System.currentTimeMillis(); return sn;
        }
    }
    private Snap<Ch> liveAll() throws Exception {
        return bulk(liveB, new Fetch<Ch>() { public List<Ch> get() throws Exception { return src.channels(null); } }, new CatOf<Ch>() { public String of(Ch c) { return c.catId; } }, null);
    }
    private Snap<Vid> vidAll(final boolean series) throws Exception {
        return bulk(series ? serB : vodB, new Fetch<Vid>() { public List<Vid> get() throws Exception { return series ? src.seriesList(null) : src.vodStreams(null); } }, new CatOf<Vid>() { public String of(Vid v) { return v.catId; } }, NEWEST);
    }

    /* the address of the same channel below 4K, "" when there is none (the network may be asked: not on the main thread) */
    String lowerTwin(String streamId, String ext) throws Exception {
        List<Ch> all = liveAll().all; List<String> names = new ArrayList<>(all.size()); int self = -1;
        for (Ch c : all) { if (c.id.equals(streamId)) self = names.size(); names.add(c.name); }
        int t = self < 0 ? -1 : Quality4k.twin(names, self);
        return t < 0 ? "" : src.url(all.get(t).id, ext);
    }
    XtreamAddon(Source src, boolean hideAdult) { this.src = src; this.hideAdult = hideAdult; }

    /* starts listening: the preferred port when it is free (the address then stays the same between runs), else any; the port, 0 on failure */
    synchronized int start(int preferred) {
        if (running) return server.getLocalPort();
        try { try { server = new ServerSocket(preferred, 64, InetAddress.getByName("127.0.0.1")); } catch (IOException busy) { server = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1")); } }
        catch (IOException e) { return 0; }
        running = true;
        /* a fixed few workers (the app asks for hundreds of categories at once: a thread each would be hundreds of threads) */
        pool = new java.util.concurrent.ThreadPoolExecutor(24, 24, 30, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>(), new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable r) { Thread w = new Thread(r, "xtream-conn"); w.setDaemon(true); return w; } });
        pool.allowCoreThreadTimeOut(true);
        final ServerSocket ss = server; final java.util.concurrent.ThreadPoolExecutor pl = pool;
        Thread t = new Thread(() -> { while (running) { try { final Socket s = ss.accept(); pl.execute(() -> serve(s)); } catch (IOException e) { if (!running) break; } catch (java.util.concurrent.RejectedExecutionException e) { break; } } }, "xtream-accept");
        t.setDaemon(true); t.start();
        warm();
        return server.getLocalPort();
    }
    synchronized void stop() { running = false; try { if (server != null) server.close(); } catch (IOException e) { } server = null; if (pool != null) pool.shutdownNow(); pool = null; }
    int port() { return running && server != null ? server.getLocalPort() : 0; }
    volatile boolean forceUpdate; void updateNow() { forceUpdate = true; refresh(); }
    synchronized void refresh() {
        cats = null; vodCats = null; serCats = null; chCache.clear(); chAt.clear(); vCache.clear(); vAt.clear();
        vodInfoCache.clear(); vodInfoAt.clear(); showCache.clear(); showAt.clear(); liveB.reset(); vodB.reset(); serB.reset();
        warm();
    }
    /* the three whole lists fetched in the background right away (live first), so the first screens find them ready and counts() can say what the account holds */
    private volatile int warmGen;
    private void warm() {
        final int gen = ++warmGen;
        Thread ix = new Thread(this::indexAll, "xtream-index"); ix.setDaemon(true); ix.start();
        Thread t = new Thread(() -> {
            try { cats(); liveAll(); } catch (Exception e) { }
            try { vodCats(); serCats(); } catch (Exception e) { }
            for (int s = 0; s < 2; s++) { try { kind(s == 1); } catch (Exception e) { } }
            indexAll();
            boolean fo = forceUpdate; forceUpdate = false;
            try { if (src.update(0, fo)) { liveB.reset(); synchronized (XtreamAddon.this) { cats = null; } liveAll(); } } catch (Exception e) { }
            for (int s = 0; s < 2; s++) { try { if (src.update(s + 1, fo)) { synchronized (XtreamAddon.this) { if (s == 0) vodCats = null; else serCats = null; } if (s == 0) vodCats(); else serCats(); kind(s == 1); } } catch (Exception e) { } }
            indexAll();
        }, "xtream-warm");
        t.setDaemon(true); t.start();
    }

    /* what the account holds, for the IPTV settings: "live \t films \t series \t liveAll \t filmsAll \t seriesAll". The first three are what the app offers
       (the adult categories out when they are hidden), the last three what the panel has; -1: not read yet (the lists are fetched in the background) */
    String counts() {
        int[] l = countOf(liveB.snap == null ? null : liveB.snap.all, liveKept, liveRaw), v = vcount(false), e = vcount(true);
        return l[0] + "\t" + v[0] + "\t" + e[0] + "\t" + l[1] + "\t" + v[1] + "\t" + e[1];
    }
    private int[] countOf(List<?> all, Set<String> kept, Set<String> raw) {
        if (all == null) return new int[] { -1, -1 }; if (kept == null || raw == null) return new int[] { -1, all.size() };
        int n = 0; for (Object o : all) if (shown(catOf(o), kept, raw)) n++; return new int[] { n, all.size() };
    }
    private int[] vcount(boolean series) {
        Kind k = kinds[series ? 1 : 0]; Map<String, int[]> by = k.by; Set<String> kept = series ? serKept : vodKept, raw = series ? serRaw : vodRaw;
        if (by == null) return new int[] { -1, src.loaded(series ? 2 : 1) };
        int all = k.size; if (kept == null || raw == null) return new int[] { -1, all };
        int n = 0; for (Map.Entry<String, int[]> e : by.entrySet()) if (shown(e.getKey(), kept, raw)) n += e.getValue().length; return new int[] { n, all };
    }
    private static String catOf(Object o) { return o instanceof Ch ? ((Ch) o).catId : o instanceof Vid ? ((Vid) o).catId : ""; }
    /* a title is offered when its category is kept, or when the panel does not list its category at all ("loose": it would otherwise be nowhere) */
    private static boolean shown(String cat, Set<String> kept, Set<String> raw) { if (cat == null) cat = ""; return kept.contains(cat) || !raw.contains(cat); }

    /* ---- films and series: the whole list on the device; the titles' places newest first, and each category's own ---- */
    private static final class Kind { volatile Lst lst; volatile Map<String, int[]> by; volatile int[] order, more; volatile int size; }
    private final Kind[] kinds = { new Kind(), new Kind() };
    private static final int PAGE = 100;
    private Kind kind(boolean series) throws Exception { synchronized (kinds[series ? 1 : 0]) { return kindNow(series); } }
    private Kind kindNow(boolean series) throws Exception {
        Kind k = kinds[series ? 1 : 0]; Lst l = src.vodList(series);
        if (l == null) return k.by == null ? null : k;
        if (k.lst == l && k.by != null) return k;
        int n = Math.min(l.size(), (1 << 20) - 1); long[] key = new long[n];
        for (int i = 0; i < n; i++) key[i] = ((2147483647L - Math.max(0L, Math.min(2147483647L, l.added(i)))) << 20) | i;
        Arrays.sort(key); int[] ord = new int[n]; for (int i = 0; i < n; i++) ord[i] = (int) (key[i] & 0xFFFFF); key = null;
        String[] cs = new String[n]; HashMap<String, int[]> cnt = new HashMap<>();
        for (int i = 0; i < n; i++) { String c = l.cat(ord[i]); int[] a = cnt.get(c); if (a == null) { a = new int[1]; cnt.put(c, a); } a[0]++; cs[i] = c; }
        Map<String, int[]> by = new HashMap<>(); HashMap<String, int[]> at = new HashMap<>();
        for (Map.Entry<String, int[]> e : cnt.entrySet()) { by.put(e.getKey(), new int[e.getValue()[0]]); at.put(e.getKey(), new int[1]); }
        for (int i = 0; i < n; i++) { String c = cs[i]; by.get(c)[at.get(c)[0]++] = ord[i]; }
        k.order = ord; k.more = null; k.size = n; k.lst = l; k.by = by; return k;
    }
    private int[] moreIds(Kind k, List<Cat> cs, Set<String> raw, int cap) {
        int[] m = k.more; if (m != null) return m;
        Set<String> offered = new HashSet<>(); for (int i = cap; i < cs.size(); i++) offered.add(cs.get(i).id); if (raw == null) raw = new HashSet<String>();
        int[] tmp = new int[k.order.length]; int c = 0;
        for (int r : k.order) { String x = k.lst.cat(r); if (offered.contains(x) || !raw.contains(x == null ? "" : x)) tmp[c++] = r; }
        m = Arrays.copyOf(tmp, c); k.more = m; return m;
    }
    private String vidCatalog(boolean series, String catalogId, int skip) throws Exception {
        Kind k = kind(series); StringBuilder b = new StringBuilder("{\"metas\":[");
        if (k == null) return b.append("],\"hasMore\":false,\"cacheMaxAge\":0}").toString();
        List<Cat> cs = series ? serCats() : vodCats(); String pre = series ? "xts_" : "xtm_"; int cap = Math.min(MAX_CATS, cs.size()); int[] ids = null;
        if (catalogId.equals(pre + "more")) ids = moreIds(k, cs, series ? serRaw : vodRaw, cap);
        else { String id = catalogId.startsWith(pre) ? catalogId.substring(pre.length()) : catalogId; for (int i = 0; i < cap; i++) if (cs.get(i).id.equals(id)) { ids = k.by.get(id); break; } }
        if (ids == null) ids = new int[0];
        int end = Math.min(ids.length, skip + PAGE), from = Math.min(skip, end);
        for (int i = from; i < end; i++) b.append(i > from ? "," : "").append(card(k.lst.get(ids[i]), series));
        return b.append("],\"hasMore\":").append(end < ids.length).append(",\"cacheMaxAge\":300}").toString();
    }
    /* ---- data ---- */
    private static final java.util.regex.Pattern ADULT = java.util.regex.Pattern.compile("(?i)\\b(xxx|adult|porn|18\\s*\\+|erotic|sex)\\b");
    private List<Cat> keepable(List<Cat> all) { List<Cat> keep = new ArrayList<>(); for (Cat c : all) if (!(hideAdult && ADULT.matcher(c.name).find())) keep.add(c); return keep; }
    private static Set<String> ids(List<Cat> l) { Set<String> s = new HashSet<>(); for (Cat c : l) s.add(c.id == null ? "" : c.id); return s; }
    private synchronized List<Cat> cats() throws Exception {
        if (cats != null && System.currentTimeMillis() - catsAt < CACHE_MS) return cats;
        List<Cat> raw = src.categories(); List<Cat> keep = keepable(raw); liveRaw = ids(raw); liveKept = ids(keep);
        cats = keep; catsAt = System.currentTimeMillis(); return cats;
    }
    /* films' and series' categories: a panel without them (or an answer that is not one) gives none, never an error for the whole account;
       an answer that failed is asked again in 20 s, not kept for the whole cache time */
    private synchronized List<Cat> vodCats() {
        if (vodCats != null && System.currentTimeMillis() - vodCatsAt < CACHE_MS) return vodCats;
        try { List<Cat> raw = src.vodCategories(); List<Cat> keep = keepable(raw); vodRaw = ids(raw); vodKept = ids(keep); vodCats = keep; vodCatsAt = System.currentTimeMillis(); }
        catch (Exception e) { vodCats = new ArrayList<>(); vodCatsAt = System.currentTimeMillis() - CACHE_MS + 20000; }
        return vodCats;
    }
    private synchronized List<Cat> serCats() {
        if (serCats != null && System.currentTimeMillis() - serCatsAt < CACHE_MS) return serCats;
        try { List<Cat> raw = src.seriesCategories(); List<Cat> keep = keepable(raw); serRaw = ids(raw); serKept = ids(keep); serCats = keep; serCatsAt = System.currentTimeMillis(); }
        catch (Exception e) { serCats = new ArrayList<>(); serCatsAt = System.currentTimeMillis() - CACHE_MS + 20000; }
        return serCats;
    }
    /* a catalog's channels: split from the whole list; only a panel that gives no whole list is asked category by category */
    private synchronized List<Ch> chansOne(String categoryId) throws Exception {
        Long at = chAt.get(categoryId); if (at != null && System.currentTimeMillis() - at < CACHE_MS) return chCache.get(categoryId);
        List<Ch> l = src.channels(categoryId); chCache.put(categoryId, l); chAt.put(categoryId, System.currentTimeMillis()); return l;
    }
    private List<Ch> catalogChannels(String catalogId) throws Exception {
        List<Cat> cs = cats(); Snap<Ch> sn = liveAll(); int cap = Math.min(MAX_CATS, cs.size());
        if (catalogId.equals("xt_more")) {   /* the categories past the cap, and the channels whose category the panel does not list */
            Set<String> offered = new HashSet<>(); for (int i = cap; i < cs.size(); i++) offered.add(cs.get(i).id); Set<String> raw = liveRaw == null ? new HashSet<String>() : liveRaw;
            List<Ch> out = new ArrayList<>(); for (Ch c : sn.all) if (offered.contains(c.catId) || !raw.contains(c.catId == null ? "" : c.catId)) out.add(c); return out; }
        String id = catalogId.startsWith("xt_") ? catalogId.substring(3) : catalogId;
        for (int i = 0; i < cap; i++) if (cs.get(i).id.equals(id)) { if (sn.all.isEmpty()) return chansOne(id); List<Ch> l = sn.by.get(id); return l == null ? Collections.<Ch>emptyList() : l; }
        return Collections.emptyList();
    }
    private synchronized List<Vid> vidsOne(boolean series, String categoryId) throws Exception {
        String k = (series ? "s:" : "m:") + categoryId; Long at = vAt.get(k); if (at != null && System.currentTimeMillis() - at < CACHE_MS) return vCache.get(k);
        List<Vid> got = series ? src.seriesList(categoryId) : src.vodStreams(categoryId); List<Vid> l = new ArrayList<>(got == null ? Collections.<Vid>emptyList() : got); Collections.sort(l, NEWEST);
        vCache.put(k, l); vAt.put(k, System.currentTimeMillis()); return l;
    }
    private List<Vid> catalogVids(boolean series, String catalogId) throws Exception {
        List<Cat> cs = series ? serCats() : vodCats(); String pre = series ? "xts_" : "xtm_"; int cap = Math.min(MAX_CATS, cs.size()); Set<String> raw = series ? serRaw : vodRaw;
        if (cs.isEmpty() && (raw == null || raw.isEmpty()) && !catalogId.equals(pre + "more")) return Collections.emptyList();
        if (!catalogId.equals(pre + "more") && (series ? serB : vodB).snap == null) { /* whole list not in yet: only this category from the panel (fast) */
            String id0 = catalogId.startsWith(pre) ? catalogId.substring(pre.length()) : catalogId;
            for (int i = 0; i < cap; i++) if (cs.get(i).id.equals(id0)) return vidsOne(series, id0);
            return Collections.emptyList(); }
        Snap<Vid> sn = vidAll(series);
        if (catalogId.equals(pre + "more")) {
            Set<String> offered = new HashSet<>(); for (int i = cap; i < cs.size(); i++) offered.add(cs.get(i).id); if (raw == null) raw = new HashSet<String>();
            List<Vid> out = new ArrayList<>(); for (Vid v : sn.all) if (offered.contains(v.catId) || !raw.contains(v.catId == null ? "" : v.catId)) out.add(v); return out; }
        String id = catalogId.startsWith(pre) ? catalogId.substring(pre.length()) : catalogId;
        for (int i = 0; i < cap; i++) if (cs.get(i).id.equals(id)) { if (sn.all.isEmpty()) return vidsOne(series, id); List<Vid> l = sn.by.get(id); return l == null ? Collections.<Vid>emptyList() : l; }
        return Collections.emptyList();
    }
    /* are there titles whose category the panel does not list (the manifest then offers "More" for them)? Answered from what is already read: it never waits */
    private boolean loose(Bulk<?> b, Set<String> raw) {
        Snap<?> sn = b.snap; if (sn == null || raw == null) return false; for (Object o : sn.all) { String c = catOf(o); if (!raw.contains(c == null ? "" : c)) return true; } return false;
    }
    private synchronized Vid vodInfo(String id) throws Exception {
        Long at = vodInfoAt.get(id); if (at != null && System.currentTimeMillis() - at < CACHE_MS) return vodInfoCache.get(id);
        Vid v = src.vodInfo(id); if (vodInfoCache.size() >= INFO_KEEP) { vodInfoCache.clear(); vodInfoAt.clear(); }
        if (v != null) { vodInfoCache.put(id, v); vodInfoAt.put(id, System.currentTimeMillis()); } return v;
    }
    private synchronized Show show(String id) throws Exception {
        Long at = showAt.get(id); if (at != null && System.currentTimeMillis() - at < CACHE_MS) return showCache.get(id);
        Show s = src.seriesInfo(id); if (showCache.size() >= INFO_KEEP) { showCache.clear(); showAt.clear(); }
        if (s != null) { showCache.put(id, s); showAt.put(id, System.currentTimeMillis()); } return s;
    }

    /* ---- JSON ---- */
    static String esc(String s) {
        StringBuilder b = new StringBuilder(s == null ? 0 : s.length() + 8);
        if (s != null) for (int i = 0; i < s.length(); i++) { char c = s.charAt(i);
            switch (c) { case '"': b.append("\\\""); break; case '\\': b.append("\\\\"); break; case '\n': b.append("\\n"); break; case '\r': b.append("\\r"); break; case '\t': b.append("\\t"); break;
                default: if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); } }
        return b.toString();
    }
    private static void kv(StringBuilder b, String k, String v) { b.append(",\"").append(k).append("\":\"").append(esc(v)).append('"'); }
    private static void kvIf(StringBuilder b, String k, String v) { if (v != null && !v.isEmpty()) kv(b, k, v); }
    private static void list(StringBuilder b, String k, String csv, int max) {
        if (csv == null || csv.trim().isEmpty()) return; StringBuilder a = new StringBuilder(); int n = 0;
        for (String p : csv.split("[,/|]")) { p = p.trim(); if (p.isEmpty() || n >= max) continue; a.append(n++ > 0 ? "," : "").append('"').append(esc(p)).append('"'); }
        if (n > 0) b.append(",\"").append(k).append("\":[").append(a).append(']');
    }
    /* "7.5" from whatever the panel keeps in its rating ("0", "", "7.5", "7,5", "8/10" are all met); "" when it is none */
    static String rating(String r) {
        if (r == null) return ""; r = r.trim().replace(',', '.'); int cut = r.indexOf('/'); if (cut >= 0) r = r.substring(0, cut).trim();
        try { double d = Double.parseDouble(r); if (d <= 0 || d > 10) return ""; return String.format(Locale.ROOT, "%.1f", d); } catch (NumberFormatException e) { return ""; }
    }
    /* an ISO date-time ("2020-05-12T00:00:00.000Z") from a day the panel gave ("2020-05-12", "2020-05-12 10:00:00"), else from a unix time, else the fallback */
    static String iso(String day, long unix, String fallback) {
        if (day != null) { java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*(\\d{4})-(\\d{2})-(\\d{2})").matcher(day); if (m.find()) return m.group(1) + "-" + m.group(2) + "-" + m.group(3) + "T00:00:00.000Z"; }
        if (unix > 0) { java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'00:00:00.000'Z'", Locale.ROOT); f.setTimeZone(TimeZone.getTimeZone("UTC")); return f.format(new Date(unix * 1000L)); }
        return fallback;
    }
    static String year(String s) { if (s == null) return ""; java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19|20)\\d{2}").matcher(s); return m.find() ? m.group() : ""; }
    private static String meta(Ch c, String catName) {
        String logo = c.logo == null ? "" : c.logo;
        return "{\"id\":\"" + PREFIX + esc(c.id) + "\",\"type\":\"tv\",\"name\":\"" + esc(c.name) + "\",\"poster\":\"" + esc(logo) + "\",\"logo\":\"" + esc(logo) + "\",\"posterShape\":\"square\"" + (catName == null ? "" : ",\"genres\":[\"" + esc(catName) + "\"]") + "}";
    }
    /* a film or a series in a catalog: what a poster card needs */
    private String card(Vid v, boolean series) {
        StringBuilder b = new StringBuilder("{\"id\":\"").append(series ? SERIES_PREFIX : MOVIE_PREFIX).append(esc(v.id)).append("\",\"type\":\"").append(series ? "series" : "movie").append("\"");
        String y = !v.year.isEmpty() ? year(v.year) : year(v.released); String poster = v.image;
        if (ART_ON) {   /* a local address: Cinemeta is asked only when the picture is really shown, so the list itself never waits */
            String k = (series ? "s/" : "m/") + v.id; if (known.size() > 20000) known.clear(); known.put(k, new String[] { v.name, y, v.image });
            String at = "http://127.0.0.1:" + port() + "/img/"; poster = at + "p/" + k + ".jpg"; kv(b, "background", at + "b/" + k + ".jpg"); }
        kv(b, "name", v.name); kv(b, "poster", poster); kv(b, "posterShape", "poster");
        kvIf(b, "releaseInfo", y); String r = rating(v.rating); kvIf(b, "imdbRating", r);
        return b.append('}').toString();
    }
    private static String filmMeta(Vid v) {
        StringBuilder b = new StringBuilder("{\"id\":\"").append(MOVIE_PREFIX).append(esc(v.id)).append("\",\"type\":\"movie\"");
        kv(b, "name", v.name); kv(b, "poster", v.image); kv(b, "posterShape", "poster"); kvIf(b, "background", v.backdrop.isEmpty() ? v.image : v.backdrop);
        kvIf(b, "description", v.plot); String y = !v.year.isEmpty() ? year(v.year) : year(v.released); kvIf(b, "releaseInfo", y); kvIf(b, "imdbRating", rating(v.rating)); kvIf(b, "runtime", v.runtime);
        kvIf(b, "released", iso(v.released, 0, "")); list(b, "genres", v.genre, 6); list(b, "cast", v.cast, 12); list(b, "director", v.director, 4);
        if (!v.trailer.isEmpty()) b.append(",\"trailers\":[{\"source\":\"").append(esc(v.trailer)).append("\",\"type\":\"Trailer\"}]");
        return b.append('}').toString();
    }
    private static String seriesMeta(Show s) {
        Vid v = s.info; StringBuilder b = new StringBuilder("{\"id\":\"").append(SERIES_PREFIX).append(esc(v.id)).append("\",\"type\":\"series\"");
        kv(b, "name", v.name); kv(b, "poster", v.image); kv(b, "posterShape", "poster"); kvIf(b, "background", v.backdrop.isEmpty() ? v.image : v.backdrop);
        kvIf(b, "description", v.plot); String y = !v.year.isEmpty() ? year(v.year) : year(v.released); kvIf(b, "releaseInfo", y); kvIf(b, "imdbRating", rating(v.rating)); kvIf(b, "runtime", v.runtime);
        list(b, "genres", v.genre, 6); list(b, "cast", v.cast, 12); list(b, "director", v.director, 4);
        if (!v.trailer.isEmpty()) b.append(",\"trailers\":[{\"source\":\"").append(esc(v.trailer)).append("\",\"type\":\"Trailer\"}]");
        /* every episode: "released" is never left out (the app counts an episode with no date as not yet out) */
        String fallback = iso(v.released, v.added, "2000-01-01T00:00:00.000Z"); b.append(",\"videos\":[");
        for (int i = 0; i < s.eps.size(); i++) { Ep e = s.eps.get(i); if (i > 0) b.append(',');
            b.append("{\"id\":\"").append(SERIES_PREFIX).append(esc(v.id)).append(':').append(e.season).append(':').append(e.num).append("\",\"season\":").append(e.season).append(",\"episode\":").append(e.num);
            kv(b, "title", e.title.isEmpty() ? "Episode " + e.num : e.title); kv(b, "released", iso(e.released, e.added, fallback)); kvIf(b, "thumbnail", e.thumb); kvIf(b, "overview", e.plot); b.append('}'); }
        return b.append(']').append('}').toString();
    }
    String manifest() throws Exception {
        List<Cat> cs = cats(); StringBuilder b = new StringBuilder();
        b.append("{\"id\":\"").append(ID).append("\",\"version\":\"1.3.0\",\"name\":\"IPTV\",\"description\":\"Your IPTV subscription (Xtream): live channels\",\"resources\":[\"catalog\",{\"name\":\"meta\",\"idPrefixes\":[\"xt:\"]},{\"name\":\"stream\",\"idPrefixes\":[\"xt:\",\"tt\"]},{\"name\":\"subtitles\",\"idPrefixes\":[\"xt:\",\"tt\"]}],\"types\":[\"tv\",\"movie\",\"series\"],\"idPrefixes\":[\"")
         .append(PREFIX).append("\"],\"catalogs\":[");
        int k = 0;
        k = catalogsOf(b, k, cs, "tv", "xt_", loose(liveB, liveRaw), false);
        List<Cat> vc = vodCats(), sc = serCats(); k = catalogsOf(b, k, vc, "movie", "xtm_", false, true); k = catalogsOf(b, k, sc, "series", "xts_", false, true);
        /* one search per kind: it needs a word (isRequired), so the app asks it only from its search page, never as a row or a list */
        String[][] se = { { "tv", "xt_search", "IPTV \u00b7 Live TV" }, { "movie", "xtm_search", "IPTV \u00b7 Movies" }, { "series", "xts_search", "IPTV \u00b7 Series" } };
        for (String[] x : se) b.append(k++ > 0 ? "," : "").append("{\"type\":\"").append(x[0]).append("\",\"id\":\"").append(x[1]).append("\",\"name\":\"").append(x[2]).append("\",\"extra\":[{\"name\":\"search\",\"isRequired\":true}]}");
        return b.append("]}").toString();
    }
    private static int catalogsOf(StringBuilder b, int k, List<Cat> cs, String type, String pre, boolean loose, boolean skip) {
        int n = Math.min(MAX_CATS, cs.size());
        for (int i = 0; i < n; i++) b.append(k++ > 0 ? "," : "").append("{\"type\":\"").append(type).append("\",\"id\":\"").append(pre).append(esc(cs.get(i).id)).append("\",\"name\":\"").append(esc(cs.get(i).name)).append(skip ? "\",\"extra\":[{\"name\":\"skip\"}]}" : "\"}");
        if (cs.size() > n || loose) b.append(k++ > 0 ? "," : "").append("{\"type\":\"").append(type).append("\",\"id\":\"").append(pre).append("more\",\"name\":\"More\"").append(skip ? ",\"extra\":[{\"name\":\"skip\"}]}" : "}");
        return k;
    }
    private String catalog(String type, String catalogId, int skip) throws Exception {
        StringBuilder b = new StringBuilder("{\"metas\":[");
        if (type.equals("tv")) { List<Ch> l = catalogChannels(catalogId); int n = Math.min(MAX_CH, l.size()); for (int i = 0; i < n; i++) b.append(i > 0 ? "," : "").append(meta(l.get(i), null)); }
        else return vidCatalog(type.equals("series"), catalogId, skip);
        return b.append("],\"cacheMaxAge\":300}").toString();
    }
    /* 0 the name starts with the word (or a word of it does), 1 it holds it, -1 it does not */
    private static int rank(String name, String needle) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT); int at = n.indexOf(needle);
        if (at < 0) {   /* several words: the name must hold every one of them, in any order (the first word decides how high it ranks) */
            String[] w = needle.split("\\s+"); if (w.length < 2) return -1; int first = -1;
            for (String x : w) { if (x.isEmpty()) continue; int i = n.indexOf(x); if (i < 0) return -1; if (first < 0) first = i; }
            return first == 0 || (first > 0 && !Character.isLetterOrDigit(n.charAt(first - 1))) ? 0 : 1; }
        return at == 0 || !Character.isLetterOrDigit(n.charAt(at - 1)) ? 0 : 1;
    }
    private static final int MAX_FOUND = 3000, MAX_FOUND_V = 1000;   /* (the IPTV tab's search shows them all: it was 60) */
    /* a search for a word in the channels, the films or the series of the account (the categories it keeps: the adult ones stay out) */
    private final java.util.concurrent.atomic.AtomicLongArray searchGen = new java.util.concurrent.atomic.AtomicLongArray(3);   /* the newest search of each kind: older ones still scanning stop (typing sent one per letter and they piled up) */
    private String searchCatalog(String type, String query) throws Exception {
        final int gi = type.equals("tv") ? 0 : type.equals("movie") ? 1 : 2; final long mine = searchGen.incrementAndGet(gi); final String none = "{\"metas\":[],\"cacheMaxAge\":0}";
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT); StringBuilder b = new StringBuilder("{\"metas\":[");
        if (!needle.isEmpty()) {
            if (type.equals("tv")) {
                cats(); Set<String> kept = liveKept, raw = liveRaw; List<Ch> a = new ArrayList<>(), z = new ArrayList<>();
                int scan = 0; for (Ch c : liveAll().all) { if ((++scan & 1023) == 0 && searchGen.get(gi) != mine) return none; if (!shown(c.catId, kept, raw)) continue; int r = rank(c.name, needle); if (r == 0) a.add(c); else if (r == 1) z.add(c); }
                a.addAll(z); for (int i = 0; i < Math.min(MAX_FOUND, a.size()); i++) b.append(i > 0 ? "," : "").append(meta(a.get(i), null));
            } else {
                boolean series = type.equals("series"); if (series) serCats(); else vodCats(); Set<String> kept = series ? serKept : vodKept, raw = series ? serRaw : vodRaw;
                List<Integer> a = new ArrayList<>(), z = new ArrayList<>(); Kind kd = kind(series); if (kept == null || raw == null || kd == null) return b.append("],\"cacheMaxAge\":0}").toString();
                Lst ls = kd.lst; int ln = kd.size; for (int i = 0; i < ln && a.size() < MAX_FOUND_V; i++) { if ((i & 1023) == 0 && searchGen.get(gi) != mine) return none; if (!shown(ls.cat(i), kept, raw)) continue; int r = rank(ls.name(i), needle); if (r == 0) a.add(i); else if (r == 1 && z.size() < MAX_FOUND_V) z.add(i); }
                a.addAll(z); for (int i = 0; i < Math.min(MAX_FOUND_V, a.size()); i++) b.append(i > 0 ? "," : "").append(card(ls.get(a.get(i)), series));
            }
        }
        return b.append("],\"cacheMaxAge\":60}").toString();
    }
    private String stream(String id) {
        String first = src.ext(), second = first.equals("ts") ? "m3u8" : "ts";
        return "{\"streams\":[{\"url\":\"" + esc(src.url(id, first)) + "\",\"name\":\"IPTV\"},{\"url\":\"" + esc(src.url(id, second)) + "\",\"name\":\"IPTV (" + second + ")\"}]}";
    }
    private static String oneStream(String url, String ext) {
        if (url == null || url.isEmpty()) return "{\"streams\":[]}";
        return "{\"streams\":[{\"url\":\"" + esc(url) + "\",\"name\":\"IPTV\",\"title\":\"" + esc(ext == null || ext.isEmpty() ? "" : ext.toUpperCase(Locale.ROOT)) + "\"}]}";
    }
    private String filmStream(String id) throws Exception {
        Vid v = null; try { v = vodInfo(id); } catch (Exception e) { }   /* (its container; mp4 when the panel will not say) */
        String ext = v != null && !v.ext.isEmpty() ? v.ext : "mp4"; return oneStream(src.movieUrl(id, ext), ext);
    }
    /* "xt:s:<series>:<season>:<episode>" (the part after the prefix): that episode's address */
    private String episodeStream(String rest) throws Exception {
        String[] p = rest.split(":"); if (p.length < 3) return "{\"streams\":[]}";
        int season, num; try { season = Integer.parseInt(p[p.length - 2]); num = Integer.parseInt(p[p.length - 1]); } catch (NumberFormatException e) { return "{\"streams\":[]}"; }
        StringBuilder sid = new StringBuilder(); for (int i = 0; i < p.length - 2; i++) sid.append(i > 0 ? ":" : "").append(p[i]);
        Show s = show(sid.toString()); if (s == null) return "{\"streams\":[]}";
        for (Ep e : s.eps) if (e.season == season && e.num == num) return oneStream(src.episodeUrl(e.id, e.ext.isEmpty() ? "mp4" : e.ext), e.ext.isEmpty() ? "mp4" : e.ext);
        return "{\"streams\":[]}";
    }

    /* ---- subtitles for films and episodes, from Stremio's OpenSubtitles add-on (no key) ---- */
    private static final String NO_SUBS = "{\"subtitles\":[],\"cacheMaxAge\":0}";
    private String filmSubs(String id) {
        try { Vid v = vodInfo(id); if (v == null || v.name.isEmpty()) return NO_SUBS;
            return openSubs("movie", imdbId(false, v.name, !v.year.isEmpty() ? v.year : v.released)); }
        catch (Exception e) { return NO_SUBS; }
    }
    private String episodeSubs(String rest) {
        try { String[] p = rest.split(":"); if (p.length < 3) return NO_SUBS;
            int season = Integer.parseInt(p[p.length - 2]), num = Integer.parseInt(p[p.length - 1]);
            Show s = show(rest.substring(0, rest.length() - p[p.length - 2].length() - p[p.length - 1].length() - 2));
            if (s == null || s.info.name.isEmpty()) return NO_SUBS;
            String tt = imdbId(true, s.info.name, !s.info.year.isEmpty() ? s.info.year : s.info.released);
            return openSubs("series", tt.isEmpty() ? "" : tt + ":" + season + ":" + num); }
        catch (Exception e) { return NO_SUBS; }
    }
    private static String enc(String s) throws UnsupportedEncodingException { return java.net.URLEncoder.encode(s, "UTF-8"); }
    /* the IMDb id of a title in the account, asked of Cinemeta by name ("" not found) */
    private static String imdbId(boolean series, String name, String year) throws IOException {
        String title = cleanName(name); if (title.isEmpty()) return "";
        String j = new String(fetch(CINEMETA + "/catalog/" + (series ? "series" : "movie") + "/top/search=" + enc(title).replace("+", "%20") + ".json", 1_000_000), StandardCharsets.UTF_8);
        String tt = match(j, title, year(year));
        return tt.isEmpty() && series ? match(j, title, "") : tt;
    }
    static String OPEN_SUBS = "https://opensubtitles-v3.strem.io";
    /* the add-on's Arabic entries, passed on as they are: each TV downloads from strem.io itself */
    private static String openSubs(String type, String vid) throws IOException {
        if (vid.isEmpty()) return NO_SUBS;
        String j = new String(fetch(OPEN_SUBS + "/subtitles/" + type + "/" + vid + ".json", 4_000_000), StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{[^{}]*\\}").matcher(j);
        StringBuilder b = new StringBuilder("{\"subtitles\":["); int n = 0;
        while (n < 10 && m.find()) if (field(m.group(), "lang").equals("ara")) b.append(n++ > 0 ? "," : "").append(m.group());
        return b.append("],\"cacheMaxAge\":0}").toString();
    }
    private static byte[] fetch(String url, int max) throws IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(8000); c.setRequestProperty("User-Agent", "IptvSubs/1.0");
        try { if (c.getResponseCode() != 200) throw new IOException("status " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) { return read(in, max); } }
        finally { c.disconnect(); }
    }
    private static byte[] read(InputStream in, int max) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[4096];
        for (int n; (n = in.read(b)) > 0; ) { o.write(b, 0, n); if (o.size() > max) throw new IOException("too big"); }
        return o.toByteArray();
    }
    /* "/sub/<zip name>/<season>/<episode>.srt": the subtitle inside that zip, as UTF-8; null when there is none */
    private static byte[] subFile(String path) throws IOException {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^/sub/([A-Za-z0-9._-]+)/(\\d{1,4})/(\\d{1,5})\\.srt$").matcher(path);
        if (!m.matches()) return null;
        int season = Integer.parseInt(m.group(2)), ep = Integer.parseInt(m.group(3));
        java.util.regex.Pattern want = java.util.regex.Pattern.compile("(?i)(s0*" + season + "[ ._-]*e0*" + ep + "|\\b0*" + season + "x0*" + ep + ")(?!\\d)");
        byte[] zip = fetch("https://dl.subdl.com/subtitle/" + m.group(1) + ".zip", 8_000_000), only = null; int count = 0;
        try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.ISO_8859_1)) {
            for (java.util.zip.ZipEntry e; (e = z.getNextEntry()) != null; ) {
                if (!e.getName().toLowerCase(Locale.ROOT).endsWith(".srt")) continue;
                byte[] data = read(z, 4_000_000); count++;
                if (ep == 0 || want.matcher(e.getName()).find()) return utf8(data);
                only = data;
            }
        }
        return count == 1 ? utf8(only) : null;
    }
    /* many Arabic files are Windows-1256: anything that is not valid UTF-8 is read as that */
    private static byte[] utf8(byte[] d) throws IOException {
        try { StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(d)); return d; }
        catch (java.nio.charset.CharacterCodingException e) { return new String(d, "windows-1256").getBytes(StandardCharsets.UTF_8); }
    }

    /* ---- a film or episode opened by its IMDb id (Home's Cinemeta rows, the banner): found in the account by name and year ---- */
    /* a string field of the "meta" object itself (not of its cast, links or episodes) */
    static String top(String j, String key) {
        int i = j.indexOf("\"meta\""); if (i < 0) return ""; i = j.indexOf('{', i); if (i < 0) return "";
        int depth = 0; String last = null; boolean value = false;
        for (; i < j.length(); i++) { char c = j.charAt(i);
            if (c == '"') { StringBuilder s = new StringBuilder();
                for (i++; i < j.length() && j.charAt(i) != '"'; i++) { char d = j.charAt(i);
                    if (d == '\\' && i + 1 < j.length()) { d = j.charAt(++i);
                        if (d == 'u' && i + 4 < j.length()) { d = (char) Integer.parseInt(j.substring(i + 1, i + 5), 16); i += 4; }
                        else if (d == 'n' || d == 't' || d == 'r') d = ' '; }
                    s.append(d); }
                if (depth == 1) { if (value) { if (key.equals(last)) return s.toString(); value = false; } else last = s.toString(); } }
            else if (c == ':' && depth == 1) value = true;
            else if (c == ',' && depth == 1) value = false;
            else if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') { if (--depth == 0) break; }
        }
        return "";
    }
    /* 0 not this title, 1 the whole name is it, 2 it is once a year written after it is dropped */
    private static int sameTitle(String panel, String want) {
        String n = cleanName(panel), was;
        do { was = n; n = n.replaceFirst("(?i)[\\s._|-]+(4k|uhd|fhd|hd|1080p|720p|2160p)\\s*$", ""); } while (!n.equals(was));
        if (plain(n).equals(want)) return 1;
        return plain(n.replaceFirst("[\\s._|-]+(19|20)\\d{2}\\s*$", "")).equals(want) ? 2 : 0;
    }
    /* title hash (high half) and place in the list (low half), sorted: built once per list, then a lookup is instant */
    private static final class Idx { Lst lst; long[] keys; int n; }
    private final Idx[] idx = { new Idx(), new Idx() };
    private static final java.util.regex.Pattern QUALITY = java.util.regex.Pattern.compile("(?i)[\\s._|-]+(4k|uhd|fhd|hd|1080p|720p|2160p)\\s*$");
    private static final java.util.regex.Pattern YEAR_END = java.util.regex.Pattern.compile("[\\s._|-]+(19|20)\\d{2}\\s*$");
    private static String baseTitle(String panel) {
        String n = cleanName(panel), was;
        do { was = n; n = QUALITY.matcher(n).replaceFirst(""); } while (!n.equals(was));
        return n;
    }
    private static File idxFile(boolean series) {
        return ART_CACHE == null || ART_CACHE.getParentFile() == null ? null : new File(ART_CACHE.getParentFile(), series ? "titles-s.idx" : "titles-m.idx");
    }
    private static boolean loadIdx(Idx x, File f, Lst l) {
        if (f == null || !f.isFile() || l.stamp().isEmpty()) return false;
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
            if (!in.readUTF().equals("T1 " + l.stamp())) return false;
            int c = in.readInt(); if (c < 0 || c > l.size() * 2L) return false;
            byte[] b = new byte[c * 8]; in.readFully(b); long[] a = new long[c]; java.nio.ByteBuffer.wrap(b).asLongBuffer().get(a);
            x.keys = a; x.n = c; x.lst = l; return true;
        } catch (IOException e) { return false; }
    }
    private static void saveIdx(Idx x, File f) {
        if (f == null || x.lst.stamp().isEmpty()) return;
        File tmp = new File(f.getPath() + ".tmp"); java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(x.n * 8); b.asLongBuffer().put(x.keys, 0, x.n);
        try (DataOutputStream o = new DataOutputStream(new FileOutputStream(tmp))) { o.writeUTF("T1 " + x.lst.stamp()); o.writeInt(x.n); o.write(b.array()); }
        catch (IOException e) { tmp.delete(); return; }
        if (!tmp.renameTo(f)) tmp.delete();
    }
    private Idx titleIndex(boolean series, Lst l) {
        Idx x = idx[series ? 1 : 0];
        synchronized (x) {
            if (x.lst == l && x.keys != null) return x;
            File f = idxFile(series); if (loadIdx(x, f, l)) return x;
            int size = l.size(), c = 0; long[] a = new long[size * 2];
            for (int i = 0; i < size; i++) {
                String name = l.name(i); if (name == null) continue;
                String n = baseTitle(name), full = plain(n), noYear = plain(YEAR_END.matcher(n).replaceFirst(""));
                a[c++] = ((long) full.hashCode() << 32) | i;
                if (!noYear.equals(full)) a[c++] = ((long) noYear.hashCode() << 32) | i;
            }
            Arrays.sort(a, 0, c); x.keys = a; x.n = c; x.lst = l; saveIdx(x, f); return x;
        }
    }
    private Lst titles(boolean series) throws Exception {
        Lst l = src.vodList(series); if (l != null) return l;
        Kind k = kind(series); return k == null ? null : k.lst;
    }
    private void indexAll() {
        for (int s = 0; s < 2; s++) try { Lst l = titles(s == 1); if (l != null) titleIndex(s == 1, l); } catch (Exception e) { }
    }
    private List<Vid> findTitle(boolean series, String title, String y) throws Exception {
        List<Vid> out = new ArrayList<>(); String want = plain(title); if (want.isEmpty()) return out;
        if (series) serCats(); else vodCats(); Set<String> kept = series ? serKept : vodKept, raw = series ? serRaw : vodRaw;
        Lst now = titles(series); if (kept == null || raw == null || now == null) return out;
        Idx x = titleIndex(series, now); Lst l = x.lst; int h = want.hashCode();
        int j = Arrays.binarySearch(x.keys, 0, x.n, (long) h << 32); if (j < 0) j = -j - 1;
        for (; j < x.n && (int) (x.keys[j] >> 32) == h && out.size() < 5; j++) {
            int i = (int) x.keys[j]; String name = l.name(i); if (name == null || !shown(l.cat(i), kept, raw)) continue;
            int how = sameTitle(name, want); if (how == 0) continue;
            Vid v = l.get(i); String vy = year(!v.year.isEmpty() ? v.year : v.released);
            if (vy.isEmpty() && how == 2) { java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19|20)\\d{2}").matcher(name); while (m.find()) vy = m.group(); }
            if (!y.isEmpty() && !vy.isEmpty() && Math.abs(Integer.parseInt(y) - Integer.parseInt(vy)) > 1) continue;
            out.add(v);
        }
        return out;
    }
    private String[] imdbName(boolean series, String tt) throws Exception {
        if (!tt.matches("tt\\d+")) return null;
        String j = new String(fetch(CINEMETA + "/meta/" + (series ? "series" : "movie") + "/" + tt + ".json", 8_000_000), StandardCharsets.UTF_8);
        String y = year(top(j, "releaseInfo")); if (y.isEmpty()) y = year(top(j, "year")); if (y.isEmpty()) y = year(top(j, "released"));
        return new String[] { top(j, "name"), y };
    }
    private String imdbStream(boolean series, String id) throws Exception { return imdbStream0(series, id); }
    private String imdbStream0(boolean series, String id) throws Exception {
        String[] p = id.split(":"); StringBuilder b = new StringBuilder("{\"streams\":["); int n = 0;
        if (series && p.length != 3) return "{\"streams\":[],\"cacheMaxAge\":0}";
        String[] t = imdbName(series, p[0]);
        if (t != null) for (Vid v : findTitle(series, t[0], t[1])) {
            String url = "", ext = v.ext;
            if (series) {
                Show s = show(v.id); if (s == null) continue;
                for (Ep e : s.eps) if (e.season == Integer.parseInt(p[1]) && e.num == Integer.parseInt(p[2])) { ext = e.ext.isEmpty() ? "mp4" : e.ext; url = src.episodeUrl(e.id, ext); break; }
            } else {
                Vid info = null; try { if (ext.isEmpty()) info = vodInfo(v.id); } catch (Exception e) { }
                if (info != null && !info.ext.isEmpty()) ext = info.ext;
                if (ext.isEmpty()) ext = "mp4"; url = src.movieUrl(v.id, ext);
            }
            if (url == null || url.isEmpty()) continue;
            b.append(n++ > 0 ? "," : "").append("{\"url\":\"").append(esc(url)).append("\",\"name\":\"IPTV\",\"title\":\"").append(esc(v.name + "\n" + ext.toUpperCase(Locale.ROOT))).append("\"}");
        }
        return b.append("],\"cacheMaxAge\":0}").toString();
    }
    private String imdbSubs(boolean series, String id) {
        try { if (series && id.split(":").length != 3) return NO_SUBS;
            return openSubs(series ? "series" : "movie", id); }
        catch (Exception e) { return NO_SUBS; }
    }

    /* ---- sharper pictures from Cinemeta; the panel's own stay wherever it has none or cannot be reached ---- */
    private final Map<String, String[]> known = new java.util.concurrent.ConcurrentHashMap<>();   /* "m/<id>" -> name, year, the panel's picture */
    private static final Map<String, String[]> ART = new java.util.concurrent.ConcurrentHashMap<>();   /* "m|name|year" -> poster, backdrop ("" none) */
    private static boolean artLoaded;
    private static final java.util.regex.Pattern TAGS = java.util.regex.Pattern.compile("^\\s*(\\[[^\\]]*\\]\\s*)+"),
        LEAD = java.util.regex.Pattern.compile("^\\s*[A-Z0-9+]{1,6}(-[A-Z0-9+]+)*(\\s*\\|\\s*|\\s+-\\s+)"),
        BRACKETS = java.util.regex.Pattern.compile("[\\[(][^\\])]*[\\])]"), SPACES = java.util.regex.Pattern.compile("\\s+");
    static String cleanName(String n) {
        n = LEAD.matcher(TAGS.matcher(n).replaceFirst("")).replaceFirst("");
        return SPACES.matcher(BRACKETS.matcher(n).replaceAll(" ")).replaceAll(" ").trim();
    }
    private static synchronized void loadArt() {
        if (artLoaded) return; artLoaded = true; if (ART_CACHE == null || !ART_CACHE.isFile()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(ART_CACHE), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) { String[] p = l.split("\t", -1); if (p.length == 3) ART.put(p[0], new String[] { p[1], p[2] }); } }
        catch (IOException e) { }
    }
    private static synchronized void saveArt(String k, String[] a) {
        if (ART_CACHE == null) return;
        try (Writer w = new OutputStreamWriter(new FileOutputStream(ART_CACHE, true), StandardCharsets.UTF_8)) { w.write(k + "\t" + a[0] + "\t" + a[1] + "\n"); }
        catch (IOException e) { }
    }
    private static String field(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }
    /* the objects of the "metas" list, one string each (braces inside quoted text do not count) */
    private static List<String> metas(String j) {
        List<String> out = new ArrayList<>(); int i = j.indexOf("\"metas\""); if (i < 0) return out; int depth = 0, from = 0; boolean quoted = false;
        for (i = j.indexOf('[', i) + 1; i > 0 && i < j.length() && out.size() < 10; i++) { char c = j.charAt(i);
            if (quoted) { if (c == '\\') i++; else if (c == '"') quoted = false; }
            else if (c == '"') quoted = true;
            else if (c == '{') { if (depth++ == 0) from = i; }
            else if (c == '}') { if (--depth == 0) out.add(j.substring(from, i + 1)); }
            else if (c == ']' && depth == 0) break; }
        return out;
    }
    private static String plain(String s) {
        String t = s.toLowerCase(Locale.ROOT); StringBuilder b = new StringBuilder(t.length());
        for (int i = 0, c; i < t.length(); i += Character.charCount(c)) { c = t.codePointAt(i); int g = Character.getType(c);
            if (Character.isLetterOrDigit(c) || g == Character.LETTER_NUMBER || g == Character.OTHER_NUMBER) b.appendCodePoint(c); }
        return b.toString();
    }
    /* the IMDb id of the result that is this title: the same name and year, else the same name when no year is known, else the first of that year */
    private static String match(String json, String title, String y) {
        String byName = "", byYear = "";
        for (String m : metas(json)) {
            String id = field(m, "imdb_id"); if (id.isEmpty()) id = field(m, "id"); if (!id.matches("tt\\d+")) continue;
            boolean name = plain(field(m, "name")).equals(plain(title)), same = !y.isEmpty() && year(field(m, "releaseInfo")).equals(y);
            if (name && same) return id;
            if (name && byName.isEmpty()) byName = id;
            if (same && byYear.isEmpty()) byYear = id;
        }
        return y.isEmpty() ? byName : byYear;
    }
    /* poster and backdrop addresses of a title ("" none); null when Cinemeta could not be asked (asked again next time) */
    private static String[] art(String name, String year, boolean series) {
        String title = cleanName(name == null ? "" : name), y = year(year); if (!ART_ON || title.isEmpty()) return null;
        loadArt(); String k = (series ? "s|" : "m|") + title.toLowerCase(Locale.ROOT).replace('\t', ' ') + "|" + y; String[] a = ART.get(k); if (a != null) return a;
        try {
            String url = CINEMETA + "/catalog/" + (series ? "series" : "movie") + "/top/search=" + enc(title).replace("+", "%20") + ".json";
            String id = match(new String(fetch(url, 1_000_000), StandardCharsets.UTF_8), title, y);
            a = id.isEmpty() ? new String[] { "", "" } : new String[] { METAHUB + "/poster/medium/" + id + "/img", METAHUB + "/background/medium/" + id + "/img" };
            ART.put(k, a); saveArt(k, a); return a;
        } catch (Exception e) { return null; }
    }
    private Vid withArt(Vid v, boolean series) {
        String[] a = art(v.name, !v.year.isEmpty() ? v.year : v.released, series); if (a == null) return v;
        Vid c = new Vid(); c.id = v.id; c.name = v.name; c.catId = v.catId; c.ext = v.ext; c.rating = v.rating; c.year = v.year; c.plot = v.plot; c.genre = v.genre;
        c.cast = v.cast; c.director = v.director; c.runtime = v.runtime; c.trailer = v.trailer; c.released = v.released; c.added = v.added;
        c.image = a[0].isEmpty() ? v.image : a[0]; c.backdrop = a[1].isEmpty() ? v.backdrop : a[1];
        return c;
    }
    /* "/img/<p poster|b backdrop>/<m|s>/<id>.jpg": the picture's bytes; null when there is none */
    private byte[] picture(String path) throws Exception {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^/img/([pb])/([ms])/([A-Za-z0-9_-]+)\\.jpg$").matcher(path);
        if (!m.matches()) return null;
        boolean back = m.group(1).equals("b"), series = m.group(2).equals("s"); String[] t = known.get(m.group(2) + "/" + m.group(3));
        if (t == null) {   /* the app kept the address from an earlier run: the title is looked for in the whole list */
            Kind k = kind(series); if (k == null || k.lst == null) return null;
            for (int i = 0; i < k.size && t == null; i++) { Vid v = k.lst.get(i); if (v.id.equals(m.group(3))) t = new String[] { v.name, year(!v.year.isEmpty() ? v.year : v.released), v.image }; }
            if (t == null) return null;
        }
        String[] a = art(t[0], t[1], series); String found = a == null ? "" : a[back ? 1 : 0];
        if (!found.isEmpty()) try { return fetch(found, 6_000_000); } catch (IOException e) { }
        return t[2].startsWith("http") ? fetch(t[2], 6_000_000) : null;
    }

    /* ---- HTTP ---- */
    private void serve(Socket s) {
        try { s.setSoTimeout(15000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String req = in.readLine(); if (req == null) return; for (String h; (h = in.readLine()) != null && !h.isEmpty(); ) { }
            String[] p = req.split(" "); String path = p.length > 1 ? p[1] : "/"; int q = path.indexOf('?'); if (q >= 0) path = path.substring(0, q);
            if (path.startsWith("/sub/")) {
                byte[] sub = null; int subCode = 460;   /* 460 no file for it, 461 the site refused, 462 no connection, 463 bad file */
                try { sub = subFile(path); }
                catch (java.net.SocketTimeoutException | java.net.ConnectException | java.net.UnknownHostException | javax.net.ssl.SSLException e) { subCode = 462; }
                catch (Exception e) { subCode = String.valueOf(e.getMessage()).startsWith("status ") ? 461 : 463; }
                OutputStream o = s.getOutputStream();
                o.write(("HTTP/1.1 " + (sub != null ? "200 OK" : subCode + " Error") + "\r\nContent-Type: application/x-subrip; charset=utf-8\r\nContent-Length: " + (sub != null ? sub.length : 0) + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                if (sub != null) o.write(sub); o.flush(); return;
            }
            if (path.startsWith("/img/")) {
                byte[] img = null; try { img = picture(path); } catch (Exception e) { }
                OutputStream o = s.getOutputStream();
                String type = img != null && img.length > 4 && img[0] == (byte) 0x89 ? "image/png" : "image/jpeg";
                o.write(("HTTP/1.1 " + (img != null ? "200 OK" : "404 Error") + "\r\nContent-Type: " + type + "\r\nContent-Length: " + (img != null ? img.length : 0) + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                if (img != null) o.write(img); o.flush(); return;
            }
            int code = 200; String body;
            try { body = route(path); if (body == null) { code = 404; body = "{\"err\":\"not found\"}"; } }
            catch (Exception e) { code = 502; body = "{\"err\":\"the server did not answer\"}"; }
            byte[] bb = body.getBytes(StandardCharsets.UTF_8); OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 " + code + (code == 200 ? " OK" : " Error") + "\r\nContent-Type: application/json; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + bb.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(bb); out.flush();
        } catch (IOException e) { } finally { try { s.close(); } catch (IOException e) { } }
    }
    String route(String path) throws Exception {
        if (path.equals("/manifest.json")) return manifest();
        String[] seg = path.split("/"); if (seg.length < 4 || !seg[0].isEmpty()) return null;   /* "", resource, type, id[, extra].json */
        String type = seg[2]; if (!type.equals("tv") && !type.equals("movie") && !type.equals("series")) return null;
        String id = dec(seg[3]); if (id.endsWith(".json")) id = id.substring(0, id.length() - 5);
        switch (seg[1]) {
            case "catalog": {
                if (id.endsWith("_search")) { String q = ""; if (seg.length > 4) { String e = dec(seg[4]); if (e.endsWith(".json")) e = e.substring(0, e.length() - 5); for (String part : e.split("&")) if (part.startsWith("search=")) q = part.substring(7); }
                    return searchCatalog(type, q); }
                int skip = 0; if (seg.length > 4) { String e = dec(seg[4]); if (e.endsWith(".json")) e = e.substring(0, e.length() - 5); for (String part : e.split("&")) if (part.startsWith("skip=")) try { skip = Math.max(0, Integer.parseInt(part.substring(5).trim())); } catch (NumberFormatException x) { } }
                return catalog(type, id, skip); }
            case "subtitles":
                if (id.startsWith("tt") && !type.equals("tv")) return imdbSubs(type.equals("series"), id);
                if (type.equals("movie")) return id.startsWith(MOVIE_PREFIX) ? filmSubs(id.substring(MOVIE_PREFIX.length())) : null;
                if (type.equals("series")) return id.startsWith(SERIES_PREFIX) ? episodeSubs(id.substring(SERIES_PREFIX.length())) : null;
                return null;
            case "stream":
                if (id.startsWith("tt") && !type.equals("tv")) return imdbStream(type.equals("series"), id);
                if (type.equals("movie")) return id.startsWith(MOVIE_PREFIX) ? filmStream(id.substring(MOVIE_PREFIX.length())) : null;
                if (type.equals("series")) return id.startsWith(SERIES_PREFIX) ? episodeStream(id.substring(SERIES_PREFIX.length())) : null;
                return id.startsWith(PREFIX) ? stream(id.substring(PREFIX.length())) : null;
            case "meta": {
                if (type.equals("movie")) { if (!id.startsWith(MOVIE_PREFIX)) return null; Vid v = vodInfo(id.substring(MOVIE_PREFIX.length())); return v == null ? null : "{\"meta\":" + filmMeta(withArt(v, false)) + "}"; }
                if (type.equals("series")) { if (!id.startsWith(SERIES_PREFIX)) return null; Show s = show(id.substring(SERIES_PREFIX.length())); if (s == null) return null; Show t = new Show(); t.info = withArt(s.info, true); t.eps = s.eps; return "{\"meta\":" + seriesMeta(t) + "}"; }
                if (!id.startsWith(PREFIX)) return null; String sid = id.substring(PREFIX.length());
                for (Ch c : liveAll().all) if (c.id.equals(sid)) return "{\"meta\":" + meta(c, null) + "}"; return null; }
            default: return null;
        }
    }
    private static String dec(String s) { try { return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); } catch (Exception e) { return s; } }
}
