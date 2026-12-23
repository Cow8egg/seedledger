package seedledger;

import java.util.*;

/** Integer-only tactics duel. Every experiment owns its own generator. */
final class Combat {
  record Outcome(int rushWins, int rounds) {
    Result result() {
      return Result.of(Map.of("rush_wins", rushWins, "rounds", rounds));
    }
  }

  static Outcome simulate(int seed, int bouts) {
    Random rng = new Random(seed);
    int wins = 0, rounds = 0;
    for (int i = 0; i < bouts; i++) {
      int rush = 64, kite = 48, distance = 6 + rng.nextInt(5), slash = 0, bolt = 0;
      for (int turn = 0; turn < 40 && rush > 0 && kite > 0; turn++) {
        rounds++;
        // Close before retreat. Both attacks resolve even on a lethal hit.
        distance = Math.max(0, distance - 1 - rng.nextInt(3));
        if (distance < 4 && rng.nextInt(4) != 0) distance++;
        if (slash > 0) slash--;
        else if (distance <= 1) {
          kite -= 9 + rng.nextInt(12);
          slash = 2;
        }
        if (bolt > 0) bolt--;
        else if (distance <= 8) {
          rush -= 5 + rng.nextInt(9);
          bolt = 1;
        }
      }
      if (rush > kite || (rush == kite && ((seed ^ i) & 1) == 0)) wins++;
    }
    return new Outcome(wins, rounds);
  }
}
