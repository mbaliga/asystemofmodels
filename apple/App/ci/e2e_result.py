#!/usr/bin/env python3
"""Judge the DEBUG auto-run of the watch app (ModelsController.autoRunIfRequested). Python 3 standard library only.

  e2e_result.py LOGFILE --engine present|absent     exit 0 when the run proved what that engine state can prove
  e2e_result.py --selftest

The app prints one `ASOM_E2E_RESULT {json}` line and then `ASOM_E2E_DONE` to stderr (visible through
`simctl launch --console`). Rules:
  always:           state == "VERIFIED", >= 2 download rows with a 302 from huggingface.co and a 200 from a *.hf.co host
  --engine present: engine present, a `conformance PASS` line, tryChars > 0 (non-empty inference output)
  --engine absent:  engine absent, the honest unavailable text is what Try shows (tryError empty here; the UI string is
                    asserted by the app tests), and the S2 gate for watchOS is NOT met (the workflow records BLOCKED(S2-W1))
Exit 1 = the run did not prove it, 2 = usage or no result line.
"""
import json
import sys


def parse(text):
    result = None
    done = False
    for line in text.splitlines():
        line = line.strip()
        if line.startswith("ASOM_E2E_RESULT "):
            result = json.loads(line[len("ASOM_E2E_RESULT "):])
        elif line == "ASOM_E2E_DONE":
            done = True
    return result, done


def judge(result, engine):
    problems = []
    if result.get("state") != "VERIFIED":
        problems.append("state is %r, expected VERIFIED" % result.get("state"))
    rows = result.get("downloadRows", [])
    if len(rows) < 2:
        problems.append("fewer than 2 download rows: %s" % rows)
    if not any(r.startswith("302 huggingface.co") for r in rows):
        problems.append("no 302 row from huggingface.co: %s" % rows)
    if not any(r.startswith("200 ") and r.split(" ", 1)[1].endswith("hf.co") for r in rows):
        problems.append("no 200 row from a *.hf.co host: %s" % rows)
    present = bool(result.get("enginePresent"))
    if engine == "present":
        if not present:
            problems.append("engine is absent but the run was expected to have one")
        if not any("conformance PASS" in line for line in result.get("verifyLines", [])):
            problems.append("no 'conformance PASS' line: %s" % result.get("verifyLines"))
        if not result.get("tryChars", 0) > 0:
            problems.append("Try produced no output")
    else:
        if present:
            problems.append("engine is present but the run was judged as the absent case")
    return problems


def selftest():
    good_rows = ["302 huggingface.co", "200 us.aws.cdn.hf.co"]
    ok_present = {"state": "VERIFIED", "downloadRows": good_rows, "enginePresent": True,
                  "verifyLines": ["conformance PASS"], "tryChars": 40}
    ok_absent = {"state": "VERIFIED", "downloadRows": good_rows, "enginePresent": False, "verifyLines": [], "tryChars": 0}
    ok = judge(ok_present, "present") == [] and judge(ok_absent, "absent") == []
    ok &= judge(dict(ok_present, tryChars=0), "present") != []
    ok &= judge(dict(ok_present, state="REFUSED: x"), "present") != []
    ok &= judge(dict(ok_present, downloadRows=["200 x.hf.co"]), "present") != []
    ok &= judge(ok_absent, "present") != []
    ok &= judge(ok_present, "absent") != []
    res, done = parse('noise\nASOM_E2E_RESULT {"state": "VERIFIED"}\nASOM_E2E_DONE\n')
    ok &= res == {"state": "VERIFIED"} and done
    print("selftest ok" if ok else "SELFTEST FAIL")
    return 0 if ok else 1


def main(argv):
    if argv == ["--selftest"]:
        return selftest()
    if len(argv) != 3 or argv[1] != "--engine" or argv[2] not in ("present", "absent"):
        print(__doc__, file=sys.stderr)
        return 2
    with open(argv[0], "r", encoding="utf-8", errors="replace") as fh:
        result, done = parse(fh.read())
    if result is None or not done:
        print("no complete ASOM_E2E_RESULT / ASOM_E2E_DONE in %s" % argv[0], file=sys.stderr)
        return 2
    problems = judge(result, argv[2])
    for p in problems:
        print("FAIL " + p)
    if problems:
        return 1
    print("e2e_result: ok (engine %s): %s" % (argv[2], json.dumps(result, sort_keys=True)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
