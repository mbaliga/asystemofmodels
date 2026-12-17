"""The /proc/net/tcp6 parsing of the two-process driver's socket probe: a JVM listener on an IPv4 address is a v4-mapped tcp6 row. Run: python3 test_tcp_probe.py"""
import os
import socket
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ut_mesh_two_process as d  # noqa: E402


class Probe(unittest.TestCase):
    def test_mapped(self):
        self.assertEqual(d.parse_tcp_addr("0000000000000000FFFF00001100010A:C8B7"), ("10.1.0.17", 51383))

    def test_wildcards(self):
        self.assertEqual(d.parse_tcp_addr("00000000000000000000000000000000:C7B7")[0], "0:0:0:0:0:0:0:0")
        self.assertEqual(d.parse_tcp_addr("0000000000000000FFFF000000000000:C7B7")[0], "0.0.0.0")
        self.assertEqual(d.parse_tcp_addr("0100007F:0050"), ("127.0.0.1", 80))

    def test_norm_ip_compares_link_local_spellings(self):
        # the run that failed saw the same address as 'fe80:0:0:0:222:48ff:fe91:c69' (proc), 'fe80::222:48ff:fe91:c69%eth0' (ip) and in the QR
        self.assertEqual(d.norm_ip("fe80:0:0:0:222:48ff:fe91:c69"), d.norm_ip("fe80::222:48ff:fe91:c69%eth0"))
        self.assertEqual(d.norm_ip("0:0:0:0:0:0:0:0"), "::")
        self.assertNotEqual(d.norm_ip("fe80::1"), d.norm_ip("10.1.0.58"))

    def test_live_dual_stack_listener(self):
        if not socket.has_ipv6:
            self.skipTest("no IPv6")
        try:
            s = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
        except OSError:
            self.skipTest("IPv6 sockets unavailable")
        try:
            s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
            s.bind(("::ffff:127.0.0.1", 0))
            s.listen(1)
        except OSError:
            s.close()
            self.skipTest("cannot bind a v4-mapped socket here")
        port = s.getsockname()[1]
        try:
            self.assertIn(("127.0.0.1", port), d.listeners(os.getpid()))
        finally:
            s.close()


if __name__ == "__main__":
    unittest.main()
