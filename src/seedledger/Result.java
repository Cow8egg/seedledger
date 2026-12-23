package seedledger;

import java.util.*;

/** One seed's outcome: a flat JSON object of named numbers, strings or booleans. */
record Result(String canonical, Map<String, Double> metrics) {
  static final int MAX_BYTES = 65536;

  static Result of(Map<String, ?> values) {
    if (values.isEmpty() || values.size() > 64)
      throw new IllegalArgumentException("A result needs 1 to 64 fields");
    var metrics = new TreeMap<String, Double>();
    values.forEach(
        (key, value) -> {
          if (!key.matches("[A-Za-z][A-Za-z0-9_.-]{0,62}"))
            throw new IllegalArgumentException("Unusable result field name");
          if (value instanceof Map || value instanceof List)
            throw new IllegalArgumentException("Result field " + key + " must not be nested");
          if (value instanceof Number number) {
            if (!Double.isFinite(number.doubleValue()))
              throw new IllegalArgumentException("Result field " + key + " is not finite");
            metrics.put(key, number.doubleValue());
          }
        });
    return new Result(Json.write(values), Collections.unmodifiableMap(metrics));
  }

  static Result parse(String text) {
    if (!(Json.parse(text) instanceof Map<?, ?> map))
      throw new IllegalArgumentException("Expected one JSON object");
    var values = new TreeMap<String, Object>();
    map.forEach((key, value) -> values.put((String) key, value));
    return of(values);
  }

  /** Binds the outcome to the exact code, parameters and seed that produced it. */
  String checksum(String definition, long seed) {
    return Hash.of(definition + "|" + seed + "|" + canonical);
  }
}
