/* channels inside a catalog: the viewer's order and hidden ones (chOrder, chHidden: {group: [ids]}), and their editor */
#ifndef SB_CHEDIT_H
#define SB_CHEDIT_H
#include "ui/groups.h"
typedef struct { const char *id; int i; } ChId;
typedef struct { int open, n, sel, moving, from, changed; char group[96]; char (*id)[SB_ID]; char (*name)[96]; int *ord; char *hid; } ChEdit;
static int ce_idcmp(const void *a, const void *b) { return strcmp(((const ChId *)a)->id, ((const ChId *)b)->id); }
static cJSON *ce_list(const char *key, const char *group) { cJSON *o = store_node(key); cJSON *a = cJSON_IsObject(o) ? cJSON_GetObjectItemCaseSensitive(o, group) : NULL; return cJSON_IsArray(a) ? a : NULL; }
/* out: the channels' places in the saved order. hid NULL: the hidden ones left out; else all kept and hid[i] says which */
static int ch_apply(const char *title, const char *const *ids, int n, int *out, char *hid) {
  if (n <= 0) return 0;
  char g[96]; gm_norm(title, g); ChId *x = malloc(sizeof *x * (size_t)n); GmSlot *s = malloc(sizeof *s * (size_t)n); char *h = calloc((size_t)n, 1); int m = 0, p = 0; const cJSON *v; cJSON *a;
  if (!x || !s || !h) { for (int i = 0; i < n; i++) out[i] = i; if (hid) memset(hid, 0, (size_t)n); free(x); free(s); free(h); return n; }
  for (int i = 0; i < n; i++) { x[i].id = ids[i]; x[i].i = i; s[i].i = i; s[i].p = 1000000; }
  qsort(x, (size_t)n, sizeof *x, ce_idcmp);
  a = ce_list("chOrder", g); if (a) cJSON_ArrayForEach(v, a) { if (v->valuestring) { ChId k = { v->valuestring, 0 }; ChId *f = bsearch(&k, x, (size_t)n, sizeof *x, ce_idcmp); if (f) s[f->i].p = p; } p++; }
  qsort(s, (size_t)n, sizeof *s, gm_cmp);
  a = ce_list("chHidden", g); if (a) cJSON_ArrayForEach(v, a) { if (v->valuestring) { ChId k = { v->valuestring, 0 }; ChId *f = bsearch(&k, x, (size_t)n, sizeof *x, ce_idcmp); if (f) h[f->i] = 1; } }
  for (int i = 0; i < n; i++) if (hid || !h[s[i].i]) out[m++] = s[i].i;
  if (hid) memcpy(hid, h, (size_t)n);
  free(x); free(s); free(h); return m; }
/* saved: the new list, then what was saved for channels not in this list now */
static void ce_put(const ChEdit *e, const char *key, cJSON *now, const ChId *x) {
  cJSON *old = ce_list(key, e->group); const cJSON *v;
  if (old) cJSON_ArrayForEach(v, old) { if (v->valuestring) { ChId k = { v->valuestring, 0 }; if (!bsearch(&k, x, (size_t)e->n, sizeof *x, ce_idcmp)) cJSON_AddItemToArray(now, cJSON_CreateString(v->valuestring)); } }
  cJSON *all = store_node(key); cJSON *o = cJSON_IsObject(all) ? cJSON_Duplicate(all, 1) : cJSON_CreateObject();
  cJSON_DeleteItemFromObjectCaseSensitive(o, e->group); if (cJSON_GetArraySize(now)) cJSON_AddItemToObject(o, e->group, now); else cJSON_Delete(now);
  store_set_node(key, o); }
static void ce_close(ChEdit *e) {
  if (e->open && e->moving) { /* left while carrying one: it goes back */
    int v = e->ord[e->sel]; if (e->from < e->sel) memmove(&e->ord[e->from + 1], &e->ord[e->from], sizeof(int) * (size_t)(e->sel - e->from)); else memmove(&e->ord[e->sel], &e->ord[e->sel + 1], sizeof(int) * (size_t)(e->from - e->sel)); e->ord[e->from] = v; }
  if (e->open && e->changed) { ChId *x = malloc(sizeof *x * (size_t)e->n);
    if (x) { for (int i = 0; i < e->n; i++) { x[i].id = e->id[i]; x[i].i = i; } qsort(x, (size_t)e->n, sizeof *x, ce_idcmp);
      int last = -1; for (int i = 0; i < e->n; i++) if (e->ord[i] != i) last = i; /* only up to the last one out of place */
      cJSON *o = cJSON_CreateArray(), *h = cJSON_CreateArray();
      for (int i = 0; i <= last; i++) cJSON_AddItemToArray(o, cJSON_CreateString(e->id[e->ord[i]]));
      for (int i = 0; i < e->n; i++) if (e->hid[i]) cJSON_AddItemToArray(h, cJSON_CreateString(e->id[i]));
      ce_put(e, "chOrder", o, x); ce_put(e, "chHidden", h, x); free(x); } }
  free(e->id); free(e->name); free(e->ord); free(e->hid); memset(e, 0, sizeof *e); }
/* ids and names in the catalog's own order (copied) */
static void ce_open(ChEdit *e, const char *title, const char *const *ids, const char *const *names, int n) {
  ce_close(e); if (n <= 0) return;
  e->id = malloc(sizeof *e->id * (size_t)n); e->name = malloc(sizeof *e->name * (size_t)n); e->ord = malloc(sizeof(int) * (size_t)n); e->hid = calloc((size_t)n, 1);
  if (!e->id || !e->name || !e->ord || !e->hid) { ce_close(e); return; }
  for (int i = 0; i < n; i++) { snprintf(e->id[i], sizeof e->id[i], "%s", ids[i]); snprintf(e->name[i], sizeof e->name[i], "%s", names[i]); }
  e->n = n; gm_norm(title, e->group); ch_apply(title, ids, n, e->ord, e->hid); e->open = 1; }
static void ce_move(ChEdit *e, int to) {
  if (to < 0) to = 0; if (to > e->n - 1) to = e->n - 1; int v = e->ord[e->sel];
  if (to > e->sel) memmove(&e->ord[e->sel], &e->ord[e->sel + 1], sizeof(int) * (size_t)(to - e->sel)); else memmove(&e->ord[to + 1], &e->ord[to], sizeof(int) * (size_t)(e->sel - to));
  e->ord[to] = v; e->sel = to; }
/* a key while open; 1: closed with changes, make the list again */
static int ce_key(ChEdit *e, int k) {
  int step = k == K_UP ? -1 : k == K_DOWN ? 1 : k == K_CH_UP ? -8 : k == K_CH_DOWN ? 8 : 0;
  if (step) { int to = e->sel + step; if (to < 0) to = 0; if (to > e->n - 1) to = e->n - 1; if (e->moving) ce_move(e, to); else e->sel = to; }
  else if (k == K_OK) { if (e->moving) { e->moving = 0; if (e->sel != e->from) e->changed = 1; } else { e->moving = 1; e->from = e->sel; } sound_play(SND_TOGGLE); }
  else if ((k == K_LEFT || k == K_RIGHT) && !e->moving) { e->hid[e->ord[e->sel]] ^= 1; e->changed = 1; sound_play(SND_TOGGLE); }
  else if (k == K_BACK) { if (e->moving) { ce_move(e, e->from); e->moving = 0; } else { int c = e->changed; ce_close(e); return c; } }
  return 0; }
static void ce_draw(const ChEdit *e) {
  if (!e->open) return; int vis = e->n < 9 ? e->n : 9, first = e->sel - vis / 2; if (first > e->n - vis) first = e->n - vis; if (first < 0) first = 0;
  float w = 900, rh = 72, h = 160 + vis * rh, x = (SB_W - w) / 2, y = (SB_H - h) / 2;
  gfx_rect(0, 0, SB_W, SB_H, RGBA(0, 0, 0, 190)); if (ui_new()) ui_glass_body(x, y, w, h, 24, 210, 1); else gfx_rrect(x, y, w, h, 24, RGBA(30, 27, 42, 255));
  text_draw(T(e->group), x + w / 2, y + 36, 30, 700, WHITE_A(255), 0, w - 60, ALIGN_CENTER);
  for (int i = first; i < first + vis; i++) { int c = e->ord[i], f = i == e->sel, off = e->hid[c]; float ry = y + 96 + (i - first) * rh; char lb[140];
    if (off) snprintf(lb, sizeof lb, "%d.  %s  (%s)", i + 1, e->name[c], T("Hidden")); else snprintf(lb, sizeof lb, "%d.  %s", i + 1, e->name[c]);
    if (ui_new() && f && !e->moving) ui_glass_pill(x + 24, ry, w - 48, rh - 8, 14, 1); else gfx_rrect(x + 24, ry, w - 48, rh - 8, 14, f ? (e->moving ? RGB(0xf5, 0xc5, 0x18) : WHITE_A(255)) : WHITE_A(18));
    text_draw(lb, x + w / 2, ry + (rh - 8) / 2 - text_line_height(26) / 2.0f, 26, f ? 700 : 500, f && (e->moving || !ui_new()) ? RGB(0x15, 0x13, 0x1c) : WHITE_A(off ? 90 : f ? 255 : 230), 0, w - 96, ALIGN_CENTER); }
  text_draw(e->moving ? T("Up / Down: move    OK: drop    Back: cancel") : T("OK: move    Left / Right: hide or show    Back: save"), x + w / 2, y + h - 48, 22, 500, WHITE_A(170), 0, w - 60, ALIGN_CENTER); }
#endif
