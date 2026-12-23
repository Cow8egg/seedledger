package seedledger;

import java.io.*;
import java.sql.*;
import java.util.*;
import java.util.stream.IntStream;

/** Command-line client and Indexed Job entry point. */
public final class Main {
  private Main() {}

  /**
   * Submit one manifest from stdin, execute a shard, or report ledger state. Operational failures
   * exit 1, bad commands exit 2, the post-commit drill exits 37.
   *
   * @param args command and arguments as described by help
   */
  public static void main(String[] args) {
    try {
      System.exit(run(args));
    } catch (IllegalStateException e) {
      System.err.println(e.getMessage());
      System.exit(1);
    } catch (IllegalArgumentException e) {
      System.err.println(
          "Invalid manifest or argument. Check format, version, checksum and distinct seeds.");
      System.exit(2);
    } catch (SQLException e) {
      System.err.println(
          "PostgreSQL failure SQLSTATE="
              + e.getSQLState()
              + "; check endpoints and authentication");
      System.exit(1);
    } catch (Exception e) {
      System.err.println("Operation failed: " + e.getClass().getSimpleName());
      System.exit(1);
    }
  }

  private static Ledger connect(boolean setup) throws Exception {
    // CoreDNS and the new Service can lag the database readiness probe.
    for (int attempt = 0; ; attempt++) {
      try {
        return new Ledger(setup);
      } catch (SQLException e) {
        if (!setup || attempt >= 4 || !"08001".equals(e.getSQLState())) throw e;
        Thread.sleep(1500);
      }
    }
  }

  private static int run(String[] a) throws Exception {
    int length =
        switch (a.length == 0 ? "" : a[0]) {
          case "init", "submit", "race" -> 1;
          case "inspect", "trace" -> 2;
          case "compare" -> 3;
          case "manifest", "work" -> 4;
          default -> 0;
        };
    if (length == 0 || length != a.length) {
      System.out.println(
          "manifest ID COUNT BOUTS | submit < file | inspect ID | compare A B | trace ID | work ID"
              + " SHARDS normal|crash | init | race");
      return a.length == 1 && a[0].equals("help") ? 0 : 2;
    }
    if (a[0].equals("manifest")) {
      int count = Integer.parseInt(a[2]);
      if (count > 10000) throw new IllegalArgumentException();
      System.out.println(
          new Manifest(a[1], Integer.parseInt(a[3]), IntStream.range(0, count).boxed().toList())
              .serialize());
      return 0;
    }
    try (var ledger = connect(a[0].equals("init"))) {
      switch (a[0]) {
        case "init" -> ledger.init();
        case "submit" ->
            ledger.submit(
                Manifest.parse(
                    new String(
                        System.in.readNBytes(120001), java.nio.charset.StandardCharsets.US_ASCII)));
        case "inspect" -> ledger.inspect(a[1]);
        case "trace" -> ledger.trace(a[1]);
        case "compare" -> ledger.read(a[1]).compare(ledger.read(a[2]));
        case "race" -> Drill.check(ledger);
        case "work" -> {
          if (!Set.of("normal", "crash").contains(a[3])) throw new IllegalArgumentException();
          Manifest m = ledger.manifest(a[1]);
          String worker = System.getenv().getOrDefault("POD_UID", UUID.randomUUID().toString());
          int index = Integer.parseInt(System.getenv().getOrDefault("JOB_COMPLETION_INDEX", "0"));
          var shard = m.partition(index, Integer.parseInt(a[2]));
          ledger.start(m.id(), worker);
          for (int seed : shard) {
            var result = Combat.simulate(seed, m.bouts());
            if (ledger.publish(m, seed, result, worker, a[3].equals("crash")).equals("crash"))
              return 37;
          }
        }
        default -> throw new AssertionError();
      }
    }
    return 0;
  }
}
