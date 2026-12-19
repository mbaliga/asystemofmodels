# tools/engine

Tools for the pinned llama.cpp engine (S2). Nothing here is native code and nothing here is linked into the app.

| Tool | Purpose |
|---|---|
| `fetch_llama.py` | Fetches the llama.cpp tree pinned in `engine/llama.lock` and verifies BOTH the commit and the tree. `python3 -I tools/engine/fetch_llama.py --lock engine/llama.lock --dest <dir>`; `--selftest` runs the negative controls (wrong tree, wrong commit, malformed lock). |
| `check_no_network_symbols.py` | Fails if a native binary imports `curl_*`, `SSL_*`, `getaddrinfo`, `connect`, `socket`, `gethostbyname` or `WSAStartup`. Takes binaries (uses `nm -D` / `llvm-nm`), `--nm-output <file>` or `--dumpbin-output <file>`; `--selftest`. Fails closed when no symbol tool can read the file. Every native build job calls it on its produced binaries. |

The fetched tree goes under `build/` or a temp directory and is never committed (the repo carries only the lock).

## Why a commit + tree lock, not a tarball

GitHub codeload tarballs return HTTP 403 through some proxies, including the planning sandbox (DECISIONS D-S2-2).
Git commit and tree ids are content-addressed, so pinning both gives the same integrity guarantee as a tarball sha256.

## MANDATORY llama.cpp CMake options for every consumer

Every build of llama.cpp (Android NDK, desktop JNI shim, Apple xcframework/watchOS slices, Ubuntu Touch) MUST pass:

```
-DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_EXAMPLES=OFF
-DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_APP=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF
-DLLAMA_CONNECT=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_TOOLS_INSTALL=OFF
```

Why: at the pinned tag (b12650) the `LLAMA_BUILD_*` options default to `LLAMA_STANDALONE`, which is ON whenever llama.cpp is
the top-level project, and `LLAMA_USE_PREBUILT_UI` / `LLAMA_OPENSSL` default ON. Some of those targets (server, tools, the
prebuilt web UI) DOWNLOAD content at configure or build time or link an HTTP/TLS client. asom's invariant 1 forbids any
network code or silent transmission in the engine: egress is limited to provider API calls, the catalogue fetch and
user-initiated model downloads, all done by asom's own ledgered code. `LLAMA_CURL` is deprecated (a warning-only option at
this pin) and is NOT relied on; the options above are what actually keep libcurl and OpenSSL out of the build.

After building, run `check_no_network_symbols.py` on every produced binary (`.so`, `.dylib`, `.dll` import listing,
static archive); the build fails if any network symbol is imported.

`GGML_BACKEND_DL`, `GGML_NATIVE`, Metal and per-ABI options belong to the engine packages; the options above are the
network-safety floor shared by all of them.
