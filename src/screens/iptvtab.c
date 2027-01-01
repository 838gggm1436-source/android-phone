#include "ui/glass.h"
/* The IPTV tab, beside Home, Library and Discover: everything the IPTV account offers in one place. Three buttons choose
   what to browse (Live TV, Movies, Series); under them, one chip per catalog the account has of that kind (its categories,
   all of them, the row scrolls); under those, the chosen catalog as a grid. OK on a channel plays it (the line-up is the
   grid, so Up/Down zaps within the catalog); OK on a film or a series opens its title page as anywhere. The account's films
   and series are in no other list of the app (core/stremio.c keeps them off Home and Discover). */
#include "screens/board.h"
#include "screens/iptvtab.h"
#include "core/keys.h"
#include "core/i18n.h"
#include "core/iptv.h"
#include "core/store.h"
#include "core/theme.h"
#include "core/live.h"
#include "ui/groups.h"
#include "ui/chedit.h"
#include "ui/shared.h"
#include "ui/gfx.h"
#include "ui/text.h"
#include "ui/img.h"
#include "ui/widgets.h"
#include "ui/icon.h"
#include <SDL2/SDL.h>
#include <ctype.h>
#include "ui/sound.h"
#include "core/hit.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#ifdef SB_PHONE
#include "phone/phone.h"
extern void (*phKeyboardGone)(void);
#endif

#define NTYPE 3                       /* Live TV only: films and series are not offered in this fork */
#define MAXKEEP 3000                 /* titles kept of one catalog (the rest: Search) */
#define PAGEN 100                     /* a page of a film or series catalog */
#define MAXC 1000                      /* a type's catalogs: the addon offers at most 500 and a "More" */
#define MAXTITLES 100000              /* titles asked of one catalog (the addon answers with all it has) */
#define TOP_Y 108.0f                  /* the type buttons */
#define BTN_H 56.0f
#define CHIP_Y 176.0f                 /* the catalog chips */
#define CHIP_H 60.0f
#define GRID_TOP 262.0f
#define MARGIN 62.0f
#define SBTN_W 330.0f                 /* the Search button, left of the chips */
#define CHIPS_X 48.0f                 /* where the chips row starts (the Search pill is gone from this tab) */
static const char *TY[NTYPE] = { "tv", "movie", "series" };
static const char *TY_LB[NTYPE] = { "Live TV", "Movies", "Series" };
static const char *TY_IC[NTYPE] __attribute__((unused)) = { "lib_all" };

/* the grid's shape per type: posters (films, series) or channel tiles */
typedef struct { int cols; float w, h, step, rowh; } Geo;
static const Geo GEO[NTYPE] = { { 6, 288, 176, 312, 232 }, { 7, 232, 348, 256, 428 }, { 7, 232, 348, 256, 428 } };

static struct {
  int built, type, zone;              /* zone: 0 the type buttons, 1 the catalog chips, 2 the grid, 3 the Search button */
  int bi, ci, idx;                    /* the focused button, chip, card */
  CatalogDef defs[NTYPE][MAXC]; int nd[NTYPE]; int sel[NTYPE]; /* each type's catalogs and the one chosen in it */
  ItemList items; int have;           /* the chosen catalog's titles (have: they are in) */
  unsigned gen; int loading, failed, paging, more, skipAt; int cnt[6]; double cntAt, pageAt;  /* gen: the answer being waited for (an older one that comes late is dropped) */
  int ready;                          /* the account's addon was in at the last look (to notice it arriving or leaving) */
  Tween chipX, gridY; Timer1 gridIn; Nudge nudge;
  int pendType, pendCat; double pendAt;   /* a kind or a catalog picked with the keys: asked for once the keys rest (a panel is not asked at every press); -1 none */
  int layType, layN;                  /* what the chips were last laid out for (laid out again only when it changes) */
  int *view, nv, vcap; char q[48]; int kb, sMode, sPend; double sAt;   /* sMode: the grid shows the whole account's answer to the words typed (not one catalog); sPend: a search waiting for the typing to rest (at sAt) */
  /* Search: the channels whose name holds every word typed (view: their places in items), the typed words, the keyboard open */
  float cx[MAXC + 1];                 /* the chips' left edges and the row's width, as laid out for the type shown */
} Z;

static Tween focusT; static int focusAt = -1; /* New UI: the focused card's rise, 0..1 */
static const Geo *geo(void) { return &GEO[Z.type]; }
static int ncat(void) { return Z.nd[Z.type]; }
/* Appearance > Live TV layout: "list" shows Live TV like a satellite receiver (categories in one column, channels in another) */
#define LROWS 12
#define LRH 72.0f
#define LTOP 188.0f
#ifdef SB_PHONE
static int classic(void) { return 0; }   /* the phone and tablet have one touch layout */
#else
static int classic(void) { return Z.type == 0 && !strcmp(store_get("tvLayout", "grid"), "list"); }
#endif
#define NV (Z.nv)
#define VIT(i) (Z.items.items[Z.view[(i)]])
static float col_x(int c) { float x = MARGIN + c * geo()->step; return app_rtl() ? SB_W - x - geo()->w : x; }

static GMenu GM;
static ChEdit CE;
/* ---- the data ---- */
#define RECENT 0   /* Live TV's first two categories are made here: Recent, then Favorites */
#define FAV 1
static void defs_arrange(int t) { /* a kind's categories in the viewer's order, the hidden ones left out (Recent and Favorites stay first) */
  int first = t == 0 ? 2 : 0, n = Z.nd[t] - first; if (n > GM_MAX) n = GM_MAX; if (n <= 0) return;
  CatalogDef *c = malloc(sizeof *c * (size_t)n); if (!c) return; memcpy(c, &Z.defs[t][first], sizeof *c * (size_t)n);
  static const char *nm[GM_MAX]; static int ord[GM_MAX]; int was = gm_type; gm_type = t;
  for (int i = 0; i < n; i++) nm[i] = c[i].title; gm_order(nm, n, ord);
  int k = first; for (int i = 0; i < n; i++) if (!gm_hidden(c[ord[i]].title)) Z.defs[t][k++] = c[ord[i]];
  if (t && k < 2) { memcpy(Z.defs[t], c, sizeof *c * (size_t)n); k = n; } /* (another account's hidden names: never an empty row) */
  Z.nd[t] = k; gm_type = was; free(c); }
static void defs_load(void) {
  int had = Z.nd[0]; static char was[NTYPE][96];
  for (int t = 0; t < NTYPE; t++) snprintf(was[t], 96, "%s", Z.sel[t] < Z.nd[t] ? Z.defs[t][Z.sel[t]].title : "");
  for (int t = 0; t < NTYPE; t++) { Z.nd[t] = sb_iptv_defs(TY[t], Z.defs[t], MAXC - 2);
    if (t == 0 && Z.nd[0] > 0) {   /* both keep the first catalog's address, which the search uses */
      memmove(&Z.defs[0][2], &Z.defs[0][0], sizeof(CatalogDef) * (size_t)Z.nd[0]); Z.defs[0][RECENT] = Z.defs[0][2]; Z.defs[0][FAV] = Z.defs[0][2];
      snprintf(Z.defs[0][RECENT].title, sizeof Z.defs[0][0].title, "%s", T("Recent"));
      snprintf(Z.defs[0][FAV].title, sizeof Z.defs[0][0].title, "%s", T("Favorites")); Z.defs[0][RECENT].skip = Z.defs[0][FAV].skip = 0; Z.nd[0] += 2; }
    defs_arrange(t);
    if (Z.sel[t] >= Z.nd[t]) Z.sel[t] = 0; }
  if (!had && Z.nd[0] > 2) Z.sel[0] = 2;
  for (int t = 0; t < NTYPE; t++) { if (!was[t][0]) continue; int at = -1; for (int i = 0; i < Z.nd[t]; i++) if (!strcmp(Z.defs[t][i].title, was[t])) { at = i; break; }
    if (at >= 0) Z.sel[t] = at; else { Z.sel[t] = t == 0 && Z.nd[0] > 2 ? 2 : 0; if (t == Z.type) Z.have = 0; } }
  Z.ready = iptv_channels_ready();
}
static int has_ci(const char *h, const char *n, size_t nl) {
  for (; *h; h++) { size_t i = 0; while (i < nl && h[i] && ((h[i] | 32) == (n[i] | 32) || h[i] == n[i])) i++; if (i == nl) return 1; } return 0; }
static void arrange_view(void) { /* a category's channels: the viewer's order, the hidden ones left out */
  if (Z.sMode || Z.type != 0 || Z.sel[0] < FAV || Z.nv <= 0) return;
  const char **ids = malloc(sizeof *ids * (size_t)Z.nv); int *ord = malloc(sizeof(int) * (size_t)Z.nv), *old = malloc(sizeof(int) * (size_t)Z.nv);
  if (ids && ord && old) { for (int i = 0; i < Z.nv; i++) { old[i] = Z.view[i]; ids[i] = Z.items.items[old[i]].id; }
    int m = ch_apply(Z.sel[0] == FAV ? "Favorites" : Z.defs[0][Z.sel[0]].title, ids, Z.nv, ord, NULL); for (int i = 0; i < m; i++) Z.view[i] = old[ord[i]]; Z.nv = m; }
  free(ids); free(ord); free(old); }
static void refilter(void) {   /* the channels of the catalog whose name holds every word of the query (none typed: all) */
  if (Z.items.n > Z.vcap) { int *v = realloc(Z.view, sizeof(int) * (size_t)Z.items.n); if (!v) { Z.nv = 0; return; } Z.view = v; Z.vcap = Z.items.n; }
  Z.nv = 0;
  for (int i = 0; i < Z.items.n; i++) { int ok = 1; const char *w = Z.sMode ? "" : Z.q;
    while (*w && ok) { while (*w == ' ') w++; if (!*w) break; const char *e = w; while (*e && *e != ' ') e++; if (!has_ci(Z.items.items[i].name, w, (size_t)(e - w))) ok = 0; w = e; }
    if (ok) Z.view[Z.nv++] = i; }
  arrange_view();
  if (Z.idx >= Z.nv) Z.idx = Z.nv ? Z.nv - 1 : 0;
}
static void on_catalog(ItemList *l, int cached, void *ud) {
  (void)cached; if (!l) return;
  if ((unsigned)(uintptr_t)ud != Z.gen) { itemlist_free(l); return; }   /* not the one waited for any more */
  itemlist_clear(&Z.items); Z.items = *l; free(l); Z.have = 1; Z.loading = 0; Z.failed = Z.items.total < 0;
  Z.paging = 0; Z.skipAt = Z.items.n; Z.more = !Z.sMode && ncat() && Z.defs[Z.type][Z.sel[Z.type]].skip && Z.items.n >= PAGEN;
  refilter();
  timer_start(&Z.gridIn, 0.42f);
}
static int type_ready(void) { return Z.type == 0 || Z.cnt[Z.type] >= 0; }   /* a film or series list is on the device (downloaded once, the first time) */
static void on_page(ItemList *l, int more, void *ud) {   /* a further page: added at the end */
  if ((unsigned)(uintptr_t)ud != Z.gen) { if (l) itemlist_free(l); return; }
  Z.paging = 0; if (!l) { Z.pageAt = app_now() + 4; return; }
  int got = l->n;
  if (got > 0) { Item *a = realloc(Z.items.items, sizeof(Item) * (size_t)(Z.items.n + got));
    if (a) { memcpy(a + Z.items.n, l->items, sizeof(Item) * (size_t)got); Z.items.items = a; Z.items.n += got; Z.skipAt += l->total > got ? l->total : got; } else got = 0; }
  itemlist_free(l); if (!got || more == 0 || Z.items.n >= MAXKEEP) Z.more = 0; refilter();
}
static void page_more(void) {
  if (!ncat() || Z.sMode || Z.paging || !Z.more || Z.items.n >= MAXKEEP) return;
  const CatalogDef *d = &Z.defs[Z.type][Z.sel[Z.type]]; Z.paging = 1; sb_catalog_page(d, Z.skipAt, on_page, (void *)(uintptr_t)Z.gen); }
static void request(void) {
  Z.sMode = 0; Z.gen++; itemlist_clear(&Z.items); memset(&Z.items, 0, sizeof Z.items); Z.have = 0; Z.failed = 0; Z.idx = 0; Z.nv = 0; tween_set(&Z.gridY, 0);
  Z.paging = Z.more = Z.skipAt = 0; if (!ncat() || !type_ready()) { Z.loading = 0; return; }
  if (Z.type == 0 && Z.sel[0] <= FAV) { ItemList fp; memset(&fp, 0, sizeof fp); if (Z.sel[0] == RECENT) live_recent(&fp); else live_pins(&fp); Z.items = fp; Z.have = 1; Z.loading = 0; refilter(); timer_start(&Z.gridIn, 0.42f); return; }
  Z.loading = 1; { const CatalogDef *d = &Z.defs[Z.type][Z.sel[Z.type]]; sb_catalog_url(d->url, d->type, d->skip ? PAGEN : MAXTITLES, on_catalog, (void *)(uintptr_t)Z.gen); } /* (the whole catalog: the plain call kept only its first titles) */
}

/* ---- the chips ---- */
static float chip_w0(int i) { return text_width(Z.defs[Z.type][i].title, 24, 600, 0) + 52; }   /* measured once per layout */
static void chips_layout(void) {
  float x = 0; for (int i = 0; i < ncat(); i++) { Z.cx[i] = x; x += chip_w0(i) + 12; } Z.cx[ncat()] = x > 12 ? x - 12 : 0; Z.layType = Z.type; Z.layN = ncat();
}
static float chip_w(int i) { return (i + 1 < ncat() ? Z.cx[i + 1] - 12 : Z.cx[ncat()]) - Z.cx[i]; }   /* from the layout: drawing never measures text for 500 chips a frame */
static void chips_scroll(void) { /* the focused chip (or the chosen one) kept in view */
  if (Z.layType != Z.type || Z.layN != ncat()) chips_layout(); int i = Z.zone == 1 ? Z.ci : Z.sel[Z.type]; float view = SB_W - CHIPS_X - 48.0f, want = 0;
  if (ncat() && i >= 0 && i < ncat()) { float l = Z.cx[i], r = l + chip_w(i); float cur = -Z.chipX.to; want = cur; if (l < cur) want = l; else if (r > cur + view) want = r - view; if (want < 0) want = 0; if (Z.cx[ncat()] - want < view) want = Z.cx[ncat()] - view > 0 ? Z.cx[ncat()] - view : 0; }
  tween_to(&Z.chipX, -want, 0.28f, EASE_OUT);
}

/* ---- focus ---- */
static void paint(void) { chips_scroll(); int row = Z.zone == 2 ? Z.idx / geo()->cols : 0; tween_to(&Z.gridY, -row * geo()->rowh, 0.32f, EASE_OUT); }
static void choose_type(int t) { if (t == Z.type && (Z.have || Z.loading)) return; Z.q[0] = 0; Z.sPend = 0; Z.type = t; Z.ci = Z.sel[t]; request(); paint(); }
static void choose_cat(int c) { if (c == Z.sel[Z.type] && (Z.have || Z.loading) && !Z.sMode) return; Z.q[0] = 0; Z.sMode = 0; Z.sPend = 0; Z.sel[Z.type] = c; request(); paint(); }
static void later_type(int t) { Z.pendType = t; Z.pendCat = -1; Z.pendAt = app_now() + 0.3; }
static void later_cat(int c) { Z.pendCat = c; Z.pendType = -1; Z.pendAt = app_now() + 0.3; }
void iptvtab_from_bar(void) { Z.zone = 0; Z.bi = Z.type; Z.ci = Z.sel[Z.type]; paint(); } /* (no type buttons any more: the catalog chips, or the grid when there is one catalog) */
static void kb_show(int on);
static void enter(const void *p) {
  (void)p; if (Z.kb) kb_show(0); Z.kb = 0; defs_load(); int first = !Z.built; Z.built = 1; Z.pendType = Z.pendCat = -1;
  if (first) { for (int i = 0; i < 6; i++) Z.cnt[i] = -1; { int c[6]; if (iptv_configured() && iptv_plat_counts(c)) for (int i = 0; i < 6; i++) Z.cnt[i] = c[i]; } Z.type = 0; for (int t = 0; t < NTYPE; t++) if (Z.nd[t]) { Z.type = t; break; } Z.zone = 0; Z.bi = Z.type; Z.ci = Z.sel[Z.type]; }
  bg_clear(); if (first || !Z.have) request(); else timer_start(&Z.gridIn, 0.3f);
  chips_layout(); tween_set(&Z.chipX, 0); paint(); tween_set(&Z.gridY, Z.gridY.to);
}
static const Item *focused(void) { return Z.zone == 2 && !Z.kb && Z.idx >= 0 && Z.idx < Z.nv ? &VIT(Z.idx) : NULL; }
static int search_url(char *out, size_t cap, const char *q) {   /* the account's own search (the IPTV addon's xt_search), asked of the same server as the catalogs */
  if (!ncat()) return 0; const char *u = Z.defs[Z.type][0].url, *c = strstr(u, "/catalog/"); if (!c) return 0; const char *j = strstr(c, ".json"), *tail = j ? j + 5 : "";
  char enc[200]; size_t n = 0; for (const unsigned char *p = (const unsigned char *)q; *p && n + 4 < sizeof enc; p++) { if (isalnum(*p) || *p == '-' || *p == '_' || *p == '.' || *p == '~') enc[n++] = (char)*p; else n += (size_t)snprintf(enc + n, 4, "%%%02X", *p); } enc[n] = 0;
  { static const char *const SP[3] = { "xt_", "xtm_", "xts_" }; snprintf(out, cap, "%.*s/catalog/%s/%ssearch/search=%s.json%s", (int)(c - u), u, TY[Z.type], SP[Z.type], enc, tail); } return 1; }
static void search_go(void) {   /* the typing rested: no words, the catalog again; words, every channel of the account that holds them all */
  Z.sPend = 0; char url[700];
  if (!Z.q[0] || !type_ready() || !search_url(url, sizeof url, Z.q)) { if (Z.sMode) { Z.sMode = 0; request(); } return; }
  Z.sMode = 1; Z.gen++; Z.loading = 1; Z.failed = 0; sb_catalog_url(url, TY[Z.type], MAXTITLES, on_catalog, (void *)(uintptr_t)Z.gen); }
#ifdef SB_PHONE
static void kb_gone(void) { Z.kb = 0; Z.zone = Z.nv ? 2 : 0; }
extern void phone_keyboard_plain(void);
static void kb_show(int on) { if (on) { phKeyboardGone = kb_gone; phone_keyboard_plain(); } else phone_keyboard(0); }
#else
static void kb_show(int on) { if (on) SDL_StartTextInput(); else SDL_StopTextInput(); }
#endif
__attribute__((unused)) static void kb_open(void) { Z.kb = 1; Z.zone = 3; kb_show(1); }   /* the system keyboard: the one the viewer chose, as in Search */
static void kb_close(void) { if (Z.kb) kb_show(0); Z.kb = 0; Z.zone = Z.nv ? 2 : 0; if (!Z.zone) Z.bi = NTYPE; }
static void search_open(void) { Z.pendType = Z.pendCat = -1; if (Z.type != 0) choose_type(0); if (ncat()) kb_open(); } /* channels only */
static void leave(void) { if (Z.zone == 3) Z.zone = 0; ce_close(&CE); GM.mode = GM.holding = 0; if (Z.kb) { kb_show(0); Z.kb = 0; } }
static void text(const char *u) {   /* what the system keyboard types: the words of the search ("\b" a backspace) */
  if (!Z.kb || !u) return; size_t n = strlen(Z.q);
  if (!strcmp(u, "\b")) { while (n && ((unsigned char)Z.q[n - 1] & 0xc0) == 0x80) n--; if (n) n--; Z.q[n] = 0; }
  else { size_t l = strlen(u); if (n + l + 1 >= sizeof Z.q) return; memcpy(Z.q + n, u, l + 1); }
  Z.idx = 0; refilter(); tween_set(&Z.gridY, 0); Z.sPend = 1; Z.sAt = app_now() + 0.5; }
int iptvtab_row_items(const char *id, const Item **row) {
  static Item *a; if (!Z.have || !NV) return 0; Item *g = realloc(a, sizeof *g * (size_t)NV); if (!g) return 0; a = g; /* (as shown: Up / Down in the player goes this way) */
  for (int i = 0; i < NV; i++) a[i] = VIT(i); for (int i = 0; i < NV; i++) if (!strcmp(a[i].id, id)) { *row = a; return NV; } return 0;
}
static int key_classic(int k) {
  if (Z.zone == 1) {
    if (k == K_UP) { if (Z.ci > 0) { Z.ci--; sound_play(SND_FILTER); later_cat(Z.ci); } else { Z.zone = 0; Z.bi = NTYPE; } }
    else if (k == K_DOWN) { if (Z.ci < ncat() - 1) { Z.ci++; sound_play(SND_FILTER); later_cat(Z.ci); } else nudge_start(&Z.nudge, k); }
    else if (k == K_RIGHT || k == K_OK) { if (Z.pendCat >= 0) { int c = Z.pendCat; Z.pendCat = -1; choose_cat(c); } if (Z.nv) Z.zone = 2; else nudge_start(&Z.nudge, k); }
    else if (k == K_BACK) return 0;
    else nudge_start(&Z.nudge, k);
  } else {
    if (k == K_UP) { if (Z.idx > 0) Z.idx--; else { Z.zone = 0; Z.bi = Z.sMode ? NTYPE : Z.type; } }
    else if (k == K_DOWN) { if (Z.idx < Z.nv - 1) Z.idx++; else nudge_start(&Z.nudge, k); }
    else if (k == K_CH_UP) { Z.idx = Z.idx > LROWS ? Z.idx - LROWS : 0; }
    else if (k == K_CH_DOWN) { if (Z.nv) Z.idx = Z.idx + LROWS < Z.nv ? Z.idx + LROWS : Z.nv - 1; }
    else if (k == K_LEFT || k == K_BACK) { if (ncat() > 1) { Z.zone = 1; Z.ci = Z.sel[Z.type]; } else if (k == K_BACK) return 0; else nudge_start(&Z.nudge, k); }
  }
  paint(); return 1;
}
static void edit_channels(void) {
  if (Z.ci != Z.sel[0] || !Z.have || Z.sMode || Z.loading || !Z.items.n) { toast(T("Loading\xe2\x80\xa6"), 1600, NULL); return; }
  int n = Z.items.n; const char **ids = malloc(sizeof *ids * (size_t)n), **nm = malloc(sizeof *nm * (size_t)n);
  if (ids && nm) { for (int i = 0; i < n; i++) { ids[i] = Z.items.items[i].id; nm[i] = Z.items.items[i].name; } ce_open(&CE, Z.ci == FAV ? "Favorites" : Z.defs[0][Z.ci].title, ids, nm, n); }
  free(ids); free(nm); }
static int key(int k) {
  if (CE.open) { if (ce_key(&CE, k)) { refilter(); Z.idx = 0; paint(); } return 1; }
  int cols = geo()->cols;
  if (Z.kb) { /* the system keyboard types (text()): OK or Down is done, Backspace a letter (none left: done), Up leaves */
    if (k == K_OK || k == K_DOWN) kb_close();
    else if (k == K_BACK) { size_t n = strlen(Z.q); if (n) { text("\b"); } else kb_close(); }
    else if (k == K_UP) { kb_close(); Z.zone = 0; }
    paint(); return 1; }
  if (GM.mode) { int r = gm_key(&GM, k); if (r == 2) edit_channels(); else if (r) { defs_load(); if (!Z.have) request(); Z.ci = Z.sel[Z.type]; chips_layout(); paint(); } return 1; }
  GM.holding = 0;
  if (k == K_BACK && Z.type == 0 && (Z.sMode || Z.sPend)) { Z.q[0] = 0; Z.sPend = 0; Z.zone = ncat() > 1 ? 1 : 0; Z.bi = 0; Z.ci = Z.sel[0]; request(); paint(); return 1; }
  if (k == K_OK && Z.zone == 1) { GM.holding = 1; GM.holdAt = app_now(); return 1; } /* (a tap or a hold: decided in tick) */
  if (classic() && ncat() && Z.zone == 0 && Z.bi == NTYPE && k != K_BACK) { /* Search, at the head of the categories */
    if (k == K_OK) { search_open(); return 1; }
    if (k == K_UP) Z.bi = Z.type;
    else if (k == K_DOWN && !Z.sMode) { Z.zone = 1; Z.ci = 0; later_cat(0); }
    else if ((k == K_DOWN || k == K_RIGHT) && Z.nv) Z.zone = 2;
    else nudge_start(&Z.nudge, k);
    paint(); return 1; }
  if (classic() && Z.zone) return key_classic(k);
  if (Z.zone == 0) {
    if (k == K_RIGHT) { if (Z.bi < NTYPE - 1) { Z.bi++; sound_play(SND_FILTER); later_type(Z.bi); } else nudge_start(&Z.nudge, k); }
    else if (k == K_LEFT) { if (Z.bi == NTYPE) { Z.bi = Z.type; sound_play(SND_FILTER); } else if (Z.bi > 0) { Z.bi--; sound_play(SND_FILTER); later_type(Z.bi); } else if (Z.type == 0 && Z.pendType <= 0 && !classic()) { Z.bi = NTYPE; sound_play(SND_FILTER); } else nudge_start(&Z.nudge, k); }
    else if (k == K_UP) { topnav_focus(); return 1; }
    else if (k == K_OK && Z.bi == NTYPE) { search_open(); return 1; }
    else if (k == K_DOWN && Z.bi == NTYPE && Z.sMode && Z.nv) Z.zone = 2;
    else if (k == K_DOWN || k == K_OK) { if (Z.pendType >= 0) { int t = Z.pendType; Z.pendType = -1; choose_type(t); } if (ncat() > 1) { Z.zone = 1; Z.ci = Z.sel[Z.type]; } else if (Z.nv) { Z.zone = 2; } else nudge_start(&Z.nudge, k); }
    else if (k == K_BACK) return 0;
    paint(); return 1; }
  if (Z.zone == 1) {
    if (k == K_RIGHT) { if (Z.ci < ncat() - 1) { Z.ci++; sound_play(SND_FILTER); later_cat(Z.ci); } else nudge_start(&Z.nudge, k); }
    else if (k == K_LEFT) { if (Z.ci > 0) { Z.ci--; sound_play(SND_FILTER); later_cat(Z.ci); } else nudge_start(&Z.nudge, k); }
    else if (k == K_UP) { Z.zone = 0; sound_play(SND_FILTER); }
    else if (k == K_DOWN || k == K_OK) { if (Z.pendCat >= 0) { int c = Z.pendCat; Z.pendCat = -1; choose_cat(c); } if (Z.nv) Z.zone = 2; else nudge_start(&Z.nudge, k); }
    else if (k == K_BACK) return 0;
    paint(); return 1; }
  if (k == K_RIGHT) { if (Z.idx % cols < cols - 1 && Z.idx < Z.nv - 1) Z.idx++; else nudge_start(&Z.nudge, k); }
  else if (k == K_LEFT) { if (Z.idx % cols > 0) Z.idx--; else nudge_start(&Z.nudge, k); }
  else if (k == K_DOWN) { if (Z.idx + cols < Z.nv) Z.idx += cols; else if (Z.idx / cols < (Z.nv - 1) / cols) Z.idx = Z.nv - 1; else nudge_start(&Z.nudge, k); }
  else if (k == K_UP) { if (Z.idx >= cols) Z.idx -= cols; else if (ncat() > 1) { Z.zone = 1; Z.ci = Z.sel[Z.type]; } else Z.zone = 0; }
  else if (k == K_BACK) return 0;
  paint(); return 1;
}
static void groups_menu(void) { static CatalogDef *d; static const char *nm[GM_MAX]; if (!d) d = malloc(sizeof *d * MAXC); if (!d || Z.ci >= ncat()) return;
  gm_type = Z.type; int n = sb_iptv_defs(TY[Z.type], d, MAXC - 1); if (n > GM_MAX) n = GM_MAX; for (int i = 0; i < n; i++) nm[i] = d[i].title; gm_open(&GM, nm, n, Z.defs[Z.type][Z.ci].title); GM.editable = Z.type == 0 && Z.ci == FAV; }
#ifdef SB_PHONE
static Scroll gridSv, chipSv, sideSv;   /* the finger: channels, categories in a row (phone), categories in a column (tablet) */
#endif
static void tick(float dt) {
  if (GM.holding) { if (Z.zone != 1 || topNav.active) GM.holding = 0;
    else if (!app_ok_down()) { GM.holding = 0; if (classic()) key_classic(K_RIGHT); else key(K_DOWN); }
    else if (app_hold_k(GM.holdAt) >= 1) { GM.holding = 0; Z.pendCat = -1; groups_menu(); } }
  if (Z.built && Z.ready != iptv_channels_ready()) { defs_load(); request(); chips_layout(); paint(); } /* the account's addon came in or went (a refresh) */
  if ((Z.pendType >= 0 || Z.pendCat >= 0) && app_now() >= Z.pendAt) { int t = Z.pendType, c = Z.pendCat; Z.pendType = Z.pendCat = -1; if (t >= 0) choose_type(t); else choose_cat(c); }
  if (Z.sPend && app_now() >= Z.sAt) search_go();
  if (iptv_configured() && app_now() - Z.cntAt > 1.0) { int c[6]; Z.cntAt = app_now(); if (iptv_plat_counts(c)) { int was = type_ready(); for (int i = 0; i < 6; i++) Z.cnt[i] = c[i]; if (!was && type_ready() && Z.type) request(); } }
  if (Z.more && !Z.paging && app_now() >= Z.pageAt && Z.have && !Z.sMode && !Z.q[0] && Z.nv && Z.idx >= Z.nv - (classic() ? 2 * LROWS : 3 * geo()->cols)) page_more();
  { static double seen;
    if (Z.built && Z.type == 0 && Z.sel[0] <= FAV && ncat() && !Z.sMode && !Z.q[0] && Z.have && app_now() - seen > 0.5) { seen = app_now();
      ItemList fp; memset(&fp, 0, sizeof fp); if (Z.sel[0] == RECENT) live_recent(&fp); else live_pins(&fp);
      int changed = fp.n != Z.items.n; for (int i = 0; !changed && i < fp.n; i++) changed = strcmp(fp.items[i].id, Z.items.items[i].id) != 0;
      itemlist_clear(&fp);
      if (changed) { int i = Z.idx; char id[sizeof Z.items.items[0].id] = ""; if (i < Z.nv) snprintf(id, sizeof id, "%s", VIT(i).id);
        request(); Z.idx = i < Z.nv ? i : (Z.nv ? Z.nv - 1 : 0); for (int j = 0; j < Z.nv; j++) if (!strcmp(VIT(j).id, id)) { Z.idx = j; break; }
        if (Z.zone == 2 && !Z.nv) Z.zone = 1; paint(); } } }
  { int want = Z.zone == 2 && !topNav.active ? Z.idx : -1; if (want != focusAt) { focusAt = want; tween_set(&focusT, 0); tween_to(&focusT, 1, 0.18f, EASE_OUT); } }
#ifdef SB_PHONE
  scroll_tick(&gridSv); scroll_tick(&chipSv); scroll_tick(&sideSv);
#endif
  tween_tick(&focusT, dt); tween_tick(&Z.chipX, dt); tween_tick(&Z.gridY, dt); timer_tick(&Z.gridIn, dt); nudge_tick(&Z.nudge, dt);
}
/* the pointer */
__attribute__((unused)) static void btn_focus(int i, int b) { (void)b; int was = topNav.active; topNav.active = 0; if (was || Z.zone != 0 || Z.bi != i) { Z.zone = 0; Z.bi = i; paint(); } }
static void chip_focus(int i, int b) { (void)b; int was = topNav.active; topNav.active = 0; if (was || Z.zone != 1 || Z.ci != i) { Z.zone = 1; Z.ci = i; paint(); } }
__attribute__((unused)) static void btn_act(int i, int b) { btn_focus(i, b); Z.pendType = Z.pendCat = -1; choose_type(i); }      /* a click or a tap: it applies (a hover only moves the highlight) */
static void search_act(int i, int b) { btn_focus(i, b); search_open(); }
static void chip_act(int i, int b) { chip_focus(i, b); Z.pendType = Z.pendCat = -1; choose_cat(i); }
static void card_focus(int i, int b) { (void)b; int was = topNav.active; topNav.active = 0; if (was || Z.zone != 2 || Z.idx != i) { Z.zone = 2; Z.idx = i; paint(); } }

/* ---- drawing ---- */
__attribute__((unused)) static float btn_w(int i) { return text_width(T(TY_LB[i]), 30, 600, 0) + 34 + 28 + 44; }
static void draw_card(const Item *it, float x, float y, int focus) {
  const Geo *g = geo(); int live = Z.type == 0; float r = CARD_R;
  if (live) { /* a channel: its logo on a quiet tile, its name under it */
    if (ui_new()) { gfx_rrect_v(x, y, g->w, g->h, r, focus ? RGB(0x48, 0x48, 0x4e) : RGB(0x22, 0x22, 0x26), focus ? RGB(0x2c, 0x2c, 0x31) : RGB(0x17, 0x17, 0x1a));  }
    else gfx_rrect(x, y, g->w, g->h, r, WHITE_A(focus ? 46 : 26));
    const char *src = it->logo[0] ? it->logo : it->poster; float s = 96;
    GLuint t = src[0] ? img_get_shaped(src, (int)s, (int)s, 10, 0) : 0; int failed = !t && (!src[0] || img_shaped_failed(src, (int)s, (int)s, 10, 0));
    if (!failed) ph_picture(t, x + (g->w - s) / 2, y + 18, s, s, 10, WHITE_A(255)); else card_standin(it, x + (g->w - s) / 2, y + 18, s, s, 10, 0, 0);
    { float nw = g->w - 24; uint32_t nc = WHITE_A(focus ? 255 : 217); int nwt = focus ? 700 : 500;
      if (strlen(it->name) <= 16 || text_width(it->name, 22, nwt, 0) <= nw) text_draw(it->name, x + g->w / 2, y + 18 + s + 14, 22, nwt, nc, 0, nw, ALIGN_CENTER);
      else text_draw_wrapped(it->name, x + g->w / 2, y + 18 + s + 8, nw, 2, 20, nwt, nc, 0, ALIGN_CENTER, 24); } /* (a long name: two lines, never cut) */
    return; }
  { const char *src = it->poster; int W = (int)g->w, H = (int)g->h; GLuint t = src[0] ? img_get_shaped(src, W, H, (int)r, 0) : 0;
    int failed = !t && (!src[0] || img_shaped_failed(src, W, H, (int)r, 0));
    if (!failed) ph_picture(t, x, y, g->w, g->h, r, WHITE_A(255)); else card_standin(it, x, y, g->w, g->h, r, 0, 0); }
  text_draw(it->name, x + g->w / 2, y + g->h + 12, 22, focus ? 700 : 500, WHITE_A(focus ? 255 : 204), 0, g->w, ALIGN_CENTER);
}
/* the dark glass look: with Interface on Dark, and always in the Classic layout (its shape is its own, fixed) */
static int glass_look(void) { return ui_new() || classic(); }
/* a choice's ground: dark glass, lit see-through where the focus is; else (Light, not Classic) solid */
static void sel_box(float x, float y, float w, float h, float r, int f, int cur) {
  if (glass_look()) { ui_glass_body(x, y, w, h, r, 110, 1); if (f) ui_glass_pill(x, y, w, h, r, 1); else if (cur) gfx_rrect(x, y, w, h, r, WHITE_A(24)); }
  else gfx_rrect(x, y, w, h, r, f ? WHITE_A(255) : WHITE_A(cur ? 41 : 18)); }
static int list_first(int *f, int sel, int n, int rows) { if (sel < *f) *f = sel; if (sel >= *f + rows) *f = sel - rows + 1; if (*f > n - rows) *f = n - rows; if (*f < 0) *f = 0; return *f; }
static void draw_classic(void) {
  int rtl = app_rtl(), al = rtl ? ALIGN_RIGHT : ALIGN_LEFT;
  float cw = 480, cx = rtl ? SB_W - 48 - cw : 48, lw = SB_W - 96 - cw - 32, lx = rtl ? 48 : 48 + cw + 32;
  int csel = Z.zone == 1 ? Z.ci : Z.sel[Z.type], cf; { static int top; cf = list_first(&top, csel, ncat(), LROWS - 1); }
  { char sl[64]; if (Z.kb) snprintf(sl, sizeof sl, "%s_", Z.q); else snprintf(sl, sizeof sl, "%s", Z.sMode && Z.q[0] ? Z.q : T("Search"));
    int f = Z.zone == 0 && !topNav.active && Z.bi == NTYPE; hit_add(cx, LTOP, cw, LRH - 8, btn_focus, search_act, NTYPE, 0);
    sel_box(cx, LTOP, cw, LRH - 8, 14, f, Z.kb || Z.sMode);
    text_draw(sl, rtl ? cx + cw - 24 : cx + 24, LTOP + (LRH - 8) / 2 - text_line_height(24) / 2.0f, 24, 600, f && !glass_look() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(255), 0, cw - 48, al); }
  for (int i = cf; i < ncat() && i < cf + LROWS - 1; i++) { float y = LTOP + (i - cf + 1) * LRH; int f = Z.zone == 1 && !topNav.active && i == Z.ci, cur = i == Z.sel[Z.type];
    hit_add(cx, y, cw, LRH - 8, chip_focus, chip_act, i, 0);
    sel_box(cx, y, cw, LRH - 8, 14, f, cur);
    text_draw(Z.defs[Z.type][i].title, rtl ? cx + cw - 24 : cx + 24, y + (LRH - 8) / 2 - text_line_height(24) / 2.0f, 24, 600, f && !glass_look() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(cur || f ? 255 : 217), 0, cw - 48, al); }
  const char *msg = Z.loading ? T("Loading\xe2\x80\xa6") : Z.failed ? T("The server did not answer.") : !Z.nv ? (Z.q[0] ? T("No channel matches your search.") : Z.type == 0 && Z.sel[0] == FAV ? T("No favorites yet: hold OK on a channel") : Z.type == 0 && Z.sel[0] == RECENT ? T("Nothing here") : T("This catalog is empty.")) : NULL;
  if (msg) { text_draw(msg, rtl ? lx + lw : lx, LTOP + 24, 30, 500, WHITE_A(191), 0, lw, al); return; }
  static int ctop; int first = list_first(&ctop, Z.idx, Z.nv, LROWS);
  for (int i = first; i < Z.nv && i < first + LROWS; i++) { const Item *it = &VIT(i); float y = LTOP + (i - first) * LRH, h = LRH - 8; int f = Z.zone == 2 && !topNav.active && i == Z.idx;
    uint32_t tc = f && !glass_look() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(f ? 255 : 230); char nb[12]; snprintf(nb, sizeof nb, "%d", i + 1);
    hit_add(lx, y, lw, h, card_focus, NULL, i, 0);
    sel_box(lx, y, lw, h, 14, f, 0);
    text_draw(nb, rtl ? lx + lw - 24 : lx + 24, y + h / 2 - text_line_height(24) / 2.0f, 24, 700, tc, 0, 0, al);
    const char *src = it->logo[0] ? it->logo : it->poster; float s = 52, ix = rtl ? lx + lw - 112 - s : lx + 112;
    GLuint t = src[0] ? img_get_shaped(src, (int)s, (int)s, 8, 0) : 0; int failed = !t && (!src[0] || img_shaped_failed(src, (int)s, (int)s, 8, 0));
    if (!failed) ph_picture(t, ix, y + (h - s) / 2, s, s, 8, WHITE_A(255)); else { gfx_rrect(ix, y + (h - s) / 2, s, s, 8, RGBA(58, 52, 82, 255)); text_draw("TV", ix + s / 2, y + h / 2 - text_line_height(20) / 2.0f, 20, 700, WHITE_A(220), 0, 0, ALIGN_CENTER); }
    text_draw(it->name, rtl ? ix - 24 : ix + s + 24, y + h / 2 - text_line_height(26) / 2.0f, 26, f ? 700 : 500, tc, 0, lw - 112 - s - 48, al); }
}
#ifdef SB_PHONE
/* phone and tablet: as many columns as fit; a wide screen has the categories down one side, else a row over the channels */
static void ph_label(const char *t, float x, float y, float w, float h, int px, int on, int align) {
  sel_box(x, y, w, h, 20, 0, on);
  text_draw(t, align == ALIGN_CENTER ? x + w / 2 : align == ALIGN_RIGHT ? x + w - 22 : x + 22, y + h / 2 - text_line_height(px) / 2.0f, px, on ? 700 : 500, on ? TXT : TXT2, 0, w - 36, align);
}
static void ph_card(const Item *it, float x, float y, float w, float h) {
  int live = Z.type == 0; const char *src = live && it->logo[0] ? it->logo : it->poster;
  if (live) {
    gfx_rrect(x, y, w, h, 20, WHITE_A(ph_pressed(x, y, w, h) ? 52 : 22));
    float s = fminf(h - 84, w - 32); int is = (int)s;
    GLuint t = src[0] ? img_get_shaped(src, is, is, 10, 0) : 0; int bad = !t && (!src[0] || img_shaped_failed(src, is, is, 10, 0));
    if (!bad) ph_picture(t, x + (w - s) / 2, y + 14, s, s, 10, WHITE_A(255)); else card_standin(it, x + (w - s) / 2, y + 14, s, s, 10, 0, 0);
    text_draw_wrapped(it->name, x + w / 2, y + 14 + s + 10, w - 16, 2, F_SMALL, 600, TXT, 0, ALIGN_CENTER, 25);
  } else {
    float ph = h - 44; GLuint t = src[0] ? img_get_shaped(src, (int)w, (int)ph, 16, 0) : 0; int bad = !t && (!src[0] || img_shaped_failed(src, (int)w, (int)ph, 16, 0));
    if (!bad) ph_picture(t, x, y, w, ph, 16, WHITE_A(255)); else card_standin(it, x, y, w, ph, 16, 0, 0);
    text_draw(it->name, x + w / 2, y + ph + 10, F_SMALL, 600, TXT, 0, w, ALIGN_CENTER);
  }
}
static void draw_phone(void) {
  int rtl = app_rtl(), wide = SB_W >= 1100, start = rtl ? ALIGN_RIGHT : ALIGN_LEFT;
  float W = SB_W - 2 * PAD, y = INS_T + 20, bottom = INS_B + BAR_H + 24;
  static unsigned shown; unsigned now = (unsigned)Z.type * 100000u + (unsigned)Z.sel[Z.type] * 2u + (unsigned)Z.sMode;
  if (now != shown) { shown = now; gridSv.pos = gridSv.vel = 0; }   /* another list: from its top */
  gfx_rect(0, 0, SB_W, SB_H, PAGE | 0xff000000u);
  { char sl[64]; if (Z.kb) snprintf(sl, sizeof sl, "%s_", Z.q); else snprintf(sl, sizeof sl, "%s", Z.sMode && Z.q[0] ? Z.q : T("Search"));
    float sw = wide ? 420 : W - 160, sx = rtl ? PAD : SB_W - PAD - sw;
    text_draw("IPTV", rtl ? SB_W - PAD : PAD, y + 12, F_H1, 800, TXT, 0, 150, start);
    if (Z.type == 0) { hit_add(sx, y, sw, 76, btn_focus, search_act, NTYPE, 0); ph_label(sl, sx, y, sw, 76, F_BODY, Z.kb || Z.sMode, start); } }
  y += 92;
  { float tw = (fminf(W, 760) - 2 * 12) / NTYPE, x0 = (SB_W - fminf(W, 760)) / 2;
    for (int i = 0; i < NTYPE; i++) { float x = x0 + (rtl ? NTYPE - 1 - i : i) * (tw + 12); hit_add(x, y, tw, 68, btn_focus, btn_act, i, 0); ph_label(T(TY_LB[i]), x, y, tw, 68, F_BODY, Z.type == i, ALIGN_CENTER); } }
  y += 84;
  float gx = PAD, gw = W;
  if (ncat() && (Z.layType != Z.type || Z.layN != ncat())) chips_layout();
  if (ncat() && wide) {
    float sw = 320, sx = rtl ? SB_W - PAD - sw : PAD, view = SB_H - y - bottom, maxS = ncat() * 84.0f - view;
    sideSv.max = maxS > 0 ? maxS : 0; gw = W - sw - 20; gx = rtl ? PAD : PAD + sw + 20;
    gfx_clip_push(sx, y, sw, SB_H - y); ph_drag(sx, y, sw, SB_H - y, &sideSv, 1);
    for (int i = 0; i < ncat(); i++) { float cy = y + i * 84.0f - sideSv.pos; if (cy + 72 < y || cy > SB_H) continue;
      hit_add(sx, cy, sw, 72, chip_focus, chip_act, i, 0); ph_label(Z.defs[Z.type][i].title, sx, cy, sw, 72, F_BODY, Z.sel[Z.type] == i, start); }
    gfx_clip_pop();
  } else if (ncat()) {
    float all = Z.cx[ncat()] + 2 * PAD, maxS = all - SB_W; chipSv.max = maxS > 0 ? maxS : 0;
    ph_drag(0, y, SB_W, 68, &chipSv, 0);
    for (int i = 0; i < ncat(); i++) { float w = chip_w(i), l = PAD + Z.cx[i] - (rtl ? -chipSv.pos : chipSv.pos), x = rtl ? SB_W - (PAD + Z.cx[i]) - w + chipSv.pos : l; if (x > SB_W || x + w < 0) continue;
      hit_add(x, y, w, 68, chip_focus, chip_act, i, 0); ph_label(Z.defs[Z.type][i].title, x, y, w, 68, 24, Z.sel[Z.type] == i, ALIGN_CENTER); }
    y += 84;
  }
  const char *msg = !ncat() ? (iptv_configured() ? T("Nothing here yet") : T("No IPTV account yet.")) : !type_ready() ? T("Downloading your list\xe2\x80\xa6") : Z.loading ? T("Loading\xe2\x80\xa6") : Z.failed ? T("The server did not answer.")
    : ((Z.items.n && !Z.nv) || (Z.sMode && !Z.items.n)) ? T("No channel matches your search.") : !Z.items.n ? T("This catalog is empty.") : NULL;
  if (msg) { text_draw_wrapped(msg, gx + gw / 2, y + 60, gw - 32, 3, F_H2, 600, TXT2, 0, ALIGN_CENTER, 42); gm_draw(&GM); ce_draw(&CE); return; }
  int cols = (int)((gw + 16) / 226); if (cols < 3) cols = 3; if (cols > 8) cols = 8;
  float cw = (gw - (cols - 1) * 16) / cols, ch = Z.type ? cw * 1.5f + 44 : 196, step = ch + 16;
  int rows = (Z.nv + cols - 1) / cols; float view = SB_H - y, maxS = rows * step - view + bottom; gridSv.max = maxS > 0 ? maxS : 0;
  gfx_clip_push(gx, y, gw, view); ph_drag(gx, y, gw, view, &gridSv, 1);
  int r0 = (int)(gridSv.pos / step); if (r0 < 0) r0 = 0;
  for (int r = r0; r < rows; r++) { float cy = y + r * step - gridSv.pos; if (cy > SB_H) break;
    for (int c = 0; c < cols; c++) { int i = r * cols + c; if (i >= Z.nv) break; float x = gx + (rtl ? cols - 1 - c : c) * (cw + 16);
      hit_add(x, cy, cw, ch, card_focus, NULL, i, 0); ph_card(&VIT(i), x, cy, cw, ch); } }
  gfx_clip_pop();
  if (Z.more && !Z.paging && app_now() >= Z.pageAt && Z.have && !Z.sMode && !Z.q[0] && (r0 + (int)(view / step) + 3) * cols >= Z.nv) page_more();
  gm_draw(&GM); ce_draw(&CE);
}
#endif
static void draw(void) {
#ifdef SB_PHONE
  draw_phone(); return;
#endif
  int rtl = app_rtl(); int al = rtl ? ALIGN_RIGHT : ALIGN_LEFT; float hx = rtl ? SB_W - 48 : 48;
  if (glass_look()) { gfx_rect(0, 0, SB_W, SB_H, RGBA(5, 5, 7, 255)); gfx_alpha_tex(gfx_radial_tex(), -SB_W * 0.25f, -SB_H * 0.6f, SB_W * 1.5f, SB_H * 1.3f, WHITE_A(20)); }
  else gfx_rect(0, 0, SB_W, SB_H, RGBA(12, 11, 17, 235));
  { float lx = 0; for (int i = 0; i < NTYPE; i++) { float w = text_width(T(TY_LB[i]), 28, 600, 0) + 64, bx = rtl ? SB_W - 48 - lx - w : 48 + lx; lx += w + 12;
      int f = Z.zone == 0 && !topNav.active && Z.bi == i, cur = Z.type == i; hit_add(bx, TOP_Y, w, BTN_H, btn_focus, btn_act, i, 0);
      float nx = f ? nudge_x(&Z.nudge) : 0, ny = f ? nudge_y(&Z.nudge) : 0;
      sel_box(bx + nx, TOP_Y + ny, w, BTN_H, BTN_H / 2, f, cur);
      text_draw(T(TY_LB[i]), bx + w / 2 + nx, TOP_Y + BTN_H / 2 - text_line_height(28) / 2.0f + ny, 28, 600, f && !glass_look() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(cur || f ? 255 : 217), 0, w - 24, ALIGN_CENTER); } }
  if (Z.type == 0 && !classic()) { /* search_live_only */
    char sl[64]; if (Z.kb) snprintf(sl, sizeof sl, "%s_", Z.q); else snprintf(sl, sizeof sl, "%s", Z.sMode && Z.q[0] ? Z.q : T("Search"));
    float w = clampf(text_width(sl, 28, 600, 0) + 64, 200, 640), bx = rtl ? 48 : SB_W - 48 - w;
    int f = Z.zone == 0 && !topNav.active && Z.bi == NTYPE; hit_add(bx, TOP_Y, w, BTN_H, btn_focus, search_act, NTYPE, 0);
    sel_box(bx, TOP_Y, w, BTN_H, BTN_H / 2, f, Z.kb || Z.sMode);
    text_draw(sl, bx + w / 2, TOP_Y + BTN_H / 2 - text_line_height(28) / 2.0f, 28, 600, f && !glass_look() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(255), 0, w - 24, ALIGN_CENTER); }
  if (classic() && ncat()) { draw_classic(); gm_draw(&GM); ce_draw(&CE); return; }
  /* the chips: every catalog of the kind, the row scrolls to keep the focus in sight */
  gfx_clip_push(rtl ? 0 : CHIPS_X, CHIP_Y - 6, SB_W - CHIPS_X, CHIP_H + 12);
  if (ncat()) { float nx = Z.zone == 1 ? nudge_x(&Z.nudge) : 0, ny = Z.zone == 1 ? nudge_y(&Z.nudge) : 0; float sc = Z.chipX.v;
    for (int i = 0; i < ncat(); i++) { float w = chip_w(i), l = CHIPS_X + sc + Z.cx[i]; float bx = rtl ? SB_W - l - w : l; if (bx > SB_W || bx + w < 0) continue;
      int f = Z.zone == 1 && !topNav.active && Z.ci == i, cur = Z.sel[Z.type] == i; hit_add(bx, CHIP_Y, w, CHIP_H, chip_focus, chip_act, i, 0);
      sel_box(bx + (f ? nx : 0), CHIP_Y + (f ? ny : 0), w, CHIP_H, CHIP_H / 2, f, cur);
      text_draw(Z.defs[Z.type][i].title, bx + w / 2 + (f ? nx : 0), CHIP_Y + CHIP_H / 2 - text_line_height(24) / 2.0f + (f ? ny : 0), 24, 600, f && !glass_look() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(cur || f ? 255 : 217), 0, w - 24, ALIGN_CENTER); } }
  gfx_clip_pop();
  /* the grid */
  gfx_clip_push(0, GRID_TOP, SB_W, SB_H - GRID_TOP);
  if (!ncat()) { float y = GRID_TOP + 60;
    int on = iptv_configured();
    text_draw(on ? T("Nothing here yet") : T("No IPTV account yet."), hx, y, 32, 600, WHITE_A(217), 0, SB_W - 96, al);
    text_draw(on ? T("This account has none of these. Try another kind.") : T("Add your IPTV account in Settings to see its channels here."), hx, y + text_line_height(32) + 10, 26, 400, WHITE_A(191), 0, SB_W - 96, al); }
  else if (!type_ready()) { char m[96]; int nn = Z.cnt[Z.type + 3]; if (nn > 0) snprintf(m, sizeof m, "%s  %d", T("Downloading your list\xe2\x80\xa6"), nn); else snprintf(m, sizeof m, "%s", T("Downloading your list\xe2\x80\xa6"));
    text_draw(m, hx, GRID_TOP + 60, 30, 500, WHITE_A(191), 0, SB_W - 96, al);
    text_draw(T("This happens once: the lists stay on this TV."), hx, GRID_TOP + 60 + text_line_height(30) + 10, 26, 400, WHITE_A(150), 0, SB_W - 96, al); }
  else if (Z.loading) text_draw(T("Loading\xe2\x80\xa6"), hx, GRID_TOP + 60, 30, 500, WHITE_A(191), 0, SB_W - 96, al);
  else if (Z.failed) text_draw(T("The server did not answer."), hx, GRID_TOP + 60, 30, 500, WHITE_A(191), 0, SB_W - 96, al);
  else if ((Z.items.n && !Z.nv) || (Z.sMode && !Z.items.n)) text_draw(T("No channel matches your search."), hx, GRID_TOP + 60, 30, 500, WHITE_A(191), 0, SB_W - 96, al);
  else if (!Z.items.n) text_draw(T("This catalog is empty."), hx, GRID_TOP + 60, 30, 500, WHITE_A(191), 0, SB_W - 96, al);
  { const Geo *g = geo(); float gy = Z.gridY.v; int rows = (Z.nv + g->cols - 1) / g->cols, r0 = (int)(-gy / g->rowh + 0.5f);
    float gx = Z.zone == 2 ? nudge_x(&Z.nudge) : 0, gyn = Z.zone == 2 ? nudge_y(&Z.nudge) : 0;
    for (int pass = 0; pass < 2; pass++) for (int r = r0 - 1; r <= r0 + 3; r++) { if (r < 0 || r >= rows) continue; float y = GRID_TOP + 20 + r * g->rowh + gy; if (y > SB_H || y + g->h < GRID_TOP) continue;
      for (int c = 0; c < g->cols; c++) { int i = r * g->cols + c; if (i >= Z.nv) break; int isF = Z.zone == 2 && !topNav.active && i == Z.idx; if (isF != pass) continue; float x = col_x(c);
        hit_add(x, y, g->w, g->h + (Z.type ? 40 : 0), card_focus, NULL, i, 0);
        float ia = 1, iy = 0; if (Z.gridIn.on) { float t = Z.gridIn.t - (c < 5 ? c * 0.03f : 0.15f); float k = clampf(t / 0.3f, 0, 1); k = 1 - powf(1 - k, 4); ia = k; iy = 24 * (1 - k); }
        if (ia < 1) gfx_opacity_push(ia);
        float k = i == focusAt ? focusT.v : 1, s = isF ? (ui_new() ? 1 + 0.08f * k : 1.05f) : 1; gfx_offset_push(isF ? gx : 0, (isF ? gyn : 0) + iy); gfx_scale_push(s, s, x + g->w / 2, y + g->h / 2);
        if (isF && ui_new()) ui_glow(x, y, g->w, g->h, CARD_R, k);
        else if (isF) gfx_ring_out(x, y, g->w, g->h, CARD_R, 4, WHITE_A(255));
        draw_card(&VIT(i), x, y, isF); gfx_scale_pop(); gfx_offset_pop();
        if (ia < 1) gfx_opacity_pop(); } } }
  gfx_clip_pop();
  gm_draw(&GM); ce_draw(&CE);
}
static int origin(float *x, float *y) {
#ifdef SB_PHONE
  (void)x; (void)y; return 0;
#endif
  if (classic() || Z.zone != 2 || !Z.nv || Z.kb || topNav.active) return 0; const Geo *g = geo(); int c = Z.idx % g->cols, r = Z.idx / g->cols;
  *x = col_x(c) + g->w / 2; *y = GRID_TOP + 20 + r * g->rowh + Z.gridY.v + g->h / 2; return 1;
}
Screen iptvTabScreen = { enter, leave, key, tick, draw, focused, NULL, text, origin };
