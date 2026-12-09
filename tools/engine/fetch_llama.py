#!/usr/bin/env python3
"""Fetch the pinned llama.cpp tree and verify it (commit AND tree) against engine/llama.lock.

Usage:  python3 -I tools/engine/fetch_llama.py --lock engine/llama.lock --dest <dir>
        python3 -I tools/engine/fetch_llama.py --selftest

`git init` + `git fetch --depth 1 <repo> refs/tags/<tag>`, falling back to the commit sha. Then
HEAD^{commit} must equal lock.commit and HEAD^{tree} must equal lock.tree, else exit non-zero.
(GitHub codeload tarballs return 403 through some proxies, so the lock pins commit + tree, which are
content-addressed: DECISIONS D-S2-2.) The tree is never committed: put --dest under build/ or a temp dir.
"""
import json
import os
import re
import subprocess
import sys
import tempfile

HEX40 = re.compile(r"^[0-9a-f]{40}$")
REQUIRED = ("schema", "repo", "tag", "commit", "tree", "committedAt", "licence")


class LockError(Exception):
    pass


def load_lock(path):
    try:
        with open(path) as f:
            lock = json.load(f)
    except (OSError, ValueError) as e:
        raise LockError("cannot read lock %s: %s" % (path, e))
    if not isinstance(lock, dict):
        raise LockError("lock is not a JSON object")
    for k in REQUIRED:
        if not isinstance(lock.get(k), str) or not lock[k]:
            raise LockError("lock key '%s' missing or not a string" % k)
    if lock["schema"] != "asom.llama-lock/1":
        raise LockError("unknown lock schema %r" % lock["schema"])
    for k in ("commit", "tree"):
        if not HEX40.match(lock[k]):
            raise LockError("lock %s is not 40 lowercase hex" % k)
    if not lock["repo"].startswith("https://"):
        raise LockError("lock repo must be https")
    return lock


def git(args, cwd, check=True):
    env = dict(os.environ, GIT_TERMINAL_PROMPT="0")
    return subprocess.run(["git"] + args, cwd=cwd, capture_output=True, text=True, env=env, check=check)


def verify(dest, lock):
    """Raises LockError when HEAD's commit or tree differs from the lock."""
    commit = git(["rev-parse", "HEAD^{commit}"], dest).stdout.strip()
    tree = git(["rev-parse", "HEAD^{tree}"], dest).stdout.strip()
    if commit != lock["commit"]:
        raise LockError("commit mismatch: got %s, lock has %s" % (commit, lock["commit"]))
    if tree != lock["tree"]:
        raise LockError("tree mismatch: got %s, lock has %s" % (tree, lock["tree"]))
    return commit, tree


def fetch(lock, dest):
    os.makedirs(dest, exist_ok=True)
    git(["init", "-q"], dest)
    r = git(["fetch", "--depth", "1", lock["repo"], "refs/tags/" + lock["tag"]], dest, check=False)
    if r.returncode != 0:
        print("tag fetch failed (%s); falling back to commit sha" % r.stderr.strip()[-200:], file=sys.stderr)
        r = git(["fetch", "--depth", "1", lock["repo"], lock["commit"]], dest, check=False)
        if r.returncode != 0:
            raise LockError("git fetch failed: %s" % r.stderr.strip()[-300:])
    git(["checkout", "-q", "--detach", "FETCH_HEAD"], dest)
    return verify(dest, lock)


def selftest():
    """Offline negative controls against a throw-away local git repo."""
    with tempfile.TemporaryDirectory() as td:
        src = os.path.join(td, "src")
        os.makedirs(src)
        git(["init", "-q"], src)
        git(["config", "user.email", "t@example.invalid"], src)
        git(["config", "user.name", "t"], src)
        with open(os.path.join(src, "f.txt"), "w") as f:
            f.write("x\n")
        git(["add", "."], src)
        git(["commit", "-q", "-m", "c"], src)
        git(["tag", "t1"], src)
        commit = git(["rev-parse", "HEAD^{commit}"], src).stdout.strip()
        tree = git(["rev-parse", "HEAD^{tree}"], src).stdout.strip()
        lock = {"schema": "asom.llama-lock/1", "repo": "https://example.invalid/x.git", "tag": "t1", "commit": commit,
                "tree": tree, "committedAt": "2026-01-01T00:00:00Z", "licence": "MIT"}

        # Positive control: the correct pins verify (fetch from a local path through the same code path).
        dest = os.path.join(td, "ok")
        os.makedirs(dest)
        git(["init", "-q"], dest)
        git(["fetch", "-q", "--depth", "1", "file://" + src, "refs/tags/t1"], dest)
        git(["checkout", "-q", "--detach", "FETCH_HEAD"], dest)
        assert verify(dest, lock) == (commit, tree)

        # Negative controls.
        bad_tree = dict(lock, tree="0" * 40)
        bad_commit = dict(lock, commit="1" * 40)
        for name, bad, needle in (("wrong tree", bad_tree, "tree mismatch"), ("wrong commit", bad_commit, "commit mismatch")):
            try:
                verify(dest, bad)
            except LockError as e:
                assert needle in str(e), (name, str(e))
            else:
                raise AssertionError(name + " was accepted")

        malformed = {
            "not json": "{nope",
            "not an object": "[1]",
            "missing tree": json.dumps({k: v for k, v in lock.items() if k != "tree"}),
            "short commit": json.dumps(dict(lock, commit="abc")),
            "uppercase tree": json.dumps(dict(lock, tree=tree.upper())),
            "wrong schema": json.dumps(dict(lock, schema="x")),
            "http repo": json.dumps(dict(lock, repo="http://example.invalid/x.git")),
        }
        for name, text in malformed.items():
            p = os.path.join(td, "lock.json")
            with open(p, "w") as f:
                f.write(text)
            try:
                load_lock(p)
            except LockError:
                continue
            raise AssertionError("malformed lock accepted: " + name)

        # The committed lock must itself be well-formed.
        here = os.path.dirname(os.path.abspath(__file__))
        load_lock(os.path.join(here, "..", "..", "engine", "llama.lock"))
    print("fetch_llama selftest OK (1 positive, 2 mismatch, %d malformed-lock negative controls)" % len(malformed))


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    args = dict(zip(argv[::2], argv[1::2]))
    if "--lock" not in args or "--dest" not in args or len(argv) != 4:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        lock = load_lock(args["--lock"])
        commit, tree = fetch(lock, args["--dest"])
    except LockError as e:
        print("fetch_llama: FAIL: %s" % e, file=sys.stderr)
        return 1
    print("fetch_llama: OK tag=%s commit=%s tree=%s dest=%s" % (lock["tag"], commit, tree, args["--dest"]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
