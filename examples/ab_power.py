"""How often would this A/B test notice a real lift? Simulated power for one seed.

Usage: python3 ab_power.py SEED CONTROL_RATE TREATMENT_RATE USERS_PER_ARM

Each seed runs 200 experiments and tests each with a two-sided pooled z-test at
the 5% level. Averaging the reported power over seeds estimates the true power.
"""

import json
import math
import random
import sys

EXPERIMENTS = 200
CRITICAL = 1.959963984540054


def significant(a, b, users):
    """Pooled two-proportion z-test on conversion counts."""
    pooled = (a + b) / (2 * users)
    spread = math.sqrt(2 * pooled * (1 - pooled) / users)
    return spread > 0 and abs(a - b) / users > CRITICAL * spread


def simulate(seed, control, treatment, users):
    """Return the share of significant experiments and the mean observed lift."""
    rng = random.Random(seed)
    hits = lift = 0
    for _ in range(EXPERIMENTS):
        a = sum(rng.random() < control for _ in range(users))
        b = sum(rng.random() < treatment for _ in range(users))
        hits += significant(a, b, users)
        lift += b - a
    return {"power": hits / EXPERIMENTS, "lift": lift / (users * EXPERIMENTS)}


if __name__ == "__main__":
    seed_arg, control_arg, treatment_arg, users_arg = sys.argv[1:]
    result = simulate(
        int(seed_arg), float(control_arg), float(treatment_arg), int(users_arg)
    )
    print(json.dumps(result))
