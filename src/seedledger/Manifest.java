package seedledger;

import java.util.*;

/** One immutable experiment definition. Seeds are a sorted set, independent of partitioning. */
record Manifest(String id, int bouts, List<Integer> seeds) {
  Manifest {
    if (!id.matches("[a-z][a-z0-9-]{0,30}")
        || bouts < 1
        || bouts > 100000
        || seeds.isEmpty()
        || seeds.size() > 10000)
      throw new IllegalArgumentException("Invalid id, bouts or seed count");
    var sorted = new TreeSet<>(seeds);
    if (sorted.first() < 0 || sorted.size() != seeds.size())
      throw new IllegalArgumentException("Seeds must be distinct and nonnegative");
    seeds = List.copyOf(sorted);
  }

  String serialize() {
    return String.join(
        " ",
        id,
        Combat.VERSION,
        Combat.RNG,
        Integer.toString(bouts),
        Combat.config(bouts),
        String.join(",", seeds.stream().map(Object::toString).toList()));
  }

  static Manifest parse(String line) {
    if (line.length() > 120000) throw new IllegalArgumentException("Manifest too long");
    var f = line.strip().split(" ");
    if (f.length != 6 || !f[1].equals(Combat.VERSION) || !f[2].equals(Combat.RNG))
      throw new IllegalArgumentException("Unknown format, version or generator");
    int n = Integer.parseInt(f[3]);
    if (!Combat.config(n).equals(f[4]))
      throw new IllegalArgumentException("Configuration checksum mismatch");
    return new Manifest(f[0], n, Arrays.stream(f[5].split(",", -1)).map(Integer::valueOf).toList());
  }

  List<Integer> partition(int index, int total) {
    if (total < 1 || total > 8 || index < 0 || index >= total || total > seeds.size())
      throw new IllegalArgumentException("Invalid completion index or partition count");
    return seeds.subList(seeds.size() * index / total, seeds.size() * (index + 1) / total);
  }

  String verify(Map<Integer, String> results, int conflicts) {
    if (conflicts != 0 || !results.keySet().equals(new TreeSet<>(seeds)))
      throw new IllegalStateException("Conflict or incomplete seed set");
    StringBuilder canonical = new StringBuilder();
    for (var seed : seeds)
      canonical.append(seed).append('=').append(results.get(seed)).append('\n');
    return Combat.hash(canonical.toString());
  }
}
