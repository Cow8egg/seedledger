# Bring your own program

A workload is any executable that maps a seed to one JSON object. It does not import anything from SeedLedger.

```bash
./seedledger submit pricing --seeds 0-999 --param sigma=0.2 --artifact model.json -- \
  python3 price.py --seed {seed} --sigma {sigma}
```

| Rule | Detail |
|---|---|
| Input | `{seed}` is required. Every `{name}` needs a matching `--param` and every parameter must be used. |
| Output | One flat JSON object on stdout, at most 64 KiB and 64 fields. Values are finite numbers, strings or booleans. Send logs to stderr. |
| Success | Exit code 0. Anything else is recorded with the last 400 bytes of stderr. |
| Determinism | The same seed must print the same values. Derive all randomness from the seed. |
| Independence | Seeds must give independent results, or the reported interval is wrong. |

Results are stored as canonical JSON: sorted keys, no spaces, redundant digits removed. `1.0` and `1` are the same result. Two floats that differ in the last digit are a conflict.

## What the manifest binds

The definition is the SHA-256 of the workload name, version, argument list, parameters, image and code hashes. Each result checksum covers that definition, the seed and the canonical result.

Code hashes cover the program itself, every argument that names an existing file, and each `--artifact`. A worker hashes them again before running and refuses any difference. It also checks file size, time and inode before every commit. Because the interpreter is hashed too, submit from the machine or image that will run the batch. `compare --across-code` compares two builds with the same parameters and seeds, which is useful after a refactor or upgrade.

**Not covered:** imported modules, shared libraries and data files you did not list. Name them with `--artifact`, or build an image and pass `--image name@sha256:...`. The generated Job then runs that image and workers refuse without a matching `SEEDLEDGER_IMAGE`. That variable is a declaration checked against mistakes. It is not attestation.

## How a program is executed

Arguments go to the operating system as a list. No shell sees them, so `$HOME`, `;` and backticks stay literal, including inside parameters. The program inherits only `PATH`, `HOME`, `LANG`, `LC_ALL`, `TZ` and `TMPDIR`, not the database variables. After the timeout (default 60 seconds) it and its remaining child processes are killed. Output beyond the limit also ends it.

**This is not a sandbox.** The program runs as you, can read your files and use the network, and could read a mounted database password. A child that detaches itself can outlive the timeout. Submit only code you trust.

## Bundled workloads

| Name | Question | Parameters (default) |
|---|---|---|
| `--builtin queue` | How long do customers wait for one of several servers? | arrival_rate (0.8), service_rate (1), servers (1), service (exponential, deterministic, lognormal), cv (1, lognormal only), customers (2000), warmup (1000) |
| [examples/ab_power.py](../examples/ab_power.py) | How often would an A/B test detect a given lift? | control rate, treatment rate, users per arm |
| `--builtin duel` | How often does a charging fighter beat a retreating one? | bouts (2000) |

[QueueTest](../tests/seedledger/QueueTest.java) checks simulated means and the share of delayed customers against Erlang C and Pollaczek-Khinchine formulas in four settings with 2,000 seeds each. All eight differences were within 1.8 standard errors. Several servers with other service times have no exact formula here. That is where simulation earns its keep, so `report` then prints no theory row. The queue starts empty and discards the warm-up. Near full load, raise `warmup`.

[test_examples.py](../lab/test_examples.py) enumerates both binomial distributions to get the exact power of the A/B test, 0.6703 for 10% against 15% with 500 users per arm. Simulation gave 0.6747 from 20,000 experiments, 1.34 standard errors away.
