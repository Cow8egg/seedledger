package seedledger;

import java.util.*;
import java.util.concurrent.*;

/** Exercises actual PostgreSQL serialization and verification with disposable batch IDs. */
final class Drill {
  static void check(Ledger db) throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    for (boolean conflict : List.of(false, true)) {
      String id = (conflict ? "conflict" : "same") + suffix;
      var m = batch(id, "1", "7");
      db.submit(m);
      db.submit(m);
      reject(() -> db.submit(batch(id, "2", "7")));
      var gate = new CyclicBarrier(2);
      try (var pool = Executors.newFixedThreadPool(2)) {
        List<Future<Ledger.Outcome>> tasks = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
          int n = i;
          tasks.add(
              pool.submit(
                  () -> {
                    try (var writer = new Ledger(false)) {
                      gate.await(10, TimeUnit.SECONDS);
                      return writer.publish(
                          m,
                          7,
                          Result.of(Map.of("rush_wins", conflict ? n : 1)),
                          "writer" + n,
                          Ledger.Kind.NORMAL);
                    }
                  }));
        }
        Set<Ledger.Outcome> outcomes = new HashSet<>();
        for (var task : tasks) outcomes.add(task.get(25, TimeUnit.SECONDS));
        var second = conflict ? Ledger.Outcome.CONFLICT : Ledger.Outcome.REPLAY;
        if (!outcomes.equals(Set.of(Ledger.Outcome.ACCEPTED, second)))
          throw new IllegalStateException("Race outcomes failed");
      }
      var snapshot = db.read(id);
      String winner =
          db.scalar("SELECT checksum FROM attempts WHERE batch_id=? AND outcome='accepted'", id);
      if (!snapshot.results().get(7L).checksum(m.definition(), 7).equals(winner))
        throw new IllegalStateException("Winner overwritten");
      if (conflict) reject(snapshot::verify);
      else snapshot.verify();
      System.out.println("Race verified: accepted + " + (conflict ? "conflict" : "replay"));
    }
    var wrong = batch("wrong" + suffix, "1", "0-99");
    db.submit(wrong);
    for (int i = 0; i < 100; i++)
      db.publish(
          wrong,
          i == 99 ? 100 : i,
          Result.of(Map.of("rush_wins", 1)),
          "fixture",
          Ledger.Kind.NORMAL);
    reject(() -> db.read(wrong.id()).verify());
    System.out.println("Rejected 0..98 plus 100");
  }

  private static Manifest batch(String id, String bouts, String seeds) throws Exception {
    return Builtin.DUEL.manifest(id, Map.of("bouts", bouts), "", Manifest.seeds(seeds));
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
