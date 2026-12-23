package seedledger;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ContractTest {
  private final Manifest manifest =
      new Manifest("test", 2000, IntStream.range(0, 100).boxed().toList());

  @Test
  void fixedExperiment() {
    var results = new HashMap<Integer, String>();
    for (int seed : manifest.seeds()) {
      var result = Combat.simulate(seed, 2000);
      assertTrue(result.rounds() > 0 && result.rounds() <= 80000);
      results.put(seed, result.digest(seed, 2000));
    }
    assertEquals(
        "94062a33a33e81148e2110d1a0ff165758dbda6cf7c9329376e03979f983ef32",
        manifest.verify(results, 0));
    assertThrows(IllegalStateException.class, () -> manifest.verify(results, 1));
    results.put(100, results.remove(99));
    assertThrows(IllegalStateException.class, () -> manifest.verify(results, 0));
  }

  @Test
  void digestsBindResultAndSeed() {
    var r = new Combat.Result(2, 20);
    assertNotEquals(r.digest(1, 2), new Combat.Result(1, 20).digest(1, 2));
    assertNotEquals(r.digest(1, 2), new Combat.Result(2, 21).digest(1, 2));
    assertNotEquals(r.digest(1, 2), r.digest(2, 2));
    assertNotEquals(r.digest(1, 2), r.digest(1, 3));
  }

  @Test
  void unevenShards() {
    for (int workers = 1; workers <= 8; workers++) {
      var all = new ArrayList<Integer>();
      for (int i = 0; i < workers; i++) all.addAll(manifest.partition(i, workers));
      assertEquals(manifest.seeds(), all);
    }
    assertThrows(IllegalArgumentException.class, () -> manifest.partition(1, 1));
    assertThrows(IllegalArgumentException.class, () -> manifest.partition(0, 9));
  }

  @Test
  void validation() {
    String line = manifest.serialize();
    assertEquals(manifest, Manifest.parse(line));
    for (String invalid :
        List.of(
            line.replace("duel-1", "unknown"),
            line.replace("2000", "3000"),
            line + ",0",
            line + ",-1",
            line + ",",
            line.repeat(1000))) {
      assertThrows(IllegalArgumentException.class, () -> Manifest.parse(invalid));
    }
  }

  @Test
  void verificationRequiresSameScientificResults() {
    var left = new Ledger.Snapshot(new Manifest("a", 1, List.of(1)), Map.of(1, "a"), 0, 1);
    var right = new Ledger.Snapshot(new Manifest("b", 1, List.of(1)), Map.of(1, "b"), 0, 1);
    assertThrows(IllegalStateException.class, () -> left.compare(right));
  }
}
