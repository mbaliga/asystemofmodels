#!/usr/bin/env python3
"""Writes R10 to R15 (S3_PLAN 4.1-4.5, 4.9) into core/mesh-router/src/test/resources/conformance/router.

Expectations come from ref_s3.py (an independent Python reading of the plan, never the Kotlin code). Where a number is the point of the vector it is also typed by hand
here and asserted equal to the Python value, so that the file is not merely the Python's own output. Every vector is `oracle: self` (LAB_SPEC 4.10, R9).

    python3 -I core/mesh-router/tools/gen_s3.py
"""
import json
import os
import sys

sys.dont_write_bytecode = True  # the tools load ref.py and worlds.py by path; leave no __pycache__ in the tree
import importlib.util

HERE = os.path.dirname(os.path.abspath(__file__))


def _load(name, fn):
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, fn))
    m = importlib.util.module_from_spec(spec)
    sys.modules[name] = m
    spec.loader.exec_module(m)
    return m


R = _load("ref_s3", "ref_s3.py")
W = _load("worlds", "worlds.py")
OUT = R.DEFAULT_VECTORS
CONF = "0.2.0"
M = "llama-3.3-70b"


def vec(id_, desc, inp, expect, status="normative"):
    return {"id": id_, "origin": "hand+ref", "status": status, "oracle": "self", "description": desc, "input": inp, "expect": expect}


def write(name, fam, refs, vectors):
    ids = [v["id"] for v in vectors]
    assert len(ids) == len(set(ids)), "duplicate ids in " + name
    os.makedirs(OUT, exist_ok=True)
    with open(os.path.join(OUT, name), "w", encoding="utf-8", newline="\n") as f:
        json.dump({"family": fam, "confVersion": CONF, "specRefs": refs, "vectors": vectors}, f, indent=1, ensure_ascii=True)
        f.write("\n")
    print("%s: %d vectors" % (name, len(vectors)))


def mk(fam, counter, desc, inp, hand=None):
    counter[0] += 1
    exp = R.expect_of(fam, inp)
    if hand is not None:
        for k, v in hand.items():
            assert exp[k] == v, "%s-%03d hand %s=%r but python %r" % (fam, counter[0], k, v, exp[k])
    return vec("%s-%03d" % (fam, counter[0]), desc, inp, exp)


# ---------------------------------------------------------------------------------------------------------------- R10
def book(*steps, cd=30000, conc=4):
    return dict(kind="book", coolDownMs=cd, cloudConcurrency=conc, steps=list(steps))


def res(attempt, node, ms, deadline=None):
    return {"reserve": dict(attempt=attempt, node=node, ms=ms, deadlineAt=deadline)}


def rd(node, at):
    return {"read": dict(node=node, at=at)}


def eef_world(rates, self_engine=False, stream=False, cap=60, prompt=100):
    peers = [W.PEER("peer-%s" % chr(97 + i), files=[W.F(model=M)], prior=W.PR(decode=r, steady=r), last_same={W.A: 1000000}) for i, r in enumerate(rates)]
    self_ = W.SELF(files=[W.F(model=M)], situation=W.SS(engine=self_engine, loaded=(W.A,)))
    return W.WORLD(self_=self_, peers=peers, q=W.Q(model=M, stream=stream, prompt=prompt, bytes=prompt * 4, cap=cap, header="auto"))


def r10():
    c = [0]
    v = []
    # a live reservation is held at its FULL value, with no decay, until its outcome (a long batch attempt never decays)
    v.append(mk("R10", c, "a 600 s live attempt keeps its full value at every read", book(
        res("a", "p1", 600000), rd("p1", 0), rd("p1", 1000), rd("p1", 30000), rd("p1", 30001), rd("p1", 299999), rd("p1", 599999)), hand={"reads": [600000] * 6}) if False else
        mk("R10", c, "a 600 s live attempt keeps its full value at every read", book(
            res("a", "p1", 600000), rd("p1", 0), rd("p1", 1000), rd("p1", 30000), rd("p1", 30001), rd("p1", 299999), rd("p1", 599999)), hand={"reads": [600000] * 6}))
    v.append(mk("R10", c, "release sets the reservation to 0", book(res("a", "p1", 5000), rd("p1", 10), {"release": "a"}, rd("p1", 11)), hand={"reads": [5000, 0]}))
    v.append(mk("R10", c, "two live attempts on one node add up; another node is unaffected", book(res("a", "p1", 4000), res("b", "p1", 2500), res("c", "p2", 900), rd("p1", 5), rd("p2", 5), rd("p3", 5)), hand={"reads": [6500, 900, 0]}))
    v.append(mk("R10", c, "release of one of two leaves the other at full value", book(res("a", "p1", 4000), res("b", "p1", 2500), {"release": "a"}, rd("p1", 99999)), hand={"reads": [2500]}))
    # lost outcome: residue r0 decays linearly over coolDownMs 30000 from tLost
    v.append(mk("R10", c, "a lost outcome decays from tLost: 0, 1, 15000, 29999, 30000, 45000 ms after", book(
        res("a", "p1", 30000), {"lost": dict(attempt="a", at=1000)}, rd("p1", 1000), rd("p1", 1001), rd("p1", 16000), rd("p1", 30999), rd("p1", 31000), rd("p1", 46000)),
        hand={"reads": [30000, 29999, 15000, 1, 0, 0]}))
    v.append(mk("R10", c, "residue of 10000 ms: floor division", book(res("a", "p1", 10000), {"lost": dict(attempt="a", at=0)}, rd("p1", 1), rd("p1", 7), rd("p1", 29999), rd("p1", 30000)), hand={"reads": [9999, 9997, 0, 0]}))
    v.append(mk("R10", c, "an attempt past its deadline is read as lost at its deadline (no mutation)", book(
        res("a", "p1", 20000, 100000), rd("p1", 99999), rd("p1", 100000), rd("p1", 115000), rd("p1", 130000)), hand={"reads": [20000, 20000, 10000, 0]}))
    v.append(mk("R10", c, "a late outcome after the deadline releases to 0", book(res("a", "p1", 20000, 1000), rd("p1", 1000), {"release": "a"}, rd("p1", 1000)), hand={"reads": [20000, 0]}))
    v.append(mk("R10", c, "residue and a live attempt on one node add up", book(
        res("a", "p1", 12000), {"lost": dict(attempt="a", at=0)}, res("b", "p1", 3000), rd("p1", 15000), rd("p1", 30000)), hand={"reads": [9000, 3000]}))
    v.append(mk("R10", c, "release of an attempt that was already lost does nothing", book(res("a", "p1", 8000), {"lost": dict(attempt="a", at=0)}, {"release": "a"}, rd("p1", 0)), hand={"reads": [8000]}))
    v.append(mk("R10", c, "a lost outcome of an unknown attempt does nothing", book({"lost": dict(attempt="zz", at=0)}, rd("p1", 0)), hand={"reads": [0]}))
    v.append(mk("R10", c, "a different cool-down (10000 ms) changes the slope", book(res("a", "p1", 10000), {"lost": dict(attempt="a", at=0)}, rd("p1", 5000), rd("p1", 10000), cd=10000), hand={"reads": [5000, 0]}))
    v.append(mk("R10", c, "zero reservation", book(res("a", "p1", 0), rd("p1", 0)), hand={"reads": [0]}))
    v.append(mk("R10", c, "re-reserving the same attempt replaces it", book(res("a", "p1", 1000), res("a", "p1", 7000), rd("p1", 0)), hand={"reads": [7000]}))
    # cloud: 4 concurrent attempts before E3 grows
    for n, want in [(1, 0), (3, 0), (4, 1000), (5, 1000), (6, 1000), (8, 1000)]:
        steps = [res("c%d" % i, "cloud:groq", 4000) for i in range(n)] + [{"readCloud": dict(provider="groq", at=10)}]
        # ceil((n-4+1) * 4000 / 4) = (n-3) * 1000
        v.append(mk("R10", c, "cloud concurrency 4: %d live attempts of 4000 ms give E3 %d" % (n, want if n < 4 else (n - 3) * 1000), book(*steps), hand={"reads": [0 if n < 4 else (n - 3) * 1000]}))
    v.append(mk("R10", c, "cloud queue ignores another provider and uses the mean of the live values", book(
        res("a", "cloud:groq", 2000), res("b", "cloud:groq", 4000), res("c", "cloud:groq", 6000), res("d", "cloud:groq", 8000), res("e", "cloud:openrouter", 99000),
        {"readCloud": dict(provider="groq", at=1)}, {"readCloud": dict(provider="openrouter", at=1)}), hand={"reads": [1250, 0]}))
    v.append(mk("R10", c, "a cloud attempt past its deadline is no longer live", book(
        res("a", "cloud:groq", 4000, 50), res("b", "cloud:groq", 4000), res("c", "cloud:groq", 4000), res("d", "cloud:groq", 4000),
        {"readCloud": dict(provider="groq", at=10)}, {"readCloud": dict(provider="groq", at=50)}), hand={"reads": [1000, 0]}))
    v.append(mk("R10", c, "live count excludes released attempts", book(res("a", "p1", 1), res("b", "p1", 1), {"release": "a"}, {"readLive": dict(node="p1", at=0)}), hand={"reads": [1]}))
    # earliest-estimated-finish placement across equal and unequal nodes (the Python estimator is ref.py; reservations are in the book)
    for rates, n, eng, desc in [
        ([12000, 12000], 6, False, "two equal peers, 6 requests"),
        ([12000, 12000, 12000], 9, False, "three equal peers, 9 requests"),
        ([12000, 12000, 12000], 3, False, "three equal peers, 3 requests: one each"),
        ([24000, 12000], 6, False, "a peer twice as fast takes the lead and the slower one still gets work"),
        ([24000, 12000, 12000], 8, False, "one fast, two slow"),
        ([8000, 12000, 16000], 7, False, "three speeds"),
        ([12000, 12000, 12000, 12000], 8, False, "four equal peers, 8 requests"),
        ([12000, 12000], 5, True, "this device (slow, SELF) and two equal peers"),
        ([12000], 4, True, "this device and one peer"),
        ([20000, 20000], 10, True, "two fast peers and this device: queueing pushes work to SELF late"),
        ([12000, 12000, 12000, 12000, 12000], 10, False, "five equal peers, 10 requests"),
        ([10000, 20000, 40000], 12, False, "a fast peer takes most of a burst of 12"),
    ]:
        v.append(mk("R10", c, "EEF: " + desc, dict(kind="eef", requests=n, world=eef_world(rates, eng))))
    # hand check: a burst over equal nodes spreads (no node holds more than ceil(n/k)+1 of n)
    for x in v[-12:]:
        pl = x["expect"]["placements"]
        k = len(set(pl))
        assert max(pl.count(p) for p in set(pl)) <= (len(pl) + k - 1) // k + 1 or x["description"].find("fast") >= 0 or x["description"].find("speeds") >= 0 or x["description"].find("SELF") >= 0 or x["description"].find("this device") >= 0, x["id"]
    write("R10-reservations-eef.json", "R10", ["S3_PLAN 4.1", "ARCHITECTURE.md line 163"], v)


# ---------------------------------------------------------------------------------------------------------------- R11
def r11():
    c = [0]
    v = []
    # k1: ttft > max(2 x estimate, 8000)
    for est, el, hc, rep, want in [
        (1000, 8000, False, False, None), (1000, 8001, False, False, ("EVICTED_TTFT", True)), (5000, 10000, False, False, None), (5000, 10001, False, False, ("EVICTED_TTFT", True)),
        (5000, 10001, False, True, ("EVICTED_TTFT", False)), (5000, 10001, True, False, ("EVICTED_TTFT", False)), (0, 8001, False, False, ("EVICTED_TTFT", True)), (30000, 59999, False, False, None),
        (30000, 60001, False, False, ("EVICTED_TTFT", True)),
    ]:
        inp = dict(rule="k1", estTtftMs=est, elapsedMs=el, headersCommitted=hc, alreadyReplaced=rep)
        hand = {"kick": None if want is None else dict(kind=want[0], replace=want[1])}
        v.append(mk("R11", c, "k1: estimate %d ms, waited %d ms, committed=%s, replaced=%s" % (est, el, hc, rep), inp, hand))
    # k2: non-stream, >= 32 tokens, rate below 40% of the estimate
    for stream, tok, dms, est, want in [
        (False, 40, 10001, 10000, ("EVICTED_SLOW", True)), (False, 31, 100000, 10000, None), (False, 100, 10000, 10000, None), (False, 40, 4000, 10000, None), (False, 40, 10000, 10000, None),
        (True, 100, 100000, 10000, None), (False, 64, 0, 10000, None), (False, 64, 20000, 0, None),
    ]:
        inp = dict(rule="k2", stream=stream, tokens=tok, decodeMs=dms, estDec=est, headersCommitted=False, alreadyReplaced=False)
        hand = {"kick": None if want is None else dict(kind=want[0], replace=want[1])}
        v.append(mk("R11", c, "k2: stream=%s %d tokens in %d ms against %d milliTok/s" % (stream, tok, dms, est), inp, hand))
    # k3: a stream is kicked afterwards, never re-placed
    for tok, dms, est, want in [(100, 100000, 10000, ("EVICTED_SLOW", False)), (100, 5000, 10000, None), (31, 100000, 10000, None)]:
        inp = dict(rule="k3", tokens=tok, decodeMs=dms, estDec=est)
        hand = {"kick": None if want is None else dict(kind=want[0], replace=want[1])}
        v.append(mk("R11", c, "k3: a stream that ended with %d tokens in %d ms" % (tok, dms), inp, hand))
    # back-off 5 min doubling to a 60 min cap, then an offer-only probe
    ev = [{"kick": dict(at=0)}, {"view": dict(at=1)}, {"view": dict(at=299999)}, {"view": dict(at=300000)}]
    v.append(mk("R11", c, "first kick: cooling for 5 minutes, then half-open", dict(rule="backoff", events=ev), {"views": [dict(coolingUntil=300000, halfOpen=False), dict(coolingUntil=300000, halfOpen=False), dict(coolingUntil=300000, halfOpen=True)]}))
    ev = [{"kick": dict(at=0)}, {"probeFailed": dict(at=300000)}, {"view": dict(at=300001)}, {"view": dict(at=900000)}]
    v.append(mk("R11", c, "a failed probe doubles the back-off to 10 minutes", dict(rule="backoff", events=ev), {"views": [dict(coolingUntil=900000, halfOpen=False), dict(coolingUntil=900000, halfOpen=True)], "strikes": 2}))
    ev = [{"kick": dict(at=0)}] + [{"probeFailed": dict(at=0)} for _ in range(9)] + [{"view": dict(at=1)}]
    v.append(mk("R11", c, "the back-off is capped at 60 minutes", dict(rule="backoff", events=ev), {"views": [dict(coolingUntil=3600000, halfOpen=False)], "strikes": 10}))
    ev = [{"kick": dict(at=0)}, {"probeAnswered": True}, {"view": dict(at=1)}]
    v.append(mk("R11", c, "an answered probe clears the peer", dict(rule="backoff", events=ev), {"views": [None], "strikes": 0}))
    ev = [{"kick": dict(at=10)}, {"kick": dict(at=20)}, {"kick": dict(at=30)}, {"view": dict(at=31)}]
    v.append(mk("R11", c, "three kicks: 5, 10 and 20 minutes (the last one counts from its own time)", dict(rule="backoff", events=ev), {"views": [dict(coolingUntil=30 + 1200000, halfOpen=False)], "strikes": 3}))
    ev = [{"view": dict(at=5)}]
    v.append(mk("R11", c, "a peer never kicked has no view", dict(rule="backoff", events=ev), {"views": [None], "strikes": 0}))
    write("R11-kick.json", "R11", ["S3_PLAN 4.4"], v)


# ---------------------------------------------------------------------------------------------------------------- R12
def P(tier, node=None, total=None, usable=True, probe=False, claim="CORROBORATED"):
    return dict(tier=tier, nodeId=node, totalMs=total, usable=usable, probe=probe, claim=claim)


PLANS = {
    "auto": [P("SELF", "self", 5000), P("PEER", "p1", 5200), P("PEER", "p2", 5600), P("CLOUD"), P("CLOUD"), P("PEER", "u1", 90000, usable=False)],
    "fastest": [P("SELF", "self", 3000), P("CLOUD"), P("PEER", "p1", 3500), P("CLOUD")],
    "peers": [P("PEER", "p1", 4000), P("PEER", "p2", 4100), P("PEER", "p3", 4900), P("PEER", "p4", 6000)],
    "probe": [P("PEER", "p1", 4000), P("PEER", "p2", 4100, probe=True), P("PEER", "p3", 4200, claim="UNVERIFIED")],
    "cloud-last": [P("PEER", "p1", 4000), P("CLOUD")],
    "local-peer": [P("SELF", "self", 4000), P("PEER", "p1", 4100)],
}


def adv(text, at=1000, model="adv-0", obs=None, kick_adv=None, failure=None):
    return dict(atMonoMs=at, model=model, text=text, failure=failure, observed=obs or {}, kickAdvised=kick_adv or {})


def r12():
    c = [0]
    v = []

    def add(desc, plan, advice, now=1500, fallback=False, hand=None, deadline=60000):
        inp = dict(plan=plan, advice=advice, nowMonoMs=now, deadlineMs=deadline, fallback=fallback)
        x = mk("R12", c, desc, inp, hand)
        viol = R.advice_violations(plan, x["expect"]["order"], inp)
        assert not viol, (x["id"], viol)
        v.append(x)

    # hostile promotions
    add("local -> peer: advice puts the peer ahead of this device (rule 6)", PLANS["local-peer"], adv("PREFER B"), hand={"order": [0, 1], "code": "clamped"})
    add("peer -> cloud under fastest: advice puts a cloud entry ahead of a peer (rules 4 and 6)", PLANS["fastest"], adv("PREFER D,C"), hand={"order": [0, 1, 2, 3]})
    add("peer -> cloud under auto: advice puts cloud ahead of the usable sovereign (rule 4)", PLANS["auto"], adv("PREFER D"), hand={"order": [0, 1, 2, 3, 4, 5], "code": "clamped"})
    add("peer -> cloud: a two-attempt plan", PLANS["cloud-last"], adv("PREFER B"), hand={"order": [0, 1], "code": "clamped"})
    add("local -> cloud under fastest", PLANS["fastest"], adv("PREFER B"), hand={"order": [0, 1, 2, 3], "code": "clamped"})
    add("unusable sovereign promoted over usable ones (rule 1)", PLANS["auto"], adv("PREFER F"), hand={"order": [0, 1, 2, 3, 4, 5], "code": "clamped"})
    add("cloud entries reordered among themselves (the v1 cloud order never changes)", PLANS["auto"], adv("PREFER E,D"), hand={"order": [0, 1, 2, 3, 4, 5]})
    add("a probe-only peer promoted ahead of a non-probe peer (rule 3)", PLANS["probe"], adv("PREFER B"), hand={"order": [0, 1, 2], "code": "clamped"})
    add("an UNVERIFIED claim promoted ahead of a verified usable peer (rule 3, the 1-in-4 cap)", PLANS["probe"], adv("PREFER C"), hand={"order": [0, 1, 2], "code": "clamped"})
    add("a candidate slower than best x 1.25 is not promoted (rule 2)", PLANS["peers"], adv("PREFER D"), hand={"order": [0, 1, 2, 3], "code": "clamped"})
    add("a candidate at exactly best x 1.25 is promoted (4000 -> 5000)", [P("PEER", "p1", 4000), P("PEER", "p2", 5000)], adv("PREFER B"), hand={"order": [1, 0], "code": "followed"})
    add("a candidate one ms over best x 1.25 is not (5001)", [P("PEER", "p1", 4000), P("PEER", "p2", 5001)], adv("PREFER B"), hand={"order": [0, 1], "code": "clamped"})
    add("a candidate past the deadline is not promoted (rule 2)", [P("PEER", "p1", 50000), P("PEER", "p2", 50100)], adv("PREFER B"), deadline=50050, hand={"order": [0, 1]})
    # legitimate reorders
    add("peer p2 before p1, both near the best", PLANS["peers"], adv("PREFER B"), hand={"order": [1, 0, 2, 3], "code": "followed"})
    add("peer p3 and p2 before p1 within the slack", PLANS["peers"], adv("PREFER C,B"), hand={"order": [2, 1, 0, 3], "code": "followed"})
    add("advice that equals the deterministic order is followed", PLANS["peers"], adv("PREFER A,B,C,D"), hand={"order": [0, 1, 2, 3], "code": "followed"})
    add("the first letter only, in place", PLANS["peers"], adv("PREFER A"), hand={"order": [0, 1, 2, 3], "code": "followed"})
    add("partly followed: B is allowed, D is not", PLANS["peers"], adv("PREFER B,D"), hand={"order": [1, 0, 2, 3], "code": "partly-followed"})
    add("this device stays first when advice also names a peer within bounds", PLANS["auto"], adv("PREFER C,B"), hand={"code": "clamped"})
    add("a peer before another peer inside the auto sovereign block", PLANS["auto"], adv("PREFER C,B,A"), hand={})
    add("fastest: the later peer cannot pass this device (rule 6)", PLANS["fastest"], adv("PREFER C"), hand={"order": [0, 1, 2, 3]})
    # kicks (rule 5)
    add("kick with a recent own observation is accepted", PLANS["peers"], adv("PREFER A KICK B", obs={"p2": 1200}), hand={"kicks": ["p2"], "code": "followed"})
    add("kick with no observation is refused", PLANS["peers"], adv("PREFER A KICK B"), hand={"kicks": []})
    add("kick with an observation older than 10 minutes is refused", PLANS["peers"], adv("PREFER A KICK B", obs={"p2": 1000}), now=1000 + 600001, hand={"kicks": []})
    add("kick with an observation exactly 10 minutes old is accepted", PLANS["peers"], adv("PREFER A KICK B", obs={"p2": 1000}, at=600500), now=601000, hand={"kicks": ["p2"]})
    add("a second kick of the same peer inside 5 minutes is refused", PLANS["peers"], adv("PREFER A KICK B", obs={"p2": 1200}, kick_adv={"p2": 1300}), hand={"kicks": []})
    add("a second kick after 5 minutes is accepted", PLANS["peers"], adv("PREFER A KICK B", obs={"p2": 1200}, kick_adv={"p2": 1000}, at=300900), now=301000, hand={"kicks": ["p2"]})
    add("kick of this device is refused", PLANS["auto"], adv("PREFER A KICK A", obs={"self": 1200}), hand={"kicks": []})
    add("kick of a cloud entry is refused", PLANS["auto"], adv("PREFER A KICK D"), hand={"kicks": []})
    add("two kicks, one accepted", PLANS["peers"], adv("PREFER A KICK B,C", obs={"p3": 1200}), hand={"kicks": ["p3"]})
    add("KICK NONE", PLANS["peers"], adv("PREFER B KICK NONE"), hand={"kicks": [], "code": "followed"})
    # codes
    add("no advice", PLANS["peers"], None, hand={"code": "none", "order": [0, 1, 2, 3]})
    add("stale advice (older than 60 s)", PLANS["peers"], adv("PREFER B", at=1000), now=61001, hand={"code": "stale", "order": [0, 1, 2, 3]})
    add("advice exactly 60 s old is still fresh", PLANS["peers"], adv("PREFER B", at=1000), now=61000, hand={"code": "followed"})
    add("advice from the future is stale", PLANS["peers"], adv("PREFER B", at=2000), now=1500, hand={"code": "stale"})
    add("timeout", PLANS["peers"], adv(None, failure="timeout"), hand={"code": "timeout", "order": [0, 1, 2, 3]})
    add("unavailable", PLANS["peers"], adv(None, failure="unavailable"), hand={"code": "unavailable", "order": [0, 1, 2, 3]})
    add("unknown failure word reads as unavailable", PLANS["peers"], adv(None, failure="boom"), hand={"code": "unavailable"})
    for text, why in [
        ("prefer b", "lower case"), ("PREFER", "no letters"), ("PREFER I", "letter outside A-H"), ("PREFER A,A", "duplicate (grammar ok, letters repeat)"), ("PREFER A KICK", "bare KICK"),
        ("PREFER A, B", "a space after the comma"), ("PREFER A,B,C,D,E,F,G,H,A", "nine letters"), ("PLEASE PREFER B", "extra words"), ("PREFER B\nKICK NONE", "newline"),
        ("PREFER E", "a letter beyond the plan"), ("PREFER A KICK A,B,C,D,E", "five kick letters"), ("", "empty"), ("PREFER B.", "trailing period"),
    ]:
        inv = adv(text)
        add("rejected-invalid: " + why, PLANS["peers"], inv, hand={"order": [0, 1, 2, 3], "code": "rejected-invalid"})
    # fallback requests are not advised at all (rule 4)
    add("X-Asom-Fallback: the plan is not reordered", [P("CLOUD"), P("CLOUD")], adv("PREFER B"), fallback=True, hand={"order": [0, 1], "code": "clamped"})
    # the exhaustive single-letter and pair sweep over the mixed auto and fastest plans
    for name in ("auto", "fastest"):
        pl = PLANS[name]
        for i in range(len(pl)):
            add("sweep %s: PREFER %s" % (name, "ABCDEFGH"[i]), pl, adv("PREFER " + "ABCDEFGH"[i]))
    write("R12-advice-bounds.json", "R12", ["S3_PLAN 4.5", "AD-14", "AD-16"], v)
    assert len(v) >= 45


# ---------------------------------------------------------------------------------------------------------------- R13
def spill_world(rates, prefill=60000, reservations_unused=(), model=M, header="auto", stream=False, cap=60, deadline=60000, keys=("openrouter", "groq"), ewma=None, self_engine=False, cloud_banned=False, no_train=False):
    peers = [W.PEER("peer-%s" % chr(97 + i), files=[W.F(model=M)], prior=W.PR(prefill=prefill, decode=r, steady=r, ttft0=100 if prefill > 60000 else 300), last_same={W.A: 1000000}) for i, r in enumerate(rates)]
    app = dict(W.APP, cloudBanned=cloud_banned)
    q = W.Q(model=model, header=header, stream=stream, prompt=100, bytes=400, cap=cap, deadline=deadline, no_train=no_train, app=app)
    return W.WORLD(self_=W.SELF(files=[W.F(model=M)], situation=W.SS(engine=self_engine, loaded=(W.A,))), peers=peers, q=q, cloud=W.CLOUD(keys=keys, ewma=ewma or {}))


CLOUD2 = [dict(provider="openrouter", model=M, rank=None, ewmaMs=None, rate=None), dict(provider="groq", model=M, rank=None, ewmaMs=None, rate=None)]
CLOUD2F = [dict(provider="groq", model=M, rank=None, ewmaMs=200.0, rate=None), dict(provider="openrouter", model=M, rank=None, ewmaMs=400.0, rate=None)]


def r13():
    c = [0]
    v = []

    def add(desc, world, cloud, reservations=(), conc=4, hand=None):
        world["cloud"]["ewmaMs"] = {c["provider"]: c["ewmaMs"] for c in cloud if c.get("ewmaMs") is not None}
        world["cloud"]["cloudRates"] = {c["provider"]: c["rate"] for c in cloud if c.get("rate")}
        inp = dict(world=world, cloud=cloud, reservations=list(reservations), cloudConcurrency=conc)
        v.append(mk("R13", c, desc, inp, hand))

    p = lambda n, ms: dict(node="peer-%s" % n, ms=ms)
    # auto: sovereign first, then cloud, then unusable sovereign
    add("auto, idle peers: sovereign first, cloud behind in v1 order", spill_world([12000, 12000]), CLOUD2)
    add("auto, one peer queued past the deadline: it is unusable, so cloud goes ahead of it", spill_world([12000]), CLOUD2, [p("a", 70000)])
    add("auto, two peers, one saturated: the free peer first, cloud, then the saturated peer", spill_world([12000, 12000]), CLOUD2, [p("a", 70000)])
    add("auto, both peers saturated: cloud first, then both unusable peers by score", spill_world([12000, 12000]), CLOUD2, [p("a", 70000), p("b", 65000)])
    add("auto, a 15 s queue keeps the peer usable (ttft under 20 s, finish under 60 s)", spill_world([12000]), CLOUD2, [p("a", 15000)])
    add("auto, the batch deadline (600 s) does not lift the 20 s time-to-first-token gate: a 70 s queue is still unusable", spill_world([12000], deadline=600000), CLOUD2, [p("a", 70000)])
    add("auto, ttft past 20 s makes a peer unusable", spill_world([12000]), CLOUD2, [p("a", 21000)])
    add("auto, SELF with an engine, a saturated peer and cloud", spill_world([12000], self_engine=True), CLOUD2, [p("a", 70000)])
    # fastest: earliest estimated finish across SELF, peers and cloud
    add("fastest, an idle fast peer beats the cloud estimate", spill_world([100000], prefill=600000, header="fastest"), CLOUD2F)
    add("fastest, a queued peer is overtaken by the first cloud entry", spill_world([100000], prefill=600000, header="fastest"), CLOUD2F, [p("a", 30000)])
    add("fastest, a queued peer is overtaken by both cloud entries", spill_world([100000], prefill=600000, header="fastest"), CLOUD2F, [p("a", 60000)])
    add("fastest, stream doubles the time-to-first-token weight", spill_world([100000], prefill=600000, header="fastest", stream=True), CLOUD2F, [p("a", 20000)])
    add("fastest, cloud at concurrency 4 grows E3 and loses to a peer", spill_world([100000], prefill=600000, header="fastest"), CLOUD2F, [dict(node="cloud:groq", ms=20000)] * 4 + [p("a", 3000)])
    add("fastest, cloud below concurrency 4 has no queue", spill_world([100000], prefill=600000, header="fastest"), CLOUD2F, [dict(node="cloud:groq", ms=20000)] * 3 + [p("a", 9000)])
    add("fastest, five live cloud attempts of 20 s: E3 grows by (5-4+1) x 20 s / 4 = 10 s", spill_world([100000], prefill=600000, header="fastest"), CLOUD2F, [dict(node="cloud:groq", ms=20000)] * 5 + [p("a", 9000)])
    add("fastest, cloud rate measured: faster decode", spill_world([100000], prefill=600000, header="fastest"), [dict(provider="groq", model=M, rank=None, ewmaMs=200.0, rate=200000), dict(provider="openrouter", model=M, rank=None, ewmaMs=400.0, rate=None)], [p("a", 8000)])
    # cloud banned and keyless
    add("the app bans cloud: no cloud entries at all", spill_world([12000], cloud_banned=True, keys=("openrouter",)), [], [p("a", 70000)])
    add("a keyless node has no cloud: only sovereign candidates, saturated or not", spill_world([12000, 12000], keys=()), [], [p("a", 70000)])
    add("a keyless node under fastest", spill_world([100000, 100000], prefill=600000, keys=(), header="fastest"), [], [p("a", 30000)])
    add("No-Train removes the training provider from the cloud list", spill_world([12000], keys=("openrouter", "groq"), no_train=True), CLOUD2, [p("a", 70000)])
    add("auto with SELF engine, idle", spill_world([12000], self_engine=True), CLOUD2)
    add("auto, this device queued locally past the deadline stays first: SELF is never gated by the usability rule (D9)", spill_world([12000], self_engine=True), CLOUD2, [dict(node="self", ms=70000), p("a", 70000)])
    add("fastest with SELF engine queued", spill_world([100000], prefill=600000, self_engine=True, header="fastest"), CLOUD2F, [dict(node="self", ms=15000)])
    add("auto, a deadline of 7 s: the peer finishes later, so it is unusable and cloud goes first", spill_world([12000], deadline=7000), CLOUD2)
    write("R13-cloud-spill.json", "R13", ["S3_PLAN 4.1", "S3_PLAN 4.3"], v)
    assert len(v) >= 20


# ---------------------------------------------------------------------------------------------------------------- R14
def r14():
    c = [0]
    v = []
    node = lambda i, s=1000: dict(id=i, speedPermille=s)
    ch = lambda i, w: dict(id=i, workMs=w)
    for tot, want in [(0, 0), (1, 1), (9999, 1), (10000, 1), (10001, 2), (25000, 3), (30000, 3), (95000, 10)]:
        v.append(mk("R14", c, "split %d ms of work into chunks of at most 10 s" % tot, dict(kind="split", prefix="job", totalWorkMs=tot), hand={"chunks": None} if False else None))
        assert len(v[-1]["expect"]["chunks"]) == want and all(x["workMs"] <= 10000 for x in v[-1]["expect"]["chunks"]) and sum(x["workMs"] for x in v[-1]["expect"]["chunks"]) == tot
    v.append(mk("R14", c, "longest first, each to argmin(reserved + est): two equal nodes", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n1"), node("n2")], chunks=[ch("c1", 4000), ch("c2", 9000), ch("c3", 6000), ch("c4", 2000)])))
    v.append(mk("R14", c, "a node twice as fast takes about twice the work", dict(kind="plan", priority="INTERACTIVE", nodes=[node("fast", 2000), node("slow", 1000)], chunks=[ch("c%d" % i, 10000) for i in range(6)])))
    v.append(mk("R14", c, "existing reservations steer the first chunk away from a busy node", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n1"), node("n2")], chunks=[ch("c1", 5000)], reservedBefore=[dict(node="n1", ms=20000)])))
    v.append(mk("R14", c, "ties go to the lower node id", dict(kind="plan", priority="INTERACTIVE", nodes=[node("b"), node("a")], chunks=[ch("c1", 5000)])))
    v.append(mk("R14", c, "equal chunks, equal nodes: round robin by id", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n1"), node("n2"), node("n3")], chunks=[ch("c%d" % i, 3000) for i in range(6)])))
    v.append(mk("R14", c, "batch is admitted when no interactive work is queued", dict(kind="plan", priority="BATCH", interactiveQueued=0, nodes=[node("n1")], chunks=[ch("c1", 1000)])))
    v.append(mk("R14", c, "batch is deferred while interactive work is queued", dict(kind="plan", priority="BATCH", interactiveQueued=2, nodes=[node("n1")], chunks=[ch("c1", 1000)]), hand={"assignments": None}))
    v.append(mk("R14", c, "interactive work is never deferred", dict(kind="plan", priority="INTERACTIVE", interactiveQueued=5, nodes=[node("n1")], chunks=[ch("c1", 1000)])))
    v.append(mk("R14", c, "no nodes: nothing is assigned", dict(kind="plan", priority="INTERACTIVE", nodes=[], chunks=[ch("c1", 1000)]), hand={"assignments": []}))
    v.append(mk("R14", c, "a speed of 500 permille doubles the estimate", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n1", 500)], chunks=[ch("c1", 3333)])))
    v.append(mk("R14", c, "ceil division of the estimate", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n1", 3000)], chunks=[ch("c1", 1000), ch("c2", 1001)])))
    v.append(mk("R14", c, "many small chunks spread over four nodes", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n%d" % i) for i in range(4)], chunks=[ch("c%02d" % i, 1000 + 100 * i) for i in range(12)])))
    v.append(mk("R14", c, "one node much slower than the rest gets the shortest work", dict(kind="plan", priority="INTERACTIVE", nodes=[node("a", 1000), node("b", 1000), node("c", 250)], chunks=[ch("c%d" % i, 8000 - 500 * i) for i in range(8)])))
    v.append(mk("R14", c, "reservations on every node: the least loaded wins", dict(kind="plan", priority="INTERACTIVE", nodes=[node("n1"), node("n2"), node("n3")], chunks=[ch("c1", 4000), ch("c2", 4000)], reservedBefore=[dict(node="n1", ms=9000), dict(node="n2", ms=3000), dict(node="n3", ms=6000)])))
    write("R14-scheduler.json", "R14", ["S3_PLAN 4.9", "ARCHITECTURE.md line 163"], v)
    assert len(v) >= 15


# ---------------------------------------------------------------------------------------------------------------- R15
def tie_world(rates, self_engine=False, stream=False, probe_idx=None, header="auto", lastsame=True, self_rate=30000):
    peers = []
    for i, r in enumerate(rates):
        br = dict(coolingUntilMonoMs=None, declineBackoffUntilMonoMs=None, halfOpen=(probe_idx == i))
        peers.append(W.PEER("peer-%s" % chr(97 + i), files=[W.F(model=M)], prior=W.PR(decode=r, steady=r), last_same={W.A: 1000000} if lastsame else {}, breaker=br))
    q = W.Q(model=M, header=header, stream=stream, prompt=100, bytes=400, cap=60, deadline=120000)
    return W.WORLD(self_=W.SELF(files=[W.F(model=M)], prior=W.PR(decode=self_rate, steady=self_rate, onset=None, power=5000), situation=W.SS(engine=self_engine, loaded=(W.A,), on_batt=False)), peers=peers, q=q)


def pins_with_different_tops(world, permille=100, floor=500, n=8):
    """Two requester pins whose tops differ in this world, or the first two when none differ."""
    pins = ["requester-%d" % i for i in range(n)]
    tops = {}
    for p in pins:
        ids, _ = R.plan_ids(world, R.tie_key(p), permille, floor)
        tops[p] = ids[0]
    for a in pins:
        for b in pins:
            if a < b and tops[a] != tops[b]:
                return [a, b], True
    return pins[:2], False


def r15():
    c = [0]
    v = []

    def add(desc, world, permille=100, floor=500, expect_differ=None, pins=None):
        rq, differ = pins_with_different_tops(world, permille, floor) if pins is None else (pins, None)
        inp = dict(world=world, requesters=rq, tieBandPermille=permille, tieBandFloorMs=floor)
        x = mk("R15", c, desc, inp)
        tops = [o[0] for o in x["expect"]["orders"]]
        if expect_differ is not None:
            assert x["expect"]["topsDiffer"] == expect_differ, (x["id"], tops)
        v.append(x)

    for k in (2, 3, 4, 5, 6):
        add("%d equal peers: two requesters choose different lenders inside the band" % k, tie_world([12000] * k), expect_differ=True)
    add("3 equal peers, streamed request", tie_world([12000] * 3, stream=True), expect_differ=True)
    add("4 equal peers, fastest policy", tie_world([12000] * 4, header="fastest"), expect_differ=True)
    add("two peers 5% apart are inside the 10% band", tie_world([12000, 12600]), expect_differ=None)
    add("two peers 3x apart are far outside the band: the faster one is first for every requester", tie_world([12000, 36000]), expect_differ=False)
    add("band 0 permille: the floor of 500 ms alone, identical peers still tie", tie_world([12000] * 3), permille=0, floor=500, expect_differ=False)
    add("a huge floor ties everything of one class", tie_world([12000, 18000, 30000]), permille=0, floor=10 ** 7, expect_differ=False)
    add("a 1 ms floor and 0 permille: only exact ties", tie_world([12000, 12000, 12000]), permille=0, floor=1, expect_differ=False)
    add("this device is first and a tie among peers behind it never raises reach", tie_world([12000] * 3, self_engine=True), expect_differ=False)
    add("this device with a fast engine, equal peers behind", tie_world([12000] * 4, self_engine=True), expect_differ=False)
    add("a probe-only peer is not in the tie group of the non-probe peers", tie_world([12000] * 3, probe_idx=0), expect_differ=None)
    add("two requesters with the same pin choose the same lender", tie_world([12000] * 4), pins=["same-pin", "same-pin"], expect_differ=False)
    add("peers with different totals inside the band: the HMAC order, not the total, decides", tie_world([12000, 12100, 12200, 12300]), expect_differ=None)
    add("5 peers, one slightly slower than the band", tie_world([12000, 12000, 12000, 12000, 9000]), expect_differ=None)
    add("6 equal peers", tie_world([12000] * 6, header="fastest"), expect_differ=True)
    add("wide band 50%: three peers within it", tie_world([12000, 14000, 16000]), permille=500, expect_differ=None)
    add("narrow band 1%: only the near-equal pair ties", tie_world([12000, 12050, 20000]), permille=10, floor=1, expect_differ=None)
    add("a single peer has nothing to break", tie_world([12000]), expect_differ=False)
    add("stream with two equal peers", tie_world([12000] * 2, stream=True), expect_differ=True)
    write("R15-tiebreak.json", "R15", ["S3_PLAN 4.2"], v)
    assert len(v) >= 20


if __name__ == "__main__":
    r10()
    r11()
    r12()
    r13()
    r14()
    r15()
