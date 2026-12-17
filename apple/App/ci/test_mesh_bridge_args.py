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


if __name__ == "__main__":
    unittest.main()
