# Where does another worker help?

Three trials per setting in one kind v0.33.0 node with Kubernetes v1.37.0 and PostgreSQL 17, on a Docker VM (Linux arm64, 12 vCPU, 13.6 GiB) on macOS. Each Job ran seeds 0–99 of the duel with 100,000 bouts per seed. The order of the three settings rotated each round. Every pod had at most one core and 320 MiB.

All nine runs matched on every seed: **6,718,077 rush wins in 10,000,000 bouts**, results digest `a3c9d233fa03eb9e8d45da631573800990e90777584043ffee1b36ebbd00b5c6`.

```text
workers  startup s [min,max]    work s [min,max]      work (0.25 s per block)
      1   4.72 [3.18,4.90]       4.23 [4.11,4.30]      █████████████████
      4   4.40 [2.22,5.73]       1.68 [1.08,1.94]      ███████
      8   7.57 [2.47,8.08]       1.83 [0.87,2.56]      ███████
```

[Measured rows](trials.csv). Columns show median and full range. Startup runs from submission to the first worker's start record, including the client, scheduling and first JVM. Work runs from there to the last accepted row and includes computation, SQL and the startup of later workers. It excludes image loading and Job polling.

**Read this as a rough guide.** The VM was shared and busy, with a load average around 17 to 21 on 12 CPUs shortly before the run. Four workers were clearly faster than one. The ranges for four and eight overlap, so these trials do not rank them. Each of eight JVMs gets only 12 or 13 seeds to repay its startup.

An earlier attempt on the same busy VM stopped when an eight-worker Job missed its three-minute limit. The lab did not yet record why. A repeat of the benchmark and then 25 consecutive eight-worker Jobs all completed, so load is likely but unproven. The lab now prints Job conditions and pod logs when this happens.

Run `./run benchmark` to repeat it in a fresh cluster and `python3 lab/chart.py FILE` to redraw the chart from the printed CSV path.
