#!/usr/bin/env python3
"""A scripted node for the QML tests: speaks asom-ut-ctl/1 on stdin/stdout with canned peers and answers, no JVM and no network.
It mirrors `--fake-ui` of the JVM node (FakeNode.kt); tools/check_fake_nodes.py runs one script against both and fails on any
difference, so the QML tests exercise the same wire the real node speaks. LAB / test double: it proves nothing about a device.
Standard library only."""
import base64
import json
import struct
import sys
import zlib

NODE_TAG = "fake0fake0fake0fa"
COLUMNS = ["ts", "callerPkg", "requestedModel", "servedProvider", "servedModel", "egress", "bytesOut", "tokensIn", "tokensOut",
           "costEst", "costBasis", "latencyMs", "status", "requestId", "attemptId", "phase", "attemptIndex", "reach", "terminal",
           "servedClass", "peerNode", "peerAlias", "peerPath", "meshKind", "bytesIn", "meshCode", "destAddr", "addrSource",
           "routeReason", "routeDetail", "droppedFields", "overheadBytes", "overheadBasis", "sessionId"]
PROJECTED = ["ts", "requestId", "requestedModel", "servedProvider", "servedModel", "egress", "reach", "servedClass", "peerNode",
             "peerAlias", "peerPath", "routeReason", "status", "latencyMs", "tokensIn", "tokensOut", "terminal", "meshCode"]
POLICIES = {"auto", "cheapest", "fastest", "best-reasoning", "local-only"}
PEERS = [("fake-deck", {"fake", "fake-interrupt"}, False), ("fake-cooling-peer", {"fake-cooling"}, True)]
MAX_LINE = 1 << 20

# S2 (s2-ubuntu-touch): the scripted model services; mirrors FakeModels in FakeNode.kt (check_fake_nodes.py compares the frames).
REVISION = "0123456789abcdef0123456789abcdef01234567"
SHA = "a" * 64
INTERRUPTED_TEXT = "the app was paused, so the answer was cut"
INSTALLED = []


def model_row(model_id, size, fit, reasons, need, starter):
    return {"id": model_id, "bytes": size, "licence": "Apache-2.0", "publisher": "fake-publisher", "revision": REVISION, "sha256": SHA,
            "shaSource": "hashed", "hosts": ["huggingface.co", "*.hf.co"], "fitOk": fit, "fitReasons": reasons, "needRamBytes": need,
            "starter": starter, "ciOnly": False, "state": "verified" if model_id in INSTALLED else "absent", "partialBytes": 0}


def local_record(rid, model):
    rec = {"ts": 3000, "requestId": rid, "requestedModel": model, "servedProvider": "local", "servedModel": model, "egress": "local",
           "reach": "local", "servedClass": "local", "peerNode": None, "peerAlias": None, "peerPath": None, "routeReason": None,
           "status": 200, "latencyMs": 12, "tokensIn": 3, "tokensOut": 5, "terminal": True, "meshCode": None}
    rec["provenance"] = "served by this device/" + model
    return rec


# S3 (s3-ubuntu-touch): the scripted mesh. It is switched on by the first `net.list` (the Devices page); until then every frame above behaves
# exactly as before, so tools/check_fake_nodes.py still compares the same 29 frames. The QR is a deterministic test PICTURE (a checker
# pattern in a PNG), not a pairing code: this double pairs nobody. The typed code that pairs is SAS below; three wrong codes end the ceremony.
SAS = "123456"
MESH_NETS = [
    {"id": "wlan0", "kind": "wifi", "name": "wlan0", "addresses": ["192.168.1.20"], "confirmed": False},
    {"id": "rmnet0", "kind": "cellular", "name": "rmnet0", "addresses": ["10.64.0.9"], "confirmed": False},
]


def fake_qr_png():
    n, scale, quiet = 25, 6, 4
    size = (n + 2 * quiet) * scale
    raw = bytearray()
    for py in range(size):
        raw.append(0)
        my = py // scale - quiet
        for px in range(size):
            mx = px // scale - quiet
            dark = 0 <= my < n and 0 <= mx < n and ((mx * 7 + my * 13 + (mx ^ my)) % 3 == 0 or (mx < 7 and my < 7))
            raw.append(0 if dark else 255)

    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)

    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 0, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b"")
    return base64.b64encode(png).decode("ascii")


def out(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False, separators=(",", ":")) + "\n")
    sys.stdout.flush()


def row(rid, model, ts):
    r = {c: None for c in COLUMNS}
    r.update({"ts": ts, "callerPkg": "self-ui:xyz.mdhv.asom.ut", "requestedModel": model, "servedProvider": "peer", "servedModel": "fake",
              "egress": "peer", "bytesOut": 0, "tokensIn": 3, "tokensOut": 4, "costBasis": "none", "latencyMs": 12, "status": 200,
              "requestId": rid, "reach": "peer", "terminal": True, "servedClass": "peer", "peerNode": NODE_TAG, "peerAlias": "fake-deck",
              "peerPath": "lan"})
    return r


def record(rid, model):
    r = row(rid, model, 2000)
    rec = {k: r[k] for k in PROJECTED}
    rec["provenance"] = "served by peer:fake-deck/fake · via lan"
    return rec


def error_for(model):
    if model == "local-only":
        return "LOCAL_ENGINE_ABSENT"
    policy = model in POLICIES
    holders = [p for p in PEERS if p[1]] if policy else [p for p in PEERS if model in p[1]]
    if not holders:
        return "NO_PROVIDER_KEY" if policy else "MODEL_UNKNOWN"
    if all(p[2] for p in holders):
        return "ALL_PROVIDERS_COOLING"
    return None


def main():
    ui_active = False
    state = "idle"
    last = None
    mesh = {"on": False, "window": False, "wrong": 0, "peers": []}

    def emit_state():
        nonlocal last
        if last != state:
            last = state
            out({"t": "state", "node": state, "sessions": 0, "lending": "off"})

    def set_state(s):
        nonlocal state
        state = s
        emit_state()

    def fail(reason):
        sys.stderr.write("asom-ut: protocol violation " + reason + "\n")
        sys.stderr.flush()
        sys.exit(65)

    def read_line():
        line = sys.stdin.buffer.readline(MAX_LINE + 2)
        if not line:
            return None
        if not line.endswith(b"\n"):
            fail("TOO_LONG")
        return line[:-1]

    def mesh_frame(t, f):
        if not ui_active or state == "interrupted":
            out({"t": "error", "rid": None, "code": "INTERRUPTED_BY_SUSPEND"})
            return
        if state == "idle":
            set_state("active")

        def result(what, code):
            out({"t": "mesh.result", "what": what, "code": code})

        if t == "net.list":
            mesh["on"] = True
            out({"t": "net", "list": MESH_NETS})
        elif t in ("net.confirm", "net.unconfirm"):
            for n in MESH_NETS:
                if n["id"] == f["id"]:
                    if t == "net.confirm" and n["kind"] not in ("wifi", "ethernet"):
                        result(t, "KIND_NOT_CONFIRMABLE")
                        return
                    n["confirmed"] = t == "net.confirm"
                    result(t, "ok")
                    return
            result(t, "NO_SUCH_INTERFACE")
        elif t == "pair.open":
            if not any(n["confirmed"] for n in MESH_NETS):
                result("pair.open", "NO_CONFIRMED_NETWORK")
                return
            mesh["window"] = True
            mesh["wrong"] = 0
            result("pair.open", "ok")
            out({"t": "pair.window", "qr": "asom-pair://fake-test-picture", "png": fake_qr_png(), "windowMs": 120000, "port": 11436, "addrs": ["192.168.1.20"]})
            out({"t": "pair.state", "state": "AWAIT_TYPED_CODE", "detail": "", "peer": ""})
        elif t == "pair":
            if not mesh["window"]:
                result("pair.sas", "NO_WINDOW")
                return
            result("pair.sas", "ok")
            if f.get("value", "").replace(" ", "") == SAS:
                mesh["window"] = False
                mesh["peers"].append({"peer": "fakelaptop0000000", "alias": "fake-laptop", "status": "paired", "borrow": False, "state": False})
                out({"t": "pair.state", "state": "DONE", "detail": "", "peer": "fakelaptop0000000"})
                out({"t": "pair.state", "state": "CLOSED", "detail": "DONE", "peer": ""})
            else:
                mesh["wrong"] += 1
                if mesh["wrong"] >= 3:
                    mesh["window"] = False
                    out({"t": "pair.state", "state": "ABORTED", "detail": "TRIES_EXHAUSTED", "peer": ""})
                    out({"t": "pair.state", "state": "CLOSED", "detail": "ABORTED", "peer": ""})
        elif t == "pair.cancel":
            if mesh["window"]:
                mesh["window"] = False
                out({"t": "pair.state", "state": "CLOSED", "detail": "CANCELLED", "peer": ""})
            result("pair.cancel", "ok")
        else:
            peer = next((p for p in mesh["peers"] if p["peer"] == f.get("peer")), None)
            what = "peer.op" if t in ("peer.op", "revoke") else t
            if peer is None:
                result(what, "NO_SUCH_PEER")
                return
            if t == "peer.grant":
                peer["borrow"], peer["state"] = f["borrow"], f["status"]
            elif t == "peer.op" and f["op"] == "suspend":
                peer["status"] = "suspended"
            elif t == "peer.op" and f["op"] == "restore":
                peer["status"] = "paired"
            elif t == "peer.op" and f["op"] == "forget":
                mesh["peers"].remove(peer)
            elif t == "revoke":
                peer["status"] = "revoked"
            result(what, "ok")

    first = read_line()
    if first is None:
        sys.exit(0)
    try:
        hello = json.loads(first.decode("utf-8"))
    except ValueError:
        fail("NOT_JSON")
    if hello != {"t": "hello", "v": 1}:
        fail("BAD_FIELD")
    out({"t": "hello_ack", "nodeTag": NODE_TAG, "keyStorage": "file"})
    emit_state()
    while True:
        raw = read_line()
        if raw is None:
            return
        try:
            f = json.loads(raw.decode("utf-8"))
        except ValueError:
            fail("NOT_JSON")
        t = f.get("t") if isinstance(f, dict) else None
        if t == "lifecycle":
            s = f.get("state")
            if s == "active":
                ui_active = True
                if state == "interrupted":
                    set_state("idle")
            else:
                ui_active = False
                if state in ("idle", "active"):
                    set_state("interrupted")
        elif t == "peers":
            if f.get("op") == "open":
                if not ui_active or state == "interrupted":
                    out({"t": "error", "rid": None, "code": "INTERRUPTED_BY_SUSPEND"})
                else:
                    if state == "idle":
                        set_state("active")
                    out({"t": "peers", "list": mesh["peers"] if mesh["on"] else [{"alias": p[0]} for p in PEERS]})
        elif t in ("net.list", "net.confirm", "net.unconfirm", "pair.open", "pair.cancel", "peer.op", "peer.grant", "peer.endpoint") or (
                t == "pair" and mesh["on"] and f.get("op") == "confirm") or (t == "revoke" and mesh["on"]):
            mesh_frame(t, f)
        elif t == "borrow" and mesh["on"]:
            rid = f["rid"]
            lenders = [p for p in mesh["peers"] if p["borrow"] and p["status"] == "paired"]
            if not lenders:
                out({"t": "error", "rid": rid, "code": "NO_PROVIDER_KEY"})
            elif not ui_active or state == "interrupted":
                out({"t": "error", "rid": rid, "code": "INTERRUPTED_BY_SUSPEND"})
            else:
                if state == "idle":
                    set_state("active")
                out({"t": "chunk", "rid": rid, "delta": "From "})
                out({"t": "chunk", "rid": rid, "delta": lenders[0]["alias"] + "."})
                rec = record(rid, f["model"])
                rec["peerAlias"] = lenders[0]["alias"]
                rec["provenance"] = "served by peer:" + lenders[0]["alias"] + "/fake \u00b7 via lan"
                out({"t": "end", "rid": rid, "record": rec})
        elif t == "borrow":
            rid, model = f["rid"], f["model"]
            code = error_for(model)
            if code is not None:
                out({"t": "error", "rid": rid, "code": code})
            elif not ui_active or state == "interrupted":
                out({"t": "error", "rid": rid, "code": "INTERRUPTED_BY_SUSPEND"})
            else:
                if state == "idle":
                    set_state("active")
                out({"t": "chunk", "rid": rid, "delta": "Hello "})
                if model == "fake-interrupt":
                    out({"t": "error", "rid": rid, "code": "MESH_STREAM_INTERRUPTED"})
                else:
                    out({"t": "chunk", "rid": rid, "delta": "from the fake node."})
                    out({"t": "end", "rid": rid, "record": record(rid, model)})
        elif t == "catalogue.list":
            out({"t": "catalogue", "profile": {"class": "phone", "os": "ubuntu-touch", "arch": "aarch64", "totalRamBytes": 6000000000,
                                                "availableAppBytes": 3000000000, "freeStorageBytes": 20000000000},
                 "models": [model_row("fake-small", 1000, True, [], 500000000, True),
                            model_row("fake-big", 9000000000, False, ["needs 9400000000 bytes of RAM, limit is 4200000000 (700 permille of total)"],
                                      9400000000, False)]})
        elif t == "engine.status":
            out({"t": "engine.status", "status": {"present": True, "backend": "CPU", "commit": "fake", "reason": "", "nCtx": 2048,
                                                   "installed": list(INSTALLED)}})
        elif t == "download.start":
            mid = f["modelId"]
            if not ui_active or state == "interrupted":
                out({"t": "download.done", "modelId": mid, "result": "interrupted", "detail": INTERRUPTED_TEXT})
            else:
                if state == "idle":
                    set_state("active")
                if mid != "fake-small":
                    out({"t": "download.done", "modelId": mid, "result": "unknown_model", "detail": "this model is not in the one-click list"})
                elif f["bytes"] != 1000 or f["sha256"] != SHA:
                    out({"t": "download.done", "modelId": mid, "result": "consent_mismatch",
                         "detail": "the size or checksum shown to you is not the one this node would fetch"})
                elif "fake-small" in INSTALLED:
                    out({"t": "download.done", "modelId": mid, "result": "ok", "detail": "already installed; nothing was fetched"})
                else:
                    out({"t": "download.progress", "modelId": mid, "bytes": 500, "total": 1000})
                    out({"t": "download.progress", "modelId": mid, "bytes": 1000, "total": 1000})
                    INSTALLED.append("fake-small")
                    out({"t": "download.done", "modelId": mid, "result": "ok", "detail": "verified 1000 bytes, sha256 matches"})
        elif t == "engine.verify":
            mid = f["modelId"]
            if not ui_active or state == "interrupted":
                out({"t": "engine.verified", "modelId": mid, "ok": False, "checks": [], "tokPerSecX10": None, "reason": INTERRUPTED_TEXT})
            else:
                if state == "idle":
                    set_state("active")
                if mid not in INSTALLED:
                    out({"t": "engine.verified", "modelId": mid, "ok": False, "checks": [], "tokPerSecX10": None, "reason": "this model is not installed"})
                else:
                    out({"t": "engine.verified", "modelId": mid, "ok": True,
                         "checks": [{"id": "C1", "status": "PASS", "detail": "model installed"}], "tokPerSecX10": 123, "reason": ""})
        elif t == "generate.start":
            rid, mid = f["rid"], f["modelId"]
            if not ui_active or state == "interrupted":
                out({"t": "error", "rid": rid, "code": "INTERRUPTED_BY_SUSPEND"})
            else:
                if state == "idle":
                    set_state("active")
                if mid not in INSTALLED:
                    out({"t": "error", "rid": rid, "code": "MODEL_UNKNOWN"})
                else:
                    out({"t": "generate.token", "rid": rid, "delta": "Hello "})
                    out({"t": "generate.token", "rid": rid, "delta": "from the local engine."})
                    out({"t": "generate.end", "rid": rid, "record": local_record(rid, mid),
                         "usage": {"promptTokens": 3, "completionTokens": 5}, "tokPerSecX10": 456, "finish": "stop"})
        elif t in ("download.cancel", "generate.cancel"):
            pass
        elif t in ("pair", "revoke", "export"):
            out({"t": "error", "rid": None, "code": "UNSUPPORTED_BY_DRIVER"})
        elif t == "ledger":
            out({"t": "rows", "rows": [row("fake-1", "fake", 1000)][: f.get("limit", 1)]})
        elif t == "selftest":
            out({"t": "selftest", "result": {"selftest": "ok", "profile": "fake-ui"}})
        elif t == "shutdown":
            return
        elif t == "cancel":
            pass
        else:
            fail("UNKNOWN_TYPE")


if __name__ == "__main__":
    main()
