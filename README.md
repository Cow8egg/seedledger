# SeedLedger

SeedLedger runs a seeded simulation in any language across many workers and counts every seed exactly once, even when workers crash and are retried. It is for engineers and scientists whose results are averages over thousands of random runs.

**Why it matters:** when lost acknowledgements followed the result, counting every retry moved the estimate, and its 95% interval contained the truth only 73% of the time. The ledger's interval held at 95% on the same simulated queues.

![Five failure patterns: estimates from counting every commit drift or become overconfident, the ledger stays at 95% coverage or refuses](evidence/study.svg)

Random retries do not shift the average, they only make it look more certain than it is. Retries or kills that depend on the result do shift it. [The numbers and their limits](docs/retries.md).

## Run your own script

You need Java 21 and any PostgreSQL. Your program takes a seed and prints one JSON object.

```bash
docker run -d --name ledger-pg -e POSTGRES_PASSWORD=local -p 127.0.0.1:5432:5432 postgres:17-alpine
export PGHOST=127.0.0.1 PGUSER=postgres PGPASSWORD=local
./seedledger init

./seedledger submit ab --seeds 0-99 --param users=500 -- \
  python3 examples/ab_power.py {seed} 0.10 0.15 {users}
./seedledger run ab --workers 8
./seedledger report ab
```

```text
metric         counting           n         mean   95% interval
lift           per seed         100     0.050094   [0.049797, 0.050391]
power          per seed         100      0.67475   [0.66785, 0.68165]
```

So an A/B test with 500 users per arm notices a lift from 10% to 15% about two times in three. The exact answer is 0.6703. Interrupt `run` whenever you like and start it again. `export`, `compare` and `status` do what they say.

No script at hand? `--builtin queue` answers how long customers wait for a given number of servers. It is [checked against queueing theory](docs/workloads.md#bundled-workloads).

## What keeps the count honest

```mermaid
flowchart LR
  M[Manifest<br/>code hashes, parameters, seeds] --> W[Workers<br/>threads or Kubernetes Job]
  W -->|one transaction per seed| P{Seed already<br/>in PostgreSQL?}
  P -->|no| A[accepted]
  P -->|same result| R[replay, logged]
  P -->|different result| C[conflict, batch refused]
```

- **One row per seed.** A primary key decides races, and workers have no right to update or delete.
- **No mixed code.** Workers hash the program again and refuse if it changed after submission.
- **No hidden randomness.** `run` repeats a sample of seeds. A different answer is a conflict with its own exit code.
- **No silent gaps.** A batch with missing seeds gets no estimate, only the list of what failed and why.

`seedledger job` prints a locked-down Indexed Job for [your own cluster](docs/operations.md#on-your-own-cluster). In a [recorded kind run](evidence/recovery.txt), a pod died after committing seed 37. Its replacement repeated 13 seeds, and all 100 results matched an uninterrupted run. The same script cuts off the database and restores it.

## Limits

- Your program runs with your rights. It is not sandboxed.
- Imported modules are not hashed unless you list them or pin a container image.
- The determinism check is a sample by default.
- The ledger cannot tell if the first result for a seed is wrong, only if a later one disagrees.
- The failure patterns in the chart are injected, not observed in production.

[Workload contract](docs/workloads.md) · [Operations](docs/operations.md) · [Benchmark](evidence/benchmark.md) · [CI](CI.md)
