/* asom_engine.h: the C shim over the pinned llama.cpp (engine/llama.lock). ARCHITECTURE 5.1.
 *
 * This library makes NO network calls. It loads local model files only. The build passes the mandatory
 * no-network llama.cpp options (tools/engine/README.md) and CI runs tools/engine/check_no_network_symbols.py.
 *
 * Threading: one handle serves one asom_generate / asom_nll at a time (the Kotlin layer is single-flight).
 * asom_cancel may be called from any thread while a call is running.
 */
#ifndef ASOM_ENGINE_H
#define ASOM_ENGINE_H

#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32)
#  if defined(ASOM_ENGINE_BUILD)
#    define ASOM_API __declspec(dllexport)
#  else
#    define ASOM_API __declspec(dllimport)
#  endif
#else
#  define ASOM_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct asom_engine asom_engine;

/* Result codes. Functions that can fail with a typed error return these (negated where noted). */
enum {
    ASOM_OK               = 0,  /* generation ended by an end-of-generation token or a stop string */
    ASOM_LENGTH           = 1,  /* generation ended at max_tokens or at n_ctx */
    ASOM_CONTEXT_OVERFLOW = 2,  /* prompt >= n_ctx, or max_tokens >= 0 and prompt + max_tokens > n_ctx; nothing decoded */
    ASOM_CANCELLED        = 3,  /* asom_cancel, or the token callback returned non-zero */
    ASOM_ERROR            = 4,
    ASOM_NO_TEMPLATE      = 5   /* asom_apply_chat_template: no embedded template and none given */
};

typedef struct {
    int32_t  n_ctx_train;
    int32_t  n_vocab;
    int32_t  has_chat_template; /* 1 when the GGUF embeds a chat template */
    uint64_t size_bytes;        /* llama_model_size */
    int32_t  n_ctx;             /* the context this handle was created with */
} asom_model_info_t;

typedef struct {
    int32_t            max_tokens;  /* -1 = n_ctx - prompt tokens */
    float              temperature; /* 0 = greedy */
    float              top_p;       /* 1 or 0 = off */
    uint32_t           seed;
    const char *const *stop;        /* n_stop NUL-terminated stop strings, or NULL */
    int32_t            n_stop;
} asom_gen_params_t;

typedef struct {
    int32_t prompt_tokens;
    int32_t gen_tokens;
    double  t_prefill_ms;
    double  t_gen_ms;
    int32_t aborted_in_prefill; /* 1 when the last call was cancelled before the first generated token */
} asom_stats_t;

/* Receives generated text (whole UTF-8 sequences only, stop strings withheld). Return non-zero to cancel. */
typedef int (*asom_token_cb)(const char *piece, int32_t len, void *user);

/* Loads weights and creates a context. Returns NULL and writes a message to out_err on failure. No half-loaded handle. */
ASOM_API asom_engine *asom_load(const char *path, int32_t n_ctx, int32_t n_threads, int32_t n_gpu_layers,
                                char *out_err, size_t err_len);
ASOM_API void asom_unload(asom_engine *h);

ASOM_API int32_t asom_model_info(asom_engine *h, asom_model_info_t *out);

/* tmpl: NULL = the GGUF-embedded template; else a template name ("chatml", "llama3", ...) or a template string.
 * Returns the formatted length in bytes (a value >= cap means the buffer was too small: retry with length + 1),
 * or -ASOM_NO_TEMPLATE / -ASOM_ERROR. */
ASOM_API int32_t asom_apply_chat_template(asom_engine *h, const char *tmpl, const char *const *roles,
                                          const char *const *contents, int32_t n, int32_t add_assistant,
                                          char *buf, int32_t cap);

/* Returns the token count, or -(needed) when cap is too small, or INT32_MIN on error. */
ASOM_API int32_t asom_tokenize(asom_engine *h, const char *text, int32_t len, int32_t *tokens, int32_t cap,
                               int32_t add_special, int32_t parse_special);

/* prompt is the already-templated text. Returns one of the result codes above. */
ASOM_API int32_t asom_generate(asom_engine *h, const char *prompt, const asom_gen_params_t *params,
                               asom_token_cb cb, void *user);

/* Sets an atomic flag checked between tokens AND by the ggml abort callback inside llama_decode (prefill). */
ASOM_API void asom_cancel(asom_engine *h);

ASOM_API int32_t asom_stats(asom_engine *h, asom_stats_t *out);

/* Writes "backends=CPU,...;features=AVX2=1,..." (NUL-terminated, truncated to cap). Callable without a handle. */
ASOM_API int32_t asom_backend_info(char *buf, int32_t cap);

/* DL builds: ggml_backend_load_all_from_path(dir). Other builds: no-op. Returns the backend count afterwards. */
ASOM_API int32_t asom_load_backends(const char *dir);

/* Mean negative log-likelihood per predicted token (nats) of text, teacher-forced. */
ASOM_API int32_t asom_nll(asom_engine *h, const char *text, double *out_nll, int32_t *out_tokens);

/* "llama.cpp <tag> <commit>" as baked in by the build. */
ASOM_API const char *asom_engine_version(void);

#ifdef __cplusplus
}
#endif
#endif
