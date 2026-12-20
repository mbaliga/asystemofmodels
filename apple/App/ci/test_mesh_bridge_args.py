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
