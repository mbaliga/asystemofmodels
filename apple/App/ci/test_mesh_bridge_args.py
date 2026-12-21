#!/usr/bin/env python3
"""Pins the mesh_bridge.py command line that run_sim_e2e.sh uses: a value starting with "-" must parse in the --jvm-opt=VALUE form, and run_sim_e2e.sh must use that form.
(The space-separated form made argparse exit 2 before ready.json was written, so the iOS UI test waited for it until its timeout.) Needs no Xcode, Java or network."""
import os, re, sys, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import mesh_bridge as b  # noqa: E402

BASE = ["--lib", "l", "--bridge", "b", "--work", "w", "--bind-ip", "10.0.0.2"]


class Args(unittest.TestCase):
    def test_equals_form_parses(self):
        a = b.build_parser().parse_args(BASE + ["--jvm-opt=-Dasom.mac.helper=/x y/h", "--jvm-opt=-Dk=v"])
        self.assertEqual(a.jvm_opt, ["-Dasom.mac.helper=/x y/h", "-Dk=v"])

    def test_separate_token_form_is_rejected(self):
        with self.assertRaises(SystemExit):
            b.build_parser().parse_args(BASE + ["--jvm-opt", "-Dk=v"])

    def test_run_sim_e2e_uses_equals_form(self):
        sh = open(os.path.join(HERE, "run_sim_e2e.sh"), encoding="utf-8").read()
        self.assertIsNone(re.search(r"--jvm-opt\s+[\"']?-", sh), "run_sim_e2e.sh passes --jvm-opt VALUE with a leading dash")
        self.assertIn('--jvm-opt="-D', sh)


class FakeNode:
    """Stands in for mesh_two_process.Node: a console that prints the code prompt `prompts` times and then `exit=<code>` once the last prompt was answered (the stale re-prompt
    of MeshControlHandler.pairShow: a fourth prompt after three wrong codes, which blocks until a line arrives)."""
    def __init__(self, prompts):
        self.prompts, self.sent, self.queue = prompts, [], ["P"]

    def expect(self, pattern, timeout=60):
        import re
        item = self.queue.pop(0) if self.queue else (_ for _ in ()).throw(b.m.Fail("blocked in readLine: nothing printed"))
        text = "Type the code shown on the other device: " if item == "P" else "exit=1"
        return re.search(pattern, text), text

    def send(self, line):
        self.sent.append(line)
        self.queue.append("P" if len(self.sent) < self.prompts else "X")


class CodePrompts(unittest.TestCase):
    def test_a_fourth_prompt_after_three_wrong_codes_is_answered_with_a_wrong_code(self):
        n = FakeNode(prompts=4)
        mt = b.answer_code_prompts(n, "123456", wrong=True)
        self.assertEqual(mt.group(1), "1")
        self.assertEqual(n.sent, ["123457"] * 4)
        self.assertNotIn("123456", n.sent)

    def test_exit_after_three_is_not_over_answered(self):
        n = FakeNode(prompts=3)
        b.answer_code_prompts(n, "000000", wrong=True)
        self.assertEqual(n.sent, ["000001"] * 3)

    def test_right_code_is_sent_once_when_the_node_accepts_it(self):
        n = FakeNode(prompts=1)
        b.answer_code_prompts(n, "654321", wrong=False)
        self.assertEqual(n.sent, ["654321"])

    def test_a_ceremony_that_never_ends_fails_instead_of_looping(self):
        n = FakeNode(prompts=99)
        with self.assertRaises(b.m.Fail):
            b.answer_code_prompts(n, "123456", wrong=True)


class Engine(unittest.TestCase):
    def test_real_status_line_is_recognised(self):
        self.assertTrue(b.has_engine("mesh:        enabled   node qwe4yc6qx2fxce4w   host foreground\nlending:     OFF   engine true\nlistener:    closed   port 11436\n"))
        self.assertTrue(b.has_engine('"engine": true'))

    def test_no_engine_is_rejected(self):
        self.assertFalse(b.has_engine("lending:     OFF   engine false\n"))
        self.assertFalse(b.has_engine("lending:     OFF   engine -\n"))


class Private(unittest.TestCase):
    def test_staged_node_dirs_are_0700_under_a_022_umask(self):
        import shutil, stat, tempfile
        old = os.umask(0o022)
        try:
            home = tempfile.mkdtemp(); src = tempfile.mkdtemp(); os.makedirs(os.path.join(src, "sub"))
            dst = os.path.join(home, "Library", "Application Support", "xyz.mdhv.asom-dev", "models")
            b.private_tree(home, os.path.dirname(dst))
            shutil.copytree(src, dst, dirs_exist_ok=True)
            b.private_walk(dst)
            for dp, _, _ in os.walk(os.path.join(home, "Library")):
                self.assertEqual(stat.S_IMODE(os.stat(dp).st_mode), 0o700, dp)
        finally:
            os.umask(old)


if __name__ == "__main__":
    unittest.main()
