package seedledger;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Command-line client and Indexed Job entry point. */
public final class Main {
  static final int CONFLICT = 3;

  private static final String HELP =
      """
      seedledger: run seeded experiments, count every seed exactly once

        init                         create the schema in the database named by PGHOST, PGUSER, ...
        submit ID --seeds 0-499 [--param K=V]... -- PROGRAM ARG... {seed} {K}
        submit ID --seeds 0-499 --builtin queue|duel [--param K=V]...
            --artifact FILE          bind another file the program reads (repeatable)
            --image NAME@sha256:...  require this container image
            --name N --version V     label the workload
            --dry-run                print the manifest, submit --manifest FILE|- to use one
        run ID [--workers N] [--timeout SECONDS] [--recheck N]
                                     run what is missing here, then N seeds again (default 3)
        work ID --shards N [--index I] [--timeout SECONDS] [--resume]
                                     run one slice, as an Indexed Job pod does
        job ID --image REF --shards N --pg-host HOST [--secret NAME] [--deadline SECONDS]
                                     print a Kubernetes Job for kubectl create -f -
        status ID [--timeline]       progress, failures and conflicts
        verify ID                    exact seed set, checksums, no conflicts
        report ID [--naive]          means with 95% intervals, --naive adds counting every commit
        compare A B [--across-code]  per-seed equality of two batches
        export ID [--format csv|jsonl]

      Exit codes: 0 ok, 1 failed or incomplete, 2 usage, 3 conflicting results.
      The program runs with your rights and is not sandboxed. Only submit code you trust.
      Fault injection and lab commands are described in docs/operations.md.
      """;

  private Main() {}

  /**
   * Submit a batch, execute it, or report ledger state. Operational failures exit 1, bad commands
   * exit 2, conflicting results exit 3, an injected post-commit crash exits 37.
   *
   * @param args command and arguments as described by help
   */
  public static void main(String[] args) {
    int code;
    try {
      code = run(args);
    } catch (Manifest.Conflict e) {
      System.err.println(e.getMessage());
      code = CONFLICT;
    } catch (IllegalStateException e) {
      System.err.println(e.getMessage());
      code = 1;
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage() + "\nSee seedledger help.");
      code = 2;
    } catch (SQLException e) {
      System.err.println(
          "PostgreSQL failure SQLSTATE=" + e.getSQLState() + "; " + advice(e.getSQLState()));
      code = 1;
    } catch (Exception e) {
      System.err.println("Operation failed: " + e.getClass().getSimpleName());
      code = 1;
    }
    System.exit(code);
  }

  private static String advice(String state) {
    if (state == null) return "check the connection settings";
    if (Set.of("42P01", "3F000", "22023").contains(state)) return "run seedledger init first";
    return switch (state.substring(0, 2)) {
      case "08" -> "cannot reach the database, check PGHOST and PGPORT";
      case "28" -> "login refused, check PGUSER and PGPASSWORD";
      case "42" -> "missing permission or schema, check PGUSER or run seedledger init";
      default -> "nothing was committed for the current seed";
    };
  }

  private static Ledger connect(boolean setup) throws Exception {
    // CoreDNS and the new Service can lag the database readiness probe.
    for (int attempt = 0; ; attempt++) {
      try {
        return new Ledger(setup);
      } catch (SQLException e) {
        if (!setup || attempt >= 9 || !"08001".equals(e.getSQLState())) throw e;
        Thread.sleep(2000);
      }
    }
  }

  private static int run(String[] argv) throws Exception {
    String command = argv.length == 0 ? "" : argv[0];
    if (Set.of("", "help", "--help", "-h").contains(command)) {
      System.out.print(HELP);
      return command.isEmpty() ? 2 : 0;
    }
    var a = new Args(argv);
    if (command.equals("submit")) return submit(a);
    // Reject bad usage before touching the database.
    switch (command) {
      case "init", "race" -> a.expect(0);
      case "study" -> a.expect(0, "repeats", "workers");
      case "run" -> a.expect(1, "workers", "timeout", "recheck");
      case "work" ->
          a.expect(1, "shards", "index", "timeout", "--resume", "crash-after", "crash-if");
      case "job" ->
          a.expect(
              1,
              "image",
              "shards",
              "pg-host",
              "secret",
              "deadline",
              "timeout",
              "pull-policy",
              "crash-after",
              "crash-if");
      case "status" -> a.expect(1, "--timeline");
      case "verify" -> a.expect(1);
      case "trace" -> a.expect(2);
      case "report" -> a.expect(1, "--naive");
      case "compare" -> a.expect(2, "--across-code");
      case "export" -> a.expect(1, "format");
      default -> throw new IllegalArgumentException("Unknown command " + command);
    }
    if (command.equals("study")) {
      Study.run(a.integer("repeats", 1000), a.integer("workers", 8));
      return 0;
    }
    try (var ledger = connect(command.equals("init"))) {
      switch (command) {
        case "init" ->
            System.out.println(ledger.init() ? "Schema created" : "Schema already exists");
        case "race" -> Drill.check(ledger);
        case "run" -> {
          Manifest m = ledger.manifest(a.at(0));
          int threads = a.integer("workers", Runtime.getRuntime().availableProcessors());
          if (threads < 1 || threads > 256)
            throw new IllegalArgumentException("--workers must be 1 to 256");
          int recheck = a.integer("recheck", 3);
          var worker = new Worker(m, open(m, a), Worker.Fault.NONE);
          int code = worker.pool(ledger.finished(m.id()), threads, recheck);
          ledger.status(m.id(), false);
          return code;
        }
        case "work" -> {
          Manifest m = ledger.manifest(a.at(0));
          int shards = a.integer("shards", 1);
          var seeds = m.partition(a.integer("index", index()), shards);
          var fault = Worker.Fault.parse(a.one("crash-after", null), a.one("crash-if", null));
          var workload = open(m, a);
          if (a.flag("resume")) {
            var finished = ledger.finished(m.id());
            seeds = seeds.stream().filter(s -> !finished.contains(s)).toList();
          }
          String name = Ledger.env("POD_UID", UUID.randomUUID().toString());
          return new Worker(m, workload, fault).slice(ledger, seeds, name);
        }
        case "job" -> System.out.println(job(ledger.manifest(a.at(0)), a));
        case "status" -> ledger.status(a.at(0), a.flag("timeline"));
        case "verify" -> {
          var snap = ledger.read(a.at(0));
          String digest = snap.verify();
          System.out.println("VERIFIED seeds=" + snap.results().size() + " results=" + digest);
        }
        case "trace" -> ledger.trace(a.at(0), Long.parseLong(a.at(1)));
        case "report" -> report(ledger.read(a.at(0)), a.flag("naive"));
        case "compare" ->
            System.out.println(
                ledger.read(a.at(0)).compare(ledger.read(a.at(1)), a.flag("across-code")));
        case "export" -> export(ledger.read(a.at(0)), a.one("format", "csv"));
        default -> throw new AssertionError();
      }
    }
    return 0;
  }

  private static int index() {
    return Integer.parseInt(Ledger.env("JOB_COMPLETION_INDEX", "0"));
  }

  private static Workload open(Manifest m, Args a) throws IOException {
    if (!m.image().isEmpty() && !m.image().equals(System.getenv("SEEDLEDGER_IMAGE")))
      throw new IllegalStateException(
          "Refusing to run: the manifest requires image "
              + m.image()
              + " and SEEDLEDGER_IMAGE does not name it");
    return Workload.open(m, a.integer("timeout", 60));
  }

  private static int submit(Args a) throws Exception {
    Manifest m;
    if (a.one("manifest", null) != null) {
      a.expect(0, "manifest");
      String source = a.one("manifest", null);
      byte[] text;
      try (var in = source.equals("-") ? System.in : Files.newInputStream(Path.of(source))) {
        text = in.readNBytes((1 << 20) + 1);
      }
      m = Manifest.parse(new String(text, StandardCharsets.UTF_8));
    } else {
      a.expect(1, "seeds", "param", "artifact", "image", "name", "version", "builtin", "--dry-run");
      var params = new TreeMap<String, String>();
      for (String pair : a.all("param")) {
        String[] kv = pair.split("=", 2);
        if (kv.length != 2 || !kv[0].matches("[a-z][a-z0-9_]*") || params.put(kv[0], kv[1]) != null)
          throw new IllegalArgumentException("Parameters look like --param rate=0.8, each once");
      }
      if (params.containsKey("seed"))
        throw new IllegalArgumentException("seed is set by the ledger, not a parameter");
      var seeds = Manifest.seeds(a.one("seeds", ""));
      String image = a.one("image", ""), builtin = a.one("builtin", null);
      if (builtin != null) {
        if (!a.command().isEmpty() || !a.all("artifact").isEmpty() || !a.all("version").isEmpty())
          throw new IllegalArgumentException(
              "A bundled workload takes no command, artifact or version");
        m = Builtin.named(builtin).manifest(a.at(0), params, image, seeds);
      } else {
        if (a.command().isEmpty())
          throw new IllegalArgumentException("Give a program after -- or --builtin");
        var program = Path.of(a.command().get(0)).getFileName();
        m =
            new Manifest(
                a.at(0),
                a.one("name", program.toString()),
                a.one("version", "1"),
                a.command(),
                params,
                Command.code(a.command(), params, a.all("artifact")),
                image,
                seeds);
      }
    }
    if (a.flag("dry-run")) {
      System.out.println(m.serialize());
      return 0;
    }
    try (var ledger = connect(false)) {
      ledger.submit(m);
    }
    System.out.printf("Submitted %s: %d seeds of %s%n", m.id(), m.seeds().size(), m.workload());
    m.code().forEach((name, hash) -> System.out.printf("  %s  %s%n", hash.substring(0, 12), name));
    return 0;
  }

  private static String job(Manifest m, Args a) {
    String image = a.one("image", m.image()), host = a.one("pg-host", "");
    if (image.isEmpty() || host.isEmpty())
      throw new IllegalArgumentException("job needs --image and --pg-host as seen by the cluster");
    if (!image.contains("@sha256:"))
      System.err.println("Warning: image is not pinned by digest. File hashes are still checked.");
    var work = new ArrayList<String>();
    for (String option : List.of("timeout", "crash-after", "crash-if"))
      if (a.one(option, null) != null) work.addAll(List.of("--" + option, a.one(option, null)));
    return JobSpec.render(
        m,
        new JobSpec.Options(
            image,
            a.one("pull-policy", "IfNotPresent"),
            host,
            Ledger.env("PGPORT", "5432"),
            Ledger.env("PGDATABASE", "postgres"),
            a.one("secret", "seedledger-db"),
            a.integer("shards", 1),
            a.integer("deadline", 3600),
            work));
  }

  private static void report(Ledger.Snapshot snap, boolean naive) {
    Manifest m = snap.manifest();
    int commits = snap.commits().values().stream().mapToInt(Integer::intValue).sum();
    System.out.printf("%s  %s %s  %s%n", m.id(), m.workload(), m.version(), Json.write(m.params()));
    IllegalStateException refusal = null;
    try {
      snap.verify();
    } catch (IllegalStateException e) {
      if (!naive || e instanceof Manifest.Conflict) throw e;
      refusal = e;
    }
    Map<String, Double> theory =
        m.command().isEmpty() && Builtin.named(m.workload()) == Builtin.QUEUE
            ? Queue.of(m.params()).theory()
            : Map.of();
    System.out.printf("%-14s %-13s %6s %12s   95%% interval%n", "metric", "counting", "n", "mean");
    for (String metric : snap.metrics()) {
      if (refusal == null) {
        row(metric, "per seed", Stats.of(snap.values(metric, false)));
      }
      if (naive) row(metric, "every commit", Stats.of(snap.values(metric, true)));
      if (theory.containsKey(metric))
        System.out.printf(
            Locale.ROOT,
            "%-14s %-13s %6s %12.5g%n",
            metric,
            "exact theory",
            "",
            theory.get(metric));
    }
    if (naive)
      System.out.printf(
          "%d commits for %d seeds. Every-commit rows count each as a new seed, for contrast.%n",
          commits, snap.results().size());
    if (refusal != null)
      throw new IllegalStateException("No per-seed estimate. " + refusal.getMessage());
  }

  private static void row(String metric, String counting, Stats s) {
    String interval =
        s.n() < 2
            ? "needs 2 or more seeds"
            : String.format(Locale.ROOT, "[%.5g, %.5g]", s.low(), s.high());
    System.out.printf(
        Locale.ROOT, "%-14s %-13s %6d %12.5g   %s%n", metric, counting, s.n(), s.mean(), interval);
  }

  private static void export(Ledger.Snapshot snap, String format) {
    if (!Set.of("csv", "jsonl").contains(format))
      throw new IllegalArgumentException("--format must be csv or jsonl");
    snap.verify();
    var out = new StringBuilder();
    if (format.equals("jsonl"))
      snap.results()
          .forEach(
              (seed, r) ->
                  out.append("{\"seed\":")
                      .append(seed)
                      .append(",\"result\":")
                      .append(r.canonical())
                      .append("}\n"));
    else {
      var fields = new TreeSet<String>();
      var rows = new TreeMap<Long, Map<?, ?>>();
      snap.results()
          .forEach(
              (seed, r) -> {
                var fieldsOfRow = (Map<?, ?>) Json.parse(r.canonical());
                fieldsOfRow.keySet().forEach(k -> fields.add((String) k));
                rows.put(seed, fieldsOfRow);
              });
      out.append("seed,").append(String.join(",", fields)).append('\n');
      rows.forEach(
          (seed, row) -> {
            out.append(seed);
            for (String field : fields) out.append(',').append(cell(row.get(field)));
            out.append('\n');
          });
    }
    System.out.print(out);
  }

  private static String cell(Object value) {
    if (value == null) return "";
    if (!(value instanceof String s)) return Json.write(value);
    return '"' + s.replace("\"", "\"\"") + '"';
  }
}
