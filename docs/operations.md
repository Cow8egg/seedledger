# Operating SeedLedger

## Database

The client reads `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD`, `PGSSLMODE` and `PGSSLROOTCERT`, with a `.pgpass` file as fallback. `SEEDLEDGER_PASSWORD_FILE` names a file to use instead of a password variable. Use `PGSSLMODE=verify-full` with a root certificate on any network you do not control.

`init` needs a login that may create a schema and a role. It creates the schema `seedledger` and the role `seedledger_runner`, which can select and insert but not update, delete or truncate. Set `SEEDLEDGER_RUNNER_PASSWORD` or `SEEDLEDGER_RUNNER_PASSWORD_FILE` during `init` to let workers log in as that role. Otherwise the role has no login, and every command switches to it after connecting. That switch prevents accidents. Only a real login as `seedledger_runner` limits a hostile worker.

To remove everything, drop the schema `seedledger` and then the role `seedledger_runner`.

## Commands

`./seedledger help` lists all options. It compiles the client on first use and again when sources change.

| Command | Behavior |
|---|---|
| `submit` | Stores an immutable manifest. Repeating the same one is safe, reusing its id for another is refused. `--dry-run` prints it for review, `--manifest FILE` submits a printed one. |
| `run ID` | Runs all seeds without a result on local threads, then runs `--recheck` seeds again (default 3, spread evenly). Interrupt and repeat it freely. |
| `work ID --shards N` | Runs one contiguous slice, chosen by `--index` or `JOB_COMPLETION_INDEX`. Repeats finished seeds unless `--resume` is given, so each retry is also a determinism check. |
| `job ID` | Prints a hardened Indexed Job. |
| `status ID` | Counts, missing seeds, failure reasons and both sides of the first conflicts. A batch without progress for 30 seconds is stalled. |
| `verify ID` | Requires the exact seed set, valid checksums and no conflicts. |
| `report ID` | Mean and 95% Student t interval of every numeric field. Refuses incomplete or conflicting batches. |
| `compare A B` | Requires equal definition, seeds and results. `--across-code` allows different code. |
| `export ID` | Verified results as CSV or JSON lines. |

Exit codes are 0 for success, 1 for failed seeds, incomplete batches and operational errors, 2 for invalid usage, 3 for conflicting results and 37 for an injected crash.

A recheck samples. A program that is nondeterministic only on rare seeds can pass. `--recheck 100000` repeats every seed.

## On your own cluster

Build an image from the worker image as in [examples/Dockerfile](../examples/Dockerfile), push it, and create a Secret with the worker password under the key `pass`. Submit from the same image, so the interpreter hash matches.

```bash
./seedledger job ab --image registry.example/ab@sha256:... --shards 8 \
  --pg-host db.internal --secret seedledger-db | kubectl create -f -
```

Job pods run as a non-root user with a read-only filesystem, no capabilities, no service account token, one CPU and 320 MiB. Edit the JSON if your program needs more. At most eight pods run at once. A Job allows four pod failures, but exit code 3 fails it at once because retrying cannot repair a nondeterministic program.

## Checks and fault injection

| Command | What it does |
|---|---|
| `./run test` | Compiler warnings as errors, Javadoc, unit tests. No Docker. |
| `./run local` | Throwaway PostgreSQL: permissions, races, broken programs, crashes, kill and resume. |
| `./run study` | The [retry study](retries.md). `--repeats` sets experiments per scenario. |
| `./run demo` | Throwaway kind cluster: Indexed Jobs, crash replay, database outage, conflict handling. |
| `./run benchmark` | Nine timed Jobs in a kind cluster. |

`work` and `job` accept `--crash-after SEED` or `--crash-if FIELD>=NUMBER`. The process halts right after the first accepted commit that matches. `trace ID SEED` then requires a crash marker followed by a replay from another worker. `race` writes deliberately invalid batches and belongs only in a disposable database.

The cluster lab needs Bash, a Java 21 JDK, Python 3.10+, curl, shasum, Docker with BuildKit and API 1.48+, kind 0.33.0 and kubectl 1.37 or 1.38. kind runs a privileged node container, so use an engine you control. If cleanup is interrupted, run the `./run clean NAME` command printed at startup from the same directory and engine.

## Diagnose a cluster run

Use the printed lab name to select **only** `build/NAME/config` with kubectl's `--kubeconfig` option. Do not dump secrets or environment variables.

1. `describe job recovery`, then `get pods -l job-name=recovery`. One exit 37 at index 1 is deliberate. Look for image errors, insufficient resources and expired deadlines.
2. `exec client -- nslookup postgres` tests DNS. If it fails, check CoreDNS.
3. `get endpointslice -l kubernetes.io/service-name=postgres` tests routing. An empty list is deliberate during the outage check.
4. `exec client -- nc -z -w 3 postgres 5432` tests the port. SQLSTATE class 08 means connection trouble, 28 a refused login, 3F or 42P01 a missing `init`.
5. For host trouble, check Docker API compatibility, memory, disk space and access to the pinned images.

## Trust and removal

The wrapper keeps a private kubeconfig under build. Before each kubectl call it checks that file's fingerprint, the Docker node ID and the cluster label. Deletion verifies the recorded node identity. Images come from Docker Hub and Alpine mirrors, Java dependencies from Maven Central with pinned checksums. Workers have no API token, host credentials or socket mount. Only kind's loopback API is reachable from the host.

Lab credentials are generated per run and mounted as Secret volumes. Traffic inside the lab node is not encrypted. The database keeps manifests, results, attempts and failure messages, which may contain text your program printed to stderr.

A worker that lies first wins. The ledger detects disagreement, not a plausible invented result. Losing the database loses the ledger, so back up a real one.

Normal cleanup removes the cluster, data and temporary image tags. Jars, benchmark files and Docker build caches remain. Delete the build directory once no labs are left.
