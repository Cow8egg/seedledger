package seedledger;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;

/** Checks the simulator against closed-form results it does not use. */
class QueueTest {
  private static Queue queue(String... pairs) {
    var given = new HashMap<String, String>();
    for (int i = 0; i < pairs.length; i += 2) given.put(pairs[i], pairs[i + 1]);
    return Queue.of(Builtin.QUEUE.complete(given));
  }

  @Test
  void theoryMatchesTextbookValues() {
    assertEquals(4, queue().theory().get("mean_wait"), 1e-12);
    assertEquals(2, queue("service", "deterministic").theory().get("mean_wait"), 1e-12);
    // Two servers at 75% load: P(wait) = 9/14 and Wq = 9/7 by direct summation of the chain.
    var two = queue("arrival_rate", "1.5", "servers", "2").theory();
    assertEquals(9.0 / 14, two.get("delayed"), 1e-12);
    assertEquals(9.0 / 7, two.get("mean_wait"), 1e-12);
    assertTrue(queue("servers", "2", "service", "deterministic").theory().isEmpty());
  }

  @Test
  void simulationAgreesWithTheory() {
    var cases =
        List.of(
            queue(),
            queue("arrival_rate", "3.2", "servers", "4"),
            queue("service", "deterministic"),
            queue("service", "lognormal", "cv", "2", "arrival_rate", "0.5"));
    for (var q : cases) {
      var runs = LongStream.range(0, 2000).parallel().mapToObj(q::simulate).toList();
      for (String metric : List.of("mean_wait", "delayed")) {
        var s = Stats.of(runs.stream().map(r -> r.metrics().get(metric)).toList());
        double z = (s.mean() - q.theory().get(metric)) / (s.sd() / Math.sqrt(s.n()));
        System.out.printf(
            Locale.ROOT, "%s %s z=%.2f mean=%.4f%n", q.service(), metric, z, s.mean());
        // Eight looks at fixed seeds. A bias of four standard errors would be a bug.
        assertTrue(Math.abs(z) < 4, q + " " + metric + " z=" + z);
      }
    }
  }

  @Test
  void waitsFollowLindleyRecursion() {
    // Recomputes the single-server case with the classic recursion instead of server free times.
    var q = queue("customers", "500", "warmup", "0");
    var rng = new Queue.Rng(11);
    double wait = 0, service = 0, sum = 0;
    for (int i = 0; i < 500; i++) {
      double gap = rng.exponential() / 0.8;
      wait = i == 0 ? 0 : Math.max(0, wait + service - gap);
      service = rng.exponential();
      sum += wait;
    }
    assertEquals(sum / 500, q.simulate(11).metrics().get("mean_wait"), 1e-9);
  }

  @Test
  void rejectsUnstableOrIneffectiveParameters() {
    assertThrows(IllegalArgumentException.class, () -> queue("arrival_rate", "1"));
    assertThrows(IllegalArgumentException.class, () -> queue("cv", "2"));
    assertThrows(IllegalArgumentException.class, () -> queue("typo", "2"));
    assertThrows(IllegalArgumentException.class, () -> queue("servers", "1.5"));
    assertThrows(IllegalArgumentException.class, () -> queue("arrival_rate", "NaN"));
  }

  @Test
  void studentQuantiles() {
    assertEquals(12.7062, Stats.t95(1), 1e-4);
    assertEquals(2.262157, Stats.t95(9), 1e-6);
    assertEquals(2.022691, Stats.t95(39), 1e-6);
    assertEquals(1.984217, Stats.t95(99), 1e-6);
    assertEquals(1.959964, Stats.t95(10_000_000), 1e-5);
    var s = Stats.of(List.of(1.0, 2.0, 3.0, 4.0));
    assertEquals(2.5, s.mean(), 1e-12);
    assertEquals(3.182446 * Math.sqrt(5.0 / 3) / 2, s.half(), 1e-6);
  }
}
