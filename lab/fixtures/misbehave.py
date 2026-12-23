"""Programs that break the workload contract, one per mode. Usage: misbehave.py MODE SEED"""

import json
import os
import subprocess
import sys
import time


def main(mode, seed):
    """Act out one failure mode."""
    if mode == "random":
        print(json.dumps({"value": time.time_ns()}))
    elif mode == "slow-when-large":
        # Seeds with the largest answers never finish in time.
        if seed % 4 == 3:
            time.sleep(3)
        print(json.dumps({"value": seed % 4}))
    elif mode == "flood":
        while True:
            print("x" * 65536)
    elif mode == "nan":
        print(json.dumps({"value": float("nan")}))
    elif mode == "exit":
        print("disk on fire", file=sys.stderr)
        sys.exit(9)
    elif mode == "orphan":
        with subprocess.Popen(["sleep", "60"]):
            os._exit(0)
    elif mode == "environment":
        leaked = [k for k in os.environ if k.startswith(("PG", "SEEDLEDGER"))]
        print(json.dumps({"leaked": len(leaked)}))
    elif mode == "literal":
        print(json.dumps({"argument": sys.argv[3]}))


if __name__ == "__main__":
    main(sys.argv[1], int(sys.argv[2]))
