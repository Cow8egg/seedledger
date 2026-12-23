# Operating the lab

## Java client

The lab runs the same entry point as `./run cli help`. It submits each manifest through stdin in the client pod. Running the following locally only generates a manifest.

```bash
./run cli manifest trial 100 2000
```

Each line contains six space-separated fields. They are a lowercase batch ID (letters, digits and hyphens, beginning with a letter, maximum 31 characters), simulation version, RNG, bouts per seed (1–100,000), SHA-256 configuration digest and up to 10,000 distinct comma-separated nonnegative Java integer seeds. Generation takes a count and starts at zero. The [parser](src/seedledger/Manifest.java) sorts seeds and validates the configuration.

| Command after `./run cli` | Behavior |
|---|---|
| `submit` | Read a manifest from stdin. Repeating the same definition is safe. |
| `work ID N normal` | Process one of N contiguous slices (1–8). JOB_COMPLETION_INDEX selects the slice, defaulting to zero. Replace normal with crash to inject the post-commit exit. |
| `inspect ID` | Report accepted/requested, publication attempts, identical replays, conflicts, throughput, and accepted counts by elapsed second. Empty seconds are omitted. An incomplete batch with no progress for 30 seconds is stalled. |
| `trace ID` | Require the exit marker and a replay from a distinct worker on seed 37. |
| `compare A B` | Require complete, conflict-free, identical experiments. Run after Jobs finish. |
| `init` and `race` | Lab setup and destructive test fixtures for a new disposable database only. The former creates the runner role and tables. The latter creates deliberately invalid batches. |

Exit codes are 0 for success, 1 for operational or verification failure, 2 for invalid usage or manifest, and 37 for the injected crash. Failed opens never count as publication attempts. Retries in the generated report count committed identical replays. Look at Job failures separately for processes that died before publication.

For direct use, the Java commands expect the lab database on postgres:5432, database postgres, role runner. LEDGER_HOST selects a trusted local host and port. LEDGER_DIR defaults to /run/ledger and contains a protected file named pass. Setup additionally reads admin for the postgres role. Keep these out of the checkout. The default demo injects all credentials automatically.

## Diagnose failure

During a run use the printed name to select **only** `build/NAME/config` with kubectl's explicit --kubeconfig option. Avoid dumping secrets, kubeconfigs or environment variables.

1. Inspect Job events with `describe job recovery`, then list pods with `get pods -l job-name=recovery`. One exit 37 at index 1 is deliberate. Look for image import errors, insufficient resources and deadline expiry. Jobs allow four failures before exceeding the backoff limit and have a 180-second deadline.
2. Check DNS with `exec client -- nslookup postgres`. If it fails, check CoreDNS readiness. A successful lookup only establishes name resolution.
3. Check routing with `get endpointslice -l kubernetes.io/service-name=postgres`. An empty list of endpoints is deliberate during the outage. Otherwise check the database readiness and Service selector.
4. Test TCP reachability using `exec client -- nc -z -w 3 postgres 5432`. SQLSTATE class 08 means connection trouble. Class 28 suggests authentication. Recreate a clean lab if credentials or roles disagree.
5. For persistent host issues, check Docker API compatibility, VM resources, disk space and the availability of the pinned repositories during dependency preparation.

## Trust and removal

The wrapper uses Docker and kind on the operator's engine. The caller must trust both and the local working copy. It stores a dedicated protected kubeconfig under build and checks its fingerprint plus the Docker node ID and cluster label before kubectl operations. Cluster deletion verifies the recorded node identity. The build context contains compiled classes and jars. Image preparation uses Docker Hub and Alpine mirrors. Java dependencies come from Maven Central. Workers use only cluster DNS and PostgreSQL, have no API token, credentials for the host, or socket mount, and cannot escalate privileges. No service is exposed to the host apart from kind's loopback API.

Credentials are generated afresh and supplied as Kubernetes Secret volumes. Only setup and the database use admin credentials. The database retains manifests, results, start times and publication attempts until teardown. Kubernetes administrators can read Secrets and database contents. Traffic inside the disposable node is trusted. The demo gives no transport confidentiality guarantee and is unsuitable for shared or production deployments.

Normal cleanup removes the private configuration, cluster, data and temporary image tags. Local dependency jars, optional benchmark CSVs and Docker build caches persist. After all labs are gone, remove the project's build directory to discard its caches. No global pruning is needed.
