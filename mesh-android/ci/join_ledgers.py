#!/usr/bin/env python3
"""Two-sided ledger join for the S3 emulator cases (docs/s3/ANDROID.md).

    python3 -I join_ledgers.py <emulator-ledger.json> <host-ledger.jsonl> <min-attempts>

Every borrow writes rows on BOTH nodes (design 8.4): the requester an INFER_SENT intent row and an outcome row, the lender an INFER_SERVED row for the same attempt.
The join key is the attempt id. Exit 0 only when at least <min-attempts> attempts have an intent and an outcome row on the emulator AND a served row on the host.
"""
import json
import sys


def main(argv):
    if len(argv) != 4:
        print(__doc__)
        return 2
    emu = json.load(open(argv[1]))
    host = [json.loads(line) for line in open(argv[2]) if line.strip()]
    sent = {}
    for r in emu:
        if r.get("meshKind") == "INFER_SENT" and r.get("attemptId"):
            sent.setdefault(r["attemptId"], set()).add(r.get("phase"))
    served = {r["attemptId"] for r in host if r.get("meshKind") == "INFER_SERVED" and r.get("attemptId")}
    both = sorted(a for a, ph in sent.items() if {"INTENT", "OUTCOME"} <= ph and a in served)
    missing_host = sorted(a for a, ph in sent.items() if {"INTENT", "OUTCOME"} <= ph and a not in served)
    print(f"emulator attempts with intent+outcome: {sum(1 for ph in sent.values() if {'INTENT', 'OUTCOME'} <= ph)}; host served rows: {len(served)}; joined: {len(both)}")
    if missing_host:
        print("no host row for:", ", ".join(missing_host[:10]))
    return 0 if len(both) >= int(argv[3]) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
