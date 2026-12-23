"""Render median work time and observed ranges from a SeedLedger CSV."""

import csv
from statistics import median
import sys


def render(rows):
    """Report seconds and a bar for median work at each parallelism."""
    print(
        "workers  startup s [min,max]    work s [min,max]      work (0.25 s per block)"
    )
    for n in (1, 4, 8):
        group = [r for r in rows if int(r["workers"]) == n]
        print(f"{n:7}", end="  ")
        for metric in ("startup_s", "work_s"):
            xs = [float(r[metric]) for r in group]
            print(f"{median(xs):5.2f} [{min(xs):.2f},{max(xs):.2f}]", end="      ")
        print("█" * round(4 * median([float(r["work_s"]) for r in group])))


if __name__ == "__main__":
    with open(sys.argv[1], encoding="utf-8") as data:
        render(list(csv.DictReader(data)))
