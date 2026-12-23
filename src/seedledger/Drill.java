package seedledger;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

/** Exercises actual PostgreSQL serialization and verification with disposable batch IDs. */
final class Drill {
  static void check(Ledger db) throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    for (boolean conflict : List.of(false, true)) {
      var m = new Manifest((conflict ? "conflict" : "same") + suffix, 1, List.of(7));
      db.submit(m);
      db.submit(m);
      reject(() -> db.submit(new Manifest(m.id(), 2, m.seeds())));
      var gate = new CyclicBarrier(2);
      try (var pool = Executors.newFixedThreadPool(2)) {
        List<Future<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
          int id = i;
          tasks.add(
              pool.submit(
                  () -> {
                    try (var writer = new Ledger(false)) {
                      gate.await(10, TimeUnit.SECONDS);
                      try {
                        return writer.publish(
                            m, 7, new Combat.Result(conflict ? id : 1, 10), "writer" + id, false);
                      } catch (IllegalStateException e) {
                        return "conflict";
                      }
                    }
                  }));
        }
        Set<String> outcomes = new HashSet<>();
        for (var task : tasks) outcomes.add(task.get(25, TimeUnit.SECONDS));
        if (!outcomes.equals(Set.of("accepted", conflict ? "conflict" : "replay")))
          throw new IllegalStateException("Race outcomes failed");
      }
      var snapshot = db.read(m.id());
      if (!snapshot
          .results()
          .equals(
              Map.of(
                  7,
                  db.scalar(
                      "SELECT checksum FROM attempts WHERE batch_id=? AND outcome='accepted'",
                      m.id())))) throw new IllegalStateException("Winner overwritten");
      if (conflict) reject(snapshot::verify);
      else snapshot.verify();
      System.out.println("Race verified: accepted + " + (conflict ? "conflict" : "replay"));
    }
    var wrong = new Manifest("wrong" + suffix, 1, IntStream.range(0, 100).boxed().toList());
    db.submit(wrong);
    for (int i = 0; i < 100; i++)
      db.publish(wrong, i == 99 ? 100 : i, new Combat.Result(1, 10), "fixture", false);
    reject(() -> db.read(wrong.id()).verify());
    System.out.println("Rejected 0..98 plus 100");
  }

  interface Check {
    void run() throws Exception;
  }

  private static void reject(Check check) throws Exception {
    try {
      check.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new IllegalStateException("Invalid input accepted");
  }
}
