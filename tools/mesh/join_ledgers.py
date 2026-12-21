#!/usr/bin/env python3
"""Independent ledger join and law checker for exported asom ledgers (design 8.4). Standard library only; run it as `python3 -I`.

    join_ledgers.py <run-dir> [--json <file>] [--compare <asom-loadgen report.json>]
    join_ledgers.py --selftest

<run-dir>/nodes/<name>/ledger.jsonl is required; identity.json ({"name","tag"}) gives a node its mesh tag, which the cross-node joins need.
It reads files only: it never reaches a node, and it never reads another machine's ledger over a network.

It was written from the text of ASOM_MESH_DESIGN.md section 8.4 (the row schema, the "which frame produces which rows" table, laws L-L14, L-L16, L-L17, L-L18 and the
Export paragraph), NOT from the Kotlin checker in desktop/loadgen. CI runs both and requires identical numbers (`--compare`). When the two disagree, one of them misreads
the text; the disagreement is the finding, and neither is "the reference".

What the checks prove: that the exported accounts are consistent with each other and with the law text. What they cannot prove: that a row is true (rows are a node's own
account and are not tamper-evident), durability ordering across a crash (the SIGKILL harness does that), or anything about a node whose export is missing.
Sessions that did not close in order on both nodes (a killed node writes no close row) are not judged by L-L16; they are counted and listed.
"""
import copy
import json
import os
import sys

FRAME_KINDS = ("CONTROL", "PAIRING", "REVOCATION", "MANIFEST_SENT", "MANIFEST_RECEIVED")
SESSION_OPEN_MODES = ("established", "pairing")
# design 8.4 table: the frames whose rows L-L16 covers, which a live fleet must have exercised on both ends
MUST_EXERCISE = ("HELLO", "HELLO_ACK", "STATE_REQ", "STATE")
LISTED = 20


def load_node(d):
    rows = []
    with open(os.path.join(d, "ledger.jsonl"), encoding="utf-8") as f:
        for line in f:
            if line.strip():
                rows.append(json.loads(line))
    ident = {}
    p = os.path.join(d, "identity.json")
    if os.path.isfile(p):
        with open(p, encoding="utf-8") as f:
            ident = json.load(f)
    return {"name": ident.get("name") or os.path.basename(d.rstrip("/")), "tag": ident.get("tag"), "rows": rows}


def load_run(run):
    base = os.path.join(run, "nodes")
    dirs = sorted(os.path.join(base, n) for n in os.listdir(base) if os.path.isfile(os.path.join(base, n, "ledger.jsonl")))
    if not dirs:
        raise SystemExit(f"no node directory with a ledger.jsonl under {base}")
    return [load_node(d) for d in dirs]


def listed(v):
    return v[:LISTED] + ([f"... and {len(v) - LISTED} more"] if len(v) > LISTED else [])


# ---------------------------------------------------------------------------------------------------------------------------------- L-L14
def law_l14(nodes):
    """Every outbound TCP connect has a durable DIAL intent before it: in file order, a DIAL outcome is preceded by the DIAL intent of the same session id."""
    viol, cases, open_dials = [], 0, 0
    for n in nodes:
        seen_intent, seen_outcome = set(), set()
        for i, r in enumerate(n["rows"]):
            if r.get("meshKind") != "DIAL":
                continue
            cases += 1
            sid = r.get("sessionId")
            if not sid or not r.get("destAddr"):
                viol.append(f"{n['name']}: DIAL row #{i} lacks sessionId or destAddr")
                continue
            if r.get("phase") == "INTENT":
                seen_intent.add(sid)
            elif r.get("phase") == "OUTCOME":
                seen_outcome.add(sid)
                if sid not in seen_intent:
                    viol.append(f"{n['name']}: DIAL outcome #{i} (session {sid}) precedes or lacks its intent")
        open_dials += len(seen_intent - seen_outcome)
    return {"cases": cases, "violationCount": len(viol), "violations": listed(viol), "detail": {"dialsWithoutOutcome": open_dials}}


# ---------------------------------------------------------------------------------------------------------------------------------- sessions
def frame_event(r):
    """(direction, code) for a per-frame row of the 8.4 table, else None. A sent frame's row records its bytes in bytesOut, a received frame's in bytesIn."""
    k = r.get("meshKind")
    if k not in FRAME_KINDS:
        return None
    if k in ("MANIFEST_SENT", "MANIFEST_RECEIVED"):
        return ("S" if k == "MANIFEST_SENT" else "R", "MANIFEST")
    if (r.get("bytesOut") or 0) > 0:
        return ("S", r.get("meshCode") or "?")
    if (r.get("bytesIn") or 0) > 0:
        return ("R", r.get("meshCode") or "?")
    return None


def sessions_of(node):
    """session id -> {"closed": bool, "n": {(dir, code): count}}"""
    out = {}
    for r in node["rows"]:
        sid = r.get("sessionId")
        if not sid:
            continue
        s = out.setdefault(sid, {"closed": False, "n": {}, "closeIn": 0})
        if r.get("meshKind") == "SESSION" and r.get("meshCode") not in SESSION_OPEN_MODES and r.get("meshCode") is not None:
            s["closed"] = True
            s["closeIn"] += r.get("bytesIn") or 0   # application bytes no other row covers: a frame that arrived after this node began to close (8.4: "input read after a failure")
        ev = frame_event(r)
        if ev:
            s["n"][ev] = s["n"].get(ev, 0) + 1
    return out


def goaways(side, d):
    """Sum of the GOAWAY frame rows (any reason) a session side wrote in direction d ("S" sent, "R" received)."""
    return sum(c for (dd, code), c in side["n"].items() if dd == d and code.startswith("GOAWAY"))


def delivered_end(sx, sy):
    """The transport carried the end of the session: every GOAWAY either side sent was received by the other. A session whose connection died under the chaos (an address change, a killed
    node) has frames written (durably, before the send) that no one received; it is not judged."""
    return goaways(sx, "S") == goaways(sy, "R") and goaways(sy, "S") == goaways(sx, "R")


# ---------------------------------------------------------------------------------------------------------------------------------- L-L16
def law_l16(nodes):
    """Per session closed by both nodes AND whose GOAWAY frames were delivered (see delivered_end): every frame one node sent is a received row on the other, same code, same count (a frame the receiver did not log is excused only when the receiver's SESSION close row carries uncovered input bytes: it arrived while that node was closing, and 8.4 puts such bytes on the close row). Every attempt intent on a session its node closed
    has an outcome row. The frames HELLO, HELLO_ACK, STATE_REQ and STATE must each have been exercised, or the law is vacuous."""
    viol, cases, judged, excused, abortive = [], 0, 0, 0, 0
    exercised = {}
    side = {n["name"]: sessions_of(n) for n in nodes}
    for ia in range(len(nodes)):
        for ib in range(ia + 1, len(nodes)):
            a, b = nodes[ia]["name"], nodes[ib]["name"]
            for sid, sa in side[a].items():
                sb = side[b].get(sid)
                if sb is None or not (sa["closed"] and sb["closed"]) or not delivered_end(sa, sb):
                    continue
                judged += 1
                # A session nobody said GOAWAY on (delivered_end is 0 == 0 for it) did not end in order: a requester that gave up on a wedged lender, or a lost path, drops the connection with
                # frames still in the lender's socket that it never read (run 50303017696: A wrote 41 STATE_REQ, the slow lender E read 26, A closed its wedged session with no GOAWAY and E's
                # last STATE replies crossed A's close). Those sessions owe no row for what was never read; a received row without a sent one is still a violation.
                in_order = goaways(sa, "S") + goaways(sb, "S") > 0
                if not in_order:
                    abortive += 1
                codes = sorted({c for (_, c) in list(sa["n"]) + list(sb["n"])})
                for c in codes:
                    for (src, dst, sname, dname) in ((sa, sb, a, b), (sb, sa, b, a)):
                        sent, recv = src["n"].get(("S", c), 0), dst["n"].get(("R", c), 0)
                        cases += 1
                        if sent and in_order:
                            exercised[c] = exercised.get(c, 0) + sent
                        if not in_order:
                            if recv > sent:
                                viol.append(f"session {sid} {c}: {dname} wrote {recv} received row(s), {sname} wrote only {sent} sent row(s) (a session that ended with no GOAWAY)")
                        elif sent > recv and dst["closeIn"] > 0:
                            excused += 1   # the frame reached the closing receiver, whose SESSION close row carries its bytes
                        elif sent != recv:
                            viol.append(f"session {sid} {c}: {sname} wrote {sent} sent row(s), {dname} wrote {recv} received row(s)")
    for n in nodes:
        closed = {sid for sid, s in side[n["name"]].items() if s["closed"]}
        have_outcome = {(r.get("meshKind"), r.get("attemptId")) for r in n["rows"] if r.get("meshKind") in ("INFER_SENT", "INFER_SERVED") and r.get("phase") == "OUTCOME"}
        for r in n["rows"]:
            if r.get("meshKind") in ("INFER_SENT", "INFER_SERVED") and r.get("phase") == "INTENT" and r.get("sessionId") in closed:
                cases += 1
                if (r["meshKind"], r.get("attemptId")) not in have_outcome:
                    viol.append(f"{n['name']}: {r['meshKind']} attempt {r.get('attemptId')} has an intent and no outcome on a closed session")
    for m in MUST_EXERCISE:
        if not exercised.get(m):
            viol.append(f"non-vacuity: no {m} frame was exercised on a session closed by both nodes")
    return {"cases": cases, "violationCount": len(viol), "violations": listed(viol), "detail": {"sessionsJudged": judged, "excusedByCloseBytes": excused, "endedWithoutGoaway": abortive}}


# ---------------------------------------------------------------------------------------------------------------------------------- L-L17
def law_l17(nodes):
    """Content is preceded by a durable intent of the same destination class in the same node's file."""
    viol, cases = [], 0
    for n in nodes:
        rows = n["rows"]
        first = {}
        for i, r in enumerate(rows):
            if r.get("phase") != "INTENT":
                continue
            mk, eg = r.get("meshKind"), r.get("egress")
            if mk == "INFER_SENT":
                first.setdefault(("peer-attempt", r.get("attemptId")), i)
                first.setdefault(("peer-request", r.get("requestId")), i)
            elif mk == "INFER_SERVED":
                first.setdefault(("lend-attempt", r.get("attemptId")), i)
            elif mk is None and eg == "CLOUD":
                first.setdefault(("cloud-attempt", r.get("attemptId")), i)
                first.setdefault(("cloud-request", r.get("requestId")), i)

        def need(key, i, what):
            nonlocal cases
            cases += 1
            if key not in first or first[key] > i:
                viol.append(f"{n['name']}: {what} (row #{i}) has no earlier intent row {key}")

        for i, r in enumerate(rows):
            mk, ph, eg = r.get("meshKind"), r.get("phase"), r.get("egress")
            if mk == "INFER_SENT" and ph == "OUTCOME" and (r.get("bytesOut") or 0) > 0:
                need(("peer-attempt", r.get("attemptId")), i, "peer attempt that sent content")
            elif mk == "INFER_SERVED" and ph == "OUTCOME" and r.get("status") == 200:
                need(("lend-attempt", r.get("attemptId")), i, "lender attempt that served")
            elif mk is None and eg == "CLOUD" and ph == "OUTCOME" and not r.get("terminal") and (r.get("bytesOut") or 0) > 0:
                need(("cloud-attempt", r.get("attemptId")), i, "cloud attempt that sent content")
            elif r.get("terminal") and r.get("reach") == "PEER":
                need(("peer-request", r.get("requestId")), i, "terminal row of a request that reached a peer")
            elif r.get("terminal") and r.get("reach") == "CLOUD":
                need(("cloud-request", r.get("requestId")), i, "terminal row of a request that reached the cloud")
    return {"cases": cases, "violationCount": len(viol), "violations": listed(viol), "detail": {}}


# ---------------------------------------------------------------------------------------------------------------------------------- L-L18
def law_l18(nodes):
    """The terminal row names the serving attempt: provider is `peer:` plus the serving outcome row's peerNode; the model equals the one that row recorded, when it recorded one;
    attemptIndex is constant across an attempt's rows and differs between the attempts of one request. (8.4 says it is 0-based within the request; an attempt that failed at the
    dial has only DIAL rows, which carry no request id, so a failed-over request can legitimately start above 0. Those are counted as indexGaps, not violations.)"""
    viol, cases, model_unchecked, index_gaps = [], 0, 0, 0
    for n in nodes:
        by_req = {}
        for r in n["rows"]:
            if r.get("requestId"):
                by_req.setdefault(r["requestId"], []).append(r)
        for req, rs in by_req.items():
            term = next((r for r in rs if r.get("terminal")), None)
            ok2xx = lambda r: 200 <= (r.get("status") or 0) <= 299
            if term and term.get("servedClass") == "PEER":
                cases += 1
                serving = [r for r in rs if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "OUTCOME" and ok2xx(r)]
                if not serving and str(term.get("meshCode") or "").endswith("_MID_STREAM"):
                    # A stream the peer began and then lost (the headers were committed to the client, so the request ended in-band with MESH_STREAM_INTERRUPTED): its serving
                    # attempt never produced a 2xx outcome (the requester writes 599 when the connection dies), so the attempt is the outcome row that carries the terminal's
                    # attemptIndex and peer. The identity checks still apply to it, and so does the egress: a peer that sent bytes back and took the prompt (bytesOut, bytesIn
                    # both > 0) has seen the content, so the terminal row (and the X-Asom-Egress header built from it) may not say LOCAL.
                    cand = [r for r in rs if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "OUTCOME" and r.get("attemptIndex") == term.get("attemptIndex") and r.get("peerNode") == term.get("peerNode")]
                    if len(cand) != 1:
                        viol.append(f"{n['name']}: request {req} ended mid-stream on {term.get('peerNode')} but has {len(cand)} outcome rows for its attempt {term.get('attemptIndex')}")
                    else:
                        s = cand[0]
                        if term.get("servedProvider") != "peer:" + str(s.get("peerNode")):
                            viol.append(f"{n['name']}: request {req} servedProvider {term.get('servedProvider')} != peer:{s.get('peerNode')}")
                        if (s.get("bytesIn") or 0) > 0 and (s.get("bytesOut") or 0) > 0 and term.get("egress") != "PEER":
                            viol.append(f"{n['name']}: request {req} ended mid-stream after peer {s.get('peerNode')} took {s.get('bytesOut')} bytes and returned {s.get('bytesIn')}, but its terminal row records egress={term.get('egress')} reach={term.get('reach')} (content reached the peer; interruptedRecord/ExecResult.Failed.contentLeft in core:mesh-router, status 599 is read as 'nothing left')")
                elif len(serving) != 1:
                    viol.append(f"{n['name']}: request {req} is PEER-served with {len(serving)} serving outcome rows (terminal status={term.get('status')} code={term.get('meshCode')} attemptIndex={term.get('attemptIndex')}; INFER_SENT outcomes of the request: {[(r.get('attemptIndex'), r.get('status'), r.get('meshCode')) for r in rs if r.get('meshKind') == 'INFER_SENT' and r.get('phase') == 'OUTCOME']})")
                else:
                    s = serving[0]
                    if term.get("servedProvider") != "peer:" + str(s.get("peerNode")):
                        viol.append(f"{n['name']}: request {req} servedProvider {term.get('servedProvider')} != peer:{s.get('peerNode')}")
                    if term.get("peerNode") != s.get("peerNode"):
                        viol.append(f"{n['name']}: request {req} terminal peerNode differs from the serving row")
                    if term.get("attemptIndex") != s.get("attemptIndex"):
                        viol.append(f"{n['name']}: request {req} terminal attemptIndex differs from the serving attempt's")
                    if s.get("servedModel") is not None:
                        if term.get("servedModel") != s.get("servedModel"):
                            viol.append(f"{n['name']}: request {req} servedModel differs from the serving row")
                    else:
                        model_unchecked += 1
            elif term and term.get("servedClass") == "CLOUD":
                cases += 1
                serving = [r for r in rs if r.get("meshKind") is None and r.get("egress") == "CLOUD" and r.get("phase") == "OUTCOME" and not r.get("terminal") and ok2xx(r)]
                if not serving:
                    # A cloud attempt that SERVED has no separate outcome row: the terminal row is that attempt's outcome (MeshPipeline.terminalServed; only a FAILED cloud attempt
                    # appends its own outcome row, and contract.md 4.11 makes the attempt row the outcome of the intent). The request is A's own, there is no lender, so the complete
                    # record is the cloud INTENT row of the terminal's own attempt plus the terminal row, naming the same provider, model and attemptIndex.
                    intents = [r for r in rs if r.get("meshKind") is None and r.get("egress") == "CLOUD" and r.get("phase") == "INTENT" and not r.get("terminal") and term.get("attemptId") and r.get("attemptId") == term.get("attemptId")]
                    if not ok2xx(term) or len(intents) != 1:
                        viol.append(f"{n['name']}: request {req} is CLOUD-served with 0 serving outcome rows and {len(intents)} cloud intent rows of the terminal's attempt (terminal status={term.get('status')} attemptId={term.get('attemptId')})")
                    elif (term.get("servedProvider"), term.get("servedModel"), term.get("attemptIndex")) != (intents[0].get("servedProvider"), intents[0].get("servedModel"), intents[0].get("attemptIndex")):
                        viol.append(f"{n['name']}: request {req} terminal provider/model/attemptIndex differ from its cloud intent row")
                elif len(serving) != 1:
                    viol.append(f"{n['name']}: request {req} is CLOUD-served with {len(serving)} serving outcome rows")
                elif (term.get("servedProvider"), term.get("servedModel")) != (serving[0].get("servedProvider"), serving[0].get("servedModel")):
                    viol.append(f"{n['name']}: request {req} terminal provider/model differ from the cloud outcome row")
            idx_rows = [r for r in rs if r.get("attemptId") and r.get("attemptIndex") is not None and not r.get("terminal")]  # the terminal row is the request's own record and has its own attempt id
            if idx_rows:
                cases += 1
                per = {}
                for r in idx_rows:
                    per.setdefault(r["attemptId"], set()).add(r["attemptIndex"])
                for a, s_ in per.items():
                    if len(s_) != 1:
                        viol.append(f"{n['name']}: attempt {a} has rows with different attemptIndex")
                firsts = [next(iter(s_)) for s_ in per.values() if len(s_) == 1]
                if firsts and (len(firsts) != len(set(firsts)) or min(firsts) < 0):
                    viol.append(f"{n['name']}: request {req} gives two attempts the same attemptIndex (or a negative one)")
                if min(r["attemptIndex"] for r in idx_rows) > 0:
                    index_gaps += 1
    return {"cases": cases, "violationCount": len(viol), "violations": listed(viol), "detail": {"modelUnchecked": model_unchecked, "indexGaps": index_gaps}}


# ---------------------------------------------------------------------------------------------------------------------------------- the join
def join(nodes):
    """Export paragraph of 8.4: requester and lender rows meet on (requester tag, lender tag, attemptId)."""
    by_tag = {n["tag"]: n for n in nodes if n.get("tag")}
    req, lend, collisions = {}, {}, 0
    for n in nodes:
        for r in n["rows"]:
            a = r.get("attemptId")
            if not a:
                continue
            if r.get("meshKind") == "INFER_SENT":
                key = (n["name"], a)
                if r.get("phase") == "INTENT" and key in req:
                    collisions += 1
                req.setdefault(key, (n, r.get("peerNode"), r.get("sessionId")))
            elif r.get("meshKind") == "INFER_SERVED":
                lend.setdefault((n["name"], a), (n, r.get("peerNode"), r.get("sessionId")))
    joined = r_orph = l_orph = external = in_closed = raced = 0
    detail, matched = [], set()
    outcome_of = {}
    for n in nodes:
        for r in n["rows"]:
            if r.get("meshKind") == "INFER_SENT" and r.get("phase") == "OUTCOME" and r.get("attemptId"):
                outcome_of.setdefault((n["name"], r["attemptId"]), r)
    side0 = {n["name"]: sessions_of(n) for n in nodes}

    def closed_both(x, y, sid):
        # An orphan is judged only on a session whose end is PROVEN to have been read through: both nodes closed it AND a GOAWAY was sent and received (TCP order then says the
        # lender read every frame before it). delivered_end alone is also true for a session nobody sent a GOAWAY on (0 == 0): a requester that gave up (599) and dropped the
        # connection while the lender was still busy serving another attempt leaves offers in the socket the lender never read, so it owes no row for them. The fleet run on
        # e747721 had exactly that: two offers of 229 bytes written to the slow lender E, which read 16 bytes more before the close and logged 0 rows (no GOAWAY either way).
        sx, sy = side0[x].get(sid), side0[y].get(sid)
        return bool(sx and sy and sx["closed"] and sy["closed"] and delivered_end(sx, sy) and goaways(sx, "S") + goaways(sy, "S") > 0)

    for (rn, a), (node, peer, sid) in req.items():
        lender = by_tag.get(peer)
        if lender is None:
            external += 1
            continue
        got = lend.get((lender["name"], a))
        if got and got[1] is not None and got[1] == node.get("tag"):
            joined += 1
            matched.add((lender["name"], a))
        else:
            r_orph += 1
            out = outcome_of.get((rn, a))
            closed = closed_both(rn, lender["name"], sid)
            ls = side0[lender["name"]].get(sid)
            # The offer raced the lender's own close: nothing came back (599, no byte in), the lender had said GOAWAY on that session, AND the lender's close row carries uncovered input bytes
            # (the offer reached a closing lender, the same evidence L-L16 requires: dir.to.closeIn > 0). A lender that read nothing extra and wrote no row is a real orphan.
            raced_close = bool(closed and out is not None and (out.get("status") or 0) == 599 and (out.get("bytesIn") or 0) == 0 and ls is not None and goaways(ls, "S") > 0 and ls["closeIn"] > 0)
            if raced_close:
                raced += 1
            elif closed:
                in_closed += 1
            detail.append(f"requester {rn} attempt {a} -> {lender['name']}: no lender row [session closed by both with GOAWAY delivered={bool(closed)}, requester outcome status={out.get('status') if out else None} code={out.get('meshCode') if out else None} bytesIn={out.get('bytesIn') if out else None}, lender GOAWAY sent={goaways(ls, 'S') if ls else None}, lender close bytesIn={ls['closeIn'] if ls else None}{', EXCUSED offer raced the lenders close' if raced_close else ''}]")
    for (ln, a), (node, peer, sid) in lend.items():
        if (ln, a) in matched:
            continue
        requester = by_tag.get(peer)
        if requester is None:
            external += 1
            continue
        l_orph += 1
        in_closed += closed_both(ln, requester["name"], sid)
        detail.append(f"lender {ln} attempt {a} <- {requester['name']}: no requester row")
    side = {n["name"]: sessions_of(n) for n in nodes}
    both = rest = judged = 0
    for ia in range(len(nodes)):
        for ib in range(ia + 1, len(nodes)):
            for sid, sa in side[nodes[ia]["name"]].items():
                sb = side[nodes[ib]["name"]].get(sid)
                if sb is None:
                    continue
                if sa["closed"] and sb["closed"]:
                    both += 1
                    judged += delivered_end(sa, sb)
                else:
                    rest += 1
    return {"attemptsJoined": joined, "requesterOrphans": r_orph, "lenderOrphans": l_orph, "externalAttempts": external, "orphansInClosedSessions": in_closed, "orphansOfferRacedLenderClose": raced, "collisions": collisions,
            "sessionsClosedBoth": both, "sessionsJudged": judged, "sessionsOpenOrOneSided": rest, "orphanDetail": detail[:LISTED]}


def check(nodes):
    return {"laws": {"L-L14": law_l14(nodes), "L-L16": law_l16(nodes), "L-L17": law_l17(nodes), "L-L18": law_l18(nodes)}, "joins": {"attempts": join(nodes)}}


# ---------------------------------------------------------------------------------------------------------------------------------- compare with the Kotlin report
def compare(mine, report):
    """Each number the two checkers share. Returns (lines, ok)."""
    lines, ok = [], True
    for law, m in mine["laws"].items():
        k = report["laws"][law]
        for field, mv, kv in (("cases", m["cases"], k["cases"]), ("violationCount", m["violationCount"], k["violationCount"])):
            same = mv == kv
            ok &= same
            lines.append(("PASS" if same else "FAIL") + f" agree {law}.{field}: join_ledgers.py={mv} asom-loadgen={kv}")
    for field, mv in mine["joins"]["attempts"].items():
        if field == "orphanDetail":
            continue
        kv = report["joins"]["attempts"][field]
        same = mv == kv
        ok &= same
        lines.append(("PASS" if same else "FAIL") + f" agree joins.{field}: join_ledgers.py={mv} asom-loadgen={kv}")
    return lines, ok


# ---------------------------------------------------------------------------------------------------------------------------------- selftest
def fixture_nodes():
    here = os.path.dirname(os.path.abspath(__file__))
    return load_run(os.path.join(here, "..", "..", "desktop", "loadgen", "src", "test", "resources", "fixtures", "two-process"))


def selftest():
    """Negative controls. The captured two-process run is the positive control (it must pass every law); each mutant breaks exactly one thing and must be caught by exactly the
    law that owns it. A checker that passes everything is not a checker."""
    base = fixture_nodes()
    problems = []

    def total_violations(res):
        return {k: v["violationCount"] for k, v in res["laws"].items()}

    res = check(base)
    for law, v in res["laws"].items():
        # the capture closed only ONE session on both nodes (the lender was killed in the scenario), and STATE_REQ/STATE happened on another, so L-L16's non-vacuity
        # rule fires for exactly those two types; every other violation in the capture would be a real one
        real = [x for x in v["violations"] if not x.startswith("non-vacuity")]
        expect_vacuous = law == "L-L16"
        print(f"{'PASS' if not real and v['cases'] > 0 else 'FAIL'} positive control: captured run, {law}: cases={v['cases']} violations={v['violationCount']} (non-vacuity notices are expected only for L-L16 on this capture)")
        if real or not v["cases"] or (v["violationCount"] and not expect_vacuous):
            problems.append(f"positive control {law}")
    if res["joins"]["attempts"]["attemptsJoined"] < 1 or res["joins"]["attempts"]["requesterOrphans"] or res["joins"]["attempts"]["lenderOrphans"]:
        problems.append("positive control join")
    print(f"{'PASS' if 'join' not in ''.join(problems) else 'FAIL'} positive control: attempts joined={res['joins']['attempts']['attemptsJoined']} orphans={res['joins']['attempts']['requesterOrphans']}/{res['joins']['attempts']['lenderOrphans']}")

    def mutate(fn):
        nodes = copy.deepcopy(base)
        fn(nodes)
        return check(nodes)

    def node(nodes, name):
        return next(n for n in nodes if n["name"] == name)

    def first_index(rows, **kw):
        return next(i for i, r in enumerate(rows) if all(r.get(k) == v for k, v in kw.items()))

    def m_missing_intent(nodes):
        rows = node(nodes, "borrower")["rows"]
        del rows[first_index(rows, meshKind="INFER_SENT", phase="INTENT")]

    def m_orphan(nodes):
        rows = node(nodes, "lender")["rows"]
        a = rows[first_index(rows, meshKind="INFER_SERVED", phase="INTENT")]["attemptId"]
        rows[:] = [r for r in rows if not (r.get("attemptId") == a and r.get("meshKind") == "INFER_SERVED")]

    def m_content_before_intent(nodes):
        rows = node(nodes, "borrower")["rows"]
        i = first_index(rows, meshKind="INFER_SENT", phase="INTENT")
        j = next(k for k in range(i + 1, len(rows)) if rows[k].get("attemptId") == rows[i]["attemptId"] and rows[k].get("phase") == "OUTCOME")
        rows[i], rows[j] = rows[j], rows[i]

    def m_terminal_mismatch(nodes):
        rows = node(nodes, "borrower")["rows"]
        rows[first_index(rows, terminal=True, servedClass="PEER")]["servedProvider"] = "peer:someoneelse"

    def m_dial_intent(nodes):
        rows = node(nodes, "borrower")["rows"]
        del rows[first_index(rows, meshKind="DIAL", phase="INTENT")]

    def m_lost_frame(nodes):
        # a received frame row that is missing on one node, inside a session BOTH nodes closed (the non-vacuity notices of the capture are not what must fire)
        lender, borrower = node(nodes, "lender"), node(nodes, "borrower")
        sl, sb = sessions_of(lender), sessions_of(borrower)
        sid = next(k for k, v in sl.items() if v["closed"] and sb.get(k, {}).get("closed"))
        i = next(i for i, r in enumerate(lender["rows"]) if r.get("sessionId") == sid and frame_event(r) and frame_event(r)[0] == "R")
        del lender["rows"][i]

    def m_attempt_index(nodes):
        rows = node(nodes, "borrower")["rows"]
        rows[first_index(rows, meshKind="INFER_SENT", phase="OUTCOME")]["attemptIndex"] = 3

    for name, fn, law, extra in (
        ("missing intent", m_missing_intent, "L-L17", None),
        ("content before intent", m_content_before_intent, "L-L17", None),
        ("terminal row names another provider", m_terminal_mismatch, "L-L18", None),
        ("attemptIndex changed on one row", m_attempt_index, "L-L18", None),
        ("DIAL outcome without its intent", m_dial_intent, "L-L14", None),
        ("a received frame row missing on the lender, in a session both closed", m_lost_frame, "L-L16", None),
    ):
        r = mutate(fn)
        was = res["laws"][law]["violationCount"]
        caught = r["laws"][law]["violationCount"] > was
        print(f"{'PASS' if caught else 'FAIL'} negative control: {name}: {law} violations={r['laws'][law]['violationCount']} (capture: {was})")
        if not caught:
            problems.append(name)
    r = mutate(m_orphan)
    j = r["joins"]["attempts"]
    caught = j["requesterOrphans"] > 0
    print(f"{'PASS' if caught else 'FAIL'} negative control: orphan (lender rows of one attempt removed): requesterOrphans={j['requesterOrphans']}")
    if not caught:
        problems.append("orphan")
    # L-L18 on a request A served itself through its own cloud member (hosted fleet run 50652915160): intent + terminal is the complete record, there is no lender and no outcome row
    def cloud_node(drop=None, tweak=None):
        def row(**kw):
            d = {"ts": 1, "status": 0, "bytesIn": 0, "bytesOut": 0, "egress": "CLOUD", "servedProvider": "openrouter", "servedModel": "m", "requestId": "q1", "attemptId": "c1", "attemptIndex": 0}
            d.update(kw)
            return d
        rows = [row(phase="INTENT"), row(phase="OUTCOME", terminal=True, servedClass="CLOUD", status=200)]
        if drop is not None:
            del rows[drop]
        if tweak:
            tweak(rows)
        return [{"name": "A", "tag": "ta", "rows": rows}]
    ok_l18 = law_l18(cloud_node())
    print(f"{'PASS' if ok_l18['violationCount'] == 0 and ok_l18['cases'] >= 1 else 'FAIL'} control: a request served by A's own cloud member (cloud intent row + CLOUD terminal row, no outcome row) is not an L-L18 violation: {ok_l18['violations']}")
    if ok_l18["violationCount"] or not ok_l18["cases"]:
        problems.append("own-cloud request judged as a violation")
    for name, nd in (("no cloud intent row", cloud_node(drop=0)), ("terminal names another model", cloud_node(tweak=lambda rs: rs[1].update(servedModel="other"))),
                     ("terminal is not 2xx", cloud_node(tweak=lambda rs: rs[1].update(status=502)))):
        r = law_l18(nd)
        print(f"{'PASS' if r['violationCount'] else 'FAIL'} negative control: CLOUD-served request, {name}: L-L18 violations={r['violationCount']}")
        if not r["violationCount"]:
            problems.append("cloud " + name)
    # a PEER-served request with no serving outcome row must still fail: the cloud allowance does not reach peers
    def m_peer_no_outcome(nodes):
        rows = node(nodes, "borrower")["rows"]
        t = first_index(rows, terminal=True, servedClass="PEER")
        req = rows[t]["requestId"]
        rows[:] = [r for r in rows if not (r.get("requestId") == req and r.get("meshKind") == "INFER_SENT" and r.get("phase") == "OUTCOME")]
    r = mutate(m_peer_no_outcome)
    caught = r["laws"]["L-L18"]["violationCount"] > res["laws"]["L-L18"]["violationCount"]
    print(f"{'PASS' if caught else 'FAIL'} negative control: PEER-served request whose serving outcome rows are removed: L-L18 violations={r['laws']['L-L18']['violationCount']} (capture: {res['laws']['L-L18']['violationCount']})")
    if not caught:
        problems.append("peer-served with no outcome row")
    # L-L16 on a session that ended with no GOAWAY from either side (a requester that closed a wedged lender, a lost path): frames the lender never read owe no row, a phantom received row still does
    def abortive_pair(extra_sent=0, extra_recv=0):
        def row(**kw):
            d = {"ts": 1, "status": 200, "bytesIn": 0, "bytesOut": 0, "sessionId": "s9"}
            d.update(kw)
            return d
        req = {"name": "R", "tag": "tr", "rows": [row(meshKind="CONTROL", meshCode="STATE_REQ", bytesOut=16, peerNode="tl")] * (3 + extra_sent) + [row(meshKind="SESSION", meshCode="close", peerNode="tl")]}
        lend = {"name": "L", "tag": "tl", "rows": [row(meshKind="CONTROL", meshCode="STATE_REQ", bytesIn=16, peerNode="tr")] * (1 + extra_recv) + [row(meshKind="SESSION", meshCode="close", peerNode="tr")]}
        return law_l16([req, lend])
    r = abortive_pair()
    real = [x for x in r["violations"] if not x.startswith("non-vacuity")]
    ok = not real and r["detail"]["endedWithoutGoaway"] == 1
    print(f"{'PASS' if ok else 'FAIL'} control: 3 STATE_REQ sent, 1 read, and neither side said GOAWAY (an abortive end) is not an L-L16 violation: {real}")
    if not ok:
        problems.append("abortive session judged")
    r = abortive_pair(extra_recv=4)
    real = [x for x in r["violations"] if not x.startswith("non-vacuity")]
    ok = len(real) == 1
    print(f"{'PASS' if ok else 'FAIL'} negative control: on an abortive end, more received rows than sent rows IS an L-L16 violation: {real}")
    if not ok:
        problems.append("abortive phantom row")
    # the offer that raced the lender's own close: excused only when nothing came back (599, no byte in) AND the lender had said GOAWAY; any other orphan on that session still counts
    def raced_pair(outcome_status, outcome_in, lender_goaway=True, lender_close_in=29):
        def row(**kw):
            d = {"ts": 1, "status": 200, "bytesIn": 0, "bytesOut": 0, "sessionId": "s1"}
            d.update(kw)
            return d
        req = {"name": "R", "tag": "tr", "rows": [
            row(meshKind="INFER_SENT", phase="INTENT", attemptId="a1", peerNode="tl"),
            row(meshKind="INFER_SENT", phase="OUTCOME", attemptId="a1", peerNode="tl", status=outcome_status, bytesIn=outcome_in),
            row(meshKind="CONTROL", meshCode="GOAWAY:idle", bytesIn=29, peerNode="tl"),
            row(meshKind="SESSION", meshCode="close", peerNode="tl")]}
        lend = {"name": "L", "tag": "tl", "rows": ([row(meshKind="CONTROL", meshCode="GOAWAY:idle", bytesOut=29, peerNode="tr")] if lender_goaway else []) + [row(meshKind="SESSION", meshCode="close", peerNode="tr", bytesIn=lender_close_in)]}
        return join([req, lend])
    j = raced_pair(599, 0)
    ok = j["requesterOrphans"] == 1 and j["orphansOfferRacedLenderClose"] == 1 and j["orphansInClosedSessions"] == 0
    print(f"{'PASS' if ok else 'FAIL'} control: an offer that raced the lender's GOAWAY (599, no byte back) is a requester orphan, excused and counted apart: {j['requesterOrphans']}/{j['orphansOfferRacedLenderClose']}/{j['orphansInClosedSessions']}")
    if not ok:
        problems.append("raced orphan excused")
    j = raced_pair(599, 0, lender_close_in=0)
    ok = j["requesterOrphans"] == 1 and j["orphansOfferRacedLenderClose"] == 0 and j["orphansInClosedSessions"] == 1
    print(f"{'PASS' if ok else 'FAIL'} negative control: a 599 orphan whose lender close row has no uncovered input (the lender never saw the offer) is NOT excused: {j['requesterOrphans']}/{j['orphansOfferRacedLenderClose']}/{j['orphansInClosedSessions']}")
    if not ok:
        problems.append("599 orphan without lender input excused")
    # a stream the peer began and lost (terminal 502 *_MID_STREAM): its serving attempt has no 2xx row; the law judges the attempt that carries the terminal's index and peer
    def midstream(egress, bytes_in=786):
        rows = [
            {"requestId": "q", "attemptId": "a2", "attemptIndex": 2, "meshKind": "INFER_SENT", "phase": "INTENT", "peerNode": "tl", "status": 0},
            {"requestId": "q", "attemptId": "a2", "attemptIndex": 2, "meshKind": "INFER_SENT", "phase": "OUTCOME", "peerNode": "tl", "status": 599, "meshCode": "PEER_UNREACHABLE", "bytesOut": 805, "bytesIn": bytes_in},
            {"requestId": "q", "attemptId": "t", "attemptIndex": 2, "terminal": True, "servedClass": "PEER", "servedProvider": "peer:tl", "peerNode": "tl", "egress": egress, "reach": egress, "status": 502, "meshCode": "PEER_UNREACHABLE_MID_STREAM", "phase": "OUTCOME"},
        ]
        return law_l18([{"name": "R", "tag": "tr", "rows": rows}])
    ok = midstream("PEER")["violationCount"] == 0
    print(f"{'PASS' if ok else 'FAIL'} control: a mid-stream-interrupted peer request whose terminal row names the peer and says egress PEER is not a PEER-served-with-no-serving-row violation")
    if not ok:
        problems.append("mid-stream terminal flagged")
    ok = midstream("LOCAL")["violationCount"] == 1
    print(f"{'PASS' if ok else 'FAIL'} negative control: the same request with egress LOCAL (the prompt reached the peer and bytes came back) IS a violation")
    if not ok:
        problems.append("mid-stream understated egress passes")
    ok = midstream("LOCAL", 0)["violationCount"] == 0
    print(f"{'PASS' if ok else 'FAIL'} control: nothing came back from the peer (bytesIn 0): LOCAL is not judged an understatement")
    if not ok:
        problems.append("mid-stream no bytes back judged")
    # a session that ended with no GOAWAY from either side proves nothing about what the lender read: its orphans are not judged, and not excused as a race either
    def no_goaway_pair(lender_close_in):
        def row(**kw):
            d = {"ts": 1, "status": 200, "bytesIn": 0, "bytesOut": 0, "sessionId": "s1"}
            d.update(kw)
            return d
        req = {"name": "R", "tag": "tr", "rows": [
            row(meshKind="INFER_SENT", phase="INTENT", attemptId="a1", peerNode="tl"),
            row(meshKind="INFER_SENT", phase="OUTCOME", attemptId="a1", peerNode="tl", status=599, bytesIn=0, bytesOut=229),
            row(meshKind="SESSION", meshCode="close", peerNode="tl")]}
        lend = {"name": "L", "tag": "tl", "rows": [row(meshKind="SESSION", meshCode="close", peerNode="tr", bytesIn=lender_close_in)]}
        return join([req, lend])
    j = no_goaway_pair(16)
    ok = j["requesterOrphans"] == 1 and j["orphansOfferRacedLenderClose"] == 0 and j["orphansInClosedSessions"] == 0
    print(f"{'PASS' if ok else 'FAIL'} control: an orphan on a session closed by both with NO GOAWAY from either side (a requester that gave up and dropped the connection) is not judged: {j['requesterOrphans']}/{j['orphansOfferRacedLenderClose']}/{j['orphansInClosedSessions']}")
    if not ok:
        problems.append("orphan on a GOAWAY-less session judged")
    j = raced_pair(200, 40)
    ok = j["requesterOrphans"] == 1 and j["orphansOfferRacedLenderClose"] == 0 and j["orphansInClosedSessions"] == 1
    print(f"{'PASS' if ok else 'FAIL'} negative control: an orphan whose attempt got bytes back and ended 200 is NOT excused: {j['requesterOrphans']}/{j['orphansOfferRacedLenderClose']}/{j['orphansInClosedSessions']}")
    if not ok:
        problems.append("served orphan still counted")
    if problems:
        print("FAIL join_ledgers selftest: " + ", ".join(problems))
        return 1
    print("PASS join_ledgers selftest")
    return 0


def main(argv):
    if "--selftest" in argv:
        return selftest()
    args = [a for a in argv if not a.startswith("--")]
    flags = dict(zip([a for a in argv if a.startswith("--")], [None] * len(argv)))
    if len(args) < 1:
        print(__doc__)
        return 2

    def opt(name):
        return argv[argv.index(name) + 1] if name in argv else None

    run = args[0]
    nodes = load_run(run)
    res = check(nodes)
    for law, v in res["laws"].items():
        print(f"{'PASS' if v['violationCount'] == 0 and v['cases'] > 0 else 'FAIL'} {law}: cases={v['cases']} violations={v['violationCount']}")
        for x in v["violations"][:5]:
            print("     " + x)
    j = res["joins"]["attempts"]
    print(f"INFO join: joined={j['attemptsJoined']} requesterOrphans={j['requesterOrphans']} lenderOrphans={j['lenderOrphans']} external={j['externalAttempts']} collisions={j['collisions']} sessionsClosedBoth={j['sessionsClosedBoth']} openOrOneSided={j['sessionsOpenOrOneSided']}")
    ok = all(v["violationCount"] == 0 and v["cases"] > 0 for v in res["laws"].values())
    if opt("--json"):
        with open(opt("--json"), "w", encoding="utf-8") as f:
            json.dump(res, f, indent=2)
    if opt("--compare"):
        with open(opt("--compare"), encoding="utf-8") as f:
            lines, agree = compare(res, json.load(f))
        print("\n".join(lines))
        ok &= agree
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
