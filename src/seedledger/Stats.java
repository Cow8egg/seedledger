package seedledger;

import java.util.*;

/** Mean of independent replications with a Student t interval. */
record Stats(int n, double mean, double sd, double low, double high) {
  static Stats of(List<Double> values) {
    int n = values.size();
    double mean = 0, squares = 0;
    int seen = 0;
    for (double x : values) {
      double delta = x - mean;
      mean += delta / ++seen;
      squares += delta * (x - mean);
    }
    if (n < 2) return new Stats(n, mean, Double.NaN, Double.NaN, Double.NaN);
    double sd = Math.sqrt(squares / (n - 1)), half = t95(n - 1) * sd / Math.sqrt(n);
    return new Stats(n, mean, sd, mean - half, mean + half);
  }

  double half() {
    return (high - low) / 2;
  }

  boolean covers(double truth) {
    return low <= truth && truth <= high;
  }

  /** Two-sided 95% point of Student's t, by bisection on the exact tail probability. */
  static double t95(int df) {
    double low = 0, high = 13;
    for (int i = 0; i < 60; i++) {
      double t = (low + high) / 2;
      if (beta(df / 2.0, 0.5, df / (df + t * t)) > 0.05) low = t;
      else high = t;
    }
    return low;
  }

  /** Regularized incomplete beta function, Lentz continued fraction. */
  private static double beta(double a, double b, double x) {
    if (x <= 0 || x >= 1) return x <= 0 ? 0 : 1;
    if (x > (a + 1) / (a + b + 2)) return 1 - beta(b, a, 1 - x);
    double front =
        Math.exp(
            a * Math.log(x) + b * Math.log1p(-x) + logGamma(a + b) - logGamma(a) - logGamma(b));
    double c = 1, d = 1 / (1 - (a + b) * x / (a + 1)), h = d;
    for (int m = 1; m <= 500; m++) {
      double up = m * (b - m) * x / ((a + 2 * m - 1) * (a + 2 * m));
      d = 1 / (1 + up * d);
      c = 1 + up / c;
      h *= d * c;
      double down = -(a + m) * (a + b + m) * x / ((a + 2 * m) * (a + 2 * m + 1));
      d = 1 / (1 + down * d);
      c = 1 + down / c;
      h *= d * c;
      if (Math.abs(d * c - 1) < 1e-14) return front * h / a;
    }
    throw new ArithmeticException("Incomplete beta did not converge");
  }

  /** Stirling series after shifting the argument above 10. */
  private static double logGamma(double x) {
    double shift = 0;
    for (; x < 10; x++) shift -= Math.log(x);
    double y = 1 / (x * x);
    return shift
        + (x - 0.5) * Math.log(x)
        - x
        + 0.5 * Math.log(2 * Math.PI)
        + (1.0 / 12 - y * (1.0 / 360 - y * (1.0 / 1260 - y / 1680))) / x;
  }
}
