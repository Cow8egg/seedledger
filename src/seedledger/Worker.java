package seedledger;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Executes seeds and publishes each result in its own transaction. */
final class Worker {
  /** Asks for an abrupt death right after a commit, before anyone hears about it. */
  interface Fault extends BiPredicate<Long, Result> {
    Fault NONE = (seed, result) -> false;

    static Fault parse(String afterSeed, String condition) {
      if (afterSeed != null && condition != null)
        throw new IllegalArgumentException("Choose --crash-after or --crash-if");
      if (afterSeed != null) {
        long chosen = Long.parseLong(afterSeed);
        return (seed, result) -> seed == chosen;
      }
      if (condition == null) return NONE;
      String[] parts = condition.split(">=");
      if (parts.length != 2) throw new IllegalArgumentException("--crash-if needs FIELD>=NUMBER");
      double limit = Double.parseDouble(parts[1]);
      return (seed, result) ->
          result.metrics().getOrDefault(parts[0], Double.NEGATIVE_INFINITY) >= limit;
    }
  }

  static final int INJECTED_CRASH = 37;
  private final Manifest m;
  private final Workload workload;
  private final Fault fault;
  private final AtomicInteger done = new AtomicInteger(),
      failed = new AtomicInteger(),
      conflicts = new AtomicInteger();

  Worker(Manifest m, Workload workload, Fault fault) {
    this.m = m;
    this.workload = workload;
    this.fault = fault;
  }

  /** One slice in order, as one pod of an Indexed Job does. */
  int slice(Ledger db, List<Long> seeds, String name) throws Exception {
    db.start(m.id(), name);
    for (long seed : seeds) one(db, seed, name, false);
    return code();
  }

  /** All seeds without a result on a local pool, then a sample again to catch nondeterminism. */
  int pool(Set<Long> finished, int threads, int recheck) throws Exception {
    var pending = new ConcurrentLinkedQueue<>(m.seeds());
    pending.removeAll(finished);
    int total = pending.size();
    System.err.printf("%d of %d seeds to run on %d workers%n", total, m.seeds().size(), threads);
    var ticker = Executors.newSingleThreadScheduledExecutor();
    ticker.scheduleAtFixedRate(
        () -> System.err.printf("%d/%d done, %d failed%n", done.get(), total, failed.get()),
        5,
        5,
        TimeUnit.SECONDS);
    try {
      drain(pending, threads, false);
      drain(new ConcurrentLinkedQueue<>(sample(m.seeds(), recheck)), threads, true);
    } finally {
      ticker.shutdownNow();
    }
    return code();
  }

  /** Evenly spread, so the first, last and middle of the range are covered. */
  static List<Long> sample(List<Long> seeds, int size) {
    if (size < 0) throw new IllegalArgumentException("--recheck must not be negative");
    if (size >= seeds.size()) return seeds;
    var out = new ArrayList<Long>();
    for (int i = 0; i < size; i++)
      out.add(seeds.get(size == 1 ? 0 : (int) ((long) i * (seeds.size() - 1) / (size - 1))));
    return out;
  }

  private void drain(java.util.Queue<Long> seeds, int threads, boolean recheck) throws Exception {
    if (seeds.isEmpty()) return;
    String prefix = UUID.randomUUID().toString();
    var pool = Executors.newFixedThreadPool(threads);
    try {
      var tasks = new ExecutorCompletionService<Void>(pool);
      for (int i = 0; i < threads; i++) {
        String name = prefix + "-" + i;
        tasks.submit(
            () -> {
              try (var db = new Ledger(false)) {
                db.start(m.id(), name);
                for (Long seed; (seed = seeds.poll()) != null; ) one(db, seed, name, recheck);
                return null;
              }
            });
      }
      for (int i = 0; i < threads; i++) tasks.take().get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception cause) throw cause;
      throw e;
    } finally {
      pool.shutdownNow();
    }
  }

  private void one(Ledger db, long seed, String name, boolean recheck) throws Exception {
    Result result;
    try {
      result = workload.run(seed);
    } catch (Workload.Failure e) {
      db.fail(m.id(), seed, name, e.getMessage());
      if (failed.getAndIncrement() < 3)
        System.err.println("Seed " + seed + " failed: " + e.getMessage());
      return;
    }
    workload.checkUnchanged();
    boolean crash = !recheck && fault.test(seed, result);
    var kind = recheck ? Ledger.Kind.RECHECK : crash ? Ledger.Kind.CRASH : Ledger.Kind.NORMAL;
    var outcome = db.publish(m, seed, result, name, kind);
    // No close, no flush, no goodbye. The commit stands, the caller never learns of it.
    if (crash && outcome == Ledger.Outcome.ACCEPTED) Runtime.getRuntime().halt(INJECTED_CRASH);
    done.incrementAndGet();
    if (outcome == Ledger.Outcome.CONFLICT && conflicts.getAndIncrement() < 3)
      System.err.println(
          "Conflict on seed " + seed + ": the same code and seed gave a different result");
  }

  private int code() {
    return conflicts.get() > 0 ? Main.CONFLICT : failed.get() > 0 ? 1 : 0;
  }
}
