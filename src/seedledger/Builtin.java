package seedledger;

import java.io.IOException;
import java.util.*;

/** Bundled workloads. They run inside the worker, identified by the hash of their class files. */
enum Builtin {
  DUEL("duel-1", Combat.class) {
    @Override
    SortedMap<String, String> complete(Map<String, String> given) {
      return defaults(given, Map.of("bouts", "2000"));
    }

    @Override
    Workload create(Map<String, String> params) {
      int bouts = integer(params, "bouts", 1, 100_000);
      return seed -> {
        if (seed > Integer.MAX_VALUE) throw new Workload.Failure("duel seeds are 32-bit");
        return Combat.simulate((int) seed, bouts).result();
      };
    }
  },
  QUEUE("queue-1", Queue.class, Queue.Rng.class) {
    @Override
    SortedMap<String, String> complete(Map<String, String> given) {
      var base = new HashMap<>(Queue.DEFAULTS);
      if ("lognormal".equals(given.get("service"))) base.put("cv", "1");
      return defaults(given, base);
    }

    @Override
    Workload create(Map<String, String> params) {
      return Queue.of(params)::simulate;
    }
  };

  final String version;
  private final List<Class<?>> classes;

  Builtin(String version, Class<?>... classes) {
    this.version = version;
    this.classes = List.of(classes);
  }

  abstract SortedMap<String, String> complete(Map<String, String> given);

  abstract Workload create(Map<String, String> params);

  static Builtin named(String name) {
    for (var b : values()) if (b.name().equalsIgnoreCase(name)) return b;
    throw new IllegalArgumentException("Bundled workloads are duel and queue");
  }

  Manifest manifest(String id, Map<String, String> given, String image, List<Long> seeds)
      throws IOException {
    var params = complete(given);
    create(params);
    return new Manifest(
        id, name().toLowerCase(Locale.ROOT), version, List.of(), params, code(), image, seeds);
  }

  static Workload open(Manifest m) throws IOException {
    var builtin = named(m.workload());
    Workload.requireSame(m.code(), builtin.code());
    return builtin.create(m.params());
  }

  private SortedMap<String, String> code() throws IOException {
    var out = new TreeMap<String, String>();
    for (var type : classes) {
      String file = type.getName().replaceFirst(".*\\.", "") + ".class";
      try (var in = type.getResourceAsStream(file)) {
        out.put(file, Hash.of(Objects.requireNonNull(in).readAllBytes()));
      }
    }
    return out;
  }

  private static SortedMap<String, String> defaults(
      Map<String, String> given, Map<String, String> base) {
    var out = new TreeMap<>(base);
    given.forEach(
        (key, value) -> {
          if (!base.containsKey(key))
            throw new IllegalArgumentException(
                "Unknown parameter " + key + ", expected one of " + new TreeSet<>(base.keySet()));
          out.put(key, value);
        });
    return out;
  }

  static int integer(Map<String, String> params, String key, int low, int high) {
    double value = number(params, key, low, high);
    if (value != Math.rint(value)) throw new IllegalArgumentException(key + " must be whole");
    return (int) value;
  }

  static double number(Map<String, String> params, String key, double low, double high) {
    double value;
    try {
      value = Double.parseDouble(params.get(key));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(key + " must be a number");
    }
    if (!(value >= low && value <= high))
      throw new IllegalArgumentException(key + " must be between " + low + " and " + high);
    return value;
  }
}
