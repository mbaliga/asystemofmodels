/* asom_jni.c: JNI binding for xyz.mdhv.asom.engine.LlamaNative. Throws only typed Java exceptions:
 *   xyz.mdhv.asom.engine.EngineLoadException  (model could not be loaded; no half-loaded handle exists)
 *   xyz.mdhv.asom.engine.EngineNativeException (any other native failure of a call)
 * Text crosses the boundary as UTF-8 byte[] (JNI GetStringUTFChars is modified UTF-8 and breaks on emoji). */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "asom_engine.h"

#define PKG "xyz/mdhv/asom/engine/"

static void throw_typed(JNIEnv *env, const char *cls, const char *msg) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass c = (*env)->FindClass(env, cls);
    if (c == NULL) return; /* NoClassDefFoundError is now pending */
    (*env)->ThrowNew(env, c, msg);
    (*env)->DeleteLocalRef(env, c);
}

/* Copies a Java byte[] into a NUL-terminated C string (caller frees). */
static char *bytes_to_cstr(JNIEnv *env, jbyteArray a, jsize *out_len) {
    jsize n = (*env)->GetArrayLength(env, a);
    char *s = (char *) malloc((size_t) n + 1);
    if (s == NULL) { throw_typed(env, PKG "EngineNativeException", "out of memory"); return NULL; }
    (*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *) s);
    s[n] = 0;
    if (out_len) *out_len = n;
    return s;
}

JNIEXPORT jint JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeLoadBackends(JNIEnv *env, jclass cls, jstring dir) {
    (void) cls;
    const char *d = dir ? (*env)->GetStringUTFChars(env, dir, NULL) : NULL;
    jint n = asom_load_backends(d);
    if (d) (*env)->ReleaseStringUTFChars(env, dir, d);
    return n;
}

JNIEXPORT jstring JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeBackendInfo(JNIEnv *env, jclass cls) {
    (void) cls;
    char buf[4096];
    asom_backend_info(buf, (int32_t) sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jstring JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeVersion(JNIEnv *env, jclass cls) {
    (void) cls;
    return (*env)->NewStringUTF(env, asom_engine_version());
}

JNIEXPORT jlong JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeLoad(JNIEnv *env, jclass cls, jbyteArray path,
                                                                         jint nCtx, jint nThreads, jint nGpuLayers) {
    (void) cls;
    char *p = bytes_to_cstr(env, path, NULL);
    if (p == NULL) return 0;
    char err[512];
    err[0] = 0;
    asom_engine *h = asom_load(p, nCtx, nThreads, nGpuLayers, err, sizeof(err));
    free(p);
    if (h == NULL) {
        throw_typed(env, PKG "EngineLoadException", err[0] ? err : "model load failed");
        return 0;
    }
    return (jlong) (intptr_t) h;
}

JNIEXPORT void JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeUnload(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    asom_unload((asom_engine *) (intptr_t) h);
}

JNIEXPORT jlongArray JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeModelInfo(JNIEnv *env, jclass cls, jlong h) {
    (void) cls;
    asom_model_info_t mi;
    if (asom_model_info((asom_engine *) (intptr_t) h, &mi) != ASOM_OK) {
        throw_typed(env, PKG "EngineNativeException", "model_info failed");
        return NULL;
    }
    jlong v[5] = { mi.n_ctx_train, mi.n_vocab, mi.has_chat_template, (jlong) mi.size_bytes, mi.n_ctx };
    jlongArray out = (*env)->NewLongArray(env, 5);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 5, v);
    return out;
}

/* Returns the formatted prompt as UTF-8 bytes, or null when no (usable) template exists. */
JNIEXPORT jbyteArray JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeApplyTemplate(
        JNIEnv *env, jclass cls, jlong h, jstring tmpl, jobjectArray roles, jobjectArray contents, jboolean addAssistant) {
    (void) cls;
    jsize n = (*env)->GetArrayLength(env, roles);
    const char **r = (const char **) calloc((size_t) n + 1, sizeof(char *));
    const char **c = (const char **) calloc((size_t) n + 1, sizeof(char *));
    jstring *rj = (jstring *) calloc((size_t) n + 1, sizeof(jstring));
    char **cown = (char **) calloc((size_t) n + 1, sizeof(char *));
    const char *t = tmpl ? (*env)->GetStringUTFChars(env, tmpl, NULL) : NULL;
    jbyteArray result = NULL;
    char *buf = NULL;
    if (r == NULL || c == NULL || rj == NULL || cown == NULL) { throw_typed(env, PKG "EngineNativeException", "out of memory"); goto done; }
    for (jsize i = 0; i < n; i++) {
        rj[i] = (jstring) (*env)->GetObjectArrayElement(env, roles, i);
        r[i] = (*env)->GetStringUTFChars(env, rj[i], NULL);
        jbyteArray cb = (jbyteArray) (*env)->GetObjectArrayElement(env, contents, i);
        cown[i] = bytes_to_cstr(env, cb, NULL);
        (*env)->DeleteLocalRef(env, cb);
        c[i] = cown[i];
        if (cown[i] == NULL) goto done;
    }
    int32_t cap = 4096;
    for (jsize i = 0; i < n; i++) cap += (int32_t) strlen(c[i]) * 2 + 64;
    buf = (char *) malloc((size_t) cap);
    if (buf == NULL) { throw_typed(env, PKG "EngineNativeException", "out of memory"); goto done; }
    int32_t len = asom_apply_chat_template((asom_engine *) (intptr_t) h, t, r, c, n, addAssistant ? 1 : 0, buf, cap);
    if (len >= cap) {
        free(buf);
        cap = len + 1;
        buf = (char *) malloc((size_t) cap);
        if (buf == NULL) { throw_typed(env, PKG "EngineNativeException", "out of memory"); goto done; }
        len = asom_apply_chat_template((asom_engine *) (intptr_t) h, t, r, c, n, addAssistant ? 1 : 0, buf, cap);
    }
    if (len < 0) goto done; /* null result: caller falls back */
    result = (*env)->NewByteArray(env, len);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, len, (const jbyte *) buf);
done:
    free(buf);
    if (cown) for (jsize i = 0; i < n; i++) free(cown[i]);
    if (r && rj) for (jsize i = 0; i < n; i++) if (rj[i] && r[i]) { (*env)->ReleaseStringUTFChars(env, rj[i], r[i]); (*env)->DeleteLocalRef(env, rj[i]); }
    if (t) (*env)->ReleaseStringUTFChars(env, tmpl, t);
    free(r); free(c); free(rj); free(cown);
    return result;
}

JNIEXPORT jintArray JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeTokenize(
        JNIEnv *env, jclass cls, jlong h, jbyteArray text, jboolean addSpecial, jboolean parseSpecial) {
    (void) cls;
    jsize len = 0;
    char *s = bytes_to_cstr(env, text, &len);
    if (s == NULL) return NULL;
    int32_t cap = len + 16;
    int32_t *tok = (int32_t *) malloc(sizeof(int32_t) * (size_t) cap);
    if (tok == NULL) { free(s); throw_typed(env, PKG "EngineNativeException", "out of memory"); return NULL; }
    int32_t n = asom_tokenize((asom_engine *) (intptr_t) h, s, len, tok, cap, addSpecial ? 1 : 0, parseSpecial ? 1 : 0);
    if (n < 0 && n != INT32_MIN) {
        cap = -n;
        free(tok);
        tok = (int32_t *) malloc(sizeof(int32_t) * (size_t) cap);
        if (tok == NULL) { free(s); throw_typed(env, PKG "EngineNativeException", "out of memory"); return NULL; }
        n = asom_tokenize((asom_engine *) (intptr_t) h, s, len, tok, cap, addSpecial ? 1 : 0, parseSpecial ? 1 : 0);
    }
    free(s);
    if (n < 0) { free(tok); throw_typed(env, PKG "EngineNativeException", "tokenize failed"); return NULL; }
    jintArray out = (*env)->NewIntArray(env, n);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, n, (const jint *) tok);
    free(tok);
    return out;
}

typedef struct {
    JNIEnv *env;
    jobject sink;
    jmethodID on_bytes;
} sink_ctx;

static int sink_cb(const char *piece, int32_t len, void *user) {
    sink_ctx *s = (sink_ctx *) user;
    JNIEnv *env = s->env;
    jbyteArray a = (*env)->NewByteArray(env, len);
    if (a == NULL) return 1;
    (*env)->SetByteArrayRegion(env, a, 0, len, (const jbyte *) piece);
    jboolean stop = (*env)->CallBooleanMethod(env, s->sink, s->on_bytes, a);
    (*env)->DeleteLocalRef(env, a);
    if ((*env)->ExceptionCheck(env)) return 1; /* cancel; the exception propagates when this native returns */
    return stop ? 1 : 0;
}

JNIEXPORT jint JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeGenerate(
        JNIEnv *env, jclass cls, jlong h, jbyteArray prompt, jint maxTokens, jfloat temperature, jfloat topP, jint seed,
        jobjectArray stops, jobject sink) {
    (void) cls;
    char *p = bytes_to_cstr(env, prompt, NULL);
    if (p == NULL) return ASOM_ERROR;
    jsize ns = stops ? (*env)->GetArrayLength(env, stops) : 0;
    char **sv = (char **) calloc((size_t) ns + 1, sizeof(char *));
    if (sv == NULL) { free(p); throw_typed(env, PKG "EngineNativeException", "out of memory"); return ASOM_ERROR; }
    for (jsize i = 0; i < ns; i++) {
        jbyteArray sb = (jbyteArray) (*env)->GetObjectArrayElement(env, stops, i);
        sv[i] = bytes_to_cstr(env, sb, NULL);
        (*env)->DeleteLocalRef(env, sb);
    }
    jclass sc = (*env)->GetObjectClass(env, sink);
    sink_ctx ctx;
    ctx.env = env;
    ctx.sink = sink;
    ctx.on_bytes = (*env)->GetMethodID(env, sc, "onBytes", "([B)Z");
    (*env)->DeleteLocalRef(env, sc);
    asom_gen_params_t gp;
    memset(&gp, 0, sizeof(gp));
    gp.max_tokens = maxTokens;
    gp.temperature = temperature;
    gp.top_p = topP;
    gp.seed = (uint32_t) seed;
    gp.stop = (const char *const *) sv;
    gp.n_stop = ns;
    int32_t rc = ASOM_ERROR;
    if (ctx.on_bytes != NULL) rc = asom_generate((asom_engine *) (intptr_t) h, p, &gp, sink_cb, &ctx);
    for (jsize i = 0; i < ns; i++) free(sv[i]);
    free(sv);
    free(p);
    return rc;
}

JNIEXPORT void JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeCancel(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    asom_cancel((asom_engine *) (intptr_t) h);
}

JNIEXPORT jdoubleArray JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeStats(JNIEnv *env, jclass cls, jlong h) {
    (void) cls;
    asom_stats_t st;
    if (asom_stats((asom_engine *) (intptr_t) h, &st) != ASOM_OK) { throw_typed(env, PKG "EngineNativeException", "stats failed"); return NULL; }
    jdouble v[5] = { st.prompt_tokens, st.gen_tokens, st.t_prefill_ms, st.t_gen_ms, st.aborted_in_prefill };
    jdoubleArray out = (*env)->NewDoubleArray(env, 5);
    if (out) (*env)->SetDoubleArrayRegion(env, out, 0, 5, v);
    return out;
}

JNIEXPORT jdoubleArray JNICALL Java_xyz_mdhv_asom_engine_LlamaNative_nativeNll(JNIEnv *env, jclass cls, jlong h, jbyteArray text) {
    (void) cls;
    char *s = bytes_to_cstr(env, text, NULL);
    if (s == NULL) return NULL;
    double nll = 0;
    int32_t nt = 0;
    int32_t rc = asom_nll((asom_engine *) (intptr_t) h, s, &nll, &nt);
    free(s);
    if (rc != ASOM_OK) { throw_typed(env, PKG "EngineNativeException", "nll failed"); return NULL; }
    jdouble v[2] = { nll, nt };
    jdoubleArray out = (*env)->NewDoubleArray(env, 2);
    if (out) (*env)->SetDoubleArrayRegion(env, out, 0, 2, v);
    return out;
}
