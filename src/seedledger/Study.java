package seedledger;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/**
 * Measures what retries do to an estimate whose true value is known. Many small experiments share
 * one pool of simulated queues, so scenarios differ only in which commits were repeated or lost.
 * Every repeat goes through the real publish path and is read back from PostgreSQL. Lost
 * acknowledgements are decided by rule, not by killing a process per seed.
 */
final class Study {
  private static final int SEEDS = 40;
  private static final long PILOT = 1_000_000_000L;

  enum Scenario {
    NO_RETRIES("no faults"),
    RANDOM("1 in 4 acks lost at random"),
    HEAVY("each ack lost with p=1/2, retried until heard"),
    BUSY_REPEATED("ack lost on the busiest quarter"),
    BUSY_KILLED("busiest quarter killed before commit");

    final String label;

    Scenario(String label) {
      this.label = label;
    }

    /** How often the seed is committed. Coins come from the seed, so the study is repeatable. */
    int commits(long seed, boolean busy) {
      var coin = new Queue.Rng(~seed);
      return switch (this) {
        case NO_RETRIES -> 1;
        case RANDOM -> coin.uniform() <= 0.25 ? 2 : 1;
        case HEAVY -> {
          int n = 1;
          while (coin.uniform() <= 0.5) n++;
          yield n;
        }
        case BUSY_REPEATED -> busy ? 2 : 1;
        case BUSY_KILLED -> busy ? 0 : 1;
      };
    }
  }

  private record Run(int commits, Stats naive, Stats ledger) {}

  static void run(int repeats, int threads) throws Exception {
    if (repeats < 2 || repeats > 10_000) throw new IllegalArgumentException("2 to 10000 repeats");
    var params = Builtin.QUEUE.complete(Map.of());
    var queue = Queue.of(params);
    double truth = queue.theory().get("mean_wait");
    // "Busy" is fixed on separate pilot seeds before any studied result is seen.
    double[] pilot =
        LongStream.range(PILOT, PILOT + 2000)
            .parallel()
            .mapToDouble(s -> queue.simulate(s).metrics().get("peak_queue"))
            .sorted()
            .toArray();
    double busy = pilot[1500];
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    System.err.printf("truth=%s busy_from_peak_queue=%.0f%n", truth, busy);
    System.out.println(
        "scenario,counting,experiments,seeds,commits,refused,mean_estimate,bias,bias_se,"
            + "coverage_95,coverage_se,mean_half_width");
    var pool = Executors.newFixedThreadPool(threads);
    var sessions = new ConcurrentLinkedQueue<Ledger>();
    try {
      for (int i = 0; i < threads; i++) sessions.add(new Ledger(false));
      for (var scenario : Scenario.values()) {
        var tasks = new ArrayList<Future<Run>>();
        for (int i = 0; i < repeats; i++) {
          int index = i;
          tasks.add(
              pool.submit(
                  () -> {
                    var db = sessions.remove();
                    try {
                      long first = (long) index * SEEDS;
                      var seeds = LongStream.range(first, first + SEEDS).boxed().toList();
                      String id = "study-" + suffix + "-" + scenario.ordinal() + "-" + index;
                      var m = Builtin.QUEUE.manifest(id, Map.of(), "", seeds);
                      return one(db, m, queue, scenario, busy);
                    } finally {
                      sessions.add(db);
                    }
                  }));
        }
        var runs = new ArrayList<Run>();
        for (var task : tasks) runs.add(task.get());
        summarize(scenario, "every commit", runs, Run::naive, truth);
        summarize(scenario, "ledger", runs, Run::ledger, truth);
      }
    } finally {
      pool.shutdownNow();
      for (var db : sessions) db.close();
    }
  }

  private static Run one(Ledger db, Manifest m, Queue queue, Scenario scenario, double busy)
      throws Exception {
    db.submit(m);
    for (long seed : m.seeds()) {
      var result = queue.simulate(seed);
      int times = scenario.commits(seed, result.metrics().get("peak_queue") >= busy);
      if (times == 0) db.fail(m.id(), seed, "study", "killed before commit");
      for (int n = 0; n < times; n++) db.publish(m, seed, result, "study-" + n, Ledger.Kind.NORMAL);
    }
    var snap = db.read(m.id());
    int commits = snap.commits().values().stream().mapToInt(Integer::intValue).sum();
    Stats ledger = null;
    try {
      snap.verify();
      ledger = Stats.of(snap.values("mean_wait", false));
    } catch (IllegalStateException refused) {
      // An incomplete batch yields no estimate rather than a biased one.
    }
    return new Run(commits, Stats.of(snap.values("mean_wait", true)), ledger);
  }

  private static void summarize(
      Scenario scenario,
      String counting,
      List<Run> runs,
      java.util.function.Function<Run, Stats> view,
      double truth) {
    var given = runs.stream().map(view).filter(Objects::nonNull).toList();
    long commits = runs.stream().mapToLong(Run::commits).sum();
    String head =
        String.join(
            ",",
            scenario.label.replace(",", ";"),
            counting,
            "" + runs.size(),
            "" + SEEDS,
            "" + commits,
            "" + (runs.size() - given.size()));
    // Averaging only the few complete batches would itself be a survivors-only estimate.
    if (given.size() < runs.size()) {
      System.out.println(head + ",,,,,,");
      return;
    }
    var means = Stats.of(given.stream().map(Stats::mean).toList());
    double covered = (double) given.stream().filter(s -> s.covers(truth)).count() / given.size();
    double half = given.stream().mapToDouble(Stats::half).average().orElseThrow();
    System.out.printf(
        Locale.ROOT,
        "%s,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
        head,
        means.mean(),
        means.mean() - truth,
        means.sd() / Math.sqrt(means.n()),
        covered,
        Math.sqrt(covered * (1 - covered) / given.size()),
        half);
  }
}
