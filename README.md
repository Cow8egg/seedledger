# SeedLedger

If a worker dies just after committing a result, can the retry bias an experiment? In a [local Kubernetes drill](evidence/recovery.txt), **113 attempts produced 100 accepted seeds**. The baseline and recovery runs agreed on every seed and on 134,343 rush wins across 200,000 bouts.

| Indexed Job | Workers | Accepted | Replays | Conflicts |
|---|---:|---:|---:|---:|
| Baseline | 1 | 100 | 0 | 0 |
| Exit after seed 37 | 4 | 100 | 13 | 0 |
| Database disconnected, then restored | 1 | 100 | 0 | 0 |

## Run the drill

Use Bash, Java 21 JDK, Python 3.10+, curl, shasum, Docker with BuildKit and API 1.48+ on a local Linux engine, kind 0.33.0 and kubectl 1.37 or 1.38. Tested with an 8-vCPU, 11.6 GiB Docker VM on macOS arm64. Use a disposable engine you control. kind requires a privileged node container.

```bash
./run demo
```

The first build downloads checksum-locked Java dependencies, pulls three digest-pinned images and refreshes Alpine packages. The experiment then runs locally. No account or tokens are needed. The wrapper creates its own kind cluster and kubeconfig, runs the checks and deletes the lab on exit. The two comparisons should both print

```text
MATCH seeds=100 rush_wins=134343 digest=94062a33a33e81148e2110d1a0ff165758dbda6cf7c9329376e03979f983ef32
```

Run `./run test` for Java compilation with warnings as errors, Javadoc, JUnit and Python checks without a cluster. If cleanup is interrupted, rerun the specific `./run clean NAME` command printed at startup from the same directory and Docker engine. Keep the local state until cleanup succeeds.

## Follow seed 37

```text
host wrapper ── kubectl via temporary config ──► kind node
                                                 ├─ Java client ── submit / compare ─┐
                                                 ├─ Indexed Job                      ▼
                                                 │    └─ worker pods ── JDBC ──► PostgreSQL
                                                 └─ database pod owns the data volume
```

The workload pits a charging melee fighter against a ranged fighter who retreats. Both have cooldowns. Damage resolves simultaneously for at most 40 turns. Higher remaining health wins, with seed and bout parity breaking ties. Each seed has its own Java Random instance. The manifest binds the version, generator, bout count, configuration hash and distinct sorted seeds.

The four-way split assigns index 1 seeds 25–49. That pod commits seed 37 and a crash marker together, then exits 37. Its replacement starts at 25, so the first 13 publications are replays. Only the first successful insert can trigger the crash. The trace uses numbered aliases for distinct pod UIDs.

[PostgreSQL](schema.sql) enforces `PRIMARY KEY (batch_id, seed)`. A competing insert waits for the winner. If it inserted nothing, a second statement under READ COMMITTED reads the winner's checksum. A blind ignore would hide a divergent result. A mismatch commits a conflict to the attempt log and fails verification. The worker role has no update or delete rights on those rows. This provides one accepted row per key even though computation can repeat.

[Verification](src/seedledger/Ledger.java) checks the exact requested set, recomputes stored checksums, rejects conflicts and compares per-seed maps. The scientific digest covers configuration, seeds, rush wins and round counts. Time, pod, batch ID and attempts only affect operations. The [database drill](src/seedledger/Drill.java) races identical and divergent writers, rejects inconsistent ID reuse and catches a batch containing 0–98 plus 100.

## Operating limits

The database outlives every Job. Losing its pod or the kind node loses the ledger. This is a trusted single-node lab. It does not protect against a malicious worker inventing a first result. The outage drill disconnects the Service before a write, checks for a connection failure and zero stored attempts, then restores routing. The separate crash drill covers lost acknowledgement after a commit.

See the [CLI, diagnostics and security boundaries](OPERATIONS.md) and [nine-trial benchmark](evidence/benchmark.md). Four workers had the lowest median work time on this host.

[GitHub Actions, GitLab CI and local security checks](CI.md)
