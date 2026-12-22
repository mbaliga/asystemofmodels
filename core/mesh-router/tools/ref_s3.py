#!/usr/bin/env python3
"""An independent Python reading of S3_PLAN 4.1-4.5 and 4.9 for the vectors R10 to R15 (`core/mesh-router/src/test/resources/conformance/router`).

It never calls the Kotlin code. It reuses ref.py (the lab's independent reading of LAB_SPEC 6.3-6.7) for the estimator, the filters and the score, and adds:
  4.1 the reservation book (live reservations at full value, residue decay of a lost outcome, the cloud concurrency term),
  4.2 the per-requester tie-break (HMAC-SHA256 over the requester's tie key),
  4.4 the kick rules k1-k3 and the back-off,
  4.5 AdviceBounds, rules (1) to (6),
  4.9 the MeshScheduler list scheduling.

    python3 -I core/mesh-router/tools/ref_s3.py check [vector-dir]     recompute every vector's expectation from its input and compare (exit 1 on any difference)

Python 3 standard library only. Nothing here reads a clock or a random source.
"""
import hashlib
import hmac
import importlib.util
import json
import math
import os
import re
import sys

sys.dont_write_bytecode = True  # the tools load ref.py and worlds.py by path; leave no __pycache__ in the tree

HERE = os.path.dirname(os.path.abspath(__file__))


def _load(name, fn):
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, fn))
    m = importlib.util.module_from_spec(spec)
    sys.modules[name] = m
    spec.loader.exec_module(m)
    return m


ref = _load("ref", "ref.py")
DEFAULT_VECTORS = os.path.join(HERE, "..", "src", "test", "resources", "conformance", "router")
MAXV = (1 << 53) - 1


def cdiv(a, b):
    return min(MAXV, -(-a // b))


# ------------------------------------------------------------------ 4.1 reservations
class Book:
    def __init__(self, cool_down=30000, cloud_conc=4):
        self.live = {}
        self.res = []
        self.cd = cool_down
        self.conc = cloud_conc

    def decay(self, r0, t_lost, now):
        dt = max(0, now - t_lost)
        return (r0 * max(0, self.cd - dt)) // self.cd

    def reserve(self, attempt, node, ms, deadline=None):
        self.live[attempt] = (node, max(0, ms), deadline)

    def release(self, attempt):
        self.live.pop(attempt, None)

    def lost(self, attempt, at):
        v = self.live.pop(attempt, None)
        if v:
            self.res.append((v[0], v[1], at))

    def reserved(self, node, now):
        s = 0
        for n, ms, dl in self.live.values():
            if n != node:
                continue
            s += self.decay(ms, dl, now) if (dl is not None and dl <= now) else ms
        for n, r0, t in self.res:
            if n == node:
                s += self.decay(r0, t, now)
        return min(MAXV, s)

    def cloud_queue(self, provider, now):
        node = "cloud:" + provider
        ms = [m for n, m, dl in self.live.values() if n == node and (dl is None or dl > now)]
        if len(ms) < self.conc:
            return 0
        mean = sum(ms) // len(ms)
        return cdiv((len(ms) - self.conc + 1) * mean, self.conc)


def run_book(inp):
    b = Book(inp.get("coolDownMs", 30000), inp.get("cloudConcurrency", 4))
    out = []
    for s in inp["steps"]:
        if "reserve" in s:
            r = s["reserve"]
            b.reserve(r["attempt"], r["node"], r["ms"], r.get("deadlineAt"))
        elif "release" in s:
            b.release(s["release"])
        elif "lost" in s:
            b.lost(s["lost"]["attempt"], s["lost"]["at"])
        elif "read" in s:
            r = s["read"]
            out.append(b.reserved(r["node"], r["at"]))
        elif "readLive" in s:
            r = s["readLive"]
            out.append(sum(1 for n, m, dl in b.live.values() if n == r["node"] and (dl is None or dl > r["at"])))
        elif "readCloud" in s:
            r = s["readCloud"]
            out.append(b.cloud_queue(r["provider"], r["at"]))
    return dict(reads=out)


# ------------------------------------------------------------------ 4.2 tie-break
def tie_key(pin):
    return hashlib.sha256(("asom-tie/1" + pin).encode()).hexdigest()


def tie_rank(key_hex, cand):
    return hmac.new(bytes.fromhex(key_hex), cand.encode(), hashlib.sha256).hexdigest()


def tie_band(best, permille, floor):
    return max(floor, (best * permille) // 1000)


def tie_order(items, primary, key_hex, permille, floor):
    """items: sovereign dicts in merge order with tier, usable, probe, total, nodeId, sha. The leading run of one tier, usability and probe state whose primary key equals the top's
    and whose estimated finish is within the band of the top's is ordered by the HMAC rank; nothing else moves."""
    if len(items) < 2:
        return items
    top = items[0]
    limit = top["total"] + tie_band(top["total"], permille, floor)
    end = 1
    while end < len(items):
        c = items[end]
        if not (c["tier"] == top["tier"] and c["usable"] == top["usable"] and c["probe"] == top["probe"] and primary(c) == primary(top) and c["total"] <= limit):
            break
        end += 1
    if end < 2:
        return items
    grp = sorted(items[:end], key=lambda x: (tie_rank(key_hex, x["nodeId"] + "/" + x["sha"]), x["nodeId"] + "/" + x["sha"]))
    return grp + items[end:]


def merge_tie(policy, sov, cloud, never_cloud, caps, key_hex=None, permille=0, floor=500):
    """ref.merge with the tie-break hook at the places the Kotlin Merge.order applies it (before the cloud interleave and before the cap)."""
    def total(x):
        return sum(x["terms"])

    def tie(x):
        return (total(x), 0 if x["tier"] == "SELF" else 1, x["nodeId"], x["modelId"], x["sha"])

    def by(primary):
        return lambda x: (primary(x), x["probe"], tie(x))

    UN = 2 ** 31 - 1
    use_tie = key_hex is not None and permille > 0

    def tb(sorted_list, primary):
        return tie_order(sorted_list, primary, key_hex, permille, floor) if use_tie else sorted_list

    zero = lambda x: 0
    cost = lambda x: x["terms"][1] + x["terms"][2]
    rnk = lambda x: x["rank"] if x["rank"] is not None else UN
    if policy == "local-only":
        items = [("S", x) for x in tb(sorted(sov, key=by(zero)), zero)]
    elif policy == "auto":
        u = [("S", x) for x in tb(sorted([x for x in sov if x["usable"]], key=by(zero)), zero)]
        n = [("S", x) for x in sorted([x for x in sov if not x["usable"]], key=by(zero))]
        c = [("C", x) for x in cloud]
        items = u + n + c if never_cloud else u + c + n
    elif policy == "cheapest":
        items = [("S", x) for x in tb(sorted(sov, key=by(cost)), cost)] + [("C", x) for x in cloud]
    else:
        if policy == "fastest":
            sv = tb(sorted(sov, key=by(lambda x: x["terms"][0])), zero)

            def beats(s, c):
                return c["s1"] is None or s["terms"][0] < c["s1"]
        else:
            sv = tb(sorted(sov, key=by(rnk)), rnk)

            def beats(s, c):
                return rnk(s) <= (c["rank"] if c["rank"] is not None else UN)
        items, ci = [], 0
        cl = list(cloud)
        for s in sv:
            while ci < len(cl) and not beats(s, cl[ci]):
                items.append(("C", cl[ci]))
                ci += 1
            items.append(("S", s))
        items += [("C", c) for c in cl[ci:]]
    return items


def world_items(w):
    """The merge-ready sovereign dicts of a JSON world, from ref.sovereign (the lab's independent estimator)."""
    ex, surv = ref.sovereign(w)
    sov = []
    for x in surv:
        sc = x["score"]
        sov.append(dict(id=x["id"], tier=x["node"]["tier"], nodeId=x["node"]["nodeId"], modelId=x["file"]["modelId"], sha=x["file"]["fileSha256"],
                        terms=[sc["S1"], sc["S2"], sc["S3"], sc["S4"], sc["S5"], sc["S6"]], usable=x["usable"], probe=x["probe"], claim=x["claim"],
                        rank=x["file"]["catalogueRank"], key=x["key"], total=x["est"]["totalMs"], queue=x["est"]["queueMs"]))
    return ex, sov


def plan_ids(w, key_hex=None, permille=0, floor=500, cloud=()):
    policy = ref.policy_of(w["query"])
    ex, sov = world_items(w)
    items = merge_tie(policy, sov, list(cloud), w["query"]["app"]["neverCloudWhenDevicesCanAnswer"], {}, key_hex, permille, floor)
    out, peers = [], 0
    for k, x in items:  # the plan keeps at most 6 attempts and at most 3 peer attempts; a peer beyond the third is dropped, never moved
        if len(out) >= 6:
            break
        if k == "S" and x["tier"] == "PEER":
            if peers >= 3:
                continue
            peers += 1
        out.append(x["id"])
    # a placement reserves the attempt's OWN work: the estimated total without the wait E3 it already includes, so that k queued attempts add k times the work, not k(k+1)/2
    return out, {x["id"]: max(1, x["total"] - x["queue"]) for x in sov}


# ------------------------------------------------------------------ R10 eef
def run_eef(inp):
    w = inp["world"]
    book = Book(inp.get("coolDownMs", 30000))
    chosen = []
    for k in range(inp["requests"]):
        w2 = json.loads(json.dumps(w))
        now = w2["nowMonoMs"]
        for n in w2["peers"]:
            n["ownReservationsMs"] = book.reserved(n["nodeId"], now)
        s = w2["self"]
        s["self"]["localQueueMs"] = book.reserved("self", now)
        ids, totals = plan_ids(w2)
        top = ids[0]
        chosen.append(top)
        node = "self" if top.startswith("SELF:") else top.split(":", 1)[1].split("/")[0]
        book.reserve("r%d" % k, node, totals[top])
    return dict(placements=chosen)


# ------------------------------------------------------------------ R13 cloud spill
def cloud_s1(c, out_tokens, stream, queue, rate_default=50000):
    if c.get("ewmaMs") is None:
        return None
    ttft = math.ceil(float(c["ewmaMs"]))
    rate = c.get("rate") or rate_default
    total = ttft + cdiv((out_tokens - 1) * 1000000, rate) + queue
    return total + (ttft if stream else 0)


def run_spill(inp):
    w = inp["world"]
    q = w["query"]
    book = Book(30000, inp.get("cloudConcurrency", 4))
    now = w["nowMonoMs"]
    for i, r in enumerate(inp.get("reservations", [])):
        book.reserve("x%d" % i, r["node"], r["ms"])
    w2 = json.loads(json.dumps(w))
    for n in w2["peers"]:
        n["ownReservationsMs"] = book.reserved(n["nodeId"], now)
    w2["self"]["self"]["localQueueMs"] = book.reserved("self", now)
    out_tokens = ref.out_tokens(w2)
    cloud = []
    for c in inp.get("cloud", []):
        queue = book.cloud_queue(c["provider"], now)
        cloud.append(dict(id="cloud:%s/%s" % (c["provider"], c["model"]), provider=c["provider"], model=c["model"], rank=c.get("rank"),
                          s1=cloud_s1(c, out_tokens, q["stream"], queue) if ref.policy_of(q) == "fastest" else None))
    ids, _ = plan_ids(w2, cloud=cloud)
    return dict(order=ids, cloudQueue={c["provider"]: book.cloud_queue(c["provider"], now) for c in inp.get("cloud", [])})


# ------------------------------------------------------------------ R15 tie-break
def run_tie(inp):
    w = inp["world"]
    out = []
    for pin in inp["requesters"]:
        ids, _ = plan_ids(w, tie_key(pin), inp.get("tieBandPermille", 100), inp.get("tieBandFloorMs", 500))
        out.append(ids)
    return dict(orders=out, keys=[tie_key(p) for p in inp["requesters"]], topsDiffer=out[0][0] != out[1][0] if len(out) > 1 else False)


# ------------------------------------------------------------------ 4.4 kick
def kick_backoff(strikes, base=300000, cap=3600000):
    if strikes <= 0:
        return 0
    d = base
    for _ in range(strikes - 1):
        d = min(cap, d * 2)
    return min(d, cap)


def below_ratio(tokens, decode_ms, est_dec, slow_permille=400):
    if decode_ms <= 0 or est_dec <= 0:
        return False
    measured = (tokens * 1000000) // decode_ms
    return measured * 1000 < est_dec * slow_permille


def run_kick(inp):
    r = inp["rule"]
    if r == "k1":
        limit = max(2 * inp["estTtftMs"], 8000)
        if inp["elapsedMs"] <= limit:
            return dict(kick=None)
        return dict(kick=dict(kind="EVICTED_TTFT", replace=(not inp["headersCommitted"]) and (not inp["alreadyReplaced"])))
    if r == "k2":
        if inp["stream"] or inp["tokens"] < 32 or not below_ratio(inp["tokens"], inp["decodeMs"], inp["estDec"]):
            return dict(kick=None)
        return dict(kick=dict(kind="EVICTED_SLOW", replace=(not inp["headersCommitted"]) and (not inp["alreadyReplaced"])))
    if r == "k3":
        if inp["tokens"] >= 32 and below_ratio(inp["tokens"], inp["decodeMs"], inp["estDec"]):
            return dict(kick=dict(kind="EVICTED_SLOW", replace=False))
        return dict(kick=None)
    if r == "backoff":
        strikes, until, views = 0, 0, []
        for e in inp["events"]:
            if "kick" in e:
                strikes += 1
                until = e["kick"]["at"] + kick_backoff(strikes)
            elif "probeAnswered" in e:
                strikes, until = 0, 0
            elif "probeFailed" in e:
                strikes += 1
                until = e["probeFailed"]["at"] + kick_backoff(strikes)
            elif "view" in e:
                now = e["view"]["at"]
                if strikes == 0:
                    views.append(None)
                else:
                    views.append(dict(coolingUntil=until, halfOpen=not (now < until)))
        return dict(views=views, strikes=strikes)
    raise ValueError(r)


# ------------------------------------------------------------------ 4.5 advice
REPLY = re.compile(r"^PREFER [A-H](,[A-H]){0,7}( KICK ([A-H](,[A-H]){0,3}|NONE))?$")
TIER_REACH = {"SELF": 0, "PEER": 1, "CLOUD": 2}


def letter(i):
    return chr(ord("A") + i)


def run_advice(inp):
    plan = inp["plan"]
    adv = inp.get("advice")
    now = inp["nowMonoMs"]
    deadline = inp["deadlineMs"]
    model = adv["model"] if adv else ""
    slack = inp.get("slackPermille", 1250)

    def det(want, applied, why):
        return "m=%s;want=%s;applied=%s;why=%s" % (model, want, applied, ",".join(why) if why else "none")

    ident = list(range(len(plan)))
    if adv is None:
        return dict(code="none", order=ident, kicks=[], detail=det("", "", []))
    if adv.get("text") is None:
        code = "timeout" if adv.get("failure") == "timeout" else "unavailable"
        return dict(code=code, order=ident, kicks=[], detail=det("", "", [code]))
    if now - adv["atMonoMs"] > 60000 or adv["atMonoMs"] > now:
        return dict(code="stale", order=ident, kicks=[], detail=det("", "", ["ttl"]))
    text = adv["text"]
    if not REPLY.match(text):
        return dict(code="rejected-invalid", order=ident, kicks=[], detail=det("", "", ["grammar"]))
    head, sep, tail = text.partition(" KICK ")
    prefer = [ord(c) - 65 for c in head[len("PREFER "):].split(",")]
    kick = [] if (sep == "" or tail == "NONE") else [ord(c) - 65 for c in tail.split(",")]
    if any(i >= len(plan) for i in prefer + kick) or len(set(prefer)) != len(prefer) or len(set(kick)) != len(kick):
        return dict(code="rejected-invalid", order=ident, kicks=[], detail=det("", "", ["letters"]))
    want = "".join(letter(i) for i in prefer) + ("|kick:" + "".join(letter(i) for i in kick) if kick else "")
    if inp.get("fallback"):
        return dict(code="clamped", order=ident, kicks=[], detail=det(want, "".join(letter(i) for i in ident), ["r4-fallback"]))
    sov_tot = [p["totalMs"] for p in plan if p["tier"] != "CLOUD" and p.get("totalMs") is not None]
    best = min(sov_tot) if sov_tot else None

    def block(p):
        return 2 if p["tier"] == "CLOUD" else (0 if p["usable"] else 1)

    def denial(x, jumped):
        if x["tier"] == "CLOUD":
            return "r4-cloud"
        for y in jumped:
            if block(x) != block(y):
                return "r4-cloud" if y["tier"] == "CLOUD" else "r1-block"
            if TIER_REACH[x["tier"]] > TIER_REACH[y["tier"]]:
                return "r6-reach"
            if x["probe"] and not y["probe"]:
                return "r3-probe"
            if x["claim"] == "UNVERIFIED" and y["claim"] != "UNVERIFIED" and y["usable"]:
                return "r3-cap"
        if x.get("totalMs") is None:
            return "r2-no-estimate"
        if x["totalMs"] > deadline:
            return "r2-deadline"
        if best is not None and x["totalMs"] * 1000 > best * slack:
            return "r2-slack"
        return None

    proposed = prefer + [i for i in ident if i not in prefer]
    remaining = list(ident)
    result = []
    why = []
    for x in prefer:
        pos = remaining.index(x)
        jumped = [plan[i] for i in remaining[:pos]]
        d = None if not jumped else denial(plan[x], jumped)
        if d:
            if d not in why:
                why.append(d)
        else:
            remaining.pop(pos)
            result.append(x)
    result += remaining
    kicks, denied = [], False

    def add_why(w):
        if w not in why:
            why.append(w)

    for k in kick:
        a = plan[k]
        node = a.get("nodeId")
        obs = adv.get("observed", {}).get(node) if node else None
        last = adv.get("kickAdvised", {}).get(node) if node else None
        if a["tier"] != "PEER" or node is None:
            add_why("r5-kick-not-peer")
            denied = True
        elif obs is None or now - obs > 600000 or obs > now:
            add_why("r5-kick-no-observation")
            denied = True
        elif last is not None and now - last < 300000:
            add_why("r5-kick-rate")
            denied = True
        else:
            kicks.append(node)
    changed = result != ident
    if (not changed and proposed == ident and not denied) or (result == proposed and not denied):
        code = "followed"
    elif changed or kicks:
        code = "partly-followed"
    else:
        code = "clamped"
    applied = "".join(letter(i) for i in result) + ("|kick:" + "".join(letter(k) for k in kick if plan[k].get("nodeId") in kicks) if kick else "")
    return dict(code=code, order=result, kicks=sorted(kicks), detail=det(want, applied, why))


def advice_violations(plan, order, inp):
    """An independent check of the pairwise bounds on a final order (rules 1, 2, 3, 4, 6). Empty means within bounds."""
    deadline, slack = inp["deadlineMs"], inp.get("slackPermille", 1250)
    sov_tot = [p["totalMs"] for p in plan if p["tier"] != "CLOUD" and p.get("totalMs") is not None]
    best = min(sov_tot) if sov_tot else None
    out = set()
    pos = {i: k for k, i in enumerate(order)}
    for i in range(len(plan)):
        for j in range(len(plan)):
            if i == j or pos[i] >= pos[j] or i < j:
                continue
            x, y = plan[i], plan[j]  # x moved ahead of y although y was ahead of it
            if x["tier"] == "CLOUD" or inp.get("fallback"):
                out.add("r4")
            bx = 2 if x["tier"] == "CLOUD" else (0 if x["usable"] else 1)
            by_ = 2 if y["tier"] == "CLOUD" else (0 if y["usable"] else 1)
            if bx != by_:
                out.add("r1")
            if TIER_REACH[x["tier"]] > TIER_REACH[y["tier"]]:
                out.add("r6")
            if (x["probe"] and not y["probe"]) or (x["claim"] == "UNVERIFIED" and y["claim"] != "UNVERIFIED" and y["usable"]):
                out.add("r3")
            t = x.get("totalMs")
            if t is None or t > deadline or (best is not None and t * 1000 > best * slack):
                out.add("r2")
    return sorted(out)


# ------------------------------------------------------------------ 4.9 scheduler
def run_sched(inp):
    kind = inp["kind"]
    if kind == "split":
        left, n, out = inp["totalWorkMs"], 0, []
        while left > 0:
            w = min(left, inp.get("maxChunkMs", 10000))
            out.append(dict(id="%s-%d" % (inp["prefix"], n), workMs=w))
            left -= w
            n += 1
        return dict(chunks=out)
    book = Book()
    for i, r in enumerate(inp.get("reservedBefore", [])):
        book.reserve("pre%d" % i, r["node"], r["ms"])
    if not inp["nodes"]:
        return dict(assignments=[])
    if inp["priority"] == "BATCH" and inp.get("interactiveQueued", 0) > 0:
        return dict(assignments=None)
    nodes = sorted(inp["nodes"], key=lambda n: n["id"])
    out = []
    for c in sorted(inp["chunks"], key=lambda c: (-c["workMs"], c["id"])):
        best, best_f, best_before = None, None, 0
        for n in nodes:
            before = book.reserved(n["id"], 0)
            f = before + cdiv(c["workMs"] * 1000, max(1, n["speedPermille"]))
            if best_f is None or f < best_f:
                best, best_f, best_before = n, f, before
        est = cdiv(c["workMs"] * 1000, max(1, best["speedPermille"]))
        book.reserve(c["id"], best["id"], est)
        out.append(dict(chunk=c["id"], node=best["id"], estMs=est, startAfterMs=best_before))
    return dict(assignments=out)


FAMILIES = {
    "R10": lambda i: run_book(i) if i["kind"] == "book" else run_eef(i),
    "R11": run_kick,
    "R12": run_advice,
    "R13": run_spill,
    "R14": run_sched,
    "R15": run_tie,
}


def expect_of(family, inp):
    return FAMILIES[family](inp)


def check(vdir):
    bad = 0
    total = 0
    for fam in sorted(FAMILIES):
        files = [f for f in os.listdir(vdir) if f.startswith(fam + "-") and f.endswith(".json")]
        if not files:
            print("%s: MISSING" % fam)
            bad += 1
            continue
        d = json.load(open(os.path.join(vdir, files[0]), encoding="utf-8"))
        n = 0
        for v in d["vectors"]:
            got = expect_of(fam, v["input"])
            want = v["expect"]
            if got != want:
                bad += 1
                print("DIFF %s: %s\n  python: %s\n  file:   %s" % (fam, v["id"], json.dumps(got, sort_keys=True), json.dumps(want, sort_keys=True)))
            if fam == "R12":
                viol = advice_violations(v["input"]["plan"], got["order"], v["input"])
                if viol:
                    bad += 1
                    print("VIOLATION %s: advised order breaks %s" % (v["id"], viol))
            n += 1
        total += n
        print("%s: %d vectors recomputed by ref_s3.py" % (fam, n))
    print("ref_s3 check: %d vectors, %d differences" % (total, bad))
    return 1 if bad else 0


if __name__ == "__main__":
    if len(sys.argv) >= 2 and sys.argv[1] == "check":
        sys.exit(check(sys.argv[2] if len(sys.argv) > 2 else DEFAULT_VECTORS))
    print(__doc__)
    sys.exit(2)
