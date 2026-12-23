"""Check lab isolation and hard worker bounds without Docker."""

import unittest
from unittest.mock import patch
import os

from cluster import Lab


class Safety(unittest.TestCase):
    @patch.dict(os.environ)
    def test_isolation(self):
        for name in ("default", "seedledger-../", "seedledger-a"):
            with self.assertRaises(ValueError):
                Lab(name)
        lab = Lab("seedledger-" + "1" * 16)
        spec = lab.pod("worker", ["work", "x", "1", "normal"])
        self.assertFalse(spec["automountServiceAccountToken"])
        self.assertTrue(spec["securityContext"]["runAsNonRoot"])
        self.assertEqual("Never", spec["restartPolicy"])
        self.assertEqual(["pass", "tmp"], [v["name"] for v in spec["volumes"]])
        self.assertEqual("1", spec["containers"][0]["resources"]["limits"]["cpu"])

    @patch.dict(os.environ)
    def test_refuse_different_cluster(self):
        lab = Lab("seedledger-" + "2" * 16)
        with patch.object(lab, "identity", return_value="other"), patch(
            "pathlib.Path.read_text", return_value="original"
        ), patch("cluster.run") as command:
            with self.assertRaises(RuntimeError):
                lab.k("delete", "job", "recovery")
            command.assert_not_called()
