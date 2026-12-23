package seedledger;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** One session per worker. No update or delete privilege on scientific results. */
final class Ledger implements AutoCloseable {
  private final Connection db;

  Ledger(boolean setup) throws SQLException, IOException {
    String url =
        "jdbc:postgresql://"
            + System.getenv().getOrDefault("LEDGER_HOST", "postgres:5432")
            + "/postgres?connectTimeout=4&socketTimeout=10&loginTimeout=6";
    db =
        DriverManager.getConnection(
            url, setup ? "postgres" : "runner", secret(setup ? "admin" : "pass"));
    db.setAutoCommit(false);
  }

  private static String secret(String key) throws IOException {
    return Files.readString(Path.of(System.getenv().getOrDefault("LEDGER_DIR", "/run/ledger"), key))
        .strip();
  }

  void init() throws SQLException, IOException {
    try (var stream = Ledger.class.getResourceAsStream("/schema.sql");
        var statement = db.createStatement()) {
      statement.execute(new String(Objects.requireNonNull(stream).readAllBytes(), UTF_8));
      statement.execute(
          "CREATE FUNCTION pg_temp.setpwd(text) RETURNS void LANGUAGE plpgsql AS $$ BEGIN EXECUTE"
              + " format('ALTER ROLE runner PASSWORD %L', $1); END $$");
      try (var p = db.prepareStatement("SELECT pg_temp.setpwd(?)")) {
        p.setString(1, secret("pass"));
        p.execute();
      }
      db.commit();
    }
  }

  private PreparedStatement prepare(String sql, Object... values) throws SQLException {
    var p = db.prepareStatement(sql);
    for (int i = 0; i < values.length; i++) p.setObject(i + 1, values[i]);
    return p;
  }

  private int insert(String sql, Object... values) throws SQLException {
    try (var p = prepare(sql, values)) {
      return p.executeUpdate();
    }
  }

  String scalar(String sql, Object... values) throws SQLException {
    try (var p = prepare(sql, values);
        var r = p.executeQuery()) {
      if (!r.next()) throw new IllegalStateException("Unknown batch");
      return r.getString(1);
    }
  }

  Manifest manifest(String id) throws SQLException {
    return Manifest.parse(scalar("SELECT manifest FROM batches WHERE id=?", id));
  }

  void submit(Manifest m) throws SQLException {
    insert(
        "INSERT INTO batches(id,manifest) VALUES (?,?) ON CONFLICT DO NOTHING",
        m.id(),
        m.serialize());
    if (!manifest(m.id()).equals(m))
      throw new IllegalStateException("Batch id already submitted with a different manifest");
    db.commit();
  }

  void start(String id, String worker) throws SQLException {
    insert("INSERT INTO starts(batch_id,worker) VALUES (?,?)", id, worker);
    db.commit();
  }

  // At READ COMMITTED an insert waits on its rival. A new statement then sees the winner.
  String publish(Manifest m, int seed, Combat.Result result, String worker, boolean fault)
      throws SQLException {
    String digest = result.digest(seed, m.bouts());
    int wrote =
        insert(
            "INSERT INTO accepted(batch_id,seed,rush_wins,rounds,checksum) VALUES (?,?,?,?,?) ON"
                + " CONFLICT DO NOTHING",
            m.id(),
            seed,
            result.rushWins(),
            result.rounds(),
            digest);
    String outcome =
        wrote == 1
            ? "accepted"
            : digest.equals(
                    scalar(
                        "SELECT checksum FROM accepted WHERE batch_id=? AND seed=?", m.id(), seed))
                ? "replay"
                : "conflict";
    boolean crash = fault && wrote == 1 && seed == 37;
    insert(
        "INSERT INTO attempts(batch_id,seed,worker,outcome,checksum,crash) VALUES (?,?,?,?,?,?)",
        m.id(),
        seed,
        worker,
        outcome,
        digest,
        crash);
    db.commit();
    if (crash) return "crash";
    if (outcome.equals("conflict"))
      throw new IllegalStateException("Conflicting result for seed " + seed);
    return outcome;
  }

  record Snapshot(Manifest manifest, Map<Integer, String> results, int conflicts, int wins) {
    String verify() {
      return manifest.verify(results, conflicts);
    }

    void compare(Snapshot other) {
      String digest = verify();
      if (!digest.equals(other.verify())
          || manifest.bouts() != other.manifest.bouts()
          || !manifest.seeds().equals(other.manifest.seeds())
          || !results.equals(other.results()))
        throw new IllegalStateException("Scientific results differ");
      System.out.println(
          "MATCH seeds=" + results.size() + " rush_wins=" + wins + " digest=" + digest);
    }
  }

  Snapshot read(String id) throws SQLException {
    Manifest m = manifest(id);
    Map<Integer, String> results = new TreeMap<>();
    int wins = 0;
    try (var p =
            prepare("SELECT seed,rush_wins,rounds,checksum FROM accepted WHERE batch_id=?", id);
        var r = p.executeQuery()) {
      while (r.next()) {
        int seed = r.getInt(1);
        var result = new Combat.Result(r.getInt(2), r.getInt(3));
        if (!result.digest(seed, m.bouts()).equals(r.getString(4)))
          throw new IllegalStateException("Corrupt result");
        results.put(seed, r.getString(4));
        wins += result.rushWins();
      }
    }
    int conflicts =
        Integer.parseInt(
            scalar("SELECT count(*) FROM attempts WHERE batch_id=? AND outcome='conflict'", id));
    return new Snapshot(m, results, conflicts, wins);
  }

  void inspect(String id) throws SQLException {
    var snap = read(id);
    try (var p =
            prepare(
                """
                WITH stats AS (
                  SELECT min(started) AS first_start FROM starts WHERE batch_id=?
                ), progress AS (
                  SELECT max(published) AS latest FROM accepted WHERE batch_id=?
                )
                SELECT count(n), count(*) FILTER(WHERE outcome='replay'),
                  extract(epoch FROM first_start-submitted), extract(epoch FROM latest-first_start),
                  clock_timestamp()-coalesce(latest,submitted)>interval '30 seconds'
                FROM batches CROSS JOIN stats CROSS JOIN progress LEFT JOIN attempts ON batch_id=id
                WHERE id=? GROUP BY first_start,submitted,latest
                """,
                id,
                id,
                id);
        var r = p.executeQuery()) {
      if (!r.next()) throw new IllegalStateException("Unknown batch");
      int count = snap.results.size();
      double seconds = r.getDouble(4);
      System.out.printf(
          Locale.ROOT,
          "seeds=%d/%d attempts=%d retries=%d conflicts=%d startup_s=%.6f work_s=%.6f seeds_s=%.2f"
              + " stalled=%s%n",
          count,
          snap.manifest.seeds().size(),
          r.getInt(1),
          r.getInt(2),
          snap.conflicts,
          r.getDouble(3),
          seconds,
          seconds <= 0 ? 0 : count / seconds,
          r.getBoolean(5) && count < snap.manifest.seeds().size());
    }
    try (var p =
            prepare(
                """
                SELECT floor(extract(epoch FROM published-submitted)), count(*) FROM accepted JOIN batches ON batch_id=id WHERE id=? GROUP BY 1 ORDER BY 1
                """,
                id);
        var r = p.executeQuery()) {
      while (r.next()) System.out.printf("second=%d accepted=%d%n", r.getLong(1), r.getInt(2));
    }
  }

  void trace(String id) throws SQLException {
    try (var p =
            prepare(
                "SELECT outcome,crash,dense_rank() OVER (ORDER BY worker) FROM attempts WHERE"
                    + " batch_id=? AND seed=37 ORDER BY n",
                id);
        var r = p.executeQuery()) {
      Set<Integer> workers = new HashSet<>();
      boolean crash = false, replayed = false;
      while (r.next()) {
        int worker = r.getInt(3);
        workers.add(worker);
        System.out.printf(
            "seed=37 worker=%d outcome=%s crash=%s%n", worker, r.getString(1), r.getBoolean(2));
        if (r.getBoolean(2) && r.getString(1).equals("accepted")) crash = true;
        if (crash && r.getString(1).equals("replay") && workers.size() > 1) replayed = true;
      }
      if (!replayed) throw new IllegalStateException("Missing replacement replay");
    }
  }

  @Override
  public void close() throws SQLException {
    db.close();
  }
}
