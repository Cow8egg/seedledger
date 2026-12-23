# Can a retry bias an experiment?

Yes, if repeated commits are counted and the chance of a repeat depends on the result.

Let Y be a seed's result and K how often it was committed. Averaging all commits converges to

```text
E[K Y] / E[K]  =  E[Y] + Cov(K, Y) / E[K]
```

- **K unrelated to Y.** The covariance is zero, so the average stays consistent. But the standard error treats copies as new evidence, so the interval is too narrow. More seeds do not repair its coverage.
- **K related to Y.** The average moves, and more seeds only make the wrong answer look more certain.
- **K = 0 for some Y.** Seeds that never finish drop out. This is survivorship bias, and no counting rule can recover it from the remaining rows.

## Measured

`./run study` simulates an M/M/1 queue at 80% load, whose mean wait is exactly 4 service times. Each scenario has 1,000 experiments of 40 seeds. All scenarios reuse the same 40,000 results, so differences come only from repeated or lost commits. Every commit goes through the normal publish path and is read back from PostgreSQL.

![Estimates and intervals by failure pattern](../evidence/study.svg)

| Failure pattern | Counting | Bias (± standard error) | 95% interval contains truth |
|---|---|---:|---:|
| no faults | every commit | -0.005 ± 0.005 | 95.1% |
| no faults | ledger | -0.005 ± 0.005 | 95.1% |
| 1 in 4 acks lost at random | every commit | -0.006 ± 0.005 | 90.3% |
| 1 in 4 acks lost at random | ledger | -0.005 ± 0.005 | 95.1% |
| each ack lost with p=1/2, retried until heard | every commit | -0.009 ± 0.006 | 73.2% |
| each ack lost with p=1/2, retried until heard | ledger | -0.005 ± 0.005 | 95.1% |
| ack lost on the busiest quarter | every commit | +0.187 ± 0.006 | 72.6% |
| ack lost on the busiest quarter | ledger | -0.005 ± 0.005 | 95.1% |
| busiest quarter killed before commit | every commit | -0.349 ± 0.004 | 22.7% |
| busiest quarter killed before commit | ledger | refused 1000 of 1000 | none |

[Full data](../evidence/study.csv). Coverage has a standard error of 0.7 to 1.4 percentage points. The ledger rows repeat because it sees the same 40 results each time. That is the point of the design.

"Busiest" means a peak queue of at least 25, the 75th percentile of 2,000 separate pilot seeds. Ties make that 27% of the studied seeds.

## One run with real process deaths

`./run local` starts one process per seed for 200 seeds. A worker whose queue peaked at 25 or more halts immediately after its commit and is restarted once. In the [recorded run](../evidence/local.txt), 60 workers died:

| Counting | n | Mean wait | 95% interval |
|---|---:|---:|---|
| Every commit | 260 | 4.32 | 4.16 to 4.48 |
| One per seed | 200 | 4.06 | 3.90 to 4.23 |
| Exact | | 4 | |

One run proves nothing about coverage. The study above does that job.

## Limits of this evidence

- The failure rules are injected. How strongly real crashes follow results depends on the system. A memory limit or deadline on long simulations is a plausible cause.
- The study repeats commits by rule instead of killing 200,000 processes.
- Any correct deduplication by seed gives the same mean. The ledger adds what a silent upsert hides: conflicting results, missing seeds and changed code.
- The ledger cannot estimate anything from missing seeds. It refuses until they are run, for example with a longer timeout.
- Intervals are Student t on per-seed values. They assume independent seeds and enough of them for the mean to be roughly normal.
