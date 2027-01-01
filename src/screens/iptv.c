/* IPTV and commentary: the Xtream account (server, user name, password), a commentary list (an M3U address), the stream chosen from it,
   the time shift and the two volumes. A plain list of rows; OK on a text row opens the keyboard, Left / Right change a value. */
#include "screens/iptv.h"
#include "core/theme.h"
#include "ui/glass.h"
#include "screens/login.h"
#include "screens/splash.h"
#include "core/iptv.h"
#include "core/keys.h"
#include "core/i18n.h"
#include "core/store.h"
#include "ui/gfx.h"
#include "ui/text.h"
#include "ui/osk.h"
#include "ui/widgets.h"
#include "platform/plat.h"
#include "core/hit.h"
#include <SDL2/SDL.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef SB_PHONE
#include "phone/phone.h"
extern float ph_px_per_unit(void);
extern void (*phKeyboardGone)(void);   /* phone/phone.c: told when the keyboard is put away */
#endif

/* the keyboard: on a phone through the phone's own call, which also hears it being put away */
static void type_stop(void) {
#ifdef SB_PHONE
  phone_keyboard(0);
#else
  SDL_StopTextInput();
#endif
}

enum { R_SERVER, R_USER, R_PASS, R_PHONE, R_KB, R_ADULT, R_HOME, R_CONNECT, R_SWITCH, R_FORGET, R_ADD, R_NLIVE, R_NMOVIE, R_NSERIES, R_UPDATE, R_LIST, R_LOAD, R_FILE, R_LPHONE, R_LI0, R_LI1, R_LI2, R_LI3, R_LI4, R_LI5, R_LI6, R_LI7, R_FIND, R_PICK, R_SHIFT, R_ORIG, R_VOL, R_ON, R_N };
#define RH (SB_W < 1000 ? 104.0f : 68.0f)
#define IS_LI(r) ((r) >= R_LI0 && (r) < R_LI0 + IPTV_MAX_LISTS)   /* the rows of the commentary lists kept: OK takes one away */
static struct {
  int foc, editing, fromLogin, hideAdult, sel, connBusy, listBusy, pickBusy;
  char server[200], user[100], pass[100], list[300], find[64], err[200], note[200];
  int cnt[6]; double cntAt;   /* what the account holds (live, films, series offered; then the panel's own totals), -1 not read yet */
  float scroll; Osk osk; Nudge nudge;
#ifdef SB_PHONE
  Scroll sv;   /* the finger's scroll */
#endif
} S;
#ifdef SB_PHONE
static void kb_gone(void) { S.editing = -1; }
#endif

/* the platform answers on Android TV (iptv_atv.c); elsewhere there is nothing to count */
__attribute__((weak)) int iptv_plat_counts(int out[6]) { (void)out; return 0; }
__attribute__((weak)) void iptv_plat_update(void) { }

/* saved servers: store key "iptvAccts" = records "server<TAB>user<TAB>pass" joined by newlines; the active one is iptvServer/iptvUser/iptvPass */
#define ACCT_MAX 8
static char AC[ACCT_MAX][600];
static int acct_load(void) {
  const char *s = store_get("iptvAccts", ""); int n = 0;
  while (*s && n < ACCT_MAX) {
    const char *e = strchr(s, '\n'); size_t len = e ? (size_t)(e - s) : strlen(s);
    if (len > 0 && len < sizeof AC[0]) { memcpy(AC[n], s, len); AC[n][len] = 0; n++; }
    if (!e) break; s = e + 1;
  }
  return n;
}
static void acct_store(int n) {
  static char out[ACCT_MAX * 600 + 8]; size_t o = 0; out[0] = 0;
  for (int i = 0; i < n; i++) { size_t l = strlen(AC[i]); if (o + l + 2 >= sizeof out) break; if (o) out[o++] = '\n'; memcpy(out + o, AC[i], l); o += l; out[o] = 0; }
  store_set("iptvAccts", out);
}
static int acct_cur(int n) {
  char r[600]; snprintf(r, sizeof r, "%s\t%s\t%s", store_get("iptvServer", ""), store_get("iptvUser", ""), store_get("iptvPass", ""));
  for (int i = 0; i < n; i++) if (!strcmp(AC[i], r)) return i;
  return -1;
}
static void acct_add_current(void) {
  if (!store_get("iptvServer", "")[0]) return;
  int n = acct_load(); if (acct_cur(n) >= 0) return;
  if (n >= ACCT_MAX) { memmove(AC[0], AC[1], (ACCT_MAX - 1) * sizeof AC[0]); n = ACCT_MAX - 1; }
  snprintf(AC[n], sizeof AC[n], "%s\t%s\t%s", store_get("iptvServer", ""), store_get("iptvUser", ""), store_get("iptvPass", "")); n++;
  acct_store(n);
}
static void acct_drop_current(void) {
  int n = acct_load(), c = acct_cur(n); if (c < 0) return;
  for (int i = c; i < n - 1; i++) memcpy(AC[i], AC[i + 1], sizeof AC[i]);
  acct_store(n - 1);
}
static int acct_n(void) { return acct_load(); }
static void acct_label(char *o, size_t cap) {
  int n = acct_load(), c = acct_cur(n);
  const char *s = store_get("iptvServer", "");
  if (!strncmp(s, "http://", 7)) s += 7; else if (!strncmp(s, "https://", 8)) s += 8;
  snprintf(o, cap, "%.40s  (%d/%d)", s, c < 0 ? 0 : c + 1, n);
}
static char *buf_of(int r, size_t *cap) {
  switch (r) { case R_SERVER: *cap = sizeof S.server; return S.server; case R_USER: *cap = sizeof S.user; return S.user; case R_PASS: *cap = sizeof S.pass; return S.pass;
    case R_LIST: *cap = sizeof S.list; return S.list; case R_FIND: *cap = sizeof S.find; return S.find; default: *cap = 0; return NULL; } }
static int is_text(int r) { return r == R_SERVER || r == R_USER || r == R_PASS || r == R_LIST || r == R_FIND; }
static int visible(int r) {
#ifdef SB_PHONE
  if (r == R_PHONE || r == R_LPHONE) return 0;   /* (this is the phone) */
#endif
  if (r == R_FIND || r == R_ORIG || r == R_VOL || r == R_ON) return 0;   /* (fixed, or chosen inside the player) */
  if (r == R_KB) return 0; if (r == R_ADD) return iptv_configured(); if (r == R_SWITCH) return acct_n() >= 2 || (acct_n() >= 1 && !iptv_configured()); if (r == R_HOME) return iptv_configured(); if (r == R_PICK || r == R_SHIFT) return 0; if (r == R_NMOVIE || r == R_NSERIES) return iptv_configured(); if (r == R_FORGET || r == R_NLIVE || r == R_UPDATE) return iptv_configured(); if (IS_LI(r)) return r - R_LI0 < iptv_lists_n(); if (r == R_FIND || r == R_PICK) return iptv_list_n() > 0 || store_get("commUrl", "")[0]; return 1; }
static int num(const char *k, int def) { const char *v = store_get(k, ""); return v[0] ? atoi(v) : def; }
static void put_num(const char *k, int v) { char b[16]; snprintf(b, sizeof b, "%d", v); store_set(k, b); }

static void load_drafts(void) {
  snprintf(S.server, sizeof S.server, "%s", store_get("iptvServer", "")); snprintf(S.user, sizeof S.user, "%s", store_get("iptvUser", "")); snprintf(S.pass, sizeof S.pass, "%s", store_get("iptvPass", ""));
  S.list[0] = 0; S.hideAdult = strcmp(store_get("iptvHideAdult", "true"), "false") != 0; S.find[0] = 0; S.sel = -1;
  for (int i = 0; i < iptv_list_n(); i++) if (!strcmp(iptv_list_url(i), store_get("commUrl", ""))) S.sel = i;
}
static void choose(int i) {   /* the stream the commentary plays: chosen and switched on, the player told (it starts at once on a live channel) */
  if (i < 0 || i >= iptv_list_n()) return; S.sel = i; iptv_comment_choose(i); }

static void enter(const void *p) {
  acct_add_current();
  store_set("kbSystem", "true"); memset(&S, 0, sizeof S); S.fromLogin = p == IPTV_FROM_LOGIN; S.editing = -1; for (int i = 0; i < 6; i++) S.cnt[i] = -1; load_drafts(); S.foc = R_SERVER;
  if (iptv_lists_n() && !iptv_list_n()) { iptv_lists_reload(); S.listBusy = 1; }   /* (the kept lists come back by themselves) */
}
static void leave(void) { type_stop(); S.editing = -1; store_flush(); }

static void connect_now(void) {
  if (S.connBusy) return;
  if (!S.server[0] || !S.user[0] || !S.pass[0]) { snprintf(S.err, sizeof S.err, "%s", T("Enter the server, the user name and the password")); return; }
  S.err[0] = 0; S.note[0] = 0; S.connBusy = 1; iptv_connect(S.server, S.user, S.pass, S.hideAdult); toast(T("Checking the account…"), 1500, NULL); }
static void after_connect(void) {
  acct_add_current();
  toast(T("Connected"), 2000, NULL);
  if (S.fromLogin) { app_splash_done = 0; splash_start(1, app_now()); topNav.idx = NAV_IPTV; app_go(SCR_IPTVTAB, NULL, 1); }   /* (the first start: on to the channels) */
  else snprintf(S.note, sizeof S.note, "%s", T("The channels are in the Live TV tab"));
}
static void add_list(const char *src) {   /* one more list kept (core/iptv.c reads them all again); what was typed is cleared once it is in */
  int r = iptv_lists_add(src);
  if (r == 1) { S.err[0] = 0; S.list[0] = 0; S.listBusy = 1; toast(T("List added"), 1800, NULL); }
  else if (r == 2) snprintf(S.err, sizeof S.err, "%s", T("This list is already added"));
  else if (r < 0) snprintf(S.err, sizeof S.err, "%s", T("As many lists as can be kept are added: remove one first"));
  else snprintf(S.err, sizeof S.err, "%s", T("Enter the address or the file path of the commentary list"));
}
void qrcard_show_iptv(void (*onClose)(void *), void *ud);
int qrcard_iptv_result(char *s, size_t sc, char *u, size_t uc, char *p, size_t pc);
static void phone_done(void *ud) { (void)ud; if (qrcard_iptv_result(S.server, sizeof S.server, S.user, sizeof S.user, S.pass, sizeof S.pass)) { S.foc = R_CONNECT; connect_now(); } }
void qrcard_show_m3u(void (*onClose)(void *), void *ud);
int qrcard_m3u_result(char *out, size_t cap);
static void lphone_done(void *ud) { (void)ud; char u[2100]; if (qrcard_m3u_result(u, sizeof u)) add_list(u); }
static void switch_next(void) {   /* the next saved server becomes the active one (the same check as Connect) */
  int n = acct_load(); if (n < 1) return;
  int i = (acct_cur(n) + 1) % n;
  char rec[600]; snprintf(rec, sizeof rec, "%s", AC[i]);
  char *t1 = strchr(rec, '\t'); if (!t1) return; *t1++ = 0;
  char *t2 = strchr(t1, '\t'); if (!t2) return; *t2++ = 0;
  snprintf(S.server, sizeof S.server, "%s", rec); snprintf(S.user, sizeof S.user, "%s", t1); snprintf(S.pass, sizeof S.pass, "%s", t2);
  connect_now();
}
static void act(int r) {
  switch (r) {
    case R_PHONE: qrcard_show_iptv(phone_done, NULL); break;
    case R_LPHONE: qrcard_show_m3u(lphone_done, NULL); break;
    case R_KB: store_set("kbSystem", strcmp(store_get("kbSystem", "true"), "false") ? "false" : "true"); break;
    case R_ADULT: S.hideAdult = !S.hideAdult; store_set("iptvHideAdult", S.hideAdult ? "true" : "false"); break;
    case R_HOME: app_go(SCR_IPTVHOME, NULL, 0); break; case R_CONNECT: connect_now(); break; case R_SWITCH: switch_next(); break; case R_ADD: acct_add_current(); S.server[0] = S.user[0] = S.pass[0] = 0; S.err[0] = 0; S.foc = R_SERVER; break;
    case R_LOAD: if (!S.list[0]) { snprintf(S.err, sizeof S.err, "%s", T("Enter the address or the file path of the commentary list")); break; }
      add_list(S.list); break;
    case R_FILE: if (S.pickBusy) break; S.err[0] = 0; S.pickBusy = 1; iptv_pick_file(); break;
    case R_ON: if (!store_get("commUrl", "")[0]) { toast(T("Pick a commentary stream first"), 2200, NULL); break; } iptv_comment_toggle(); break;
    case R_LI0: case R_LI1: case R_LI2: case R_LI3: case R_LI4: case R_LI5: case R_LI6: case R_LI7: {   /* a kept list taken away; the focus stays beside it */
      int i = r - R_LI0; iptv_lists_remove(i); int n = iptv_lists_n(); S.foc = n > 0 ? R_LI0 + (i < n ? i : n - 1) : R_FILE; S.err[0] = 0; S.listBusy = n > 0; toast(T("List removed"), 1800, NULL); break; }
    case R_UPDATE: iptv_plat_update(); toast(T("Updating the lists in the background"), 2400, NULL); break;
    case R_FORGET: acct_drop_current(); iptv_forget(); load_drafts(); S.foc = R_SERVER; toast(T("IPTV account removed"), 2000, NULL); break;
    default: break; }
}
static void adjust(int r, int d) {   /* Left / Right on a value row */
  if (r == R_PICK && iptv_list_n() > 0) { int i = iptv_list_find(S.find, S.sel < 0 ? (d > 0 ? -1 : 0) : S.sel, d); if (i >= 0) choose(i); }
  else if (r == R_SHIFT) { iptv_comment_nudge(d * 500); }
  else if (r == R_ORIG) { int v = num("commOrig", 15) + d * 5; if (v < 0) v = 0; if (v > 100) v = 100; put_num("commOrig", v); iptv_comment_apply(); }
  else if (r == R_VOL) { int v = num("commVol", 100) + d * 5; if (v < 0) v = 0; if (v > 100) v = 100; put_num("commVol", v); iptv_comment_apply(); }
  else if (r == R_ADULT || r == R_ON || r == R_KB) act(r);
}
static void done_editing(void) {
  int r = S.editing; S.editing = -1; type_stop(); osk_close(&S.osk);
  if (r == R_FIND && S.find[0] && iptv_list_n() > 0) { int i = iptv_list_find(S.find, -1, 1); if (i >= 0) choose(i); else toast(T("Nothing with that name in the list"), 2000, NULL); }
}
static int nextvis(int from, int d) { int r = from; for (int k = 0; k < R_N; k++) { r += d; if (r < 0 || r >= R_N) return from; if (visible(r)) return r; } return from; }
static int key(int k) {
  if (S.editing >= 0 && S.osk.open) { size_t cap; char *f = buf_of(S.editing, &cap); int r = osk_key(&S.osk, k, f, cap);
    if (r == 2) done_editing(); else if (!r && k == K_UP) { S.editing = -1; osk_close(&S.osk); type_stop(); } return 1; }
  if (S.editing >= 0) { size_t cap; char *f = buf_of(S.editing, &cap);
#ifdef SB_PHONE
    if (k == K_BACK) { done_editing(); return 1; }
#endif
    if (k == K_BACK) { size_t n = strlen(f); if (n) { n--; while (n && (f[n] & 0xc0) == 0x80) n--; f[n] = 0; } else { S.editing = -1; type_stop(); } return 1; }
    if (k == K_OK || k == K_DOWN) { done_editing(); return 1; } if (k == K_UP) { S.editing = -1; type_stop(); return 1; } return 1; }
  if (k == K_BACK) return 0;   /* back to where it was opened from */
  if (k == K_DOWN) { int r = nextvis(S.foc, 1); if (r == S.foc) nudge_start(&S.nudge, k); S.foc = r; return 1; }
  if (k == K_UP) { int r = nextvis(S.foc, -1); if (r == S.foc) nudge_start(&S.nudge, k); S.foc = r; return 1; }
  if (k == K_LEFT || k == K_RIGHT) { if (S.foc == R_PICK || S.foc == R_SHIFT || S.foc == R_ORIG || S.foc == R_VOL || S.foc == R_ADULT || S.foc == R_ON || S.foc == R_KB) adjust(S.foc, k == K_RIGHT ? 1 : -1); else nudge_start(&S.nudge, k); return 1; }
  if (k == K_OK) { if ((S.foc == R_ORIG && num("commOrig", 15) >= 100) || (S.foc == R_VOL && num("commVol", 100) >= 100)) adjust(S.foc, -20); else if (is_text(S.foc)) { S.editing = S.foc; 
#ifdef SB_PHONE
      phKeyboardGone = kb_gone; { extern void phone_keyboard_plain(void); phone_keyboard_plain(); }
#else
      if (plat_text_input()) SDL_StartTextInput(); else osk_open(&S.osk);
#endif
       } else if (S.foc == R_PICK || S.foc == R_SHIFT || S.foc == R_ORIG || S.foc == R_VOL) adjust(S.foc, 1); else act(S.foc); return 1; }
  return 1;
}
static void text(const char *s) {
  if (S.editing < 0) return; size_t cap; char *f = buf_of(S.editing, &cap); if (!f) return;
  if (!strcmp(s, "\b")) { size_t n = strlen(f); while (n && ((unsigned char)f[n - 1] & 0xc0) == 0x80) n--; if (n) n--; f[n] = 0; return; }
  size_t n = strlen(f), l = strlen(s); if (n + l + 1 < cap) memcpy(f + n, s, l + 1);
}
/* where a row sits in the scrolled content: the same walk draw() makes (visible rows only, the two headings), so the scroll follows the real place */
static float row_top(int target, float *end) {
  float y = 0, found = 0; int shown = 0;
  for (int r = 0; r < R_N; r++) {
    if (!visible(r)) continue;
    if (r == R_SERVER || r == R_LIST) { y += shown ? 22 : 0; y += 46; }
    if (r == target) found = y;
    y += RH; shown++;
  }
  if (end) *end = y + 160;   /* (room for the message, the note and the hint under the rows) */
  return found;
}
static void tick(float dt) {
  nudge_tick(&S.nudge, dt); osk_tick(&S.osk, dt);
  if (iptv_configured() && app_now() - S.cntAt > 1.0) { int c[6]; S.cntAt = app_now(); if (iptv_plat_counts(c)) for (int i = 0; i < 6; i++) S.cnt[i] = c[i]; }   /* (the lists are read in the background: asked again each second) */
  if (S.connBusy) { char why[200]; int st = iptv_connect_state(why, sizeof why); if (st == 2) { S.connBusy = 0; load_drafts(); after_connect(); } else if (st < 0) { S.connBusy = 0; snprintf(S.err, sizeof S.err, "%s", T(why)); } else if (st == 0) S.connBusy = 0; }
  if (S.pickBusy) { char pth[300]; int st = iptv_pick_state(pth, sizeof pth);
    if (st == 2) { S.pickBusy = 0; S.err[0] = 0; add_list(pth); }   /* (the copy the app keeps: one more list, read like any list) */
    else if (st < 0) { S.pickBusy = 0; snprintf(S.err, sizeof S.err, "%s", T(pth)); } else if (st == 0) S.pickBusy = 0; }   /* (0: the picker was closed without a file) */
  if (S.listBusy) { char why[200]; int st = iptv_list_state(why, sizeof why);
    if (st == 2) { S.listBusy = 0; for (int i = 0; i < iptv_list_n(); i++) if (!strcmp(iptv_list_url(i), store_get("commUrl", ""))) S.sel = i;
      char m[96]; snprintf(m, sizeof m, "%d %s", iptv_list_n(), T("streams in the list")); toast(m, 2000, NULL); }
    else if (st < 0) { S.listBusy = 0; snprintf(S.err, sizeof S.err, "%s", T(why)); } else if (st == 0) S.listBusy = 0; }
#ifdef SB_PHONE
  { float end, top = row_top(S.foc, &end), maxS = end - (SB_H - 190) + BAR_H + 80 + KB_H; S.sv.max = maxS < 0 ? 0 : maxS;
    if (S.editing >= 0 && KB_H > 1 && !S.sv.drag && 150 + top - S.sv.pos + RH > SB_H - KB_H - 20) S.sv.pos += (top - RH - S.sv.pos) * (dt > 0.05f ? 0.5f : dt * 10);   /* (the field typed in stays above the keyboard) */
    scroll_tick(&S.sv); S.scroll = S.sv.pos; return; }
#endif
  /* the focused row kept in view (its real place, the scroll never past either end) */
  float end, top = row_top(S.foc, &end), viewH = SB_H - 150 - 40, want = S.scroll;
  if (top < S.scroll + RH) want = top - RH * 1.5f;
  else if (top + RH > S.scroll + viewH - RH) want = top + RH * 2.5f - viewH;
  float maxS = end - viewH; if (maxS < 0) maxS = 0;
  if (want > maxS) want = maxS; if (want < 0) want = 0;
  S.scroll += (want - S.scroll) * (dt > 0.05f ? 0.5f : dt * 10);
}
static void focus_row(int r, int b) { (void)b; if (S.editing >= 0) return; S.foc = r; }
static void click_row(int r, int b) { (void)b;
#ifdef SB_PHONE
  if (S.editing == r) { extern void phone_keyboard_plain(void); phone_keyboard_plain(); return; }   /* (the same field: its keyboard back) */
  if (S.editing >= 0) done_editing();
#endif
  if (S.editing >= 0) return; S.foc = r; key(K_OK); }

static const char *label(int r) {
  switch (r) { case R_SERVER: return T("Server"); case R_USER: return T("User name"); case R_PASS: return T("Password"); case R_SWITCH: return T("Switch server"); case R_ADD: return T("Add server"); case R_PHONE: return T("Type on your phone"); case R_KB: return T("Keyboard"); case R_ADULT: return T("Hide adult categories"); case R_CONNECT: return T("Connect");
    case R_LIST: return T("Add a commentary list (link or file path)"); case R_LOAD: return T("Add the list"); case R_FILE: return T("Choose an M3U file"); case R_LPHONE: return T("Type on your phone"); case R_FIND: return T("Find in the list"); case R_PICK: return T("Commentary stream");
    case R_HOME: return T("Home catalogs (movies and series)"); case R_NLIVE: return T("Live channels"); case R_NMOVIE: return T("Movies"); case R_NSERIES: return T("Series");
    case R_SHIFT: return T("Time shift"); case R_ORIG: return T("The channel’s own sound"); case R_VOL: return T("Commentary sound"); case R_ON: return T("Commentary"); case R_UPDATE: return T("Update the lists now"); case R_FORGET: return T("Remove the IPTV account"); }
  if (IS_LI(r)) { static char nm[IPTV_MAX_LISTS][110]; char *b = nm[r - R_LI0]; iptv_lists_name(r - R_LI0, b, sizeof nm[0]); return b; }
  return ""; }
static void value(int r, char *o, size_t cap) {
  o[0] = 0;
  if (IS_LI(r)) { snprintf(o, cap, "%s", T("Remove")); return; }
  switch (r) {
    case R_ADD: o[0] = 0; break; case R_SWITCH: acct_label(o, cap); break; case R_SERVER: snprintf(o, cap, "%s", S.server); break; case R_USER: snprintf(o, cap, "%s", S.user); break;
    case R_PASS: { size_t n = 0; for (const char *p = S.pass; *p; p++) if ((*p & 0xc0) != 0x80) n++; for (size_t i = 0; i < n && i + 4 < cap && i < 30; i++) { o[i * 3] = (char)0xe2; o[i * 3 + 1] = (char)0x80; o[i * 3 + 2] = (char)0xa2; o[i * 3 + 3] = 0; if (i * 3 + 7 >= cap) break; } break; }
    case R_KB: snprintf(o, cap, "%s", strcmp(store_get("kbSystem", "true"), "false") ? T("System keyboard") : T("App keyboard")); break;
    case R_ADULT: snprintf(o, cap, "%s", S.hideAdult ? T("Yes") : T("No")); break;
    case R_LIST: snprintf(o, cap, "%s", S.list); break; case R_FIND: snprintf(o, cap, "%s", S.find); break;
    case R_PICK: if (S.sel >= 0 && S.sel < iptv_list_n()) snprintf(o, cap, "%s  (%d/%d)", iptv_list_name(S.sel), S.sel + 1, iptv_list_n()); else snprintf(o, cap, "%s", store_get("commName", "") [0] ? store_get("commName", "") : T("None")); break;
    case R_SHIFT: { int ms = iptv_comment_shift(); snprintf(o, cap, "%d.%d s", ms / 1000, (ms % 1000) / 100); break; }
    case R_ORIG: snprintf(o, cap, "%d %%", num("commOrig", 15)); break; case R_VOL: snprintf(o, cap, "%d %%", num("commVol", 100)); break;
    case R_ON: { int st = iptv_comment_state(); snprintf(o, cap, "%s", !iptv_comment_on() ? T("Off") : st == 3 ? T("Failed") : st == 1 ? T("Starting…") : T("On")); break; }
    case R_CONNECT: if (S.connBusy) snprintf(o, cap, "%s", T("Checking…")); else if (iptv_configured()) { int n = iptv_channels_ready(); if (n > 0) snprintf(o, cap, "%s · %d %s", T("Connected"), n, T("categories")); else if (iptv_last_error()[0]) snprintf(o, cap, "%s", iptv_last_error()); else snprintf(o, cap, "%s", T("Connected")); } break;
    case R_NLIVE: case R_NMOVIE: case R_NSERIES: { int k = r - R_NLIVE, shown = S.cnt[k], all = S.cnt[k + 3];
      if (shown < 0 && all < 0) snprintf(o, cap, "%s", T("Loading…")); else if (shown < 0) snprintf(o, cap, "%d", all);
      else if (all > shown) snprintf(o, cap, "%d  (%d %s)", shown, all - shown, T("hidden")); else snprintf(o, cap, "%d", shown); break; }
    case R_HOME: snprintf(o, cap, "%d", iptv_home_n()); break; case R_LOAD: if (S.listBusy) snprintf(o, cap, "%s", T("Loading…")); break;
    case R_FILE: if (S.pickBusy) snprintf(o, cap, "%s", T("Choosing…")); break;
    default: break; }
}
#ifdef SB_PHONE
/* Android types through its own text field: the keyboard only comes up once that field is shown (each frame while typing) */
static void native_field(float x, float y, float w, float h, int px) {
  size_t cap; char *f = buf_of(S.editing, &cap); if (!f || !pplat_field_native()) return;
  float sx = x, sy = y, ex = x + w, ey = y + h; gfx_to_screen(&sx, &sy); gfx_to_screen(&ex, &ey); float k = ph_px_per_unit();
  pplat_field_show(f, sx * k, sy * k, (ex - sx) * k, (ey - sy) * k, px * (ey - sy) / h * k, 0, WHITE_A(255), f, S.editing == R_PASS ? 2 : 3, (int)cap - 1);
  char nb[1024]; if (pplat_field_take(nb, sizeof nb)) snprintf(f, cap, "%s", nb);
}
#endif
static void draw(void) {
  int rtl = app_rtl(); if (ui_new()) { gfx_rect(0, 0, SB_W, SB_H, RGBA(5, 5, 7, 255)); gfx_alpha_tex(gfx_radial_tex(), -SB_W * 0.25f, -SB_H * 0.6f, SB_W * 1.5f, SB_H * 1.3f, WHITE_A(20)); }
  else { gfx_rect(0, 0, SB_W, SB_H, PAGE | 0xff000000u); login_glows_draw(); }
  float W = SB_W < 1320 ? SB_W - 32 : 1280, X = SB_W / 2 - W / 2, y0 = 150 - S.scroll; if (S.editing >= 0) y0 -= 0;
  gfx_clip_push(0, 120, SB_W, SB_H - 120 - (S.osk.a.v > 0.001f ? 0 : 0));
  float y = y0; int shown = 0;
#ifdef SB_PHONE
  ph_drag(0, 120, SB_W, SB_H - 120, &S.sv, 1);
#endif
  for (int r = 0; r < R_N; r++) {
    if (!visible(r)) continue;
    if (r == R_SERVER || r == R_LIST) { const char *h = r == R_SERVER ? T("IPTV account (Xtream)") : T("Commentary over a channel"); y += shown ? 22 : 0; text_draw(h, rtl ? X + W : X, y, 30, 700, WHITE_A(200), 0, W, rtl ? ALIGN_RIGHT : ALIGN_LEFT); y += 46; }
    int foc = S.foc == r && S.editing < 0, edit = S.editing == r; char v[320]; value(r, v, sizeof v);
    float nx = foc ? nudge_x(&S.nudge) : 0, ny = foc ? nudge_y(&S.nudge) : 0; int actionRow = r == R_ADD || r == R_PHONE || r == R_LPHONE || r == R_CONNECT || r == R_LOAD || r == R_FILE || r == R_FORGET || r == R_UPDATE;
    if (y > 100 && y < SB_H) { hit_add(X, y, W, RH - 8, focus_row, click_row, r, 0); }
    if (ui_new()) { ui_glass_body(X + nx, y + ny, W, RH - 8, 18, 110, 1); if (foc || edit) ui_glass_pill(X + nx, y + ny, W, RH - 8, 18, 1); }
    else { gfx_rrect(X + nx, y + ny, W, RH - 8, 18, WHITE_A(foc || edit ? 44 : 18)); if (foc || edit) gfx_ring(X + nx, y + ny, W, RH - 8, 18, 2.5f, ACC | 0xff000000u); }
    int narrow = SB_W < 1000; float pad = narrow ? 20 : 28; int fs = narrow ? 24 : 28;
    float lw = narrow ? W - 40 : actionRow ? W - 60 : 470;
    text_draw(label(r), rtl ? X + W - pad + nx : X + pad + nx, y + (narrow ? 10 : 13) + ny, fs, actionRow ? 700 : 500, WHITE_A(255), 0, lw, rtl ? ALIGN_RIGHT : ALIGN_LEFT);
    float vx = rtl ? X + 28 : X + 518, vw = W - 546, vy = y + 13; int va = ALIGN_LEFT;
    if (actionRow) { vx = rtl ? X + 28 : X + W - 328; vw = 300; va = rtl ? ALIGN_LEFT : ALIGN_RIGHT; }
    if (narrow) { vx = rtl ? X + W - 20 : X + 20; vw = W - 40; vy = y + 52; va = rtl ? ALIGN_RIGHT : ALIGN_LEFT; }
    int sysField = 0;
#ifdef SB_PHONE
    if (edit && pplat_field_native()) { sysField = 1; native_field(X + 20, y + (narrow ? 46 : 8), W - 40, narrow ? 46 : 50, fs); }
#endif
    if (!sysField && (!actionRow || v[0])) text_draw(v[0] ? v : (is_text(r) ? (i18n_rtl() ? "اضغط للكتابة" : "Tap to type") : ""), vx + nx, vy + ny, fs, 400, WHITE_A(v[0] ? 235 : 110), 0, vw, va);
    if (!sysField && edit && ((int)(app_now() * 2) & 1)) { float cw = text_width(v, fs, 400, 0); float cx = narrow ? (rtl ? X + W - 24 - cw : X + 22 + cw) : vx + cw + 2; gfx_rect(cx, vy + 2, 3, text_line_height(24), WHITE_A(255)); }
    y += RH; shown++;
  }
  y += 14; if (S.err[0]) text_draw(S.err, rtl ? X + W : X, y, 26, 400, RGB(0xff, 0x9a, 0x9a), 0, W, rtl ? ALIGN_RIGHT : ALIGN_LEFT), y += 40;
  if (S.note[0]) text_draw(S.note, rtl ? X + W : X, y, 26, 400, WHITE_A(190), 0, W, rtl ? ALIGN_RIGHT : ALIGN_LEFT), y += 40;
  if (SB_W >= 1000) text_draw(T("In a live channel with a commentary on, Left and Right move the time shift"), rtl ? X + W : X, y, 24, 400, WHITE_A(130), 0, W, rtl ? ALIGN_RIGHT : ALIGN_LEFT);
  gfx_clip_pop();
  if (S.editing >= 0 && S.osk.a.v > 0.001f) { float kw = 10 * 76 + 9 * 8; gfx_rect(0, SB_H - osk_height() - 60, SB_W, osk_height() + 60, PAGE | 0xf2000000u); osk_draw(&S.osk, SB_W / 2 - kw / 2, SB_H - osk_height() - 30, kw); }
}
Screen iptvScreen = { enter, leave, key, tick, draw, NULL, NULL, text };
