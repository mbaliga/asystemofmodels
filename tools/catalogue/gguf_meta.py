#!/usr/bin/env python3
"""Derive kvBytesPerToken (f16 KV cache) and parameter count from GGUF metadata.

Run as:  python3 -I tools/catalogue/gguf_meta.py <https-url> [<https-url> ...]
         python3 -I tools/catalogue/gguf_meta.py --file <local.gguf>
         python3 -I tools/catalogue/gguf_meta.py --selftest

Reads only the GGUF header + metadata section via an HTTP Range request of the
first 8 MiB, extended to 32 MiB when the metadata section is longer. Never
downloads weights. Run it from a directory that is not a download directory
(it does not write files).

Formula (A = general.architecture):
  n_layer         = A.block_count
  head_count      = A.attention.head_count          (int, or per-layer array)
  head_count_kv   = A.attention.head_count_kv       (default: head_count; may be a per-layer array)
  key_length      = A.attention.key_length          (default: A.embedding_length / head_count)
  value_length    = A.attention.value_length        (default: key_length when key_length present, else same default)
  kv per token    = sum over layers of head_count_kv_i * (key_length + value_length) * 2   (f16)

Fail closed: if the architecture carries sliding-window / recurrent / hybrid KV keys
this script does not model, or a needed key is missing with no defined default, it
exits non-zero naming the key. The row is then not one-clickable.
"""
import json
import struct
import sys
import urllib.request

FIRST = 8 * 1024 * 1024
SECOND = 32 * 1024 * 1024

UNMODELLED_MARKERS = (
    "sliding_window", "_swa", ".ssm.", ".recurrent", ".wkv.", "shortconv",
    "full_attention", "layer_types", "conv_kernel", "linear_attention",
)


class NeedMore(Exception):
    pass


class Fail(Exception):
    pass


class Buf:
    def __init__(self, data):
        self.d = data
        self.p = 0

    def take(self, n):
        if self.p + n > len(self.d):
            raise NeedMore()
        b = self.d[self.p:self.p + n]
        self.p += n
        return b

    def unpack(self, fmt):
        sz = struct.calcsize(fmt)
        return struct.unpack("<" + fmt, self.take(sz))[0]

    def string(self):
        n = self.unpack("Q")
        return self.take(n).decode("utf-8", "replace")


SCALARS = {0: "B", 1: "b", 2: "H", 3: "h", 4: "I", 5: "i", 6: "f", 7: "?", 10: "Q", 11: "q", 12: "d"}


def read_value(b, t, keep):
    if t in SCALARS:
        return b.unpack(SCALARS[t])
    if t == 8:
        return b.string()
    if t == 9:
        et = b.unpack("I")
        n = b.unpack("Q")
        if et in SCALARS:
            sz = struct.calcsize("<" + SCALARS[et])
            raw = b.take(n * sz)
            if keep and n <= 4096:
                return list(struct.unpack("<%d%s" % (n, SCALARS[et]), raw))
            return ("array", n)
        out = []
        for _ in range(n):
            v = read_value(b, et, False)
            if keep:
                out.append(v)
        return out if keep else ("array", n)
    raise Fail("unknown gguf value type %d" % t)


def parse(data, keep_keys=None):
    b = Buf(data)
    if b.take(4) != b"GGUF":
        raise Fail("not a GGUF file (bad magic)")
    ver = b.unpack("I")
    if ver < 2:
        raise Fail("unsupported GGUF version %d" % ver)
    b.unpack("Q")  # tensor count
    nkv = b.unpack("Q")
    kv = {}
    for _ in range(nkv):
        k = b.string()
        t = b.unpack("I")
        keep = keep_keys is None or keep_keys(k)
        v = read_value(b, t, keep)
        if keep:
            kv[k] = v
    return kv


def wanted(k):
    return k.startswith("general.") or ".attention." in k or k.endswith(".block_count") or k.endswith(".embedding_length") \
        or any(m in k for m in UNMODELLED_MARKERS)


def derive(kv):
    A = kv.get("general.architecture")
    if not isinstance(A, str):
        raise Fail("missing key general.architecture")
    for k in kv:
        if k.startswith(A + ".") and any(m in k for m in UNMODELLED_MARKERS):
            raise Fail("unmodelled KV key %s (sliding-window/recurrent/hybrid): row not one-clickable" % k)
    used = {"general.architecture": A}

    def need(key):
        full = A + "." + key
        if full not in kv:
            raise Fail("missing key %s" % full)
        used[full] = kv[full]
        return kv[full]

    n_layer = need("block_count")
    if not isinstance(n_layer, int) or n_layer <= 0:
        raise Fail("bad %s.block_count" % A)
    head_count = need("attention.head_count")
    hkv_key = A + ".attention.head_count_kv"
    if hkv_key in kv:
        head_count_kv = kv[hkv_key]
        used[hkv_key] = head_count_kv
    else:
        head_count_kv = head_count
        used[hkv_key] = "(default = head_count)"
    kl_key = A + ".attention.key_length"
    vl_key = A + ".attention.value_length"
    if kl_key in kv:
        key_length = kv[kl_key]
        used[kl_key] = key_length
    else:
        if isinstance(head_count, list):
            raise Fail("missing key %s with per-layer head_count (no defined default)" % kl_key)
        emb = need("embedding_length")
        if emb % head_count:
            raise Fail("embedding_length not divisible by head_count; missing key %s" % kl_key)
        key_length = emb // head_count
        used[kl_key] = "(default = embedding_length/head_count = %d)" % key_length
    if vl_key in kv:
        value_length = kv[vl_key]
        used[vl_key] = value_length
    else:
        value_length = key_length
        used[vl_key] = "(default = key_length)"

    if isinstance(head_count_kv, list):
        if len(head_count_kv) != n_layer:
            raise Fail("%s array length %d != block_count %d" % (hkv_key, len(head_count_kv), n_layer))
        total_heads = sum(head_count_kv)
    else:
        total_heads = head_count_kv * n_layer
    kvb = total_heads * (key_length + value_length) * 2
    params = kv.get("general.parameter_count")
    if isinstance(params, int):
        used["general.parameter_count"] = params
    else:
        params = None
    return {"kvBytesPerToken": kvb, "params": params, "architecture": A, "n_layer": n_layer, "keysUsed": used}


def fetch(url, n):
    req = urllib.request.Request(url, headers={"Range": "bytes=0-%d" % (n - 1), "User-Agent": "asom-gguf-meta"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return r.read(n)


def from_url(url):
    if not url.startswith("https://"):
        raise Fail("https only")
    data = fetch(url, FIRST)
    try:
        kv = parse(data, wanted)
    except NeedMore:
        data = fetch(url, SECOND)
        try:
            kv = parse(data, wanted)
        except NeedMore:
            raise Fail("GGUF metadata longer than 32 MiB")
    return derive(kv)


# ---------------------------------------------------------------- selftest

def _s(s):
    e = s.encode()
    return struct.pack("<Q", len(e)) + e


def _kv_u32(k, v):
    return _s(k) + struct.pack("<II", 4, v)


def _kv_str(k, v):
    return _s(k) + struct.pack("<I", 8) + _s(v)


def _kv_arr_u32(k, vals):
    return _s(k) + struct.pack("<IIQ", 9, 4, len(vals)) + struct.pack("<%dI" % len(vals), *vals)


def _kv_u64(k, v):
    return _s(k) + struct.pack("<IQ", 10, v)


def _blob(entries):
    return b"GGUF" + struct.pack("<IQQ", 3, 0, len(entries)) + b"".join(entries)


def selftest():
    # Known-answer: llama-like, 4 layers, 8 heads, 2 kv heads, emb 512 -> key_length 64.
    base = [_kv_str("general.architecture", "llama"), _kv_u32("llama.block_count", 4),
            _kv_u32("llama.attention.head_count", 8), _kv_u32("llama.attention.head_count_kv", 2),
            _kv_u32("llama.embedding_length", 512), _kv_u64("general.parameter_count", 1234)]
    r = derive(parse(_blob(base), wanted))
    assert r["kvBytesPerToken"] == 4 * 2 * (64 + 64) * 2 == 2048, r
    assert r["params"] == 1234
    # Default head_count_kv = head_count.
    nokv = [e for e in base if b"head_count_kv" not in e]
    assert derive(parse(_blob(nokv), wanted))["kvBytesPerToken"] == 4 * 8 * 128 * 2
    # Explicit key_length (Qwen3 style: key_length 128 independent of emb/heads).
    ql = base + [_kv_u32("llama.attention.key_length", 128)]
    assert derive(parse(_blob(ql), wanted))["kvBytesPerToken"] == 4 * 2 * 256 * 2
    # Per-layer array: sum instead of multiply.
    arr = [e for e in base if b"head_count_kv" not in e] + [_kv_arr_u32("llama.attention.head_count_kv", [2, 2, 0, 4])]
    assert derive(parse(_blob(arr), wanted))["kvBytesPerToken"] == 8 * 128 * 2
    # Negative: sliding window key -> fail closed naming the key.
    sw = base + [_kv_u32("llama.attention.sliding_window", 512)]
    try:
        derive(parse(_blob(sw), wanted))
        raise AssertionError("sliding window accepted")
    except Fail as e:
        assert "sliding_window" in str(e)
    # Negative: ssm key.
    ssm = base + [_kv_u32("llama.ssm.state_size", 16)]
    try:
        derive(parse(_blob(ssm), wanted))
        raise AssertionError("ssm accepted")
    except Fail as e:
        assert "ssm" in str(e)
    # Negative: missing block_count.
    nb = [e for e in base if b"block_count" not in e]
    try:
        derive(parse(_blob(nb), wanted))
        raise AssertionError("missing block_count accepted")
    except Fail as e:
        assert "block_count" in str(e)
    # Negative: truncated -> NeedMore; bad magic -> Fail.
    try:
        parse(_blob(base)[:-3], wanted)
        raise AssertionError("truncated accepted")
    except NeedMore:
        pass
    try:
        parse(b"NOPE" + b"\0" * 32, wanted)
        raise AssertionError("bad magic accepted")
    except Fail:
        pass
    print("gguf_meta selftest OK (6 positive/negative controls)")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    try:
        if argv[:1] == ["--file"]:
            with open(argv[1], "rb") as f:
                data = f.read(SECOND)
            res = {argv[1]: derive(parse(data, wanted))}
        else:
            res = {u: from_url(u) for u in argv}
    except (Fail, NeedMore) as e:
        print("gguf_meta: FAIL: %s" % (e or "truncated metadata"), file=sys.stderr)
        return 2
    print(json.dumps(res, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
