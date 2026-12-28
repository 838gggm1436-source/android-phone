/* Android Phone's side of core/iptv.h: VideoPlane's static calls (IPTV account and local addon, the commentary list,
   the commentary player, Auto-Sync). Everything is a short call; the work runs on Java threads, and the screens poll
   the state each frame. */
#include <SDL2/SDL.h>
#include <SDL2/SDL_system.h>
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "core/iptv.h"

#define VP_CLS "app/stremioorigin/phone/VideoPlane"

static JNIEnv *vp_env(void) { return (JNIEnv *)SDL_AndroidGetJNIEnv(); }
static int vp_check(JNIEnv *e) {
  if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionClear(e); return 0; }
  return 1;
}
static jclass vp_class(JNIEnv *e) {
  static jclass c;
  static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
  pthread_mutex_lock(&mu);
  if (!c) {
    /* Look up VideoPlane through MainActivity's ClassLoader so native worker threads always find it. */
    jobject act = (jobject)SDL_AndroidGetActivity();
    if (act) {
      jclass ac = (*e)->GetObjectClass(e, act);
      jmethodID gcl = (*e)->GetMethodID(e, ac, "getClassLoader", "()Ljava/lang/ClassLoader;");
      jobject cl = gcl ? (*e)->CallObjectMethod(e, act, gcl) : NULL;
      if (cl && vp_check(e)) {
        jclass clc = (*e)->GetObjectClass(e, cl);
        jmethodID lc = (*e)->GetMethodID(e, clc, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
        jstring nm = (*e)->NewStringUTF(e, "app.stremioorigin.phone.VideoPlane");
        jclass k = lc ? (jclass)(*e)->CallObjectMethod(e, cl, lc, nm) : NULL;
        if (k && vp_check(e)) c = (jclass)(*e)->NewGlobalRef(e, k);
        if (k) (*e)->DeleteLocalRef(e, k);
        (*e)->DeleteLocalRef(e, nm);
        (*e)->DeleteLocalRef(e, clc);
        (*e)->DeleteLocalRef(e, cl);
      }
      (*e)->DeleteLocalRef(e, ac);
      (*e)->DeleteLocalRef(e, act);
    }
    if (!c) {
      jclass k = (*e)->FindClass(e, VP_CLS);
      if (k && vp_check(e)) c = (jclass)(*e)->NewGlobalRef(e, k);
      if (k) (*e)->DeleteLocalRef(e, k);
    }
  }
  pthread_mutex_unlock(&mu);
  return c;
}
static jmethodID vp_method(JNIEnv *e, const char *name, const char *sig) {
  static struct { const char *n, *s; jmethodID m; } K[48];
  static int nk;
  static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
  pthread_mutex_lock(&mu);
  for (int i = 0; i < nk; i++) {
    if (!strcmp(K[i].n, name) && !strcmp(K[i].s, sig)) {
      jmethodID m = K[i].m;
      pthread_mutex_unlock(&mu);
      return m;
    }
  }
  pthread_mutex_unlock(&mu);
  jclass c = vp_class(e);
  if (!c) return NULL;
  jmethodID m = (*e)->GetStaticMethodID(e, c, name, sig);
  if (!m) { (*e)->ExceptionClear(e); return NULL; }
  pthread_mutex_lock(&mu);
  if (nk < 48) { K[nk].n = name; K[nk].s = sig; K[nk].m = m; nk++; }
  pthread_mutex_unlock(&mu);
  return m;
}
static jstring js(JNIEnv *e, const char *s) { return (*e)->NewStringUTF(e, s ? s : ""); }

static void call3(const char *name, const char *sig, const char *a, const char *b, const char *c, int flag, int wantInt, int *outInt) {
  JNIEnv *e = vp_env(); jmethodID m = vp_method(e, name, sig); if (!m) return;
  jstring ja = js(e, a), jb = js(e, b), jc = js(e, c);
  if (wantInt) { jint r = (*e)->CallStaticIntMethod(e, vp_class(e), m, ja, jb, jc, (jboolean)(flag != 0)); if (vp_check(e) && outInt) *outInt = (int)r; }
  else { (*e)->CallStaticVoidMethod(e, vp_class(e), m, ja, jb, jc, (jboolean)(flag != 0)); vp_check(e); }
  (*e)->DeleteLocalRef(e, ja); (*e)->DeleteLocalRef(e, jb); (*e)->DeleteLocalRef(e, jc);
}
int iptv_plat_start(const char *server, const char *user, const char *pass, int hideAdult) {
  int port = 0; call3("iptvStart", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)I", server, user, pass, hideAdult, 1, &port); return port; }
void iptv_plat_login(const char *server, const char *user, const char *pass, int hideAdult) {
  call3("iptvLogin", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V", server, user, pass, hideAdult, 0, NULL); }
void iptv_plat_stop(void) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "iptvStop", "()V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m); vp_check(e); } }
int iptv_plat_port(void) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "iptvPort", "()I"); if (!m) return 0; jint r = (*e)->CallStaticIntMethod(e, vp_class(e), m); return vp_check(e) ? (int)r : 0; }

static char *str_call(const char *name) {
  JNIEnv *e = vp_env(); jmethodID m = vp_method(e, name, "()Ljava/lang/String;"); if (!m) return NULL;
  jstring s = (jstring)(*e)->CallStaticObjectMethod(e, vp_class(e), m); if (!vp_check(e) || !s) return NULL;
  const char *c = (*e)->GetStringUTFChars(e, s, NULL); char *out = c && *c ? strdup(c) : NULL; if (c) (*e)->ReleaseStringUTFChars(e, s, c); (*e)->DeleteLocalRef(e, s); return out;
}
static int state_of(char *t, char *why, size_t cap) {
  int r = 0; if (why && cap) why[0] = 0; if (!t) return 0;
  if (!strcmp(t, "busy")) r = 1; else if (!strcmp(t, "ok")) r = 2; else if (!strncmp(t, "err:", 4)) { r = -1; if (why && cap) snprintf(why, cap, "%s", t + 4); }
  free(t); return r;
}
int iptv_plat_login_state(char *why, size_t cap) { return state_of(str_call("iptvLoginState"), why, cap); }

void iptv_plat_list_load(const char *url) {
  JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "listLoad", "(Ljava/lang/String;)V"); if (!m) return;
  jstring u = js(e, url); (*e)->CallStaticVoidMethod(e, vp_class(e), m, u); vp_check(e); (*e)->DeleteLocalRef(e, u); }
int iptv_plat_list_state(char *why, size_t cap) { return state_of(str_call("listState"), why, cap); }
char *iptv_plat_list_lines(void) { return str_call("listLines"); }

void iptv_plat_comment_set(const char *url, int delayMs, int origPct, int commPct) {
  JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "commentSet", "(Ljava/lang/String;III)V"); if (!m) return;
  jstring u = js(e, url); (*e)->CallStaticVoidMethod(e, vp_class(e), m, u, (jint)delayMs, (jint)origPct, (jint)commPct); vp_check(e); (*e)->DeleteLocalRef(e, u); }
void iptv_plat_comment_delay(int ms) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "commentDelay", "(I)V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m, (jint)ms); vp_check(e); } }
int iptv_plat_comment_state(void) { JNIEnv *e = vp_env(); static jmethodID m; if (!m) m = vp_method(e, "commentState", "()I"); if (!m) return 0; jint r = (*e)->CallStaticIntMethod(e, vp_class(e), m); return vp_check(e) ? (int)r : 0; }

static int int_call(const char *name, jmethodID *cache) {
  JNIEnv *e = vp_env(); if (!*cache) *cache = vp_method(e, name, "()I"); if (!*cache) return 0;
  jint r = (*e)->CallStaticIntMethod(e, vp_class(e), *cache); return vp_check(e) ? (int)r : 0; }
int iptv_plat_counts(int out[6]) {
  char *t = str_call("iptvCounts"); if (!t) return 0; int n = 0; char *p = t;
  for (; n < 6; n++) { char *e; long v = strtol(p, &e, 10); if (e == p) break; out[n] = (int)v; p = e; while (*p == '\t') p++; }
  free(t); return n == 6; }
int iptv_plat_comment_stat(int which) {
  static jmethodID mb, mf, mt;
  return which == 0 ? int_call("commentBuf", &mb) : which == 1 ? int_call("commentFill", &mf) : int_call("commentTarget", &mt); }
int iptv_plat_chan_muted(void) { static jmethodID m; return int_call("chanMuted", &m); }
void iptv_plat_chan_mute(int on) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "chanMute", "(I)V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m, (jint)on); vp_check(e); } }
void iptv_plat_comment_attach(int live) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "commentAttach", "(Z)V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m, (jboolean)(live != 0)); vp_check(e); } }
void iptv_plat_pick(void) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "listPick", "()V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m); vp_check(e); } }
int iptv_plat_pick_state(char *path, size_t cap) {
  if (path && cap) path[0] = 0;
  char *t = str_call("listPicked"); if (!t) return 0;
  int r;
  if (!strcmp(t, "busy")) r = 1;
  else if (!strncmp(t, "err:", 4)) { r = -1; if (path && cap) snprintf(path, cap, "%s", t + 4); }
  else { r = 2; if (path && cap) snprintf(path, cap, "%s", t); }
  free(t); return r; }

void iptv_plat_sync(int cmd) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "commentSync", "(I)V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m, (jint)cmd); vp_check(e); } }
int iptv_plat_sync_state(int *ms, int *serial, char *why, size_t cap) {
  if (ms) *ms = 0; if (serial) *serial = 0; if (why && cap) why[0] = 0;
  char *t = str_call("commentSyncState"); if (!t) return 0;
  int st = 0, v = 0, s = 0; char r[40] = ""; sscanf(t, "%d\t%d\t%d\t%39[^\t\n]", &st, &v, &s, r);
  if (ms) *ms = v; if (serial) *serial = s; if (why && cap) snprintf(why, cap, "%s", !strcmp(r, "-") ? "" : r);
  free(t); return st; }
void iptv_plat_update(void) { JNIEnv *e = vp_env(); jmethodID m = vp_method(e, "iptvUpdate", "()V"); if (m) { (*e)->CallStaticVoidMethod(e, vp_class(e), m); vp_check(e); } }
