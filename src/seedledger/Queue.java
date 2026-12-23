package seedledger;

import java.util.*;

/**
 * First-come first-served queue with Poisson arrivals and one or more identical servers. Answers
 * how long customers wait. Uses only exactly specified arithmetic (StrictMath), so a seed gives the
 * same bits on every platform.
 */
record Queue(
    double arrivalRate,
    double serviceRate,
    int servers,
    String service,
    double cv,
    int customers,
    int warmup) {
  static final Map<String, String> DEFAULTS =
      Map.of(
          "arrival_rate", "0.8",
          "service_rate", "1",
          "servers", "1",
          "service", "exponential",
          "customers", "2000",
          "warmup", "1000");

  static Queue of(Map<String, String> p) {
    String service = p.get("service");
    double cv =
        switch (service) {
          case "exponential" -> 1;
          case "deterministic" -> 0;
          case "lognormal" -> Builtin.number(p, "cv", 0.01, 20);
          default ->
              throw new IllegalArgumentException(
                  "service must be exponential, deterministic or lognormal");
        };
    var q =
        new Queue(
            Builtin.number(p, "arrival_rate", 1e-9, 1e9),
            Builtin.number(p, "service_rate", 1e-9, 1e9),
            Builtin.integer(p, "servers", 1, 1000),
            service,
            cv,
            Builtin.integer(p, "customers", 1, 10_000_000),
            Builtin.integer(p, "warmup", 0, 10_000_000));
    if (q.load() >= 1)
      throw new IllegalArgumentException(
          "Arrivals exceed capacity, so waits grow without limit. Add servers.");
    return q;
  }

  double load() {
    return arrivalRate / (servers * serviceRate);
  }

  Result simulate(long seed) {
    var rng = new Rng(seed);
    double[] free = new double[servers];
    double[] starts = new double[warmup + customers], waits = new double[customers];
    double sigma = StrictMath.sqrt(StrictMath.log(1 + cv * cv)), now = 0, sum = 0;
    int head = 0, peak = 0, delayed = 0;
    for (int i = 0; i < starts.length; i++) {
      now += rng.exponential() / arrivalRate;
      int next = 0;
      for (int s = 1; s < servers; s++) if (free[s] < free[next]) next = s;
      double start = Math.max(now, free[next]);
      double size =
          switch (service) {
            case "exponential" -> rng.exponential();
            case "deterministic" -> 1;
            default -> StrictMath.exp(sigma * rng.normal() - sigma * sigma / 2);
          };
      free[next] = start + size / serviceRate;
      // Service starts in arrival order, so everyone still waiting is a contiguous tail.
      starts[i] = start;
      while (starts[head] <= now && head < i) head++;
      if (i < warmup) continue;
      double wait = start - now;
      waits[i - warmup] = wait;
      sum += wait;
      if (wait > 0) {
        delayed++;
        peak = Math.max(peak, i - head + 1);
      }
    }
    Arrays.sort(waits);
    return Result.of(
        Map.of(
            "mean_wait",
            sum / customers,
            "p95_wait",
            waits[(int) Math.ceil(0.95 * customers) - 1],
            "delayed",
            (double) delayed / customers,
            "peak_queue",
            peak));
  }

  /** Exact steady-state values where textbooks have them: Erlang C and Pollaczek-Khinchine. */
  Map<String, Double> theory() {
    double rho = load();
    if (servers == 1)
      return Map.of(
          "mean_wait", rho * (1 + cv * cv) / (2 * serviceRate * (1 - rho)), "delayed", rho);
    if (!service.equals("exponential")) return Map.of();
    double offered = arrivalRate / serviceRate, blocked = 1;
    for (int s = 1; s <= servers; s++) blocked = offered * blocked / (s + offered * blocked);
    double delayed = blocked / (1 - rho * (1 - blocked));
    return Map.of("mean_wait", delayed / (servers * serviceRate - arrivalRate), "delayed", delayed);
  }

  /** SplitMix64 from a scrambled seed, so neighbouring seeds do not share a stream. */
  static final class Rng {
    private long state;

    Rng(long seed) {
      state = mix(seed ^ 0x5EED1ED6E5EED1EDL);
    }

    private static long mix(long z) {
      z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
      z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
      return z ^ (z >>> 31);
    }

    /** Uniform on (0, 1], safe to take the logarithm of. */
    double uniform() {
      state += 0x9E3779B97F4A7C15L;
      return ((mix(state) >>> 11) + 1) * 0x1p-53;
    }

    double exponential() {
      return -StrictMath.log(uniform());
    }

    double normal() {
      return StrictMath.sqrt(2 * exponential()) * StrictMath.cos(2 * Math.PI * uniform());
    }
  }
}
