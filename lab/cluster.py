"""Disposable kind lab. Usage: ./run demo | benchmark | clean NAME."""

import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import time

NODE = "kindest/node:v1.37.0@sha256:a1ed56cfb0e7b93589bdf97c8cd566405a265939e3620fc4f5de89adff580ae5"
PG = Path("lab/postgres.Dockerfile").read_text().split()[1]
JRE = Path("Dockerfile").read_text().split()[1]


def run(*cmd, data=None, timeout=90, quiet=False):
    """Run a bounded command without echoing stdin or Kubernetes objects."""
    proc = subprocess.run(
        cmd, input=data, text=True, capture_output=True, timeout=timeout
    )
    if proc.returncode:
        if not quiet:
            print(proc.stderr[-1000:], file=sys.stderr)
        raise RuntimeError(f"{cmd[0]} {cmd[1]} exited {proc.returncode}")
    return proc.stdout.strip()


def image(ref):
    """Download only missing, pinned inputs."""
    try:
        run("docker", "image", "inspect", ref, quiet=True)
    except RuntimeError:
        run("docker", "pull", ref, timeout=420)


class Lab:
    """Bind all changes to a dedicated kubeconfig and exact Docker node ID."""

    def __init__(self, name):
        if not re.fullmatch("seedledger-[0-9a-f]{16}", name):
            raise ValueError("Invalid lab name")
        self.name = name
        self.root = Path("build", name).absolute()
        if self.root.is_symlink() or self.root.parent.is_symlink():
            raise ValueError("Unsafe state directory")
        self.config = self.root / "config"
        self.worker = f"seedledger:{name}"
        self.postgres = f"seedledger-pg:{name}"
        self.example = f"seedledger-example:{name}"
        self.node = name + "-control-plane"
        self.kube = [
            "kubectl",
            "--kubeconfig",
            str(self.config),
            "--context",
            "kind-" + name,
            "--request-timeout=200s",
        ]
        os.environ["KUBECONFIG"] = str(self.config)

    def identity(self):
        value = run(
            "docker",
            "inspect",
            "--format",
            '{{.Id}} {{index .Config.Labels "io.x-k8s.kind.cluster"}}',
            self.node,
        )
        if value.split()[1] != self.name:
            raise RuntimeError("Unexpected node label")
        return value

    def guard(self):
        """Refuse context changes even when a cluster name has been reused."""
        if self.identity() != (self.root / "identity").read_text():
            raise RuntimeError("Unexpected node")
        if (
            hashlib.sha256(self.config.read_bytes()).hexdigest()
            != (self.root / "hash").read_text()
        ):
            raise RuntimeError("Unexpected kubeconfig")

    def k(self, *args, **kwargs):
        self.guard()
        return run(*self.kube, *args, **kwargs)

    def create(self, stage):
        self.root.mkdir(mode=0o700)
        (self.root / "owner").write_text(self.name)
        print(f"Recovery: ./run clean {self.name}", flush=True)
        for img in (NODE, PG, JRE):
            image(img)
        run(
            "docker", "build", "-t", self.worker, "-f", "Dockerfile", stage, timeout=180
        )
        run(
            *("docker", "build", "-t", self.example, "-f", "examples/Dockerfile"),
            *("--build-arg", "WORKER=" + self.worker, "examples"),
            timeout=300,
        )
        # mktemp downloads can be owner-only. Verify access as the actual runtime UID.
        run(
            "docker",
            "run",
            "--rm",
            "--network",
            "none",
            "--entrypoint",
            "sh",
            self.example,
            "-ec",
            "test -r /app/postgresql.jar && test -r /app/seedledger.jar && test -r ab_power.py",
        )
        run(
            "docker",
            "build",
            "-t",
            self.postgres,
            "-f",
            "lab/postgres.Dockerfile",
            stage,
            timeout=180,
        )
        if self.name in run("kind", "get", "clusters").split():
            raise RuntimeError("Name already in use")
        try:
            run(
                "kind",
                "create",
                "cluster",
                "--name",
                self.name,
                "--image",
                NODE,
                "--kubeconfig",
                str(self.config),
                "--wait",
                "100s",
                timeout=200,
            )
        finally:
            if self.node in run("docker", "ps", "-a", "--format", "{{.Names}}").split():
                (self.root / "identity").write_text(self.identity())
        (self.root / "hash").write_text(
            hashlib.sha256(self.config.read_bytes()).hexdigest()
        )
        if self.k("get", "nodes", "-o", "name") != "node/" + self.node:
            raise RuntimeError("Unexpected cluster")
        print("Loading lab images", flush=True)
        archive = self.root / "images.tar"
        platform = run(
            "docker", "version", "--format", "{{.Server.Os}}/{{.Server.Arch}}"
        )
        run(
            "docker",
            "save",
            "--platform=" + platform,
            "-o",
            str(archive),
            self.postgres,
            self.worker,
            self.example,
            timeout=180,
        )
        self.guard()
        run(
            "kind",
            "load",
            "image-archive",
            str(archive),
            "--name",
            self.name,
            timeout=180,
        )
        archive.unlink()

    def clean(self):
        if not self.root.exists():
            return
        if (self.root / "owner").read_text() != self.name:
            raise RuntimeError("Unrecognized lab directory")
        if (self.root / "identity").exists():
            if self.identity() != (self.root / "identity").read_text():
                raise RuntimeError("Refusing to delete a different cluster")
            run(
                "kind",
                "delete",
                "cluster",
                "--name",
                self.name,
                "--kubeconfig",
                str(self.config),
            )
        for tag in (self.example, self.worker, self.postgres):
            if run("docker", "image", "ls", "-q", tag):
                run("docker", "image", "rm", tag)
        shutil.rmtree(self.root)

    def apply(self, kind, name, **fields):
        """Create a fresh resource. Never persist its serialized contents on disk."""
        version = "batch/v1" if kind == "Job" else "v1"
        obj = dict(apiVersion=version, kind=kind, metadata={"name": name}, **fields)
        self.k("create", "-f", "-", data=json.dumps(obj), quiet=kind == "Secret")

    def pod(self, role):
        """Database or client pod. Worker Jobs come from the client's own job command."""
        pg = role == "db"
        uid = 70 if pg else 10001
        key = "admin" if pg else "pass"
        volumes = [
            dict(name=key, secret=dict(secretName=key, defaultMode=0o440)),
            dict(name="tmp", emptyDir={"sizeLimit": "128Mi"}),
        ]
        container = dict(
            name=role,
            image=self.postgres if pg else self.example,
            imagePullPolicy="Never",
            volumeMounts=[
                dict(name=key, mountPath="/run/ledger", readOnly=True),
                dict(name="tmp", mountPath="/tmp"),
            ],
            securityContext=dict(
                allowPrivilegeEscalation=False,
                readOnlyRootFilesystem=True,
                capabilities={"drop": ["ALL"]},
            ),
            resources=dict(
                requests=dict(cpu="100m", memory="96Mi"),
                limits=dict(cpu="1", memory="320Mi"),
            ),
        )
        spec = dict(
            automountServiceAccountToken=False,
            restartPolicy="Never",
            securityContext=dict(
                runAsNonRoot=True,
                runAsUser=uid,
                runAsGroup=uid,
                fsGroup=uid,
                seccompProfile=dict(type="RuntimeDefault"),
            ),
            volumes=volumes,
            containers=[container],
        )
        if pg:
            container["env"] = [
                dict(name="POSTGRES_PASSWORD_FILE", value="/run/ledger/admin"),
                dict(name="PGDATA", value="/var/lib/postgresql/data/lab"),
            ]
            container["readinessProbe"] = dict(
                tcpSocket=dict(port=5432), periodSeconds=1
            )
            for name, path in [
                ("store", "/var/lib/postgresql/data"),
                ("socket", "/var/run/postgresql"),
            ]:
                volumes.append(dict(name=name, emptyDir={"sizeLimit": "512Mi"}))
                container["volumeMounts"].append(dict(name=name, mountPath=path))
        else:
            container["command"] = ["sleep", "7200"]
            container["env"] = [
                dict(name="PGHOST", value="postgres"),
                dict(name="PGUSER", value="seedledger_runner"),
                dict(name="SEEDLEDGER_PASSWORD_FILE", value="/run/ledger/pass"),
            ]
            volumes.append(
                dict(name="admin", secret=dict(secretName="admin", defaultMode=0o440))
            )
            spec["initContainers"] = [
                dict(
                    container,
                    name="setup",
                    command=["java", "-cp", "/app/*", "seedledger.Main", "init"],
                    env=[
                        dict(name="PGHOST", value="postgres"),
                        dict(name="PGUSER", value="postgres"),
                        dict(
                            name="SEEDLEDGER_PASSWORD_FILE", value="/run/ledger/admin"
                        ),
                        dict(
                            name="SEEDLEDGER_RUNNER_PASSWORD_FILE",
                            value="/run/ledger/pass",
                        ),
                    ],
                    volumeMounts=[
                        dict(
                            name=k,
                            mountPath="/run/ledger/" + k,
                            subPath=k,
                            readOnly=True,
                        )
                        for k in ("admin", "pass")
                    ]
                    + [dict(name="tmp", mountPath="/tmp")],
                )
            ]
        return spec

    def start(self):
        # A Ready node can precede the DNS deployment on a cold kind cluster.
        self.k(
            "-n",
            "kube-system",
            "rollout",
            "status",
            "deployment/coredns",
            "--timeout=120s",
            timeout=135,
        )
        for key in ("admin", "pass"):
            self.apply("Secret", key, stringData={key: secrets.token_hex(32)})
        self.apply(
            "Service",
            "postgres",
            spec=dict(selector={"run": "db"}, ports=[{"port": 5432}]),
        )
        for role in ("db", "client"):
            self.apply("Pod", role, spec=self.pod(role))
            if role == "db":
                self.k("label", "pod", "db", "run=db")
            try:
                self.k(
                    "wait",
                    "--for=condition=Ready",
                    "pod/" + role,
                    "--timeout=120s",
                    timeout=135,
                )
            except RuntimeError:
                status = json.loads(self.k("get", "pod", role, "-o", "json"))["status"]
                for key in ("initContainerStatuses", "containerStatuses"):
                    for item in status.get(key, []):
                        for state, detail in item["state"].items():
                            print(
                                role, state, detail.get("reason", ""), file=sys.stderr
                            )
                if role == "client":
                    log = self.k("logs", "client", "-c", "setup", quiet=True)
                    code = re.search(r"SQLSTATE=([0-9A-Z]{5})", log)
                    if code:
                        print("Setup SQLSTATE", code[1], file=sys.stderr)
                raise
            if role == "db":
                self.k(
                    "wait",
                    "--for=jsonpath={.endpoints[0].conditions.ready}=true",
                    "endpointslice",
                    "-l",
                    "kubernetes.io/service-name=postgres",
                    "--timeout=60s",
                )

    def cli(self, *args, data=None):
        return self.k(
            "exec",
            "-i",
            "client",
            "--",
            "java",
            "-cp",
            "/app/*",
            "seedledger.Main",
            *args,
            data=data or "",
        )

    def job(self, name, n, *extra, example=False):
        """Let the client render the Job, as an operator would."""
        return self.cli(
            *("job", name, "--shards", str(n), "--pg-host", "postgres"),
            *("--image", self.example if example else self.worker),
            *("--pull-policy", "Never", "--secret", "pass", "--deadline", "180"),
            *extra,
        )

    def launch(self, *args, **kwargs):
        """The scripted form of: seedledger job ... | kubectl create -f -"""
        self.k("create", "-f", "-", data=self.job(*args, **kwargs))

    def wait(self, name):
        try:
            self.k(
                "wait",
                "--for=condition=Complete",
                "job/" + name,
                "--timeout=185s",
                timeout=195,
            )
        except RuntimeError:
            self.explain(name)
            raise

    def explain(self, name):
        """Show why a Job did not complete: its conditions and each pod's last words."""
        job = json.loads(self.k("get", "job", name, "-o", "json"))["status"]
        for condition in job.get("conditions", []):
            print(condition["type"], condition.get("reason"), file=sys.stderr)
        pods = json.loads(self.k("get", "pods", "-l", "job-name=" + name, "-o", "json"))
        for pod in pods["items"]:
            state = pod["status"].get("containerStatuses", [{}])[0].get("state")
            print(pod["status"]["phase"], json.dumps(state), file=sys.stderr)
            if pod["status"]["phase"] != "Pending":
                pod_name = pod["metadata"]["name"]
                print(self.k("logs", pod_name, "--tail=3"), file=sys.stderr)

    def submit(self, name, bouts):
        self.cli(
            *("submit", name, "--seeds", "0-99", "--builtin", "duel"),
            *("--param", f"bouts={bouts}"),
        )

    def benchmark(self):
        rows = ["trial,workers,startup_s,work_s,seeds_s"]
        for trial, order in enumerate(((1, 4, 8), (4, 8, 1), (8, 1, 4)), 1):
            for workers in order:
                batch = f"trial-{trial}-{workers}"
                self.submit(batch, 100000)
                self.launch(batch, workers)
                self.wait(batch)
                print(self.cli("compare", "trial-1-1", batch), flush=True)
                first = self.cli("status", batch).splitlines()[0]
                print(batch, first, flush=True)
                stats = dict(field.split("=") for field in first.split())
                rows.append(
                    ",".join(
                        [
                            str(trial),
                            str(workers),
                            stats["startup_s"],
                            stats["work_s"],
                            stats["seeds_s"],
                        ]
                    )
                )
        return "\n".join(rows) + "\n"

    def demo(self):
        print(self.cli("race"))
        for name, n in (("baseline", 1), ("recovery", 4)):
            self.submit(name, 2000)
            self.launch(name, n, *(["--crash-after", "37"] if n > 1 else []))
            self.wait(name)
            print(name, self.cli("status", name, "--timeline"))
        print(self.cli("trace", "recovery", "37"))
        print(self.cli("compare", "baseline", "recovery"))
        rows = self.cli("export", "recovery").splitlines()
        column = rows[0].split(",").index("rush_wins")
        wins = sum(int(row.split(",")[column]) for row in rows[1:])
        if wins != 134343:
            raise RuntimeError(f"Unexpected rush wins {wins}")
        print(f"rush_wins={wins} of 200000 bouts")
        self.queue()
        self.python()
        self.outage()

    def queue(self):
        """A capacity question with a known answer, interrupted near the end of a slice."""
        self.cli("submit", "queue", "--seeds", "0-199", "--builtin", "queue")
        self.launch("queue", 4, "--crash-after", "99")
        self.wait("queue")
        print(self.cli("trace", "queue", "99"))
        print(self.cli("report", "queue", "--naive"), flush=True)

    def python(self):
        """The example image runs an outside program, then a nondeterministic one."""
        self.cli(
            *("submit", "ab", "--seeds", "0-99", "--param", "control=0.10"),
            *("--param", "treatment=0.15", "--param", "users=500", "--"),
            *("python3", "ab_power.py", "{seed}", "{control}", "{treatment}"),
            "{users}",
        )
        self.launch("ab", 4, "--crash-after", "37", example=True)
        self.wait("ab")
        print(self.cli("trace", "ab", "37"))
        print(self.cli("report", "ab"), flush=True)
        clock = "import time; print('{\"t\":%d}' % time.time_ns())"
        self.cli(
            "submit", "clock", "--seeds", "0-9", "--", "python3", "-c", clock, "{seed}"
        )
        self.launch("clock", 1, "--crash-after", "5", example=True)
        self.k(
            "wait", "--for=condition=Failed", "job/clock", "--timeout=100s", timeout=110
        )
        job = json.loads(self.k("get", "job", "clock", "-o", "json"))
        reasons = [c.get("reason") for c in job["status"]["conditions"]]
        status = self.cli("status", "clock")
        if "PodFailurePolicy" not in reasons or "conflicts=0" in status:
            raise RuntimeError("Conflict did not stop the Job")
        print(
            "Nondeterministic Job stopped by PodFailurePolicy:", status.splitlines()[0]
        )

    def outage(self):
        """Cut the database off before a write, check nothing leaked in, then restore it."""
        self.submit("outage", 2000)
        spec = self.job("outage", 1)
        self.k(
            "patch",
            "service",
            "postgres",
            "-p",
            '{"spec":{"selector":{"run":"offline"}}}',
        )
        try:
            for _ in range(15):
                slices = json.loads(
                    self.k(
                        "get",
                        "endpointslice",
                        "-l",
                        "kubernetes.io/service-name=postgres",
                        "-o",
                        "json",
                    )
                )
                if not any(item.get("endpoints") for item in slices["items"]):
                    break
                time.sleep(1)
            else:
                raise RuntimeError("Service still has endpoints")
            self.k("create", "-f", "-", data=spec)
            self.k(
                "wait",
                "--for=jsonpath={.status.failed}=1",
                "job/outage",
                "--timeout=45s",
            )
            pods = json.loads(
                self.k("get", "pods", "-l", "job-name=outage", "-o", "json")
            )
            failed = next(
                p["metadata"]["name"]
                for p in pods["items"]
                if p["status"]["phase"] == "Failed"
            )
            if "PostgreSQL failure SQLSTATE=08" not in self.k("logs", failed):
                raise RuntimeError("Failure did not originate from a connection error")
            sql = (
                "SELECT count(*) FROM (SELECT seed FROM seedledger.accepted WHERE batch_id='outage' "
                "UNION ALL SELECT seed FROM seedledger.attempts WHERE batch_id='outage') AS work"
            )
            if self.k("exec", "db", "--", "psql", "-U", "postgres", "-Atc", sql) != "0":
                raise RuntimeError("Outage left partial work")
            print("PostgreSQL disconnected: SQLSTATE class 08, 0 accepted, 0 attempts")
        finally:
            self.k(
                "patch",
                "service",
                "postgres",
                "-p",
                '{"spec":{"selector":{"run":"db"}}}',
            )
        self.wait("outage")
        print("restored", self.cli("status", "outage"))
        print(self.cli("compare", "baseline", "outage"))


def main(args):
    """Run a bounded lab with cleanup on failure, cancellation and normal exit."""
    os.umask(0o077)
    if len(args) == 2 and args[0] == "clean":
        Lab(args[1]).clean()
        return
    if len(args) != 2 or args[0] not in ("demo", "benchmark"):
        raise ValueError("Use ./run demo, benchmark or clean NAME")
    lab = Lab("seedledger-" + secrets.token_hex(8))

    def stop(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, stop)
    try:
        lab.create(args[1])
        lab.start()
        if args[0] == "demo":
            lab.demo()
        else:
            report = lab.benchmark()
            dest = Path("build", lab.name + ".csv")
            dest.write_text(report)
            print(report, "Saved", dest)
    finally:
        for sig in (signal.SIGINT, signal.SIGTERM):
            signal.signal(sig, signal.SIG_IGN)
        lab.clean()


if __name__ == "__main__":
    main(sys.argv[1:])
