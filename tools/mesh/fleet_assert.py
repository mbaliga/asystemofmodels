#!/usr/bin/env python3
"""The linux-fleet assertions, one printed line each (PASS, FAIL, BLOCKED(reason), NOTE, SKIP). Standard library only; run it as `python3 -I`.

    fleet_assert.py --run <out of fleet_run.py> [--report <asom-loadgen report.json>] [--key-file <file holding the dummy key>] [--evidence <file.jsonl>]
    fleet_assert.py --selftest

The run directory (written by fleet_run.py): meta.json, bridge.pcap, nodes/<A..E>/{ledger.jsonl, trace.jsonl, identity.json, loadgen.jsonl, frames.jsonl, home/, tmp/}, transcripts/.
VIRTUALIZED - NOT DEVICE EVIDENCE. Exit 1 when any line is FAIL; BLOCKED is not a pass and is not hidden: it names the defect that stops the check.

What each family can and cannot show (docs/s3/FLEET.md, "What each check proves"):
  * ledger laws and joins: the exported accounts agree with each other and with the law text. Not that a row is true.
  * the bridge pcap: FLOW SHAPE only (who talked to whom on which ports, and when). Inter-node traffic is TLS 1.3, so it says nothing about content.
  * the frame tap (a test-only decrypted-frame log on every node): CONTENT claims, e.g. that the key never travelled in a frame.
  * file greps: that the dummy key is in no file of the nodes that must not hold it. A grep proves only what its positive control proves it can find.
"""
import base64
import contextlib
import io
import json
import os
import re
import struct
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import join_ledgers as jl  # noqa: E402  (the independent checker; it is imported for its parsing and laws, never for the Kotlin report)

LABEL = "VIRTUALIZED - NOT DEVICE EVIDENCE"
ADVICE_CODES = {"none", "followed", "partly-followed", "clamped", "rejected-invalid", "stale", "timeout", "unavailable"}
ADVICE_DETAIL = re.compile(r"^m=[^;]*;want=[A-H,]*(\|kick:[A-H,]*)?;applied=[A-H,]*(\|kick:[A-H,]*)?;why=[^;]*$")


class Out:
    def __init__(self, evidence=None):
        self.lines, self.evidence, self.fails = [], evidence, 0

    def emit(self, status, name, detail=""):
        text = f"{status:<8} {name}" + (f": {detail}" if detail else "")
        print(text, flush=True)
        self.lines.append((status, name, detail))
        if status == "FAIL":
            self.fails += 1
        if self.evidence:
            with open(self.evidence, "a", encoding="utf-8") as f:
                f.write(json.dumps({"step": name, "ok": status in ("PASS", "NOTE", "SKIP"), "status": status, "detail": detail, "label": LABEL}) + "\n")


# ---------------------------------------------------------------------------------------------------------------------------------- pcap
def read_pcap(path):
    """Yields (ts_ms, proto, src_ip, sport, dst_ip, dport, tcp_flags) for every IPv4 TCP or UDP packet. Ethernet, Linux cooked v1 and v2 captures."""
    with open(path, "rb") as f:
        data = f.read()
    if len(data) < 24:
        return
    magic = data[:4]
    if magic in (b"\xd4\xc3\xb2\xa1", b"\x4d\x3c\xb2\xa1"):
        end, nano = "<", magic == b"\x4d\x3c\xb2\xa1"
    elif magic in (b"\xa1\xb2\xc3\xd4", b"\xa1\xb2\x3c\x4d"):
        end, nano = ">", magic == b"\xa1\xb2\x3c\x4d"
    else:
        raise ValueError("not a pcap file (pcapng is not read; tcpdump -w writes pcap)")
    link = struct.unpack(end + "I", data[20:24])[0]
    off = 24
    while off + 16 <= len(data):
        sec, frac, caplen, _ = struct.unpack(end + "IIII", data[off:off + 16])
        off += 16
        pkt = data[off:off + caplen]
        off += caplen
        ts = sec * 1000 + (frac // 1_000_000 if nano else frac // 1000)
        if link == 1 and len(pkt) >= 14:
            et, ip = struct.unpack(">H", pkt[12:14])[0], pkt[14:]
            if et == 0x8100 and len(pkt) >= 18:
                et, ip = struct.unpack(">H", pkt[16:18])[0], pkt[18:]
        elif link == 113 and len(pkt) >= 16:
            et, ip = struct.unpack(">H", pkt[14:16])[0], pkt[16:]
        elif link == 276 and len(pkt) >= 20:
            et, ip = struct.unpack(">H", pkt[0:2])[0], pkt[20:]
        else:
            continue
        if et != 0x0800 or len(ip) < 20 or ip[0] >> 4 != 4:
            continue
        ihl, proto = (ip[0] & 15) * 4, ip[9]
        src, dst = ".".join(map(str, ip[12:16])), ".".join(map(str, ip[16:20]))
        if proto in (6, 17) and len(ip) >= ihl + 8:
            sp, dp = struct.unpack(">HH", ip[ihl:ihl + 4])
            flags = ip[ihl + 13] if proto == 6 and len(ip) >= ihl + 14 else 0
            yield ts, "tcp" if proto == 6 else "udp", src, sp, dst, dp, flags
        else:
            yield ts, "other-%d" % proto, src, 0, dst, 0, 0


TEARDOWN_SLACK_MS = 3_000
TEARDOWN_PACKETS_PER_SESSION = 16  # GOAWAY segment, its ACK, close_notify, FIN/ACK both ways, RST: 6 to 8 on the wire, 16 leaves room for a retransmitted one


def account_teardown(rest, closes):
    """Split [rest] (packets, as read_pcap yields them) into (accounted, unaccounted). A packet is accounted when a SESSION close or GOAWAY row of the SAME node pair, written
    by either end within TEARDOWN_SLACK_MS of it, exists and that session has not used up TEARDOWN_PACKETS_PER_SESSION. [closes] is a list of (ts_ms, frozenset({ip_x, ip_y}), session_id).
    A session that closes in the idle window (the node's own idle rule, rows on both nodes) legitimately puts its own teardown on the wire; anything else is not explained by a row."""
    used = {}
    ok, left = [], []
    for p in sorted(rest, key=lambda q: q[0]):
        pair = frozenset((p[2], p[4]))
        hit = next((c for c in closes if c[1] == pair and abs(c[0] - p[0]) <= TEARDOWN_SLACK_MS and used.get(c[2], 0) < TEARDOWN_PACKETS_PER_SESSION), None)
        if hit:
            used[hit[2]] = used.get(hit[2], 0) + 1
            ok.append(p)
        else:
            left.append(p)
    return ok, left


def pcap_checks(out, pcap, node_ips, port, idle, gone_ips=(), closes=(), mock=None):
    pk = list(read_pcap(pcap))
    out.emit("PASS" if pk else "FAIL", "pcap-non-vacuous", f"{len(pk)} IPv4 TCP/UDP packets on the bridge (BPF `ip and (tcp or udp)`; ARP, IPv6 ND/MLD and IGMP are outside the filter by construction, and IPv6 is disabled on the network)")
    foreign = [p for p in pk if p[1] != "tcp"]
    out.emit("PASS" if not foreign else "FAIL", "pcap-tcp-only", f"{len(pk) - len(foreign)} TCP packets, {len(foreign)} other" + (f"; first: {foreign[0][1]} {foreign[0][2]}:{foreign[0][3]} -> {foreign[0][4]}:{foreign[0][5]}" if foreign else ""))
    udp5353 = [p for p in pk if p[1] == "udp" and 5353 in (p[3], p[5])]
    out.emit("PASS" if not udp5353 else "FAIL", "pcap-no-mdns", f"{len(udp5353)} UDP packets on port 5353 (no mDNS in S3)")
    tcp_all = [p for p in pk if p[1] == "tcp"]
    # TEST ONLY mock provider (docs/s3/FLEET.md): the one non-node address on the bridge. Its flows are judged apart: only node A may talk to it, only on its own port. Everything else is judged as before.
    is_mock = (lambda p: mock is not None and mock["ip"] in (p[2], p[4]))
    tcp = [p for p in tcp_all if not is_mock(p)]
    if mock is not None:
        mp = [p for p in tcp_all if is_mock(p)]
        bad = [p for p in mp if not ((p[2] == mock["ip"] and p[3] == mock["port"] and p[4] == mock["allowed"]) or (p[4] == mock["ip"] and p[5] == mock["port"] and p[2] == mock["allowed"]))]
        out.emit("PASS" if not bad else "FAIL", "pcap-mock-provider-flows-only-A", f"{len(mp)} TCP packets to or from the TEST ONLY mock provider {mock['ip']}:{mock['port']}, {len(bad)} not between it and node A ({mock['allowed']})"
                 + (f"; first: {bad[0][2]}:{bad[0][3]} -> {bad[0][4]}:{bad[0][5]}" if bad else ""))
    stray = [p for p in tcp if p[2] not in node_ips or p[4] not in node_ips]
    off_port = [p for p in tcp if port not in (p[3], p[5])]
    out.emit("PASS" if not stray else "FAIL", "pcap-only-node-addresses", f"{len(tcp)} TCP packets" + (" (the mock provider's flows are judged by pcap-mock-provider-flows-only-A)" if mock is not None else "") + f", {len(stray)} with an endpoint outside the node addresses {sorted(node_ips)}")
    out.emit("PASS" if not off_port else "FAIL", "pcap-only-mesh-port", f"{len(off_port)} TCP packets whose neither end is the mesh port {port}")
    if idle:
        n = [p for p in pk if idle[0] <= p[0] < idle[1]]  # includes the mock's flows: no provider traffic is expected while idle
        # A node that moved to another address leaves a TCP connection that its peers' kernels keep retransmitting into (tcp_retries2 allows about 15 minutes): data segments toward the OLD
        # address, with the exponential back-off. That is the kernel answering a vanished peer, not a node initiating anything; they are counted and listed apart, never silently dropped.
        stale = [p for p in n if gone_ips and p[4] in gone_ips and p[6] & 0x18 == 0x18]
        rest0 = [p for p in n if p not in stale]
        # A session the node closes by its own idle rule INSIDE the window writes its teardown (GOAWAY, close_notify, FIN/RST, ACKs); the SESSION close and GOAWAY:idle rows of both nodes are the
        # evidence, and a packet is explained only by a row of the same node pair within TEARDOWN_SLACK_MS (run 50456970804: 35 packets = 15 kernel retransmissions + 20 teardown packets of 7 idle closes
        # at +36 to +39 s and +163 to +169 s; the earlier 45 s window ended before the first idle close and so never saw one).
        torn, rest = account_teardown(rest0, closes)
        fmt = lambda p: f"+{(p[0] - idle[0]) / 1000:.1f}s {p[2]}:{p[3]}>{p[4]}:{p[5]} flags=0x{p[6]:02x}"
        out.emit("PASS" if not rest else "FAIL", "pcap-idle-window-silent", f"{len(rest)} TCP/UDP packets in the idle window of {(idle[1] - idle[0]) // 1000} s (mesh enabled, A-E lending, no caller) that no SESSION close or GOAWAY row of the same node pair explains"
                 + (f"; first: {'; '.join(fmt(p) for p in rest[:12])}" if rest else ""))
        if torn:
            out.emit("NOTE", "pcap-idle-session-teardown", f"{len(torn)} packets in the idle window are the teardown of {len({c[2] for c in closes if any(c[1] == frozenset((p[2], p[4])) and abs(c[0] - p[0]) <= TEARDOWN_SLACK_MS for p in torn)})} sessions the nodes closed by their own idle rule (rows SESSION close / GOAWAY:idle within {TEARDOWN_SLACK_MS // 1000} s on the same node pair, at most {TEARDOWN_PACKETS_PER_SESSION} packets per session)")
        if stale:
            out.emit("NOTE", "pcap-idle-kernel-retransmissions", f"{len(stale)} data segments in the idle window toward {sorted(gone_ips)} (the address B left); they are one stale connection's TCP retransmissions with back-off, sent by the kernel of the peer that still held it")
    flows = {}
    for p in tcp:
        k = tuple(sorted([(p[2], p[3]), (p[4], p[5])]))
        flows[k] = flows.get(k, 0) + 1
    pairs = {}
    for (a, b), c in flows.items():
        key = tuple(sorted([a[0], b[0]]))
        pairs[key] = pairs.get(key, 0) + 1
    out.emit("NOTE", "pcap-flow-shape", f"{len(flows)} TCP connections between {len(pairs)} node pairs (flow shape only: the payload is TLS 1.3 and says nothing about content)")


# ---------------------------------------------------------------------------------------------------------------------------------- leak grep
def grep_tree(root, needles, skip=()):
    """(files scanned, hits) over every regular file under [root], raw bytes, no decoding assumptions."""
    files, hits = 0, []
    for d, _, names in os.walk(root):
        for n in names:
            p = os.path.join(d, n)
            if n in skip or os.path.islink(p) or not os.path.isfile(p):
                continue
            try:
                with open(p, "rb") as f:
                    blob = f.read()
            except OSError:
                continue
            files += 1
            for nd in needles:
                if nd.encode() in blob:
                    hits.append(p)
                    break
    return files, hits


def tap_hits(frames_path, needles):
    """(frames scanned, hits) over a frame tap file: every payload is decoded, so a key sent inside a frame is found whatever its base64 alignment."""
    n, hits = 0, 0
    with open(frames_path, "rb") as f:
        for line in f:
            m = re.search(rb'"payloadB64":"([^"]*)"', line)
            if not m:
                continue
            n += 1
            dec = base64.b64decode(m.group(1))
            if any(nd.encode() in dec or nd.encode() in line for nd in needles):
                hits += 1
    return n, hits


# ---------------------------------------------------------------------------------------------------------------------------------- helpers over the run
def load(run):
    with open(os.path.join(run, "meta.json"), encoding="utf-8") as f:
        meta = json.load(f)
    nodes = []
    for n in sorted(meta["nodes"]):
        d = os.path.join(run, "nodes", n)
        node = jl.load_node(d) if os.path.isfile(os.path.join(d, "ledger.jsonl")) else {"name": n, "tag": None, "rows": []}
        node["name"] = n
        node["tag"] = node["tag"] or meta["nodes"][n].get("tag")
        node["dir"] = d
        node["trace"] = []
        tp = os.path.join(d, "trace.jsonl")
        if os.path.isfile(tp):
            node["trace"] = [l for l in open(tp, encoding="utf-8") if l.strip()]
        node["results"] = []
        lp = os.path.join(d, "loadgen.jsonl")
        if os.path.isfile(lp):
            node["results"] = [json.loads(l) for l in open(lp, encoding="utf-8") if l.strip()]
        nodes.append(node)
    return meta, nodes


def by_name(nodes, n):
    return next(x for x in nodes if x["name"] == n)


def placed_shares(nodes, t_from, t_to):
    """Placed attempts per target in [t_from, t_to): peer intent rows, cloud intent rows, and terminal rows served locally (self). Same definition as the Kotlin report's."""
    tag2name = {n["tag"]: n["name"] for n in nodes if n["tag"]}
    counts = {}
    for n in nodes:
        for r in n["rows"]:
            ts = r.get("ts") or 0
            if not (t_from <= ts < t_to):
                continue
            if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "INTENT":
                k = tag2name.get(r.get("peerNode"), "tag:" + str(r.get("peerNode")))
            elif r.get("meshKind") is None and r.get("egress") == "CLOUD" and r.get("phase") == "INTENT":
                k = "cloud@" + n["name"]
            elif r.get("terminal") and r.get("servedClass") == "LOCAL":
                k = "self@" + n["name"]
            else:
                continue
            counts[k] = counts.get(k, 0) + 1
    return counts


def advice_counts(nodes, names=("A", "B")):
    c = {}
    detail_bad = []
    for n in nodes:
        if n["name"] not in names:
            continue
        for r in n["rows"]:
            if r.get("terminal") and r.get("adviceCode") is not None:
                code = r["adviceCode"]
                c[code] = c.get(code, 0) + 1
                if code not in ADVICE_CODES:
                    detail_bad.append(f"{n['name']}: unknown code {code}")
                if r.get("adviceDetail") is not None and not ADVICE_DETAIL.match(r["adviceDetail"]):
                    detail_bad.append(f"{n['name']}: detail grammar {r['adviceDetail'][:60]}")
    return c, detail_bad


# ---------------------------------------------------------------------------------------------------------------------------------- the assertions
def e_probe_due(kick_ts, backoff_ms=300_000, cap_ms=3_600_000):
    """When a kicked lender is next due a probe: the last kick plus a back-off that doubles with each strike (Kick.kt: kickBackoffMs 5 min, kickBackoffCapMs 1 h)."""
    d = min(cap_ms, backoff_ms * (1 << max(0, len(kick_ts) - 1)))
    return max(kick_ts) + d


def revoke_checks(out, A, tags, ch, meta):
    t_rev = ch.get("revokeDMs")
    if t_rev:
        after = [r for r in A["rows"] if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "INTENT" and r.get("peerNode") == tags["D"] and (r.get("ts") or 0) > t_rev + 2000]
        out.emit("PASS" if not after else "FAIL", "d-no-attempts-after-revoke", f"{len(after)} placement intents on D more than 2 s after A revoked it")
        peers = meta.get("peersOnAAfterRevoke", "")
        d_line = next((l for l in peers.splitlines() if f"tag={tags['D']}" in l), "")
        out.emit("PASS" if "status=REVOKED" in d_line else "FAIL", "d-shown-revoked-on-A", f"`asom peers` on A right after the revoke: {d_line.strip()[:160]!r}")
        revrows = [r for r in A["rows"] if r.get("meshKind") == "REVOCATION"]
        out.emit("NOTE", "d-revocation-rows", f"{len(revrows)} REVOCATION rows on A (a REVOKE_NOTICE is sent only while a session to D is open; none open is a legitimate 0)")
        served = [r for r in A["rows"] if r.get("meshKind") == "INFER_SERVED" and r.get("peerNode") == tags["D"] and (r.get("ts") or 0) > t_rev + 2000]
        # The tap line is {"dir","type","name","stream","len","payloadB64"}: it carries NO peer identity, and B, C and E stay PAIRED with inbound=infer on A, so an inbound
        # INFER_OFFER/INFER_BODY after the revoke is usually theirs (hosted run 50652915160: 4 such frames; A's ledger shows 0 rows for D and 3 served outcomes for B). The frame count
        # is therefore reported, not judged. What the contract promises about a revoked peer is judged from A's own ledger, which names the peer: A served D nothing after the
        # grace (any INFER_SERVED row naming D, intent or outcome), and A closed D's open session promptly: a GOAWAY:revoked and a SESSION close row for D within 5 s of the revoke.
        fp = os.path.join(A["dir"], "frames.jsonl")
        off = meta.get("aFramesBeforeRevoke", 0)
        offers = 0
        if os.path.isfile(fp):
            with open(fp, "rb") as f:
                for i, line in enumerate(f):
                    if i >= off and b'"dir":"in"' in line and (b'"name":"INFER_OFFER"' in line or b'"name":"INFER_BODY"' in line):
                        offers += 1
        others = sum(1 for r in A["rows"] if r.get("meshKind") == "INFER_SERVED" and r.get("peerNode") != tags["D"] and (r.get("ts") or 0) > t_rev)
        out.emit("PASS" if not served else "FAIL", "d-next-frame-refused", f"after the revoke A served {len(served)} attempts for D (INFER_SERVED rows naming D); the tap shows {offers} inbound INFER_OFFER/INFER_BODY frames from any peer (it names none) and A wrote {others} INFER_SERVED rows for the other peers in the same time (D ran {meta.get('dProbeAfterRevokeExit')!r} as its probe exit)")
        d_open = any(r.get("peerNode") == tags["D"] and t_rev - 10_000 <= (r.get("ts") or 0) <= t_rev for r in A["rows"])
        goaway = [r for r in A["rows"] if r.get("peerNode") == tags["D"] and r.get("meshKind") == "CONTROL" and r.get("meshCode") == "GOAWAY:revoked" and t_rev - 1000 <= (r.get("ts") or 0) <= t_rev + 5000]
        closed = [r for r in A["rows"] if r.get("peerNode") == tags["D"] and r.get("meshKind") == "SESSION" and r.get("meshCode") == "close" and t_rev - 1000 <= (r.get("ts") or 0) <= t_rev + 5000]
        if not d_open:
            out.emit("NOTE", "d-session-closed-on-revoke", "no row for D in the 10 s before the revoke: no session was open, so there was nothing to close")
        else:
            out.emit("PASS" if goaway and closed else "FAIL", "d-session-closed-on-revoke", f"D had rows on A in the 10 s before the revoke; A wrote {len(goaway)} GOAWAY:revoked and {len(closed)} SESSION close rows for D within 5 s of it" + (f" (first at +{min(r['ts'] for r in goaway + closed) - t_rev} ms)" if goaway or closed else ""))
    else:
        out.emit("FAIL", "d-no-attempts-after-revoke", "no revoke time in meta.json")


def run_all(run, report_path, key_file, evidence):
    out = Out(evidence)
    meta, nodes = load(run)
    ch, t0, L = meta.get("chaos", {}), meta.get("t0Ms", 0), meta.get("loadSeconds", 0)
    names = {n["name"] for n in nodes}
    tags = {n["name"]: n["tag"] for n in nodes}
    A, B = by_name(nodes, "A"), by_name(nodes, "B")

    out.emit("PASS" if not meta.get("defaultRouteOnA", True) else "FAIL", "no-default-route", "the fleet network is internal: no default route, so the core `no-gw` fingerprint applies for the whole run")
    w = meta.get("wrongSasRefused")
    out.emit("PASS" if w and w["aExit"] != 0 and w["eExit"] != 0 else "FAIL", "wrong-sas-refused", f"typed wrong code x3 between A and E: exits {w}")
    total_req = sum(len(n["results"]) for n in nodes)
    out.emit("PASS" if total_req >= 600 else "FAIL", "load-volume", f"{total_req} requests from A and B (>= 600 required for the full run; the profile was builtin:sustained for {L} s)")

    # ledger joins, the four laws, and the two checkers
    res = jl.check(nodes)
    for law, v in res["laws"].items():
        out.emit("PASS" if v["violationCount"] == 0 and v["cases"] > 0 else "FAIL", f"law-{law}", f"cases={v['cases']} violations={v['violationCount']}" + ("; " + "; ".join(v["violations"][:3]) if v["violationCount"] else ""))
    j = res["joins"]["attempts"]
    bad_orphans = j["orphansInClosedSessions"] != 0 or j["attemptsJoined"] <= 0
    out.emit("PASS" if not bad_orphans else "FAIL", "ledger-joins-complete",
             f"attempts joined={j['attemptsJoined']}, orphans on sessions closed by both nodes={j['orphansInClosedSessions']} (plus {j['orphansOfferRacedLenderClose']} offers that raced the lender's own GOAWAY: no byte came back, 599, never read by the lender); all orphans: requester={j['requesterOrphans']} lender={j['lenderOrphans']} (sessions the chaos killed have no close row and are not judged), external={j['externalAttempts']}, collisions={j['collisions']}"
             + ("; ORPHANS: " + " | ".join(j["orphanDetail"][:8]) if bad_orphans or j["orphansOfferRacedLenderClose"] else ""))
    if report_path and os.path.isfile(report_path):
        with open(report_path, encoding="utf-8") as f:
            kreport = json.load(f)
        lines, ok = jl.compare(res, kreport)
        out.emit("PASS" if ok else "FAIL", "checkers-agree", f"{len(lines)} shared numbers, Kotlin asom-loadgen report == join_ledgers.py" + ("" if ok else ": " + "; ".join(l for l in lines if l.startswith("FAIL"))[:300]))
        tr = kreport.get("trace", {})
        for n in ("A", "B"):
            t = tr.get(n)
            ok = isinstance(t, dict) and t.get("chainOk") is True and t.get("planLines", 0) > 0 and t.get("integrityFailures", 1) == 0
            out.emit("PASS" if ok else "FAIL", f"replay-chain-{n}", f"{t.get('lines') if isinstance(t, dict) else '?'} trace lines, {t.get('planLines') if isinstance(t, dict) else '?'} plan lines, integrity failures {t.get('integrityFailures') if isinstance(t, dict) else '?'}")
        out.emit("NOTE", "replay-replan", "re-plan equality is UNAVAILABLE offline: the exported trace holds digests of the router's inputs, not the inputs (the in-process replay is PipelineTest's). 'replay mismatches 0' here means the hash chain and every line shape verify.")
    else:
        out.emit("FAIL", "checkers-agree", "no Kotlin report was given (--report)")

    # spread during contention: after the warm-up, before the first chaos event
    kill = ch.get("killCMs", t0 + int(0.3 * L * 1000))
    shares = placed_shares(nodes, t0 + int(0.05 * L * 1000), kill)
    lenders = {k: v for k, v in shares.items() if not k.startswith(("self@", "cloud@"))}
    tot = sum(lenders.values())  # the same population on both sides: peer placements only (self@ and cloud@ are neither counted nor in the denominator)
    if len(lenders) >= 3 and tot:
        mx = max(lenders.items(), key=lambda kv: kv[1])
        out.emit("PASS" if mx[1] * 1000 <= 700 * tot else "FAIL", "spread-le-70pct", f"{len(lenders)} lenders placed on, {tot} peer placements in the contention window, max {mx[0]} {mx[1] * 100 // tot}% (limit 70%): {shares}")
    else:
        out.emit("FAIL", "spread-le-70pct", f"fewer than 3 lenders were placed on in the window ({shares}); the bound is not testable")

    # C: interruption or failover, then reused after the rejoin
    t_kill, t_start = ch.get("killCMs"), ch.get("startCMs")
    if t_kill and t_start:
        hit = [r for n in nodes for r in n["results"] if (r.get("interrupted") or r.get("failover")) and t_kill - 5000 <= r.get("startWallMs", 0) <= t_start + 60000]
        out.emit("PASS" if hit else "FAIL", "c-interruption-or-failover", f"{len(hit)} requests started in [kill-5s, restart+60s] were interrupted or carried X-Asom-Failover")
        reused = [r for n in (A, B) for r in n["rows"] if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "INTENT" and r.get("peerNode") == tags["C"] and (r.get("ts") or 0) > t_start + 20000]
        out.emit("PASS" if reused else "FAIL", "c-reused-after-rejoin", f"{len(reused)} placement intents on C after its restart + 20 s")
    else:
        out.emit("FAIL", "c-interruption-or-failover", "no kill/restart times in meta.json")

    # B: reused after the address change; the new endpoint came from B's HELLO
    t_ip = ch.get("ipChangeBMs")
    if t_ip:
        new = meta.get("bNewIp", "")
        served = [r for r in A["rows"] if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "OUTCOME" and r.get("peerNode") == tags["B"] and 200 <= (r.get("status") or 0) <= 299 and (r.get("ts") or 0) > t_ip + 10000]
        a_dials = [r for r in A["rows"] if r.get("meshKind") == "DIAL" and r.get("phase") == "OUTCOME" and r.get("meshCode") == "connected" and str(r.get("destAddr", "")).startswith(new + ":") and (r.get("ts") or 0) > t_ip]
        # A dial of B in the last 30 s of the load (or after it) cannot be judged: A has no time left to place anything on B. (Runs 50303017696 and e747721: B first dialled A at about +960 s because its sessions were dead
        # and nothing closed them; counted as a dial that late it would send the check to the wrong branch, blaming A for not learning an address it was never given in time.)
        load_end = meta.get("loadEndMs") or (t0 + L * 1000)
        b_all = [r for r in B["rows"] if r.get("meshKind") == "DIAL" and r.get("phase") == "OUTCOME" and r.get("meshCode") == "connected" and r.get("peerNode") == tags["A"] and (r.get("ts") or 0) > t_ip]
        b_dials = [r for r in b_all if (r.get("ts") or 0) < load_end - 30_000]  # A needs time to act on the hello (the served check below also starts 10 s after the move)
        src = sorted({r.get("addrSource") for r in a_dials})
        # (1) what B itself did: the SAME interface stayed confirmed and the listener, if open, is on the new address (the confirmation-binds-an-interface rule of S3_PLAN 4.6)
        try:
            with open(os.path.join(B["dir"], "status.json"), encoding="utf-8") as f:
                bst = json.load(f)
            eth = next((x for x in bst.get("networks", []) if x.get("name") == "eth0"), {})
            lst = bst.get("listener", {})
            bound_ok = (not lst.get("open")) or lst.get("reason") != "lending" or any(str(x).startswith(new + ":") for x in lst.get("bound", []))
            ok_b = eth.get("confirmation") == "MATCH" and bound_ok
            out.emit("PASS" if ok_b else "FAIL", "b-stayed-confirmed-after-ip-change", f"B's eth0 after the move: confirmation {eth.get('confirmation')!r}, listener open={lst.get('open')} reason={lst.get('reason')} bound={lst.get('bound')} (the new address is {new})")
        except (OSError, ValueError) as e:
            out.emit("FAIL", "b-stayed-confirmed-after-ip-change", f"no readable status of B: {e}")
        # (2) what A learned and did: only meaningful if B had a reason to talk to A after the move
        if served and (("hello" in src) or b_dials):
            out.emit("PASS", "b-reused-after-ip-change", f"{len(served)} attempts from A on B SERVED (2xx outcome rows) more than 10 s after B moved to {new}")
            out.emit("PASS", "b-endpoint-from-hello", f"A connected to the new address {len(a_dials)} times (address sources {src}); B dialled A {len(b_dials)} times after the move. No locate exists in S3")
        elif not b_dials:
            first = min((r.get("ts") or 0) for r in b_all) if b_all else None
            when = f"B's first dial of A after the move was at +{(first - t_ip) // 1000}s (the load ended at +{(load_end - t_ip) // 1000}s)" if first else "B never dialled A after the move"
            closes = sorted((r.get("ts") or 0) for r in B["rows"] if r.get("meshKind") == "SESSION" and r.get("meshCode") not in ("established", "pairing") and (r.get("ts") or 0) > t_ip)
            sess = f"B's first SESSION close after the move was at +{(closes[0] - t_ip) // 1000}s" if closes else "B closed no session after the move"
            why = (f"FAIL(node defect unless the diagnostics say otherwise: {when}; {sess}; the B-hello burst "
                   f"{'did not finish: ' + '; '.join(ch.get('errors', []))[:200] if ch.get('errors') else 'ran'}. Established cause (run 50303017696): B's sessions were opened from the address that disappeared, so every frame B wrote after the move went into a dead "
                   f"socket and nothing came back; B kept calling them established and dialled nobody until the kernel's retransmission limit (about 925 s) closed them. The node now closes a requester session whose STATE_REQ has lapsed "
                   f"after SILENT_PEER_MS (90 s) with no frame from the peer, so a first dial later than that plus one tick is a regression. A's attempts on B after the move: {len(served)} served)")
            out.emit("FAIL", "b-reused-after-ip-change", why)
            out.emit("FAIL", "b-endpoint-from-hello", why)
        else:
            # decisive diagnostics: what A did toward B after the move, by address and outcome (A never trying B, A trying the old address, or A dialling the new one and failing are three different causes)
            a_all = [r for r in A["rows"] if r.get("meshKind") == "DIAL" and r.get("phase") == "OUTCOME" and (r.get("ts") or 0) > t_ip and r.get("peerNode") == tags["B"]]
            by_dial = {}
            for r in a_all:
                k = (str(r.get("destAddr")), r.get("meshCode"), r.get("addrSource"))
                by_dial[k] = by_dial.get(k, 0) + 1
            a_intents = [r for r in A["rows"] if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "INTENT" and r.get("peerNode") == tags["B"] and (r.get("ts") or 0) > t_ip]
            a_out = {}
            for r in A["rows"]:
                if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "OUTCOME" and r.get("peerNode") == tags["B"] and (r.get("ts") or 0) > t_ip:
                    k = (r.get("status"), r.get("meshCode"))
                    a_out[k] = a_out.get(k, 0) + 1
            # a kick (S3_PLAN 4.4, 5 min back-off) keeps a lender out of every plan until it ends; the trace names the kicked node by its full id (not its tag), so list every kick of A after the move
            kicks = []
            try:
                with open(os.path.join(A["dir"], "trace.jsonl"), encoding="utf-8") as f:
                    for line in f:
                        if '"kick"' in line:
                            k = json.loads(line)
                            if k.get("kind") == "kick" or k.get("t", 0) > t_ip:
                                kicks.append(f"{str(k.get('node'))[:6]} {k.get('kind')} at +{(k.get('t', 0) - t_ip) // 1000}s until +{(int(k.get('until', 0)) - t_ip) // 1000}s")
            except (OSError, ValueError, TypeError):
                kicks = ["trace unreadable"]
            diag = (f"A's DIAL outcomes toward B after the move (destAddr, code, source): {sorted(by_dial.items(), key=str)}; A's placement intents on B after the move: {len(a_intents)}; their outcomes (status, code): {sorted(a_out.items(), key=str)}; "
                    f"A's kicks (node prefix, kind, time relative to the move): {kicks[-6:]}; the load ended at +{(load_end - t_ip) // 1000}s")
            out.emit("FAIL", "b-reused-after-ip-change", f"B dialled A {len(b_dials)} times after the move but A placed {len(served)} served attempts on B; {diag}")
            out.emit("FAIL", "b-endpoint-from-hello", f"A connected to the new address {len(a_dials)} times (address sources {src}); {diag}")
    else:
        out.emit("FAIL", "b-reused-after-ip-change", "no address-change time in meta.json")

    # E: kicked, then probed (the back-off is 5 minutes, so a short load cannot show the probe)
    placed_on_e = [r for n in (A, B) for r in n["rows"] if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "INTENT" and r.get("peerNode") == tags["E"]]
    kicks = [(n["name"], r.get("ts") or 0) for n in (A, B) for r in n["rows"] if r.get("terminal") and "EVICTED_" in str(r.get("routeDetail")) and tags["E"] in str(r.get("routeDetail"))]
    if kicks:
        first = min(k[1] for k in kicks)
        per_node = {}
        for nm, ts in kicks:
            per_node.setdefault(nm, []).append(ts)
        split = ", ".join(f"{nm}: {len(v)}" for nm, v in sorted(per_node.items()))
        out.emit("PASS", "e-kicked", f"{len(kicks)} terminal rows record EVICTED_* for E ({split}), first at +{(first - t0) // 1000}s ({len(placed_on_e)} placements on E in all)")
        # Kick.kt's KickBook is per requester node and its strikes are per peer on that node: the back-off (5 min, 10 min, ... capped at 1 h) doubles only with repeated kicks of E BY THE
        # SAME NODE. So the due time is computed per writing node; rows pooled across A and B would overstate the strikes. A probe is owed by any node whose own due time is inside the load.
        end = t0 + L * 1000
        dues = {nm: e_probe_due(v) for nm, v in per_node.items()}
        owed = {nm: d for nm, d in dues.items() if d + 10_000 <= end}
        if not owed:
            desc = "; ".join(f"{nm}: {len(per_node[nm])} strike(s), last at +{(max(per_node[nm]) - t0) // 1000}s, back-off ends +{(dues[nm] - t0) // 1000}s" for nm in sorted(dues))
            out.emit("SKIP", "e-probed-after-backoff", f"no node's back-off for E ends inside the {L} s load ({desc}), so a probe cannot be observed in this run")
        else:
            miss = []
            for nm, d in sorted(owed.items()):
                node = A if nm == "A" else B
                later = [r for r in node["rows"] if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "INTENT" and r.get("peerNode") == tags["E"] and (r.get("ts") or 0) > d]
                if not later:
                    miss.append(f"{nm} (back-off of {len(per_node[nm])} strike(s) ended +{(d - t0) // 1000}s)")
            out.emit("FAIL" if miss else "PASS", "e-probed-after-backoff", ("no placement intent on E after the back-off on " + ", ".join(miss)) if miss else f"every node owed a probe placed on E after its own back-off ({', '.join(f'{nm} +{(d - t0) // 1000}s' for nm, d in sorted(owed.items()))})")
    elif not placed_on_e:
        out.emit("FAIL", "e-kicked", "E was never placed on (0 intents), so a kick could not happen: the scenario did not exercise the slow lender (no endpoint for E, or the router never chose it)")
    else:
        out.emit("FAIL", "e-kicked", f"E was placed on {len(placed_on_e)} times and no terminal row records an EVICTED_* kick of it")

    # D: revoked at +80%: no new attempts, and its next frames are refused
    revoke_checks(out, A, tags, ch, meta)

    # cloud
    cloud = {n["name"]: sum(1 for r in n["rows"] if r.get("egress") == "CLOUD") for n in nodes}
    others = {k: v for k, v in cloud.items() if k != "A"}
    out.emit("PASS" if not any(others.values()) else "FAIL", "cloud-rows-only-on-A", f"cloud rows per node {cloud}; B, C, D, E must hold 0")
    mlog = read_mock_log(run)
    override_banner_checks(out, nodes, meta)
    cloud_served_checks(out, nodes, meta, mlog)

    # key leak, four parts
    key = None
    if key_file and os.path.isfile(key_file):
        key = open(key_file, encoding="utf-8").read().strip()
    if not key:
        out.emit("FAIL", "key-leak", "no dummy key file was given (--key-file): the grep has no needle")
    else:
        key_leak_mock_log_check(out, meta, mlog, key)
        with tempfile.TemporaryDirectory() as t:
            os.makedirs(os.path.join(t, "x"))
            with open(os.path.join(t, "x", "planted.txt"), "w") as f:
                f.write("planted copy: " + key)
            n, hits = grep_tree(t, [key])
        out.emit("PASS" if hits else "FAIL", "key-leak-i-b-grep-self-check", f"the same file grep finds a planted copy of the key ({len(hits)} of {n} files): it proves the grep of parts iii and iv can find a key; that A sent the key to the provider is part i above")
        planted_tap = tempfile.NamedTemporaryFile("w", delete=False)
        planted_tap.write('{"dir":"out","payloadB64":"%s"}\n' % base64.b64encode(("x" + key + "y").encode()).decode())
        planted_tap.close()
        _, ph = tap_hits(planted_tap.name, [key])
        os.unlink(planted_tap.name)
        out.emit("PASS" if ph == 1 else "FAIL", "key-leak-ii-tap-control", "the frame-tap scan finds a key hidden inside a base64 payload")
        tot_frames, tot_hits = 0, 0
        for n in nodes:
            fp = os.path.join(n["dir"], "frames.jsonl")
            if os.path.isfile(fp):
                f_, h_ = tap_hits(fp, [key])
                tot_frames, tot_hits = tot_frames + f_, tot_hits + h_
        out.emit("PASS" if tot_frames > 0 and tot_hits == 0 else "FAIL", "key-leak-ii-frame-taps", f"{tot_frames} decrypted peer frames over {len(nodes)} nodes, {tot_hits} contain the key")
        files, hits = 0, []
        for n in "BCDE":
            f_, h_ = grep_tree(by_name(nodes, n)["dir"], [key])
            files, hits = files + f_, hits + h_
        out.emit("PASS" if files > 20 and not hits else "FAIL", "key-leak-iii-files-of-B-to-E", f"{files} files of B, C, D, E (state, ledger, logs, /tmp), {len(hits)} contain the key")
        fa, ha = 0, []
        for sub in ("ledger.jsonl", "trace.jsonl", "route-log.jsonl", "status.json", "home", "tmp", "loadgen.jsonl"):
            p = os.path.join(A["dir"], sub)
            if os.path.isdir(p):
                f_, h_ = grep_tree(p, [key])
                fa, ha = fa + f_, ha + h_
            elif os.path.isfile(p):
                f_, h_ = grep_tree(os.path.dirname(p), [key], skip=tuple(x for x in os.listdir(os.path.dirname(p)) if x != sub))
                fa, ha = fa + f_, ha + h_
        tr = os.path.join(run, "transcripts")
        f_, h_ = grep_tree(tr, [key]) if os.path.isdir(tr) else (0, [])
        out.emit("PASS" if fa > 5 and f_ > 0 and not ha and not h_ else "FAIL", "key-leak-iv-A-ledger-trace-logs-control-outputs", f"{fa} files of A and {f_} transcript files (the CLI and control-socket outputs), {len(ha) + len(h_)} contain the key")

    # advice
    codes, bad = advice_counts(nodes)
    failure_codes = ("none", "timeout", "unavailable")  # timeout / unavailable mean the advisor produced no reply: they are not advice
    real = sum(v for k, v in codes.items() if k not in failure_codes)
    out.emit("PASS" if real >= 20 else "FAIL", "advice-codes", f"{real} adviceCodes that reflect a real advisor reply (followed, partly-followed, clamped, rejected-invalid, stale; >= 20 required) on A and B; per code {dict(sorted(codes.items()))}"
             + ("" if real >= 20 or not codes.get("timeout") else "; the advisor only timed out or was unavailable, it produced no advice"))
    # decisive diagnostic for a run with no real advice: how often the advisor was asked at all and how long it took (its own run is a ledger row, callerPkg asom:advisor, status 408 = timed out)
    arows = [r for n in nodes if n["name"] == "A" for r in n["rows"] if r.get("callerPkg") == "asom:advisor"]
    lat = sorted(r.get("latencyMs", 0) for r in arows)
    out.emit("NOTE", "advisor-runs", f"{len(arows)} advisor runs on A ({sum(1 for r in arows if r.get('status') == 408)} timed out, status 408); latency ms min/median/max "
             + (f"{lat[0]}/{lat[len(lat) // 2]}/{lat[-1]}" if lat else "n/a") + "; it is asked at most once per 30 s and only while the plan holds two sovereign candidates")
    out.emit("PASS" if not bad else "FAIL", "advice-grammar", f"every adviceCode is in the closed set and every adviceDetail has the m=;want=;applied=;why= form ({len(bad)} violations)")
    out.emit("NOTE", "advice-rules-1-to-6", "rules (1)-(6) are enforced by AdviceBounds and proven by its 10 000-case property tests and R12 vectors; the exported trace holds digests of the plan and the advised plan, not their contents, so the fleet cannot re-derive the bounds from the trace (no inputs export exists in S3)")

    # pcap
    ips = {v["ip"] for v in meta["nodes"].values()} | {meta.get("bNewIp")}
    idle = (meta["idle"]["fromMs"], meta["idle"]["toMs"]) if meta.get("idle", {}).get("toMs") else None
    pp = os.path.join(run, "bridge.pcap")
    if os.path.isfile(pp):
        gone = {meta["nodes"]["B"]["ip"]} if meta.get("chaos", {}).get("ipChangeBMs") else set()
        tag2ips = {v["tag"]: {v["ip"]} | ({meta.get("bNewIp")} if k == "B" else set()) for k, v in meta["nodes"].items()}
        closes = []
        for n in nodes:
            for r in n["rows"]:
                if r.get("meshKind") in ("SESSION", "CONTROL") and (r.get("meshCode") == "close" or str(r.get("meshCode", "")).startswith("GOAWAY")) and r.get("peerNode") in tag2ips and (r.get("ts") or 0):
                    me = tag2ips.get(tags.get(n["name"]), set())
                    for a in me:
                        for b in tag2ips[r["peerNode"]]:
                            closes.append((r["ts"], frozenset((a, b)), r.get("sessionId") or (n["name"] + str(r["ts"]))))
        mp_meta = meta.get("mockProvider")
        pcap_checks(out, pp, ips, meta.get("meshPort", 11436), idle, gone, closes,
                    mock={"ip": mp_meta["ip"], "port": mp_meta["port"], "allowed": meta["nodes"][mp_meta.get("onlyNode", "A")]["ip"]} if mp_meta else None)
    else:
        out.emit("FAIL", "pcap-non-vacuous", "no bridge.pcap")
    print(f"fleet_assert: {sum(1 for s, _, _ in out.lines if s == 'PASS')} PASS, {out.fails} FAIL, {sum(1 for s, _, _ in out.lines if s == 'BLOCKED')} BLOCKED ({LABEL})")
    if out.fails:
        return 1
    return 3 if any(s == "BLOCKED" for s, _, _ in out.lines) else 0  # BLOCKED is not a pass: the job stays red until the node defect is fixed


# ---------------------------------------------------------------------------------------------------------------------------------- cloud members (TEST ONLY mock provider)
def read_mock_log(run):
    """The mock provider's request log (one JSON line per request: headers, body size and hash, never the body). Empty when the run had no mock."""
    p = os.path.join(run, "mock-provider", "headers.jsonl")
    if not os.path.isfile(p):
        return []
    out = []
    with open(p, encoding="utf-8") as f:
        for line in f:
            if line.strip():
                try:
                    out.append(json.loads(line))
                except ValueError:
                    out.append({"unparsable": line[:80]})
    return out


def override_banner_checks(out, nodes, meta):
    """The provider base-URL override is TEST ONLY and recorded: the node prints a labelled banner at start; only A has it, and only for the mock's literal address on the internal network."""
    mp = meta.get("mockProvider")
    if not mp:
        out.emit("FAIL", "provider-override-test-only", "meta.json has no mockProvider record")
        return
    want = f"http://{mp['ip']}:{mp['port']}/v1"
    seen = {}
    for n in nodes:
        p = os.path.join(n["dir"], "home", "logs", "node.err")
        txt = open(p, encoding="utf-8", errors="replace").read() if os.path.isfile(p) else None
        seen[n["name"]] = None if txt is None else [l for l in txt.splitlines() if "provider-override=" in l]
    a_ok = bool(seen.get("A")) and all("TEST ONLY" in l and want in l for l in seen["A"])
    others = {k: v for k, v in seen.items() if k != "A" and v}
    unread = [k for k, v in seen.items() if v is None]
    out.emit("PASS" if a_ok and not others and not unread else "FAIL", "provider-override-test-only",
             f"TEST ONLY: A's node.err carries the labelled banner for {want} ({len(seen.get('A') or [])} line(s)); B-E carry none ({sorted(others)}); node.err unread: {unread}; production endpoints are the providers' https hosts and only a node started with ASOM_TESTKIT=1 accepts the variable")


def cloud_served_checks(out, nodes, meta, mlog):
    """cloud-served-by-A: requests for the cloud model placed on A are answered through A's cloud member by the mock provider; A's terminal rows are CLOUD (served class CLOUD, status 200, the provider and model),
    each with an earlier cloud intent row of the same request; B, which holds no key, is refused and sends nothing; the mock saw every request from A and from nobody else."""
    cm, mp = meta.get("cloud"), meta.get("mockProvider")
    if not cm or not mp:
        out.emit("FAIL", "cloud-served-by-A", "meta.json has no cloud scenario (the cloud requests did not run)")
        return
    A = by_name(nodes, "A")
    prov, model = mp["provider"], mp["model"]
    rows = A["rows"]
    served = [r for r in rows if r.get("terminal") and r.get("egress") == "CLOUD" and r.get("servedClass") == "CLOUD" and r.get("status") == 200 and r.get("servedProvider") == prov and r.get("servedModel") == model]
    intents = {r.get("requestId") for r in rows if r.get("egress") == "CLOUD" and r.get("phase") == "INTENT" and r.get("status") == 0}
    no_intent = [r for r in served if r.get("requestId") not in intents]
    exits = [c.get("exit") for c in cm.get("onA", [])]
    a_ip = meta["nodes"]["A"]["ip"]
    from_other = [m for m in mlog if m.get("client") != a_ip]
    by_class = {}
    for r in rows:
        if r.get("terminal"):
            by_class[r.get("servedClass")] = by_class.get(r.get("servedClass"), 0) + 1
    ok = bool(exits) and all(e == 0 for e in exits) and len(served) >= len(exits) and not no_intent and len(mlog) >= len(served) and not from_other
    out.emit("PASS" if ok else "FAIL", "cloud-served-by-A",
             f"{len(exits)} requests for {model} placed on A, exits {exits}; A's terminal rows CLOUD/200/{prov}/{model}: {len(served)} (without an earlier cloud intent row: {len(no_intent)}); the TEST ONLY mock provider saw {len(mlog)} requests, {len(from_other)} from an address other than A; "
             f"A's terminal rows by served class {dict(sorted((str(k), v) for k, v in by_class.items()))} (peer and cloud attempts in one router). NOT shown: a peer borrowing A's cloud model (no S3 frame carries a cloud member; docs/s3/DESKTOP.md)")
    b = cm.get("onB") or {}
    b_rows = by_name(nodes, "B")["rows"]
    b_cloud = [r for r in b_rows if r.get("egress") == "CLOUD" or r.get("servedProvider") == prov]
    # the verdict is the LEDGER's, not the CLI's exit code: `asom chat` exits 0 and prints nothing when the router refuses (status in the end frame only)
    b_terms = [r for r in b_rows if r.get("terminal") and r.get("requestedModel") == model]
    b_served = [r for r in b_terms if (r.get("status") or 0) < 400]
    members_b = cm.get("membersOnB")
    out.emit("PASS" if b_terms and not b_served and not b_cloud and not members_b and "canned" not in str(b.get("out", "")) else "FAIL", "cloud-refused-without-key-on-B",
             f"the same request on B (no key): {len(b_terms)} terminal row(s) for {model}, {len(b_served)} served (0 required), statuses {sorted({r.get('status') for r in b_terms})}, codes {sorted({str(r.get('meshCode')) for r in b_terms})}; B has {len(b_cloud)} cloud rows and cloud members {members_b!r} (empty required): a key is not borrowed from a peer")
    members = cm.get("membersOnA") or []
    leaked = [m for m in members if set(m) - {"class", "provider", "kind", "models"}]
    out.emit("PASS" if [m.get("provider") for m in members] == [prov] and all(m.get("class") == "cloud" for m in members) and not leaked else "FAIL", "cloud-member-listing-on-A",
             f"A's `mesh status` lists cloud members {[(m.get('class'), m.get('provider'), len(m.get('models', []))) for m in members]}: class, provider, kind and model ids only (extra fields: {len(leaked)})")


def key_leak_mock_log_check(out, meta, mlog, key):
    """key-leak part i, the positive control: the dummy key reached the MOCK provider's request-header log (A's own key, as A's Authorization header), and every logged request carries exactly it."""
    n = len(mlog)
    auth = [m for m in mlog if (m.get("headers") or {}).get("authorization") == "Bearer " + key]
    anywhere = [m for m in mlog if key in json.dumps(m)]
    # the key must be in the Authorization header and in no other header or field of the log
    elsewhere = [m for m in anywhere if json.dumps({k: v for k, v in (m.get("headers") or {}).items() if k != "authorization"}).find(key) >= 0 or any(key in str(v) for k, v in m.items() if k != "headers")]
    out.emit("PASS" if n > 0 and len(auth) == n and not elsewhere else "FAIL", "key-leak-i-mock-provider-log",
             f"POSITIVE CONTROL: the dummy key is in the Authorization header of {len(auth)} of {n} requests in the TEST ONLY mock provider's header log, and in no other header or field ({len(elsewhere)}); parts ii to iv show it is in no other place")


# ---------------------------------------------------------------------------------------------------------------------------------- upload set
KEY_SHAPE = re.compile(r"sk-[A-Za-z0-9_\-]{8,}")


def upload_stall_evidence(run, out, nodes):
    """What a stalled run needs in the artifact: the thread dumps and host views fleet_run.py took (diag/: stack frames, kernel task states and pressure counters, never a request or a row),
    and the last lines of each node's own error log (the node's slow-ledger-append line is there). A line shaped like a key is dropped from the log tails, as the leak checks demand."""
    dd = os.path.join(run, "diag")
    if os.path.isdir(dd):
        od = os.path.join(out, "diag")
        os.makedirs(od, exist_ok=True)
        for f in sorted(os.listdir(dd)):
            src = os.path.join(dd, f)
            if os.path.isfile(src) and f.endswith(".txt"):
                with open(src, "rb") as a, open(os.path.join(od, f), "wb") as b:
                    b.write(a.read(4_000_000))
    for n in nodes:
        for rel in ("home/logs/node.err",):
            src = os.path.join(n["dir"], rel)
            if os.path.isfile(src):
                with open(src, "r", encoding="utf-8", errors="replace") as f:
                    tail = [l for l in f.readlines()[-300:] if not KEY_SHAPE.search(l)]
                with open(os.path.join(out, "nodes", n["name"], "node.err.tail"), "w", encoding="utf-8") as f:
                    f.writelines(tail)


def summaries(run, out):
    """The upload set of the fleet job: the per-node exports as the nodes wrote them (ledger, trace, identity, status, loadgen results; they hold no content and no key), a frame-tap SUMMARY
    (counts by node, direction and frame name: no frame body, no payload) and a capture SUMMARY (packets per node pair and per direction). Never a home directory, a frame body or a transcript."""
    os.makedirs(out, exist_ok=True)
    meta, nodes = load(run)
    tap = {}
    for n in nodes:
        fp = os.path.join(n["dir"], "frames.jsonl")
        d = os.path.join(out, "nodes", n["name"])
        os.makedirs(d, exist_ok=True)
        for f in ("ledger.jsonl", "trace.jsonl", "identity.json", "status.json", "route-log.jsonl", "loadgen.jsonl", "run.json"):
            if os.path.isfile(os.path.join(n["dir"], f)):
                with open(os.path.join(n["dir"], f), "rb") as src, open(os.path.join(d, f), "wb") as dst:
                    dst.write(src.read())
        c = {}
        if os.path.isfile(fp):
            with open(fp, "rb") as f:
                for line in f:
                    m = re.search(rb'"dir":"(in|out)".*?"name":"([A-Za-z0-9_x]+)"', line)
                    if m:
                        k = m.group(1).decode() + " " + m.group(2).decode()
                        c[k] = c.get(k, 0) + 1
        tap[n["name"]] = dict(sorted(c.items()))
    with open(os.path.join(out, "frame-tap-summary.json"), "w") as f:
        json.dump({"label": LABEL, "note": "counts only: no frame body, no payload", "nodes": tap}, f, indent=1)
    upload_stall_evidence(run, out, nodes)
    pp = os.path.join(run, "bridge.pcap")
    lines = [f"capture summary ({LABEL}); flow shape only, the payload is TLS 1.3", "BPF: ip and (tcp or udp)"]
    if os.path.isfile(pp):
        pairs = {}
        n_tcp = n_udp = 0
        for ts, proto, src, sp, dst, dp, _ in read_pcap(pp):
            n_tcp += proto == "tcp"
            n_udp += proto == "udp"
            k = (src, dst, proto)
            pairs[k] = pairs.get(k, 0) + 1
        lines.append(f"tcp packets {n_tcp}, udp packets {n_udp}")
        for (src, dst, proto), c in sorted(pairs.items()):
            lines.append(f"{proto} {src} -> {dst}: {c}")
    with open(os.path.join(out, "capture-summary.txt"), "w") as f:
        f.write("\n".join(lines) + "\n")
    print(f"fleet_assert: upload set in {out}")
    return 0


# ---------------------------------------------------------------------------------------------------------------------------------- selftest
def _pcap(packets, link=1):
    b = struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, link)
    for ts_ms, proto, src, sp, dst, dp in packets:
        ip = bytes([0x45, 0, 0, 40, 0, 0, 0, 0, 64, 6 if proto == "tcp" else 17, 0, 0]) + bytes(map(int, src.split("."))) + bytes(map(int, dst.split(".")))
        l4 = struct.pack(">HH", sp, dp) + bytes(16)
        fr = bytes(12) + b"\x08\x00" + ip + l4
        b += struct.pack("<IIII", ts_ms // 1000, (ts_ms % 1000) * 1000, len(fr), len(fr)) + fr
    return b


def _pcap_flags(packets):
    """Like _pcap, with the PSH+ACK flags (0x18) set in every TCP header."""
    raw = bytearray(_pcap(packets))
    off = 24
    while off + 16 <= len(raw):
        caplen = struct.unpack("<I", raw[off + 8:off + 12])[0]
        raw[off + 16 + 14 + 20 + 13] = 0x18
        off += 16 + caplen
    return bytes(raw)


def selftest():
    bad = []

    def check(name, cond):
        print(("PASS " if cond else "FAIL ") + name)
        if not cond:
            bad.append(name)

    ips = {"172.30.0.11", "172.30.0.12"}
    good = [(1000, "tcp", "172.30.0.11", 40000, "172.30.0.12", 11436), (1010, "tcp", "172.30.0.12", 11436, "172.30.0.11", 40000)]
    with tempfile.TemporaryDirectory() as d:
        def run_pcap(pk, idle=None):
            p = os.path.join(d, "x.pcap")
            open(p, "wb").write(_pcap(pk))
            o = Out()
            import io, contextlib
            with contextlib.redirect_stdout(io.StringIO()):
                pcap_checks(o, p, ips, 11436, idle)
            return {n: s for s, n, _ in o.lines}

        def run_pcap_closes(pk, idle, closes):
            p = os.path.join(d, "z.pcap")
            open(p, "wb").write(_pcap(pk))
            o = Out()
            import io, contextlib
            with contextlib.redirect_stdout(io.StringIO()):
                pcap_checks(o, p, ips, 11436, idle, (), closes)
            return {name: st for st, name, _ in o.lines}

        def run_pcap_gone(pk, idle):
            p = os.path.join(d, "y.pcap")
            open(p, "wb").write(_pcap_flags(pk))
            o = Out()
            import io, contextlib
            with contextlib.redirect_stdout(io.StringIO()):
                pcap_checks(o, p, ips | {"172.30.0.99"}, 11436, idle, {"172.30.0.99"})
            return {n: s for s, n, _ in o.lines}

        r = run_pcap(good, (5000, 6000))
        check("pcap: a clean capture passes every pcap check", all(v in ("PASS", "NOTE") for v in r.values()) and r["pcap-idle-window-silent"] == "PASS")
        check("pcap: a UDP 5353 packet fails the no-mDNS and TCP-only checks", run_pcap(good + [(1020, "udp", "172.30.0.11", 5353, "224.0.0.251", 5353)])["pcap-no-mdns"] == "FAIL")
        r2 = run_pcap_gone(good + [(5500, "tcp", "172.30.0.11", 11436, "172.30.0.99", 55222)], (5000, 6000))
        check("pcap: a retransmission toward an address that left is a NOTE, not a failure", r2.get("pcap-idle-window-silent") == "PASS" and r2.get("pcap-idle-kernel-retransmissions") == "NOTE")
        tcl = [(5500, frozenset(("172.30.0.11", "172.30.0.12")), "s1")]
        pk = [(5490 + i * 10, "tcp", "172.30.0.11", 40000, "172.30.0.12", 11436) for i in range(5)]
        check("pcap: the teardown of a session that a close row explains passes and is a NOTE", run_pcap_closes(pk, (5000, 6000), tcl).get("pcap-idle-window-silent") == "PASS" and run_pcap_closes(pk, (5000, 6000), tcl).get("pcap-idle-session-teardown") == "NOTE")
        check("pcap: a packet far from every close row fails", run_pcap_closes(pk + [(15000, "tcp", "172.30.0.11", 40000, "172.30.0.12", 11436)], (5000, 20000), tcl).get("pcap-idle-window-silent") == "FAIL")
        check("pcap: a packet of ANOTHER node pair is not explained by the close", run_pcap_closes([(5500, "tcp", "172.30.0.11", 40000, "172.30.0.12", 11436)], (5000, 6000), [(5500, frozenset(("172.30.0.13", "172.30.0.12")), "s2")]).get("pcap-idle-window-silent") == "FAIL")
        check("pcap: more than the per-session budget fails", run_pcap_closes([(5500 + i, "tcp", "172.30.0.11", 40000, "172.30.0.12", 11436) for i in range(TEARDOWN_PACKETS_PER_SESSION + 1)], (5000, 6000), tcl).get("pcap-idle-window-silent") == "FAIL")
        check("pcap: a packet in the idle window fails it", run_pcap(good + [(5500, "tcp", "172.30.0.11", 40000, "172.30.0.12", 11436)], (5000, 6000))["pcap-idle-window-silent"] == "FAIL")
        check("pcap: a foreign address fails", run_pcap(good + [(1030, "tcp", "172.30.0.11", 40000, "8.8.8.8", 11436)])["pcap-only-node-addresses"] == "FAIL")
        check("pcap: a packet off the mesh port fails", run_pcap(good + [(1040, "tcp", "172.30.0.11", 40000, "172.30.0.12", 22)])["pcap-only-mesh-port"] == "FAIL")
        check("pcap: an empty capture is not a pass", run_pcap([])["pcap-non-vacuous"] == "FAIL")
        key = "sk-fleet-DUMMY-selftest-1"
        os.makedirs(os.path.join(d, "clean"))
        for i in range(3):
            open(os.path.join(d, "clean", f"f{i}"), "w").write("nothing here")
        check("grep: a clean tree has no hit", grep_tree(os.path.join(d, "clean"), [key])[1] == [])
        open(os.path.join(d, "clean", "f1"), "w").write("a " + key + " b")
        check("grep: a planted key is found (the positive control)", len(grep_tree(os.path.join(d, "clean"), [key])[1]) == 1)
        tp = os.path.join(d, "frames.jsonl")
        open(tp, "w").write('{"dir":"in","payloadB64":"%s"}\n{"dir":"out","payloadB64":"%s"}\n' % (base64.b64encode(b"hello").decode(), base64.b64encode(b"zz" + key.encode()).decode()))
        check("tap: a key inside a decoded frame payload is found, an innocent frame is not", tap_hits(tp, [key]) == (2, 1))
    rows = [{"ts": 100 + i, "meshKind": "INFER_SENT", "phase": "INTENT", "peerNode": "tagB" if i % 4 else "tagC"} for i in range(8)]
    nodes = [{"name": "A", "tag": "tagA", "rows": rows}, {"name": "B", "tag": "tagB", "rows": []}, {"name": "C", "tag": "tagC", "rows": []}]
    s = placed_shares(nodes, 0, 1000)
    check("spread: shares count peer intents per target", s == {"B": 6, "C": 2})
    c, badd = advice_counts([{"name": "A", "rows": [{"terminal": True, "adviceCode": "followed", "adviceDetail": "m=x;want=BA;applied=BA;why=none"}, {"terminal": True, "adviceCode": "none", "adviceDetail": "m=;want=;applied=;why=none"},
                                                    {"terminal": True, "adviceCode": "weird", "adviceDetail": "garbage"}]}])
    check("advice: counts per code and grammar violations are found", c == {"followed": 1, "none": 1, "weird": 1} and len(badd) == 2)
    o = Out()
    import io, contextlib
    with contextlib.redirect_stdout(io.StringIO()):
        o.emit("FAIL", "x")
        o.emit("BLOCKED", "y")
    check("a BLOCKED line is not a FAIL and not a PASS", o.fails == 1 and [s for s, _, _ in o.lines] == ["FAIL", "BLOCKED"])
    import tempfile as _tf
    with _tf.TemporaryDirectory() as _d:
        ev = os.path.join(_d, "ev.jsonl")
        o2 = Out(ev)
        with contextlib.redirect_stdout(io.StringIO()):
            o2.emit("BLOCKED", "z")
        check("a BLOCKED line is written to the evidence with ok:false", json.loads(open(ev).read())["ok"] is False)
    k = 1_000_000
    check("e-probe: one kick is due 5 min later", e_probe_due([k]) == k + 300_000)
    check("e-probe: the back-off doubles with each strike and counts from the LAST kick", e_probe_due([k, k + 27_000]) == k + 27_000 + 600_000)
    # one kick on A and one on B are one strike EACH (per-node KickBook): 5 min after each kick, not 10 min after the later
    check("e-probe: separate nodes do not pool strikes", e_probe_due([k]) == k + 300_000 and e_probe_due([k + 27_000]) == k + 27_000 + 300_000)
    check("e-probe: the back-off is capped at 1 h", e_probe_due(list(range(1, 20))) == 19 + 3_600_000)

    # ---- cloud members (TEST ONLY mock provider): the two checks that were BLOCKED are real, with their negative controls
    import copy, io, contextlib

    def judge(fn, *a):
        o = Out()
        with contextlib.redirect_stdout(io.StringIO()):
            fn(o, *a)
        return {n: st for st, n, _ in o.lines}

    # ---- revoke: the frame tap names no peer, so the check judges A's ledger (served nothing for D, closed D's session) and reports the frame count
    tg = {"D": "tagD", "B": "tagB"}
    t0 = 1_000_000
    meta_r = {"peersOnAAfterRevoke": "peer - D (x)  tag=tagD  status=REVOKED  inbound=  route=true\n"}

    def a_rows(extra):
        base = [{"ts": t0 - 500, "meshKind": "CONTROL", "meshCode": "STATE", "peerNode": "tagD"}, {"ts": t0 + 1100, "meshKind": "CONTROL", "meshCode": "GOAWAY:revoked", "peerNode": "tagD"},
                {"ts": t0 + 1110, "meshKind": "SESSION", "meshCode": "close", "peerNode": "tagD"}]
        return {"rows": base + extra, "dir": "/nonexistent"}

    # B (still paired) is served after the revoke: the tap would show its offer frames, which are not D's
    b_served = [{"ts": t0 + 5000, "meshKind": "INFER_SERVED", "phase": "INTENT", "peerNode": "tagB"}, {"ts": t0 + 5100, "meshKind": "INFER_SERVED", "phase": "OUTCOME", "peerNode": "tagB", "status": 200}]
    rres = judge(revoke_checks, a_rows(b_served), tg, {"revokeDMs": t0}, meta_r)
    check("revoke: A served only B after the revoke and closed D's session promptly passes (frames of other peers are not D's)", rres["d-next-frame-refused"] == "PASS" and rres["d-session-closed-on-revoke"] == "PASS")
    d_served = [{"ts": t0 + 5000, "meshKind": "INFER_SERVED", "phase": "INTENT", "peerNode": "tagD"}]
    check("revoke: an INFER_SERVED row naming D after the grace fails d-next-frame-refused", judge(revoke_checks, a_rows(d_served), tg, {"revokeDMs": t0}, meta_r)["d-next-frame-refused"] == "FAIL")
    late = a_rows([])
    late["rows"] = [dict(r, ts=r["ts"] + 20_000) if r.get("meshCode") in ("GOAWAY:revoked", "close") else r for r in late["rows"]]
    check("revoke: a session left open 20 s after the revoke fails d-session-closed-on-revoke", judge(revoke_checks, late, tg, {"revokeDMs": t0}, meta_r)["d-session-closed-on-revoke"] == "FAIL")

    ck = "sk-fleet-DUMMY-selftest-cloud"
    meta_c = {"nodes": {"A": {"ip": "172.30.0.11"}, "B": {"ip": "172.30.0.12"}}, "mockProvider": {"ip": "172.30.0.30", "port": 8080, "provider": "openrouter", "model": "llama-3.3-70b"},
              "cloud": {"onA": [{"exit": 0}, {"exit": 0}], "onB": {"exit": 1}, "membersOnA": [{"class": "cloud", "provider": "openrouter", "kind": "openai-compat", "models": ["llama-3.3-70b"]}], "membersOnB": []}}

    def crow(rid, phase, term=False, status=0):
        r = {"requestId": rid, "egress": "CLOUD", "phase": phase, "status": status, "servedProvider": "openrouter", "servedModel": "llama-3.3-70b"}
        if term:
            r.update({"terminal": True, "servedClass": "CLOUD"})
        return r

    rows_ok = [crow("r1", "INTENT"), crow("r1", "OUTCOME", True, 200), crow("r2", "INTENT"), crow("r2", "OUTCOME", True, 200)]
    b_refused = [{"requestId": "b1", "requestedModel": "llama-3.3-70b", "egress": "LOCAL", "phase": "OUTCOME", "terminal": True, "status": 503, "meshCode": "NO_PROVIDER_KEY"}]
    nodes_c = [{"name": "A", "rows": rows_ok, "dir": "/nonexistent"}, {"name": "B", "rows": b_refused, "dir": "/nonexistent"}]
    mlog_ok = [{"client": "172.30.0.11", "headers": {"authorization": "Bearer " + ck}, "path": "/v1/chat/completions"}] * 2
    cres = judge(cloud_served_checks, nodes_c, meta_c, mlog_ok)
    check("cloud: answered CLOUD rows on A, B refused, a member listing without key material pass", cres == {"cloud-served-by-A": "PASS", "cloud-refused-without-key-on-B": "PASS", "cloud-member-listing-on-A": "PASS"})
    check("cloud: a terminal row that is not CLOUD fails cloud-served-by-A", judge(cloud_served_checks, [{"name": "A", "rows": [dict(r, servedClass="PEER") if r.get("terminal") else r for r in rows_ok], "dir": "x"}, nodes_c[1]], meta_c, mlog_ok)["cloud-served-by-A"] == "FAIL")
    check("cloud: a terminal row with no earlier cloud intent row fails", judge(cloud_served_checks, [{"name": "A", "rows": [r for r in rows_ok if r["phase"] != "INTENT"], "dir": "x"}, nodes_c[1]], meta_c, mlog_ok)["cloud-served-by-A"] == "FAIL")
    check("cloud: a request the mock never saw fails", judge(cloud_served_checks, nodes_c, meta_c, mlog_ok[:1])["cloud-served-by-A"] == "FAIL")
    check("cloud: a mock request from another node's address fails", judge(cloud_served_checks, nodes_c, meta_c, [dict(mlog_ok[0], client="172.30.0.12")] * 2)["cloud-served-by-A"] == "FAIL")
    check("cloud: a B request that was served, that left no row at all, or a cloud row on B, fails",
          judge(cloud_served_checks, [nodes_c[0], {"name": "B", "rows": [dict(b_refused[0], status=200)], "dir": "x"}], meta_c, mlog_ok)["cloud-refused-without-key-on-B"] == "FAIL"
          and judge(cloud_served_checks, [nodes_c[0], {"name": "B", "rows": [], "dir": "x"}], meta_c, mlog_ok)["cloud-refused-without-key-on-B"] == "FAIL"
          and judge(cloud_served_checks, [nodes_c[0], {"name": "B", "rows": b_refused + [crow("x", "INTENT")], "dir": "x"}], meta_c, mlog_ok)["cloud-refused-without-key-on-B"] == "FAIL")
    check("cloud: a member listing with an extra field (a key length, an endpoint) fails", judge(cloud_served_checks, nodes_c, dict(copy.deepcopy(meta_c), cloud=dict(meta_c["cloud"], membersOnA=[dict(meta_c["cloud"]["membersOnA"][0], keyLen=40)])), mlog_ok)["cloud-member-listing-on-A"] == "FAIL")
    check("cloud: no cloud scenario in meta is a FAIL, not a BLOCKED and not a pass", judge(cloud_served_checks, nodes_c, {k: v for k, v in meta_c.items() if k != "cloud"}, mlog_ok) == {"cloud-served-by-A": "FAIL"})
    check("key-leak-i: the key in every Authorization header of the mock log passes (the positive control)", judge(key_leak_mock_log_check, meta_c, mlog_ok, ck) == {"key-leak-i-mock-provider-log": "PASS"})
    check("key-leak-i: an empty mock log, a different key and a key in another header all fail",
          judge(key_leak_mock_log_check, meta_c, [], ck)["key-leak-i-mock-provider-log"] == "FAIL" and judge(key_leak_mock_log_check, meta_c, mlog_ok, "sk-other")["key-leak-i-mock-provider-log"] == "FAIL"
          and judge(key_leak_mock_log_check, meta_c, [{"client": "x", "headers": {"authorization": "Bearer " + ck, "x-echo": ck}}], ck)["key-leak-i-mock-provider-log"] == "FAIL")
    with tempfile.TemporaryDirectory() as d2:
        os.makedirs(os.path.join(d2, "mock-provider"))
        check("mock log: absent is empty", read_mock_log(d2) == [])
        open(os.path.join(d2, "mock-provider", "headers.jsonl"), "w").write(json.dumps(mlog_ok[0]) + "\nnot json\n")
        check("mock log: lines are parsed, a broken line is kept visible", len(read_mock_log(d2)) == 2 and "unparsable" in read_mock_log(d2)[1])
        for nm, txt in (("A", "x\nprovider-override=TEST ONLY openrouter->http://172.30.0.30:8080/v1\n"), ("B", "nothing\n")):
            os.makedirs(os.path.join(d2, nm, "home", "logs"))
            open(os.path.join(d2, nm, "home", "logs", "node.err"), "w").write(txt)
        nds = [{"name": "A", "dir": os.path.join(d2, "A"), "rows": []}, {"name": "B", "dir": os.path.join(d2, "B"), "rows": []}]
        check("override banner: A has the labelled banner, B none: PASS", judge(override_banner_checks, nds, meta_c) == {"provider-override-test-only": "PASS"})
        open(os.path.join(d2, "B", "home", "logs", "node.err"), "w").write("provider-override=TEST ONLY openrouter->http://172.30.0.30:8080/v1\n")
        check("override banner: a banner on B fails", judge(override_banner_checks, nds, meta_c) == {"provider-override-test-only": "FAIL"})
    mock = {"ip": "172.30.0.30", "port": 8080, "allowed": "172.30.0.11"}
    pk_m = [(1000, "tcp", "172.30.0.11", 40000, "172.30.0.30", 8080), (1010, "tcp", "172.30.0.30", 8080, "172.30.0.11", 40000)] + good
    with tempfile.TemporaryDirectory() as d3:
        def run_mock(pk, mk=mock):
            pth = os.path.join(d3, "m.pcap")
            open(pth, "wb").write(_pcap(pk))
            o = Out()
            with contextlib.redirect_stdout(io.StringIO()):
                pcap_checks(o, pth, ips, 11436, None, mock=mk)
            return {n: st for st, n, _ in o.lines}
        r_m = run_mock(pk_m)
        check("pcap: the mock provider's flows with node A are judged apart and pass; the node-address check ignores them", r_m["pcap-mock-provider-flows-only-A"] == "PASS" and r_m["pcap-only-node-addresses"] == "PASS" and r_m["pcap-only-mesh-port"] == "PASS")
        check("pcap: node B talking to the mock fails", run_mock(pk_m + [(1020, "tcp", "172.30.0.12", 40001, "172.30.0.30", 8080)])["pcap-mock-provider-flows-only-A"] == "FAIL")
        check("pcap: A reaching the mock on another port fails", run_mock(pk_m + [(1020, "tcp", "172.30.0.11", 40002, "172.30.0.30", 22)])["pcap-mock-provider-flows-only-A"] == "FAIL")
        check("pcap: without a mock, traffic to its address is a stray address", run_mock(pk_m, None)["pcap-only-node-addresses"] == "FAIL")
    with tempfile.TemporaryDirectory() as d:
        run = os.path.join(d, "run")
        os.makedirs(os.path.join(run, "diag"))
        os.makedirs(os.path.join(run, "nodes", "A", "home", "logs"))
        with open(os.path.join(run, "meta.json"), "w") as f:
            json.dump({"nodes": {"A": {"tag": "t"}}}, f)
        with open(os.path.join(run, "diag", "threads-A-intro-timeout.txt"), "w") as f:
            f.write("node A jvm pid 1\n\"asom-mesh-worker\" waiting on <0x1>\n")
        with open(os.path.join(run, "nodes", "A", "home", "logs", "node.err"), "w") as f:
            f.write("asom-ledger: slow append 16000 ms\nleaked sk-fleet-DUMMY-abcdefgh-1\n")
        up = os.path.join(d, "up")
        with contextlib.redirect_stdout(io.StringIO()):
            summaries(run, up)
        check("upload set: the thread dumps of a stalled run are uploaded", os.path.isfile(os.path.join(up, "diag", "threads-A-intro-timeout.txt")))
        tail = open(os.path.join(up, "nodes", "A", "node.err.tail")).read() if os.path.isfile(os.path.join(up, "nodes", "A", "node.err.tail")) else ""
        check("upload set: the node's error-log tail is uploaded with the slow-append line and without a key-shaped line", "slow append" in tail and "sk-" not in tail)
    if bad:
        print("FAIL fleet_assert selftest: " + "; ".join(bad))
        return 1
    print("PASS fleet_assert selftest")
    return 0


def main(argv):
    if "--selftest" in argv:
        return selftest()

    def opt(n):
        return argv[argv.index(n) + 1] if n in argv else None

    if opt("--summaries"):
        return summaries(opt("--summaries"), opt("--out") or "upload")
    if not opt("--run"):
        print(__doc__)
        return 2
    return run_all(opt("--run"), opt("--report"), opt("--key-file"), opt("--evidence"))


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
