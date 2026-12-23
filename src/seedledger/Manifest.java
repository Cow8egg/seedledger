package seedledger;

import java.util.*;

/**
 * One immutable experiment. The definition (code, version, command, parameters, image) decides what
 * a seed means. Seeds are a sorted set, independent of how work is split.
 */
record Manifest(
    String id,
    String workload,
    String version,
    List<String> command,
    SortedMap<String, String> params,
    SortedMap<String, String> code,
    String image,
    List<Long> seeds) {
  static final int MAX_SEEDS = 100_000;
  private static final Set<String> FIELDS =
      Set.of("id", "workload", "version", "command", "params", "code", "image", "seeds");

  Manifest {
    if (!id.matches("[a-z][a-z0-9-]{0,30}"))
      throw new IllegalArgumentException(
          "Batch id needs 1 to 31 lowercase letters, digits or hyphens, starting with a letter");
    if (!workload.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}")
        || !version.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,62}"))
      throw new IllegalArgumentException("Unusable workload name or version");
    if (code.isEmpty() || !code.values().stream().allMatch(h -> h.matches("[0-9a-f]{64}")))
      throw new IllegalArgumentException("A manifest must bind at least one SHA-256 of its code");
    if (!image.isEmpty() && !image.matches("[^\\s@]+@sha256:[0-9a-f]{64}"))
      throw new IllegalArgumentException("Image must be pinned as name@sha256:digest");
    if (seeds.isEmpty() || seeds.size() > MAX_SEEDS)
      throw new IllegalArgumentException("A batch needs 1 to " + MAX_SEEDS + " seeds");
    var sorted = new TreeSet<>(seeds);
    if (sorted.first() < 0 || sorted.size() != seeds.size())
      throw new IllegalArgumentException("Seeds must be distinct and nonnegative");
    seeds = List.copyOf(sorted);
    command = List.copyOf(command);
    params = Collections.unmodifiableSortedMap(new TreeMap<>(params));
    code = Collections.unmodifiableSortedMap(new TreeMap<>(code));
  }

  private Map<String, Object> identity() {
    return new TreeMap<>(
        Map.of(
            "workload", workload,
            "version", version,
            "command", command,
            "params", params,
            "code", code,
            "image", image));
  }

  /** Changes with any byte of bound code, any parameter, the command, version or image. */
  String definition() {
    return Hash.of(Json.write(identity()));
  }

  String serialize() {
    var all = identity();
    all.put("id", id);
    all.put("seeds", ranges(seeds));
    return Json.write(all);
  }

  static Manifest parse(String text) {
    if (text.length() > 1 << 20) throw new IllegalArgumentException("Manifest too long");
    if (!(Json.parse(text) instanceof Map<?, ?> m) || !m.keySet().equals(FIELDS))
      throw new IllegalArgumentException("A manifest needs exactly the fields " + FIELDS);
    if (!(m.get("command") instanceof List<?> command))
      throw new IllegalArgumentException("Manifest command must be a list");
    return new Manifest(
        text(m.get("id")),
        text(m.get("workload")),
        text(m.get("version")),
        command.stream().map(Manifest::text).toList(),
        strings(m.get("params")),
        strings(m.get("code")),
        text(m.get("image")),
        seeds(text(m.get("seeds"))));
  }

  private static String text(Object value) {
    if (value instanceof String s) return s;
    throw new IllegalArgumentException("Manifest fields must be text");
  }

  private static SortedMap<String, String> strings(Object value) {
    if (!(value instanceof Map<?, ?> map))
      throw new IllegalArgumentException("Manifest params and code must be objects");
    var out = new TreeMap<String, String>();
    map.forEach((k, v) -> out.put((String) k, text(v)));
    return out;
  }

  /** Reads 0-99,200,300-310. Overlaps are rejected rather than merged. */
  static List<Long> seeds(String spec) {
    if (!spec.matches("[0-9]{1,18}(-[0-9]{1,18})?(,[0-9]{1,18}(-[0-9]{1,18})?)*"))
      throw new IllegalArgumentException("Seeds look like 0-99 or 3,5,10-20");
    var out = new ArrayList<Long>();
    for (String part : spec.split(",")) {
      String[] ends = part.split("-");
      long first = Long.parseLong(ends[0]), last = Long.parseLong(ends[ends.length - 1]);
      if (last < first || last - first >= MAX_SEEDS - out.size())
        throw new IllegalArgumentException("Bad range or more than " + MAX_SEEDS + " seeds");
      for (long s = first; s <= last; s++) out.add(s);
    }
    return out;
  }

  static String ranges(Collection<Long> sorted) {
    var out = new StringJoiner(",");
    long first = -1, last = -2;
    for (long s : sorted) {
      if (s != last + 1) {
        if (first >= 0) out.add(first == last ? "" + first : first + "-" + last);
        first = s;
      }
      last = s;
    }
    if (first >= 0) out.add(first == last ? "" + first : first + "-" + last);
    return out.toString();
  }

  List<Long> partition(int index, int total) {
    if (total < 1 || total > seeds.size() || index < 0 || index >= total)
      throw new IllegalArgumentException("Need 0 <= index < shards <= number of seeds");
    long n = seeds.size();
    return seeds.subList((int) (n * index / total), (int) (n * (index + 1) / total));
  }

  /** Digest of what was measured, not of where or by which build. */
  String verify(Map<Long, Result> results, int conflicts) {
    if (conflicts != 0)
      throw new Conflict(conflicts + " conflicting result(s): the workload is not deterministic");
    var missing = new TreeSet<>(seeds);
    missing.removeAll(results.keySet());
    if (!missing.isEmpty())
      throw new IllegalStateException(
          "Incomplete: %d of %d seeds have no result (%s)"
              .formatted(missing.size(), seeds.size(), brief(missing)));
    if (results.size() != seeds.size())
      throw new IllegalStateException("Results exist for seeds that were never requested");
    var canonical = new StringBuilder(Json.write(params)).append('\n');
    for (var seed : seeds)
      canonical.append(seed).append('=').append(results.get(seed).canonical()).append('\n');
    return Hash.of(canonical.toString());
  }

  static String brief(Collection<Long> seeds) {
    String all = ranges(seeds);
    return all.length() <= 60 ? all : all.substring(0, all.lastIndexOf(',', 60)) + ",...";
  }

  /** The same seed and code produced two different answers. */
  static final class Conflict extends IllegalStateException {
    private static final long serialVersionUID = 1;

    Conflict(String message) {
      super(message);
    }
  }
}
