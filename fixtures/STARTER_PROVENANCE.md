# Starter catalogue provenance

Source of truth for the claims in `fixtures/catalogue.starter.v1.json` (compiled into the app, OD-17). Checked 2026-12-09
by s2-foundation. Never edit a row to say "hashed" without a hash run you can link: `catalogue-live` (weekly, files <= 1 GiB)
and its dispatch-only `hash-large` job (the four larger starters) are the intended sources. Owner decisions OD-10 (licences)
and OD-11 (third-party quantiser) apply.

How each row was checked:

- `curl -sI <url>` on all 13 URLs: `x-linked-size` and `x-linked-etag` equal the pinned `bytes` and `sha256` for every row
  (0 mismatches); each URL redirects once from `huggingface.co` to `us.aws.cdn.hf.co` (allow-list `huggingface.co`, `*.hf.co`).
- `sha256` of the 9 files <= 1 GiB (1,073,741,824 B) recomputed from a full download (streamed `curl -sSL` through Python
  `hashlib.sha256`; `smollm2-1.7b-instruct-q4km` additionally with `sha256sum`): all 9 equal the pin and the byte count.
- `kvBytesPerToken`: derived from GGUF metadata by `tools/catalogue/gguf_meta.py` (HTTP Range of the first 8 MiB; f16 KV;
  sum over layers of head_count_kv * (key_length + value_length) * 2). `general.parameter_count` is absent from every one of these
  files, so `params` is omitted.
- `minRamBytes` = `RamRule.need(bytes, kvBytesPerToken, 2048)` (bytes + 2048 * kv + 300 MiB) rounded up to the MiB.

| id | bytes | kvBytesPerToken | licence | shaSource | provenance |
|---|---|---|---|---|---|
| stories260k | 1,185,376 | 640 | null (OD-15) | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| stories15m | 19,077,344 | 6,912 | null (OD-15) | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| smollm2-135m-instruct-q4km | 105,454,432 | 23,040 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| smollm2-135m-instruct-q8 | 144,811,360 | 23,040 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| smollm2-360m-instruct-q8 | 386,404,992 | 40,960 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| qwen2.5-0.5b-instruct-q4km | 491,400,032 | 12,288 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| qwen3-0.6b | 639,446,688 | 114,688 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| qwen3-1.7b | 1,834,426,016 | 114,688 | Apache-2.0 | hf-reported | HF-reported x-linked-etag, NOT HASHED BY US (owner NOV / catalogue-live hash-large) |
| smollm2-1.7b-instruct-q4km | 1,055,609,536 | 196,608 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |
| qwen3-4b | 2,497,280,256 | 147,456 | Apache-2.0 | hf-reported | HF-reported x-linked-etag, NOT HASHED BY US (owner NOV / catalogue-live hash-large) |
| qwen3-8b | 5,027,783,488 | 147,456 | Apache-2.0 | hf-reported | HF-reported x-linked-etag, NOT HASHED BY US (owner NOV / catalogue-live hash-large) |
| qwen3-14b | 9,001,752,960 | 163,840 | Apache-2.0 | hf-reported | HF-reported x-linked-etag, NOT HASHED BY US (owner NOV / catalogue-live hash-large) |
| qwen3-embedding-0.6b | 639,150,592 | 114,688 | Apache-2.0 | hashed | sha256 HASHED BY US 2026-12-09 (full download, python3 hashlib streaming; planner also sha256sum) |

Notes:

- `smollm2-135m-instruct-q4km` and `-q8` come from a third-party quantiser (bartowski), allowed in the chat catalogue only (OD-11).
- When `catalogue-live` hash-large (or the owner) hashes one of the four `hf-reported` rows and it matches, a human edits that row
  here to `sha256 HASHED BY CI <run url>` and sets `shaSource` to `hashed` in the fixture (`tools/catalogue/check_starter.py` allows it).
  If it does NOT match, the row must be removed or re-pinned before release.
