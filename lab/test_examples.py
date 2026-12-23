"""Check the bundled A/B power simulation against an exact calculation."""

import math
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).parent.parent / "examples"))
from ab_power import significant, simulate  # noqa: E402


def binomial(n, p):
    """Exact probabilities of 0..n conversions."""
    logs = [
        math.lgamma(n + 1)
        - math.lgamma(k + 1)
        - math.lgamma(n - k + 1)
        + k * math.log(p)
        + (n - k) * math.log1p(-p)
        for k in range(n + 1)
    ]
    return [math.exp(x) for x in logs]


def exact_power(control, treatment, users):
    """Sum the probability of every significant pair of counts."""
    a, b = binomial(users, control), binomial(users, treatment)
    return sum(
        p * q
        for i, p in enumerate(a)
        if p > 1e-14
        for j, q in enumerate(b)
        if q > 1e-14 and significant(i, j, users)
    )


class Power(unittest.TestCase):
    def test_against_enumeration(self):
        users, seeds = 500, 100
        exact = exact_power(0.10, 0.15, users)
        got = sum(simulate(s, 0.10, 0.15, users)["power"] for s in range(seeds)) / seeds
        error = math.sqrt(exact * (1 - exact) / (seeds * 200))
        print(f"exact={exact:.4f} simulated={got:.4f} z={(got - exact) / error:.2f}")
        self.assertLess(abs(got - exact), 4 * error)

    def test_no_lift_gives_the_nominal_error_rate(self):
        self.assertAlmostEqual(0.05, exact_power(0.10, 0.10, 500), delta=0.005)

    def test_seed_fixes_the_answer(self):
        self.assertEqual(simulate(7, 0.1, 0.2, 50), simulate(7, 0.1, 0.2, 50))
        self.assertNotEqual(simulate(7, 0.1, 0.2, 50), simulate(8, 0.1, 0.2, 50))
