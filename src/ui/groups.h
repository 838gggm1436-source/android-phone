/* channel groups: the viewer's order and hidden ones (grpOrder, grpHidden), and the menu held OK opens */
#ifndef SB_GROUPS_H
#define SB_GROUPS_H
#include "core/app.h"
#include "core/i18n.h"
#include "core/keys.h"
#include "core/store.h"
#include "core/theme.h"
#include "ui/glass.h"
#include "core/json.h"
#include "ui/gfx.h"
#include "ui/text.h"
#include "ui/shared.h"
#include "ui/sound.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#define GM_MAX 1000
typedef struct { int mode, sel, holding, cur, n, nrow, editable /* a list that is no group but whose channels can be edited: Favorites */; double holdAt; char target[96]; char name[GM_MAX][96]; int row[GM_MAX]; } GMenu; /* mode: 0 closed, 1 menu, 2 moving, 3 hidden ones */
static void gm_norm(const char *t, char *o) { /* one name for a group everywhere: "Sport · tv" is "Sport" */
  snprintf(o, 96, "%s", t ? t : ""); char *c = NULL, *p = o; while ((p = strstr(p, " \xc2\xb7 "))) { c = p; p += 4; }
  if (c && (!strcasecmp(c + 4, "tv") || !strcasecmp(c + 4, "channel") || !strcasecmp(c + 4, "live tv"))) *c = 0; }
static int gm_type; /* whose groups: 0 Live TV, 1 films, 2 series */
static const char *const GM_ORD[3] = { "grpOrder", "grpOrderMovie", "grpOrderSeries" }, *const GM_HID[3] = { "grpHidden", "grpHiddenMovie", "grpHiddenSeries" };
static int gm_pos(const char *key, const char *name) { cJSON *a = store_node(key); const cJSON *o; int i = 0; if (cJSON_IsArray(a)) cJSON_ArrayForEach(o, a) { if (o->valuestring && !strcmp(o->valuestring, name)) return i; i++; } return -1; }
static int gm_hidden(const char *title) { char k[96]; gm_norm(title, k); return gm_pos(GM_HID[gm_type], k) >= 0; }
static void gm_set_hidden(const char *name, int on) { cJSON *a = store_node(GM_HID[gm_type]), *n = cJSON_CreateArray(); const cJSON *o;
  if (cJSON_IsArray(a)) cJSON_ArrayForEach(o, a) if (o->valuestring && strcmp(o->valuestring, name)) cJSON_AddItemToArray(n, cJSON_CreateString(o->valuestring));
  if (on) cJSON_AddItemToArray(n, cJSON_CreateString(name)); store_set_node(GM_HID[gm_type], n); }
typedef struct { int i, p; } GmSlot;
static int gm_cmp(const void *a, const void *b) { const GmSlot *x = a, *y = b; return x->p != y->p ? (x->p < y->p ? -1 : 1) : x->i - y->i; }
/* out: the places 0..n-1 in the saved order (those never ordered keep theirs, after) */
static void gm_order(const char *const *names, int n, int *out) { static GmSlot s[GM_MAX]; if (n > GM_MAX) n = GM_MAX;
  for (int i = 0; i < n; i++) { char k[96]; gm_norm(names[i], k); int p = gm_pos(GM_ORD[gm_type], k); s[i].i = i; s[i].p = p < 0 ? 1000000 : p; }
  qsort(s, (size_t)n, sizeof *s, gm_cmp); for (int i = 0; i < n; i++) out[i] = s[i].i; }
static void gm_rows(GMenu *m, int hidden) { m->nrow = 0; for (int i = 0; i < m->n; i++) if (gm_hidden(m->name[i]) == hidden) m->row[m->nrow++] = i; }
static int gm_find(const GMenu *m, const char *name) { for (int i = 0; i < m->n; i++) if (!strcmp(m->name[i], name)) return i; return -1; }
/* target: the group held (a name that is none, such as Favorites: no Hide) */
static void gm_open(GMenu *m, const char *const *names, int n, const char *target) { static int ord[GM_MAX]; if (n > GM_MAX) n = GM_MAX;
  gm_order(names, n, ord); m->n = 0; for (int i = 0; i < n; i++) gm_norm(names[ord[i]], m->name[m->n++]);
  gm_norm(target, m->target); m->mode = 1; m->sel = 0; m->holding = 0; m->editable = 0; sound_play(SND_TOGGLE); }
static int gm_opts(GMenu *m, int *act) { int n = 0, hid; gm_rows(m, 1); hid = m->nrow; gm_rows(m, 0);
  if (!gm_type && (m->editable || gm_find(m, m->target) >= 0)) act[n++] = 3;
  if (m->nrow > 1) act[n++] = 0; if (m->nrow > (gm_type ? 2 : 1) && gm_find(m, m->target) >= 0) act[n++] = 1; if (hid) act[n++] = 2; return n; }
static void gm_save(GMenu *m) { cJSON *a = store_node(GM_ORD[gm_type]), *n = cJSON_CreateArray(); const cJSON *o;
  for (int i = 0; i < m->n; i++) cJSON_AddItemToArray(n, cJSON_CreateString(m->name[i]));
  if (cJSON_IsArray(a)) cJSON_ArrayForEach(o, a) if (o->valuestring && gm_find(m, o->valuestring) < 0) cJSON_AddItemToArray(n, cJSON_CreateString(o->valuestring)); /* (another server's) */
  store_set_node(GM_ORD[gm_type], n); }
/* a key while open; 1: the groups changed, make the list again */
static int gm_key(GMenu *m, int k) { int act[4], na = gm_opts(m, act);
  if (m->mode == 1) {
    if (k == K_BACK) m->mode = 0;
    else if (k == K_UP && m->sel > 0) m->sel--;
    else if (k == K_DOWN && m->sel < na - 1) m->sel++;
    else if (k == K_OK && m->sel < na) { int a = act[m->sel];
      if (a == 3) { m->mode = 0; return 2; }
      if (a == 0) { gm_rows(m, 0); m->cur = 0; int t = gm_find(m, m->target); for (int i = 0; i < m->nrow; i++) if (m->row[i] == t) m->cur = i; m->mode = 2; }
      else if (a == 1) { gm_set_hidden(m->target, 1); m->mode = 0; return 1; }
      else { m->mode = 3; m->cur = 0; } }
    return 0; }
  gm_rows(m, m->mode == 3);
  if (m->mode == 2) {
    if (k == K_BACK) m->mode = 0;
    else if (k == K_OK) { gm_save(m); m->mode = 0; return 1; }
    else if ((k == K_UP && m->cur > 0) || (k == K_DOWN && m->cur < m->nrow - 1)) { int to = m->cur + (k == K_UP ? -1 : 1); char tmp[96];
      memcpy(tmp, m->name[m->row[m->cur]], 96); memcpy(m->name[m->row[m->cur]], m->name[m->row[to]], 96); memcpy(m->name[m->row[to]], tmp, 96); m->cur = to; }
    return 0; }
  if (k == K_BACK) { m->mode = 1; m->sel = 0; }
  else if (k == K_UP && m->cur > 0) m->cur--;
  else if (k == K_DOWN && m->cur < m->nrow - 1) m->cur++;
  else if (k == K_OK && m->cur < m->nrow) { gm_set_hidden(m->name[m->row[m->cur]], 0); m->mode = 0; return 1; }
  return 0; }
static void gm_draw(GMenu *m) { if (!m->mode) return; int act[4], na = gm_opts(m, act); static const char *const OPT[4] = { "Reorder groups", "Hide group", "Show a hidden group", "Edit channels" };
  if (m->mode > 1) gm_rows(m, m->mode == 3);
  int cnt = m->mode == 1 ? na : m->nrow, sel = m->mode == 1 ? m->sel : m->cur, vis = cnt < 9 ? cnt : 9, first = sel - vis / 2; if (first > cnt - vis) first = cnt - vis; if (first < 0) first = 0;
  float w = 760, rh = 72, h = 120 + (vis ? vis : 1) * rh, x = (SB_W - w) / 2, y = (SB_H - h) / 2;
  gfx_rect(0, 0, SB_W, SB_H, RGBA(0, 0, 0, 170)); if (ui_new()) ui_glass_body(x, y, w, h, 24, 210, 1); else gfx_rrect(x, y, w, h, 24, RGBA(30, 27, 42, 255));
  const char *title = m->mode == 2 ? T("Move with Up and Down, OK to save") : m->mode == 3 ? T("Show a hidden group") : m->editable || gm_find(m, m->target) >= 0 ? m->target : T("Groups");
  text_draw(title, x + w / 2, y + 36, 30, 700, WHITE_A(255), 0, w - 60, ALIGN_CENTER);
  if (!cnt) text_draw(T("Nothing here"), x + w / 2, y + 110, 26, 500, WHITE_A(170), 0, w - 60, ALIGN_CENTER);
  for (int i = first; i < first + vis; i++) { float ry = y + 100 + (i - first) * rh; int f = i == sel; const char *s = m->mode == 1 ? T(OPT[act[i]]) : m->name[m->row[i]];
    if (ui_new() && f) ui_glass_pill(x + 24, ry, w - 48, rh - 8, 14, 1); else gfx_rrect(x + 24, ry, w - 48, rh - 8, 14, f ? WHITE_A(255) : WHITE_A(18));
    text_draw(s, x + w / 2, ry + (rh - 8) / 2 - text_line_height(26) / 2.0f, 26, f ? 700 : 500, f && !ui_new() ? RGB(0x15, 0x13, 0x1c) : WHITE_A(f ? 255 : 230), 0, w - 96, ALIGN_CENTER); } }
#endif
