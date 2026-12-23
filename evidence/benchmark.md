# Where does another worker help?

Three trials per concurrency on one Docker VM (Linux arm64, 8 vCPU, 11.6 GiB) on macOS, one kind v0.33.0 node, Kubernetes v1.37.0, PostgreSQL 17.12. Same database pod, image cache, per-worker CPU ceiling of one core and 320 MiB memory limit throughout. The host was shared and could run other work. Each Job processed seeds 0–99 with 100,000 bouts per seed, rotating the order of the three settings each round.

All nine runs produced **6,718,077 rush wins in 10,000,000 bouts** and digest `9afaa44a1ca55ced952a42fe9c3f1f1229dabab22c5d99dea4876e6e806095da`. Results apply to this workload and host only.

```text
workers  startup s [min,max]    work s [min,max]      work (0.25 s per block)
      1   1.35 [1.06,5.05]       4.92 [3.55,5.17]      ████████████████████
      4   1.40 [1.25,1.72]       1.07 [0.97,1.36]      ████
      8   1.99 [1.77,2.52]       1.34 [1.31,2.64]      █████
```

[Measured rows](trials.csv) in execution order. Each column shows median and full range. PostgreSQL timestamps bound the measurements. Startup runs from manifest insertion to the first worker's start record. This includes client overhead, scheduling and the first JVM startup. Work runs from that first start to insertion of the last accepted row. It includes computation, SQL, and any overlapping startup of later workers. It excludes Job completion polling, cluster creation and image loading. Throughput divides 100 by work seconds.

Four workers had the lowest median work time. With eight, pods share CPU with PostgreSQL and the control plane, and each JVM has only 12 or 13 seeds to amortize startup. Scheduling and contention are plausible explanations, though timings alone cannot distinguish them. The third round illustrates variability, particularly in one-worker startup. Three runs do not establish an optimal setting.

Run `./run benchmark` in the same environment as the demo. This creates a fresh cluster, verifies all nine runs against trial one, removes the lab and prints the new CSV path. Pass that path to `python3 lab/chart.py` to redraw the chart. The published trials preceded OS package refreshes to the lab images and the switch from process IDs to pod UIDs for tracing. Neither enters the simulation.
