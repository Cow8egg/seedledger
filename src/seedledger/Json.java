package seedledger;

import java.math.BigDecimal;
import java.util.*;

/**
 * Strict JSON with one canonical text per value: sorted keys, no spaces, numbers without redundant
 * digits. Two results are equal exactly when their canonical texts are equal.
 */
final class Json {
  private static final int MAX_DEPTH = 16;
  private final String text;
  private int at;

  private Json(String text) {
    this.text = text;
  }

  static Object parse(String text) {
    var json = new Json(text);
    Object value = json.value(0);
    json.space();
    if (json.at != text.length()) throw json.bad("unexpected text after the JSON value");
    return value;
  }

  private IllegalArgumentException bad(String why) {
    return new IllegalArgumentException("Invalid JSON at character " + at + ": " + why);
  }

  private void space() {
    while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) at++;
  }

  private boolean take(char c) {
    space();
    if (at >= text.length() || text.charAt(at) != c) return false;
    at++;
    return true;
  }

  private Object value(int depth) {
    if (depth > MAX_DEPTH) throw bad("nested too deeply");
    if (take('{')) {
      var map = new TreeMap<String, Object>();
      if (take('}')) return map;
      do {
        if (!take('"')) throw bad("expected a quoted key");
        String key = string();
        if (!take(':')) throw bad("expected a colon");
        if (map.containsKey(key)) throw bad("duplicate key " + key);
        map.put(key, value(depth + 1));
      } while (take(','));
      if (!take('}')) throw bad("expected , or }");
      return map;
    }
    if (take('[')) {
      var list = new ArrayList<Object>();
      if (take(']')) return list;
      do list.add(value(depth + 1));
      while (take(','));
      if (!take(']')) throw bad("expected , or ]");
      return list;
    }
    if (take('"')) return string();
    int start = at;
    while (at < text.length() && ",]} \t\r\n".indexOf(text.charAt(at)) < 0) at++;
    String word = text.substring(start, at);
    if (word.equals("true") || word.equals("false")) return Boolean.valueOf(word);
    if (word.length() <= 64 && word.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]{1,4})?"))
      return new BigDecimal(word);
    at = start;
    throw bad("expected a value, NaN, Infinity and null are not accepted");
  }

  private String string() {
    var out = new StringBuilder();
    while (at < text.length()) {
      char c = text.charAt(at++);
      if (c == '"') return out.toString();
      if (c < ' ') throw bad("control character in string");
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (at >= text.length()) break;
      char e = text.charAt(at++);
      int simple = "\"\\/bfnrt".indexOf(e);
      if (simple >= 0) out.append("\"\\/\b\f\n\r\t".charAt(simple));
      else if (e == 'u' && text.substring(at).matches("(?s)[0-9a-fA-F]{4}.*")) {
        out.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
        at += 4;
      } else throw bad("unknown escape");
    }
    throw bad("unterminated string");
  }

  static String write(Object value) {
    var out = new StringBuilder();
    write(value, out);
    return out.toString();
  }

  private static void write(Object value, StringBuilder out) {
    switch (value) {
      case Map<?, ?> map -> {
        var sorted = new TreeMap<String, Object>();
        map.forEach((k, v) -> sorted.put((String) k, v));
        String comma = "{";
        for (var entry : sorted.entrySet()) {
          quote(entry.getKey(), out.append(comma));
          write(entry.getValue(), out.append(':'));
          comma = ",";
        }
        out.append(sorted.isEmpty() ? "{}" : "}");
      }
      case List<?> list -> {
        out.append('[');
        for (int i = 0; i < list.size(); i++) write(list.get(i), i == 0 ? out : out.append(','));
        out.append(']');
      }
      case String s -> quote(s, out);
      case Boolean b -> out.append(b);
      case Number n -> out.append(number(n));
      default -> throw new IllegalArgumentException("Not a JSON value: " + value.getClass());
    }
  }

  /** 1, 1.0 and 1e0 share a text. Digits are never rounded. */
  private static String number(Number n) {
    if (n instanceof Double d && !Double.isFinite(d))
      throw new IllegalArgumentException("Results must be finite numbers");
    var exact = n instanceof BigDecimal b ? b : new BigDecimal(n.toString());
    if (exact.signum() == 0) return "0";
    exact = exact.stripTrailingZeros();
    return Math.abs(exact.scale()) <= 30 ? exact.toPlainString() : exact.toString();
  }

  private static void quote(String s, StringBuilder out) {
    out.append('"');
    for (char c : s.toCharArray()) {
      if (c == '"' || c == '\\') out.append('\\').append(c);
      else if (c < ' ') out.append(String.format("\\u%04x", (int) c));
      else out.append(c);
    }
    out.append('"');
  }
}
