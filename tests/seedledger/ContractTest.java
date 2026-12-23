package seedledger;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;

class ContractTest {
  private final Manifest manifest = duel("test", 2000, "0-99");

  static Manifest duel(String id, int bouts, String seeds) {
    try {
      return Builtin.DUEL.manifest(id, Map.of("bouts", "" + bouts), "", Manifest.seeds(seeds));
    } catch (java.io.IOException e) {
      throw new AssertionError(e);
    }
  }

  static Result value(double x) {
    return Result.of(Map.of("x", x));
  }

  @Test
  void fixedExperiment() {
    var results = new HashMap<Long, Result>();
    int wins = 0;
    for (long seed : manifest.seeds()) {
      var outcome = Combat.simulate((int) seed, 2000);
      assertTrue(outcome.rounds() > 0 && outcome.rounds() <= 80000);
      wins += outcome.rushWins();
      results.put(seed, outcome.result());
    }
    assertEquals(134343, wins);
    assertEquals(
        "d0a279dac1cb0305eb8b8c0decf74e2d0fe93a4860d0472142a7af8293cfef6b",
        manifest.verify(results, 0));
    assertThrows(Manifest.Conflict.class, () -> manifest.verify(results, 1));
    results.put(100L, results.remove(99L));
    assertThrows(IllegalStateException.class, () -> manifest.verify(results, 0));
    results.put(99L, results.get(100L));
    assertThrows(IllegalStateException.class, () -> manifest.verify(results, 0));
  }

  @Test
  void checksumBindsCodeResultAndSeed() {
    var r = value(2);
    String definition = manifest.definition();
    assertNotEquals(r.checksum(definition, 1), value(1).checksum(definition, 1));
    assertNotEquals(r.checksum(definition, 1), r.checksum(definition, 2));
    assertNotEquals(r.checksum(definition, 1), r.checksum(duel("test", 3, "0-99").definition(), 1));
  }

  @Test
  void definitionChangesWithEveryPartOfTheIdentity() {
    String hash = Hash.of("a"), pin = "app@sha256:" + hash;
    var base = List.of("sim", "1", "python3 {seed}", "2", hash, "");
    var seen = new HashSet<String>();
    seen.add(identity(base).definition());
    var changes = List.of("other", "2", "python4 {seed}", "3", Hash.of("b"), pin);
    for (int i = 0; i < base.size(); i++) {
      var changed = new ArrayList<>(base);
      changed.set(i, changes.get(i));
      assertTrue(seen.add(identity(changed).definition()), "field " + i);
    }
  }

  private static Manifest identity(List<String> f) {
    return new Manifest(
        "id",
        f.get(0),
        f.get(1),
        List.of(f.get(2).split(" ")),
        new TreeMap<>(Map.of("p", f.get(3))),
        new TreeMap<>(Map.of("sim.py", f.get(4))),
        f.get(5),
        List.of(1L));
  }

  @Test
  void unevenShards() {
    for (int workers = 1; workers <= 100; workers++) {
      var all = new ArrayList<Long>();
      for (int i = 0; i < workers; i++) {
        assertFalse(manifest.partition(i, workers).isEmpty());
        all.addAll(manifest.partition(i, workers));
      }
      assertEquals(manifest.seeds(), all);
    }
    assertThrows(IllegalArgumentException.class, () -> manifest.partition(1, 1));
    assertThrows(IllegalArgumentException.class, () -> manifest.partition(0, 101));
  }

  @Test
  void manifestRoundTripAndValidation() {
    String line = manifest.serialize();
    assertEquals(manifest, Manifest.parse(line));
    assertEquals(line, Manifest.parse(line).serialize());
    for (String invalid :
        List.of(
            line.replace("0-99", "0-99,5"),
            line.replace("0-99", "0-99,-1"),
            line.replace("0-99", "0-99,"),
            line.replace("0-99", "0-200000"),
            line.replace("\"image\":\"\"", "\"image\":\"app:latest\""),
            line.replace("\"image\"", "\"picture\""),
            line.replace("test", "Test"),
            line + line,
            " ".repeat(1 << 21))) {
      assertThrows(IllegalArgumentException.class, () -> Manifest.parse(invalid), invalid);
    }
    assertEquals("1,3-5,9", Manifest.ranges(Manifest.seeds("9,3-5,1").stream().sorted().toList()));
  }

  @Test
  void compareNeedsSameExperimentAndSameResults() {
    var a = new Ledger.Snapshot(duel("a", 1, "1"), Map.of(1L, value(1)), Map.of(), 0);
    var same = new Ledger.Snapshot(duel("b", 1, "1"), Map.of(1L, value(1)), Map.of(), 0);
    var other = new Ledger.Snapshot(duel("b", 1, "1"), Map.of(1L, value(2)), Map.of(), 0);
    var parameters = new Ledger.Snapshot(duel("b", 2, "1"), Map.of(1L, value(1)), Map.of(), 0);
    assertTrue(a.compare(same, false).startsWith("MATCH seeds=1 "));
    assertThrows(IllegalStateException.class, () -> a.compare(other, false));
    assertThrows(IllegalStateException.class, () -> a.compare(parameters, false));
    assertThrows(IllegalStateException.class, () -> a.compare(parameters, true));
    var m = a.manifest();
    var rebuilt =
        new Manifest(
            "b",
            m.workload(),
            m.version(),
            m.command(),
            m.params(),
            new TreeMap<>(Map.of("Combat.class", Hash.of("new"))),
            "",
            m.seeds());
    var refactored = new Ledger.Snapshot(rebuilt, Map.of(1L, value(1)), Map.of(), 0);
    assertThrows(IllegalStateException.class, () -> a.compare(refactored, false));
    assertTrue(a.compare(refactored, true).startsWith("MATCH"));
  }

  @Test
  void canonicalResults() {
    assertEquals(
        "{\"a\":100,\"b\":0.1}", Result.parse(" { \"b\" : 1e-1, \"a\":1.0E2 } ").canonical());
    assertEquals(Result.parse("{\"a\":-0.0}"), Result.parse("{\"a\":0}"));
    assertNotEquals(
        Result.parse("{\"a\":9007199254740993}").canonical(),
        Result.parse("{\"a\":9007199254740992}").canonical());
    for (String invalid :
        List.of(
            "",
            "7",
            "[1]",
            "{}",
            "{\"a\":NaN}",
            "{\"a\":Infinity}",
            "{\"a\":null}",
            "{\"a\":01}",
            "{\"a\":1e999}",
            "{\"a\":1,\"a\":1}",
            "{\"a\":{\"b\":1}}",
            "{\"a\":1} trailing",
            "{\"a\":\"open}",
            "[".repeat(100000)))
      assertThrows(IllegalArgumentException.class, () -> Result.parse(invalid), invalid);
  }

  @Test
  void argumentsAreNeverSplitOrInterpreted() throws Exception {
    var template = List.of("sh", "-c", "exit 0", "x={rate}/{seed}", "{\"json\":1}");
    var params = Map.of("rate", "1; rm -rf $HOME `id` $1");
    var command = new Command(template, params, Command.code(template, params, List.of()), 5);
    assertEquals(
        List.of("sh", "-c", "exit 0", "x=1; rm -rf $HOME `id` $1/42", "{\"json\":1}"),
        command.arguments(42));
    for (var bad : List.of(List.of("sh", "-c", "x"), List.of("sh", "{seed}", "{typo}")))
      assertThrows(IllegalArgumentException.class, () -> Command.code(bad, Map.of(), List.of()));
    assertThrows(
        IllegalStateException.class,
        () -> new Command(template, params, Map.of("sh", Hash.of("another shell")), 5));
  }

  @Test
  void kubernetesJobIsLockedDown() {
    var options =
        new JobSpec.Options("app:1", "Never", "db", "5432", "lab", "pass", 4, 60, List.of());
    var job = (Map<?, ?>) Json.parse(JobSpec.render(manifest, options));
    var pod = (Map<?, ?>) at(job, "spec", "template", "spec");
    assertEquals(false, pod.get("automountServiceAccountToken"));
    assertEquals("Never", pod.get("restartPolicy"));
    assertEquals(true, at(pod, "securityContext", "runAsNonRoot"));
    assertEquals(
        List.of("pass", "tmp"),
        ((List<?>) pod.get("volumes")).stream().map(v -> ((Map<?, ?>) v).get("name")).toList());
    var container = (Map<?, ?>) ((List<?>) pod.get("containers")).get(0);
    assertEquals("1", at(container, "resources", "limits", "cpu"));
    assertEquals(false, at(container, "securityContext", "allowPrivilegeEscalation"));
    assertEquals(true, at(container, "securityContext", "readOnlyRootFilesystem"));
    assertEquals(List.of("ALL"), at(container, "securityContext", "capabilities", "drop"));
    var env = Json.write(container.get("env"));
    assertTrue(env.contains(Ledger.ROLE) && !env.contains("PGPASSWORD"));
  }

  private static Object at(Object from, String... keys) {
    for (String key : keys) from = ((Map<?, ?>) from).get(key);
    return from;
  }

  @Test
  void repeatedCommitsOnlyEnterTheNaiveView() {
    var m = duel("a", 1, "1-3");
    var results = new TreeMap<>(Map.of(1L, value(1), 2L, value(2), 3L, value(6)));
    var snap = new Ledger.Snapshot(m, results, Map.of(1L, 1, 2L, 1, 3L, 3), 0);
    assertEquals(3, Stats.of(snap.values("x", false)).mean(), 1e-12);
    assertEquals(4.2, Stats.of(snap.values("x", true)).mean(), 1e-12);
  }

  @Test
  void rechecksCoverBothEnds() {
    assertEquals(List.of(0L, 49L, 99L), Worker.sample(manifest.seeds(), 3));
    assertEquals(List.of(0L), Worker.sample(manifest.seeds(), 1));
    assertEquals(manifest.seeds(), Worker.sample(manifest.seeds(), 1000));
  }
}
