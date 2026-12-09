/* asom_engine.c: C shim over the pinned llama.cpp. See asom_engine.h. No network code lives here. */
#define ASOM_ENGINE_BUILD 1
#if defined(_MSC_VER)
#  define _CRT_SECURE_NO_WARNINGS 1
#endif

#include "asom_engine.h"

#include "llama.h"
#include "ggml-backend.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef ASOM_LLAMA_TAG
#  define ASOM_LLAMA_TAG "unknown"
#endif
#ifndef ASOM_LLAMA_COMMIT
#  define ASOM_LLAMA_COMMIT "unknown"
#endif

/* ------------------------------------------------------------------ portable atomic flag */

#if defined(_MSC_VER)
#  include <intrin.h>
typedef volatile long asom_flag;
#  define FLAG_SET(f, v) ((void) _InterlockedExchange(&(f), (long) (v)))
#  define FLAG_GET(f)    ((int) _InterlockedOr(&(f), 0))
#else
typedef volatile int asom_flag;
#  define FLAG_SET(f, v) __atomic_store_n(&(f), (v), __ATOMIC_SEQ_CST)
#  define FLAG_GET(f)    __atomic_load_n(&(f), __ATOMIC_SEQ_CST)
#endif

/* ------------------------------------------------------------------ handle */

struct asom_engine {
    struct llama_model   *model;
    struct llama_context *ctx;
    const struct llama_vocab *vocab;
    int32_t      n_ctx;
    int32_t      n_batch;
    asom_flag    cancel;
    asom_stats_t stats;
};

static int g_inited = 0;

static void quiet_log(enum ggml_log_level level, const char *text, void *user) {
    (void) level; (void) text; (void) user;
}

static void ensure_init(void) {
    if (g_inited) return;
    g_inited = 1;
    if (getenv("ASOM_ENGINE_LOG") == NULL) llama_log_set(quiet_log, NULL);
    llama_backend_init();
}

static void set_err(char *out, size_t len, const char *msg) {
    if (out == NULL || len == 0) return;
    snprintf(out, len, "%s", msg);
}

static bool abort_cb(void *data) {
    asom_engine *h = (asom_engine *) data;
    return FLAG_GET(h->cancel) != 0;
}

static double now_ms(void) { return (double) llama_time_us() / 1000.0; }

/* ------------------------------------------------------------------ load / unload */

asom_engine *asom_load(const char *path, int32_t n_ctx, int32_t n_threads, int32_t n_gpu_layers,
                       char *out_err, size_t err_len) {
    ensure_init();
    if (path == NULL || n_ctx <= 0) { set_err(out_err, err_len, "bad arguments"); return NULL; }
    asom_engine *h = (asom_engine *) calloc(1, sizeof(*h));
    if (h == NULL) { set_err(out_err, err_len, "out of memory"); return NULL; }

    struct llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = n_gpu_layers;
    h->model = llama_model_load_from_file(path, mp);
    if (h->model == NULL) { set_err(out_err, err_len, "llama_model_load_from_file failed"); free(h); return NULL; }
    h->vocab = llama_model_get_vocab(h->model);

    struct llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx;
    cp.n_batch = (uint32_t) (n_ctx < 512 ? n_ctx : 512);
    cp.n_ubatch = cp.n_batch;
    if (n_threads > 0) { cp.n_threads = n_threads; cp.n_threads_batch = n_threads; }
    cp.no_perf = true;
    cp.abort_callback = abort_cb;
    cp.abort_callback_data = h;
    h->ctx = llama_init_from_model(h->model, cp);
    if (h->ctx == NULL) {
        set_err(out_err, err_len, "llama_init_from_model failed");
        llama_model_free(h->model);
        free(h);
        return NULL;
    }
    h->n_ctx = n_ctx;
    h->n_batch = (int32_t) cp.n_batch;
    llama_set_abort_callback(h->ctx, abort_cb, h);
    return h;
}

void asom_unload(asom_engine *h) {
    if (h == NULL) return;
    if (h->ctx) llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    free(h);
}

int32_t asom_model_info(asom_engine *h, asom_model_info_t *out) {
    if (h == NULL || out == NULL) return ASOM_ERROR;
    out->n_ctx_train = llama_model_n_ctx_train(h->model);
    out->n_vocab = llama_vocab_n_tokens(h->vocab);
    out->has_chat_template = llama_model_chat_template(h->model, NULL) != NULL;
    out->size_bytes = llama_model_size(h->model);
    out->n_ctx = h->n_ctx;
    return ASOM_OK;
}

/* ------------------------------------------------------------------ templates and tokens */

int32_t asom_apply_chat_template(asom_engine *h, const char *tmpl, const char *const *roles,
                                 const char *const *contents, int32_t n, int32_t add_assistant,
                                 char *buf, int32_t cap) {
    if (h == NULL || n < 0 || (n > 0 && (roles == NULL || contents == NULL))) return -ASOM_ERROR;
    const char *t = tmpl != NULL ? tmpl : llama_model_chat_template(h->model, NULL);
    if (t == NULL) return -ASOM_NO_TEMPLATE;
    struct llama_chat_message *msgs = (struct llama_chat_message *) calloc((size_t) (n > 0 ? n : 1), sizeof(*msgs));
    if (msgs == NULL) return -ASOM_ERROR;
    for (int32_t i = 0; i < n; i++) { msgs[i].role = roles[i]; msgs[i].content = contents[i]; }
    int32_t r = llama_chat_apply_template(t, msgs, (size_t) n, add_assistant != 0, buf, cap);
    free(msgs);
    if (r < 0) return -ASOM_NO_TEMPLATE; /* template not understood by llama_chat_apply_template */
    return r;
}

int32_t asom_tokenize(asom_engine *h, const char *text, int32_t len, int32_t *tokens, int32_t cap,
                      int32_t add_special, int32_t parse_special) {
    if (h == NULL || text == NULL) return INT32_MIN;
    return llama_tokenize(h->vocab, text, len, (llama_token *) tokens, cap, add_special != 0, parse_special != 0);
}

/* ------------------------------------------------------------------ output filter (UTF-8 + stop strings) */

typedef struct {
    char   *buf;
    size_t  len, cap;
    const char *const *stop;
    int32_t n_stop;
    asom_token_cb cb;
    void   *user;
    int     stopped;   /* a stop string matched */
    int     cancelled; /* the callback asked to stop */
} out_filter;

static int of_append(out_filter *f, const char *s, size_t n) {
    if (f->len + n + 1 > f->cap) {
        size_t nc = f->cap ? f->cap : 256;
        while (nc < f->len + n + 1) nc *= 2;
        char *nb = (char *) realloc(f->buf, nc);
        if (nb == NULL) return 0;
        f->buf = nb; f->cap = nc;
    }
    memcpy(f->buf + f->len, s, n);
    f->len += n;
    f->buf[f->len] = 0;
    return 1;
}

static void of_emit(out_filter *f, size_t n) {
    if (n == 0) return;
    if (f->cb != NULL && f->cb(f->buf, (int32_t) n, f->user) != 0) f->cancelled = 1;
    memmove(f->buf, f->buf + n, f->len - n);
    f->len -= n;
    f->buf[f->len] = 0;
}

/* Length of an incomplete UTF-8 sequence at the end of s (0..3). */
static size_t utf8_incomplete_tail(const char *s, size_t n) {
    for (size_t back = 1; back <= 3 && back <= n; back++) {
        unsigned char c = (unsigned char) s[n - back];
        if ((c & 0xC0) == 0x80) continue;          /* continuation byte: keep looking for the lead */
        size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        return need > back ? back : 0;
    }
    return 0;
}

static void of_push(out_filter *f, const char *piece, size_t n) {
    if (!of_append(f, piece, n)) { f->cancelled = 1; return; }
    size_t best = (size_t) -1;
    for (int32_t i = 0; i < f->n_stop; i++) {
        const char *st = f->stop[i];
        size_t sl = st ? strlen(st) : 0;
        if (sl == 0 || sl > f->len) continue;
        for (size_t p = 0; p + sl <= f->len && p < best; p++) {
            if (memcmp(f->buf + p, st, sl) == 0) { best = p; break; }
        }
    }
    if (best != (size_t) -1) {
        of_emit(f, best);
        f->len = 0; f->buf[0] = 0;
        f->stopped = 1;
        return;
    }
    size_t hold = utf8_incomplete_tail(f->buf, f->len);
    for (int32_t i = 0; i < f->n_stop; i++) {
        const char *st = f->stop[i];
        size_t sl = st ? strlen(st) : 0;
        if (sl < 2) continue;
        for (size_t k = (sl - 1 < f->len ? sl - 1 : f->len); k > hold; k--) {
            if (memcmp(f->buf + f->len - k, st, k) == 0) { hold = k; break; }
        }
    }
    of_emit(f, f->len - hold);
}

/* ------------------------------------------------------------------ generate */

static struct llama_sampler *make_sampler(const asom_gen_params_t *p) {
    struct llama_sampler *s = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (p->temperature <= 0.0f) {
        llama_sampler_chain_add(s, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(s, llama_sampler_init_temp(p->temperature));
        if (p->top_p > 0.0f && p->top_p < 1.0f) llama_sampler_chain_add(s, llama_sampler_init_top_p(p->top_p, 1));
        llama_sampler_chain_add(s, llama_sampler_init_dist(p->seed));
    }
    return s;
}

/* Decodes tokens[from..to) at positions from..to-1; logits only for the last. Returns 0, 2 (aborted) or another error. */
static int32_t decode_range(asom_engine *h, struct llama_batch_ext *batch, const int32_t *tokens, int32_t from, int32_t to) {
    llama_batch_ext_clear(batch);
    for (int32_t i = from; i < to; i++) {
        int32_t idx = llama_batch_ext_add_token(batch, 0, (llama_token) tokens[i]);
        if (idx < 0) return -10;
        llama_pos pos = (llama_pos) i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    llama_batch_ext_set_output_logits(batch, to - from - 1, true);
    return (int32_t) llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
}

int32_t asom_generate(asom_engine *h, const char *prompt, const asom_gen_params_t *params,
                      asom_token_cb cb, void *user) {
    if (h == NULL || prompt == NULL || params == NULL) return ASOM_ERROR;
    memset(&h->stats, 0, sizeof(h->stats));
    FLAG_SET(h->cancel, 0);

    int32_t plen = (int32_t) strlen(prompt);
    int32_t cap = plen + 16;
    int32_t *tokens = (int32_t *) malloc(sizeof(int32_t) * (size_t) cap);
    if (tokens == NULL) return ASOM_ERROR;
    int32_t n = llama_tokenize(h->vocab, prompt, plen, (llama_token *) tokens, cap, true, true);
    if (n < 0) {
        cap = -n;
        int32_t *nt = (int32_t *) realloc(tokens, sizeof(int32_t) * (size_t) cap);
        if (nt == NULL) { free(tokens); return ASOM_ERROR; }
        tokens = nt;
        n = llama_tokenize(h->vocab, prompt, plen, (llama_token *) tokens, cap, true, true);
    }
    if (n <= 0) { free(tokens); return ASOM_ERROR; }
    /* A chat template that already starts with the BOS text would give two BOS tokens: drop one. */
    llama_token bos = llama_vocab_bos(h->vocab);
    if (n >= 2 && bos != LLAMA_TOKEN_NULL && tokens[0] == bos && tokens[1] == bos) {
        memmove(tokens, tokens + 1, sizeof(int32_t) * (size_t) (n - 1));
        n--;
    }
    h->stats.prompt_tokens = n;

    /* Typed overflow BEFORE any decode. No silent truncation. */
    if (n >= h->n_ctx || (params->max_tokens >= 0 && (int64_t) n + params->max_tokens > h->n_ctx)) {
        free(tokens);
        return ASOM_CONTEXT_OVERFLOW;
    }
    int32_t max_gen = params->max_tokens >= 0 ? params->max_tokens : h->n_ctx - n;

    llama_memory_clear(llama_get_memory(h->ctx), true);
    struct llama_batch_ext *batch = llama_batch_ext_init(h->ctx);
    struct llama_sampler *smpl = make_sampler(params);
    out_filter f;
    memset(&f, 0, sizeof(f));
    f.stop = params->stop; f.n_stop = params->stop ? params->n_stop : 0; f.cb = cb; f.user = user;
    int32_t result = ASOM_ERROR;

    if (batch == NULL || smpl == NULL) goto done;

    /* prefill in n_batch chunks; the abort callback also interrupts inside llama_process */
    double t0 = now_ms();
    for (int32_t from = 0; from < n; ) {
        if (FLAG_GET(h->cancel)) { h->stats.aborted_in_prefill = 1; result = ASOM_CANCELLED; goto done; }
        int32_t to = from + h->n_batch < n ? from + h->n_batch : n;
        int32_t r = decode_range(h, batch, tokens, from, to);
        if (r == 2 || FLAG_GET(h->cancel)) { h->stats.aborted_in_prefill = 1; result = ASOM_CANCELLED; goto done; }
        if (r != 0) { result = ASOM_ERROR; goto done; }
        from = to;
    }
    double t1 = now_ms();
    h->stats.t_prefill_ms = t1 - t0;

    if (max_gen <= 0) { result = ASOM_LENGTH; goto done; }

    for (;;) {
        if (FLAG_GET(h->cancel)) { result = ASOM_CANCELLED; break; }
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) { result = ASOM_OK; break; }
        char piece[256];
        char *pbuf = piece;
        int32_t pl = llama_token_to_piece(h->vocab, tok, piece, (int32_t) sizeof(piece), 0, false);
        if (pl < 0) {
            pbuf = (char *) malloc((size_t) -pl);
            if (pbuf == NULL) { result = ASOM_ERROR; break; }
            pl = llama_token_to_piece(h->vocab, tok, pbuf, -pl, 0, false);
        }
        if (pl > 0) of_push(&f, pbuf, (size_t) pl);
        if (pbuf != piece) free(pbuf);
        h->stats.gen_tokens++;
        if (f.cancelled) { result = ASOM_CANCELLED; break; }
        if (f.stopped) { result = ASOM_OK; break; }
        if (h->stats.gen_tokens >= max_gen) { result = ASOM_LENGTH; break; }
        /* the sampled token sits at position n + gen - 1 */
        llama_batch_ext_clear(batch);
        int32_t idx = llama_batch_ext_add_token(batch, 0, tok);
        llama_pos pos = (llama_pos) (n + h->stats.gen_tokens - 1);
        llama_batch_ext_set_pos(batch, idx, &pos);
        llama_batch_ext_set_output_logits(batch, 0, true);
        int32_t r = (int32_t) llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (r == 2) { result = ASOM_CANCELLED; break; }
        if (r != 0) { result = ASOM_ERROR; break; }
    }
    h->stats.t_gen_ms = now_ms() - t1;
    /* flush withheld text unless cancelled or stopped by a stop string */
    if ((result == ASOM_OK || result == ASOM_LENGTH) && !f.stopped && !f.cancelled && f.len > 0) of_emit(&f, f.len);

done:
    if (smpl) llama_sampler_free(smpl);
    if (batch) llama_batch_ext_free(batch);
    free(f.buf);
    free(tokens);
    return result;
}

void asom_cancel(asom_engine *h) {
    if (h != NULL) FLAG_SET(h->cancel, 1);
}

int32_t asom_stats(asom_engine *h, asom_stats_t *out) {
    if (h == NULL || out == NULL) return ASOM_ERROR;
    *out = h->stats;
    return ASOM_OK;
}

/* ------------------------------------------------------------------ NLL */

int32_t asom_nll(asom_engine *h, const char *text, double *out_nll, int32_t *out_tokens) {
    if (h == NULL || text == NULL || out_nll == NULL) return ASOM_ERROR;
    *out_nll = NAN;
    if (out_tokens) *out_tokens = 0;
    FLAG_SET(h->cancel, 0);
    int32_t tl = (int32_t) strlen(text);
    int32_t cap = tl + 16;
    int32_t *tokens = (int32_t *) malloc(sizeof(int32_t) * (size_t) cap);
    if (tokens == NULL) return ASOM_ERROR;
    int32_t n = llama_tokenize(h->vocab, text, tl, (llama_token *) tokens, cap, true, false);
    if (n < 0) {
        cap = -n;
        int32_t *nt = (int32_t *) realloc(tokens, sizeof(int32_t) * (size_t) cap);
        if (nt == NULL) { free(tokens); return ASOM_ERROR; }
        tokens = nt;
        n = llama_tokenize(h->vocab, text, tl, (llama_token *) tokens, cap, true, false);
    }
    if (n < 2) { free(tokens); return ASOM_ERROR; }
    if (n > h->n_ctx) n = h->n_ctx;
    int32_t nv = llama_vocab_n_tokens(h->vocab);
    llama_memory_clear(llama_get_memory(h->ctx), true);
    struct llama_batch_ext *batch = llama_batch_ext_init(h->ctx);
    int32_t result = ASOM_ERROR;
    double sum = 0.0;
    int32_t count = 0;
    if (batch == NULL) { free(tokens); return ASOM_ERROR; }
    for (int32_t from = 0; from < n; ) {
        int32_t to = from + h->n_batch < n ? from + h->n_batch : n;
        llama_batch_ext_clear(batch);
        for (int32_t i = from; i < to; i++) {
            int32_t idx = llama_batch_ext_add_token(batch, 0, (llama_token) tokens[i]);
            if (idx < 0) goto done;
            llama_pos pos = (llama_pos) i;
            llama_batch_ext_set_pos(batch, idx, &pos);
            llama_batch_ext_set_output_logits(batch, idx, true);
        }
        if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) goto done;
        for (int32_t i = from; i < to && i + 1 < n; i++) {
            const float *lg = llama_get_logits_ith(h->ctx, i - from);
            if (lg == NULL) goto done;
            double mx = lg[0];
            for (int32_t v = 1; v < nv; v++) if (lg[v] > mx) mx = lg[v];
            double se = 0.0;
            for (int32_t v = 0; v < nv; v++) se += exp((double) lg[v] - mx);
            double logp = (double) lg[tokens[i + 1]] - mx - log(se);
            sum += -logp;
            count++;
        }
        from = to;
    }
    if (count > 0) {
        *out_nll = sum / (double) count;
        if (out_tokens) *out_tokens = count;
        result = ASOM_OK;
    }
done:
    llama_batch_ext_free(batch);
    free(tokens);
    return result;
}

/* ------------------------------------------------------------------ backends */

static void sb_add(char *buf, int32_t cap, int32_t *pos, const char *s) {
    if (cap <= 0) return;
    while (*s && *pos < cap - 1) buf[(*pos)++] = *s++;
    buf[*pos] = 0;
}

int32_t asom_backend_info(char *buf, int32_t cap) {
    if (buf == NULL || cap <= 0) return 0;
    ensure_init();
    int32_t pos = 0;
    buf[0] = 0;
    sb_add(buf, cap, &pos, "backends=");
    size_t nreg = ggml_backend_reg_count();
    for (size_t i = 0; i < nreg; i++) {
        if (i) sb_add(buf, cap, &pos, ",");
        sb_add(buf, cap, &pos, ggml_backend_reg_name(ggml_backend_reg_get(i)));
    }
    sb_add(buf, cap, &pos, ";features=");
    int first = 1;
    for (size_t i = 0; i < nreg; i++) {
        ggml_backend_reg_t reg = ggml_backend_reg_get(i);
        ggml_backend_get_features_t fn = (ggml_backend_get_features_t) ggml_backend_reg_get_proc_address(reg, "ggml_backend_get_features");
        if (fn == NULL) continue;
        struct ggml_backend_feature *ft = fn(reg);
        for (; ft != NULL && ft->name != NULL; ft++) {
            if (!first) sb_add(buf, cap, &pos, ",");
            first = 0;
            sb_add(buf, cap, &pos, ft->name);
            sb_add(buf, cap, &pos, "=");
            sb_add(buf, cap, &pos, ft->value);
        }
    }
    sb_add(buf, cap, &pos, ";version=");
    sb_add(buf, cap, &pos, asom_engine_version());
    return pos;
}

int32_t asom_load_backends(const char *dir) {
    ensure_init();
#if defined(ASOM_BACKEND_DL)
    if (dir != NULL && dir[0] != 0) ggml_backend_load_all_from_path(dir);
#else
    (void) dir;
#endif
    return (int32_t) ggml_backend_reg_count();
}

const char *asom_engine_version(void) {
    return "llama.cpp " ASOM_LLAMA_TAG " " ASOM_LLAMA_COMMIT;
}
