package seedledger;

import java.io.IOException;
import java.util.*;

/** A deterministic function from seed to result. Everything else about a batch is bookkeeping. */
interface Workload {
  Result run(long seed) throws Failure, InterruptedException;

  /** Throws if the code no longer matches the manifest. Called before every commit. */
  default void checkUnchanged() throws IOException {}

  /** An execution that ended without a usable result. */
  final class Failure extends Exception {
    private static final long serialVersionUID = 1;

    Failure(String reason) {
      super(reason);
    }
  }

  /** Opens the workload a manifest describes, refusing code that differs from what it binds. */
  static Workload open(Manifest m, int timeoutSeconds) throws IOException {
    return m.command().isEmpty()
        ? Builtin.open(m)
        : new Command(m.command(), m.params(), m.code(), timeoutSeconds);
  }

  static void requireSame(Map<String, String> bound, Map<String, String> actual) {
    if (bound.equals(actual)) return;
    var changed = new TreeSet<String>();
    bound.forEach(
        (name, hash) -> {
          if (!hash.equals(actual.get(name))) changed.add(name);
        });
    actual.keySet().stream().filter(name -> !bound.containsKey(name)).forEach(changed::add);
    throw new IllegalStateException(
        "Refusing to run: this code differs from the submitted manifest ("
            + String.join(", ", changed)
            + "). Submit a new batch for new code.");
  }
}
