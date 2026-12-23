package seedledger;

import java.util.*;

/** Command-line options: --key value, bare flags, positions, and a program after --. */
final class Args {
  private static final Set<String> FLAGS =
      Set.of("resume", "timeline", "naive", "across-code", "dry-run");
  private final List<String> positions = new ArrayList<>();
  private final Map<String, List<String>> options = new HashMap<>();
  private List<String> command = List.of();

  Args(String[] argv) {
    for (int i = 1; i < argv.length; i++) {
      if (argv[i].equals("--")) {
        command = List.of(argv).subList(i + 1, argv.length);
        break;
      }
      if (!argv[i].startsWith("--")) {
        positions.add(argv[i]);
        continue;
      }
      String key = argv[i].substring(2);
      if (FLAGS.contains(key)) options.put(key, List.of());
      else if (++i == argv.length)
        throw new IllegalArgumentException("--" + key + " needs a value");
      else options.computeIfAbsent(key, k -> new ArrayList<>()).add(argv[i]);
    }
  }

  void expect(int count, String... allowed) {
    if (positions.size() != count)
      throw new IllegalArgumentException("Expected " + count + " argument(s), got " + positions);
    var known = new HashSet<String>();
    for (String key : allowed) known.add(key.replaceFirst("^--", ""));
    for (String key : options.keySet())
      if (!known.contains(key)) throw new IllegalArgumentException("Unknown option --" + key);
  }

  String at(int position) {
    return positions.get(position);
  }

  boolean flag(String key) {
    return options.containsKey(key);
  }

  List<String> all(String key) {
    return options.getOrDefault(key, List.of());
  }

  String one(String key, String fallback) {
    var values = all(key);
    if (values.size() > 1) throw new IllegalArgumentException("--" + key + " given twice");
    return values.isEmpty() ? fallback : values.get(0);
  }

  int integer(String key, int fallback) {
    String value = one(key, null);
    try {
      return value == null ? fallback : Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("--" + key + " must be a whole number");
    }
  }

  List<String> command() {
    return command;
  }
}
