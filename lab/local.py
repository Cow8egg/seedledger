"""Checks and measurements against a throwaway PostgreSQL container, no Kubernetes.

Usage: ./run local | study [--repeats N]
"""

from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parent.parent
PG = (ROOT / "lab/postgres.Dockerfile").read_text().split()[1]
JAVA = ["java", "-XX:TieredStopAtLevel=1", "-cp", str(ROOT / "build/dist/*")]
MISBEHAVE = "lab/fixtures/misbehave.py"
# 75th percentile of peak_queue on separate pilot seeds, as printed by ./run study.
BUSY = "peak_queue>=25"


def docker(*args):
    """Run one Docker command and return its output."""
    return subprocess.run(
        ("docker",) + args, check=True, text=True, capture_output=True, timeout=420
    ).stdout.strip()


class Database:
    """One container with generated credentials, removed on exit."""

    def __init__(self, *settings):
        self.settings = settings

    def __enter__(self):
        self.name = "seedledger-local-" + secrets.token_hex(6)
        self.admin, self.runner = secrets.token_hex(24), secrets.token_hex(24)
        os.environ["POSTGRES_PASSWORD"] = self.admin
        docker(
            *("run", "-d", "--rm", "--name", self.name, "-e", "POSTGRES_PASSWORD"),
            *("-p", "127.0.0.1::5432", PG),
            *self.settings,
        )
        del os.environ["POSTGRES_PASSWORD"]
        port = docker("port", self.name, "5432/tcp").rsplit(":", 1)[1]
        self.env = dict(
            os.environ,
            PGHOST="127.0.0.1",
            PGPORT=port,
            PGUSER="postgres",
            PGPASSWORD=self.admin,
            SEEDLEDGER_RUNNER_PASSWORD=self.runner,
        )
        for _ in range(60):
            # The image restarts once after setup. Only the final server listens on TCP.
            probe = ("docker", "exec", self.name, "pg_isready", "-q", "-h", "127.0.0.1")
            if subprocess.run(probe, check=False, timeout=30).returncode == 0:
                break
            time.sleep(0.5)
        self.cli("init")
        # From here on every command logs in as the restricted role.
        self.env.update(PGUSER="seedledger_runner", PGPASSWORD=self.runner)
        del self.env["SEEDLEDGER_RUNNER_PASSWORD"]
        return self

    def __exit__(self, *_):
        docker("rm", "-f", self.name)

    def cli(self, *args, expect=0, show=False, **env):
        """Run the client and insist on its exit code."""
        done = subprocess.run(
            JAVA + ["seedledger.Main"] + [str(a) for a in args],
            cwd=ROOT,
            env=dict(self.env, **env),
            text=True,
            capture_output=True,
            timeout=300,
            check=False,
        )
        text = done.stdout + done.stderr
        if done.returncode != expect:
            raise RuntimeError(f"{args} exited {done.returncode}, not {expect}: {text}")
        if show:
            print("$ seedledger", *args)
            print(done.stdout.rstrip(), flush=True)
        return text

    def sql(self, statement, user="seedledger_runner"):
        """Try raw SQL as a role, returning the server's answer."""
        done = subprocess.run(
            ("docker", "exec", "-i", self.name, "psql", "-U", user, "-d", "postgres")
            + ("-v", "ON_ERROR_STOP=1", "-Atc", statement),
            text=True,
            capture_output=True,
            timeout=30,
            check=False,
        )
        return done.stdout + done.stderr


def need(condition, message):
    """Fail loudly even under python -O."""
    if not condition:
        raise RuntimeError(message)


def permissions(db):
    """The worker role can add results but not touch existing ones."""
    for statement in (
        "UPDATE seedledger.accepted SET result='{}'",
        "DELETE FROM seedledger.accepted",
        "DELETE FROM seedledger.attempts",
        "UPDATE seedledger.batches SET manifest=''",
        "TRUNCATE seedledger.failures",
        "DROP TABLE seedledger.accepted",
    ):
        answer = db.sql(statement)
        need("permission denied" in answer or "must be owner" in answer, answer)
    print("Worker role: update, delete, truncate and drop refused")


def own_program(db):
    """The documented path for somebody else's script."""
    db.cli(
        *("submit", "ab", "--seeds", "0-99", "--param", "control=0.10"),
        *("--param", "treatment=0.15", "--param", "users=500", "--"),
        *("python3", "examples/ab_power.py", "{seed}"),
        *("{control}", "{treatment}", "{users}"),
        show=True,
    )
    db.cli("run", "ab", "--workers", 8, show=True)
    db.cli("verify", "ab", show=True)
    db.cli("report", "ab", show=True)
    need(len(db.cli("export", "ab").splitlines()) == 101, "Export is incomplete")
    need("0 of 100 seeds to run" in db.cli("run", "ab"), "Rerun repeated finished work")


def contract(db):
    """Every broken program is reported for what it is."""
    cases = {
        "nan": "NaN",
        "exit": "exit 9: disk on fire",
        "flood": "printed more than",
        "orphan": "background process",
    }

    def broken(mode):
        command = ("python3", MISBEHAVE, mode, "{seed}")
        db.cli("submit", mode, "--seeds", "1", "--", *command)
        db.cli("run", mode, "--timeout", 2, expect=1)
        need(cases[mode] in db.cli("status", mode), mode + " was not explained")
        need("Incomplete" in db.cli("report", mode, expect=1), mode + " gave a report")

    with ThreadPoolExecutor(4) as pool:
        list(pool.map(broken, cases))
    print(
        "Bad JSON, nonzero exit, output flood and orphaned child: failed with a reason"
    )

    db.cli(
        "submit",
        "env",
        "--seeds",
        1,
        "--",
        "python3",
        MISBEHAVE,
        "environment",
        "{seed}",
    )
    db.cli("run", "env")
    need('"leaked":0' in db.cli("export", "env", "--format", "jsonl"), "Secrets leaked")
    trick = "$(touch build/owned); `id` && echo {rate}"
    db.cli(
        *("submit", "literal", "--seeds", 1, "--param", "rate=$HOME;id", "--"),
        *("python3", MISBEHAVE, "literal", "{seed}", trick),
    )
    db.cli("run", "literal")
    expected = trick.replace("{rate}", "$HOME;id")
    need(
        expected in db.cli("export", "literal", "--format", "jsonl"), "Argument changed"
    )
    print("Program sees no database variables, shell syntax stays literal")

    script = ROOT / "build" / ("edited-" + secrets.token_hex(4) + ".py")
    try:
        script.write_text("print('{\"x\":1}')")
        name = str(script.relative_to(ROOT))
        db.cli("submit", "edited", "--seeds", "0-9", "--", "python3", name, "{seed}")
        script.write_text("print('{\"x\":2}')")
        need("differs" in db.cli("run", "edited", expect=1), "Edited code was accepted")
        # Reverting is fine: the bytes decide, not the timestamps.
        script.write_text("print('{\"x\":1}')")
        db.cli("run", "edited")
    finally:
        script.unlink(missing_ok=True)
    print("Code edited after submission: refused before running")


def nondeterminism(db):
    """A clock-dependent program is caught by the recheck, not averaged."""
    program = ("python3", MISBEHAVE, "random", "{seed}")
    db.cli("submit", "clock", "--seeds", "0-9", "--", *program)
    db.cli("run", "clock", expect=3)
    need("conflicts=3" in db.cli("status", "clock", show=True), "Conflicts not counted")
    for command in (
        ("verify", "clock"),
        ("report", "clock"),
        ("report", "clock", "--naive"),
    ):
        db.cli(*command, expect=3)
    print("Nondeterministic program: exit 3 from run, verify and report")


def survivors(db):
    """A timeout removes the largest answers. The ledger refuses to average the rest."""
    command = ("python3", MISBEHAVE, "slow-when-large", "{seed}")
    db.cli("submit", "slow", "--seeds", "0-39", "--", *command)
    db.cli("run", "slow", "--timeout", 1, "--workers", 8, expect=1)
    print("$ seedledger report slow --naive")
    text = db.cli("report", "slow", "--naive", expect=1)
    print(text.rstrip())
    need("10 of 40 seeds" in text, "Wrong set of missing seeds")
    db.cli("run", "slow", "--timeout", 30, "--workers", 8)
    db.cli("report", "slow", show=True)


def crashes(db):
    """One process per seed. Those with a long backlog die right after their commit."""
    seeds = 200
    for name in ("steady", "crashy"):
        db.cli("submit", name, "--seeds", f"0-{seeds - 1}", "--builtin", "queue")
    db.cli("run", "steady", "--recheck", 0)

    def supervise(index):
        for restarts in range(3):
            done = subprocess.run(
                JAVA
                + ["seedledger.Main", "work", "crashy", "--shards", str(seeds)]
                + ["--index", str(index), "--crash-if", BUSY],
                env=db.env,
                capture_output=True,
                timeout=60,
                check=False,
            )
            if done.returncode == 0:
                return restarts
            need(done.returncode == 37, f"Worker exited {done.returncode}")
        raise RuntimeError("Worker kept crashing")

    with ThreadPoolExecutor(8) as pool:
        deaths = sum(pool.map(supervise, range(seeds)))
    print(f"{seeds} workers, {deaths} died after commit and were restarted")
    need(
        deaths > 0 and f"replays={deaths} " in db.cli("status", "crashy"),
        "Replays wrong",
    )
    db.cli("report", "crashy", "--naive", show=True)
    db.cli("compare", "steady", "crashy", show=True)


def killed(db):
    """SIGKILL the whole client mid-run, then resume."""
    big = ("--builtin", "queue", "--param", "customers=100000")
    for name in ("whole", "killed"):
        db.cli("submit", name, "--seeds", "0-299", *big)
    db.cli("run", "whole", "--recheck", 0)
    with subprocess.Popen(
        JAVA + ["seedledger.Main", "run", "killed", "--workers", "2"],
        env=db.env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    ) as victim:
        for _ in range(200):
            match = re.search(r"seeds=(\d+)/", db.cli("status", "killed"))
            if match and int(match[1]) >= 10:
                break
        victim.send_signal(signal.SIGKILL)
    before = db.cli("status", "killed").split()[0]
    need(before != "seeds=300/300", "The run finished before it could be killed")
    db.cli("run", "killed")
    print(f"Client killed at {before}, resumed")
    db.cli("compare", "whole", "killed", show=True)


def main(args):
    """Run every check, or the retry study."""
    os.umask(0o077)
    # The study needs many commits, not durability, and its server is thrown away.
    settings = ("postgres", "-c", "fsync=off") if args[0] == "study" else ()
    with Database(*settings) as db:
        if args[0] == "study":
            command = JAVA[:1] + JAVA[2:] + ["seedledger.Main", "study"] + args[1:]
            subprocess.run(command, env=db.env, check=True, timeout=900)
            return
        need(
            "already exists" in db.cli("init", PGUSER="postgres", PGPASSWORD=db.admin),
            "init",
        )
        permissions(db)
        print(db.cli("race").rstrip())
        for check in (
            own_program,
            contract,
            nondeterminism,
            survivors,
            crashes,
            killed,
        ):
            check(db)
        print("All local checks passed")


if __name__ == "__main__":
    main(sys.argv[1:])
