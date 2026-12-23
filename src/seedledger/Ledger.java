package seedledger;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * One PostgreSQL session. Every session except setup drops to the runner role, which cannot update
 * or delete, even when the login could.
 */
final class Ledger implements AutoCloseable {
  static final String ROLE = "seedledger_runner";
  private final Connection db;

  Ledger(boolean setup) throws SQLException, IOException {
    String host = env("PGHOST", "localhost"), port = env("PGPORT", "5432");
    String name = env("PGDATABASE", "postgres");
    if (!host.matches("[A-Za-z0-9._:\\[\\]-]+")
        || !port.matches("[0-9]{1,5}")
        || !name.matches("[A-Za-z0-9_.-]+"))
      throw new IllegalArgumentException("Unusable PGHOST, PGPORT or PGDATABASE");
    var options = new Properties();
    options.putAll(
        Map.of(
            "user", env("PGUSER", "postgres"),
            "ApplicationName", "seedledger",
            "currentSchema", "seedledger",
            "connectTimeout", "4",
            "socketTimeout", "30",
            "loginTimeout", "6"));
    // Without either variable the driver falls back to the usual .pgpass file.
    String password = secret("SEEDLEDGER_PASSWORD_FILE", "PGPASSWORD");
    if (password != null) options.put("password", password);
    for (var tls : Map.of("PGSSLMODE", "sslmode", "PGSSLROOTCERT", "sslrootcert").entrySet())
      if (System.getenv(tls.getKey()) != null)
        options.put(tls.getValue(), System.getenv(tls.getKey()));
    db =
        DriverManager.getConnection("jdbc:postgresql://" + host + ":" + port + "/" + name, options);
    try {
      if (!setup)
        try (var s = db.createStatement()) {
          s.execute("SET ROLE " + ROLE);
        }
      db.setAutoCommit(false);
    } catch (SQLException e) {
      db.close();
      throw e;
    }
  }

  static String env(String key, String fallback) {
    return System.getenv().getOrDefault(key, fallback);
  }

  private static String secret(String fileKey, String key) throws IOException {
    String file = System.getenv(fileKey);
    return file == null ? System.getenv(key) : Files.readString(Path.of(file)).strip();
  }

  /** Creates the schema and role once. Returns false if they already exist. */
  boolean init() throws SQLException, IOException {
    if (scalar("SELECT to_regnamespace('seedledger')") != null) return false;
    try (var stream = Ledger.class.getResourceAsStream("/schema.sql");
        var statement = db.createStatement()) {
      // Roles are shared by all databases of a server, so this one may exist already.
      statement.execute(
          "DO $$ BEGIN IF to_regrole('"
              + ROLE
              + "') IS NULL THEN CREATE ROLE "
              + ROLE
              + "; END IF; END $$");
      statement.execute("GRANT " + ROLE + " TO CURRENT_USER");
      statement.execute(new String(Objects.requireNonNull(stream).readAllBytes(), UTF_8));
      String password = secret("SEEDLEDGER_RUNNER_PASSWORD_FILE", "SEEDLEDGER_RUNNER_PASSWORD");
      if (password != null) {
        statement.execute(
            "CREATE FUNCTION pg_temp.setpwd(text) RETURNS void LANGUAGE plpgsql AS $$ BEGIN EXECUTE"
                + " format('ALTER ROLE "
                + ROLE
                + " LOGIN PASSWORD %L', $1); END $$");
        try (var p = prepare("SELECT pg_temp.setpwd(?)", password)) {
          p.execute();
        }
      }
      db.commit();
    }
    return true;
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
      throw new IllegalStateException(
          "Batch id " + m.id() + " already belongs to a different manifest. Choose a new id.");
    db.commit();
  }

  void start(String id, String worker) throws SQLException {
    insert("INSERT INTO starts(batch_id,worker) VALUES (?,?)", id, worker);
    db.commit();
  }

  /** Marks a publication: an ordinary one, a deliberate determinism check, or an injected crash. */
  enum Kind {
    NORMAL,
    RECHECK,
    CRASH
  }

  enum Outcome {
    ACCEPTED,
    REPLAY,
    CONFLICT
  }

  // At READ COMMITTED an insert waits on its rival. A new statement then sees the winner.
  Outcome publish(Manifest m, long seed, Result result, String worker, Kind kind)
      throws SQLException {
    String checksum = result.checksum(m.definition(), seed);
    int wrote =
        insert(
            "INSERT INTO accepted(batch_id,seed,result,checksum) VALUES (?,?,?,?) ON"
                + " CONFLICT DO NOTHING",
            m.id(),
            seed,
            result.canonical(),
            checksum);
    var outcome =
        wrote == 1
            ? Outcome.ACCEPTED
            : checksum.equals(
                    scalar(
                        "SELECT checksum FROM accepted WHERE batch_id=? AND seed=?", m.id(), seed))
                ? Outcome.REPLAY
                : Outcome.CONFLICT;
    insert(
        "INSERT INTO attempts(batch_id,seed,worker,outcome,checksum,divergent,recheck,crash)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        m.id(),
        seed,
        worker,
        outcome.name().toLowerCase(Locale.ROOT),
        checksum,
        outcome == Outcome.CONFLICT ? result.canonical() : null,
        kind == Kind.RECHECK && wrote == 0,
        kind == Kind.CRASH && wrote == 1);
    db.commit();
    return outcome;
  }

  void fail(String id, long seed, String worker, String reason) throws SQLException {
    insert(
        "INSERT INTO failures(batch_id,seed,worker,reason) VALUES (?,?,?,?)",
        id,
        seed,
        worker,
        reason.replace("\0", "").substring(0, Math.min(500, reason.replace("\0", "").length())));
    db.commit();
  }

  Set<Long> finished(String id) throws SQLException {
    var out = new HashSet<Long>();
    try (var p = prepare("SELECT seed FROM accepted WHERE batch_id=?", id);
        var r = p.executeQuery()) {
      while (r.next()) out.add(r.getLong(1));
    }
    db.commit();
    return out;
  }

  /** Accepted rows plus how often each seed was committed, leaving out deliberate rechecks. */
  record Snapshot(
      Manifest manifest, Map<Long, Result> results, Map<Long, Integer> commits, int conflicts) {
    String verify() {
      return manifest.verify(results, conflicts);
    }

    SortedSet<String> metrics() {
      var names = new TreeSet<String>();
      results.values().forEach(r -> names.addAll(r.metrics().keySet()));
      return names;
    }

    /**
     * One value per seed, or with repeats one value per commit as an append-only log would have.
     */
    List<Double> values(String metric, boolean repeats) {
      var out = new ArrayList<Double>();
      results.forEach(
          (seed, result) -> {
            Double value = result.metrics().get(metric);
            if (value == null)
              throw new IllegalStateException(
                  "Seed " + seed + " has no numeric field " + metric + ", so no mean is reported");
            int copies = repeats ? commits.getOrDefault(seed, 1) : 1;
            out.addAll(Collections.nCopies(copies, value));
          });
      return out;
    }

    String compare(Snapshot other, boolean acrossCode) {
      String digest = verify(), rival = other.verify();
      if (!manifest.definition().equals(other.manifest.definition()) && !acrossCode)
        throw new IllegalStateException(
            "Different experiments: code, version, command, parameters or image differ."
                + " Use --across-code to compare results of two builds.");
      if (!manifest.params().equals(other.manifest.params())
          || !manifest.seeds().equals(other.manifest.seeds()))
        throw new IllegalStateException("Different parameters or seeds");
      var differing =
          manifest.seeds().stream()
              .filter(s -> !results.get(s).canonical().equals(other.results.get(s).canonical()))
              .toList();
      if (!differing.isEmpty() || !digest.equals(rival))
        throw new IllegalStateException(
            "DIFFER on %d of %d seeds (%s)"
                .formatted(differing.size(), results.size(), Manifest.brief(differing)));
      return "MATCH seeds=" + results.size() + " results=" + digest;
    }
  }

  Snapshot read(String id) throws SQLException {
    Manifest m = manifest(id);
    String definition = m.definition();
    var results = new TreeMap<Long, Result>();
    var commits = new HashMap<Long, Integer>();
    int conflicts = 0;
    try (var p =
            prepare(
                """
                SELECT a.seed, a.result, a.checksum,
                  count(*) FILTER (WHERE NOT t.recheck AND t.outcome<>'conflict'),
                  count(*) FILTER (WHERE t.outcome='conflict'), count(t.n)
                FROM accepted a LEFT JOIN attempts t USING (batch_id, seed)
                WHERE a.batch_id=? GROUP BY a.batch_id, a.seed
                """,
                id);
        var r = p.executeQuery()) {
      while (r.next()) {
        long seed = r.getLong(1);
        var result = Result.parse(r.getString(2));
        if (!result.canonical().equals(r.getString(2))
            || !result.checksum(definition, seed).equals(r.getString(3)))
          throw new IllegalStateException("Corrupt result for seed " + seed);
        results.put(seed, result);
        commits.put(seed, r.getInt(4));
        conflicts += r.getInt(5);
        if (r.getInt(6) == 0)
          throw new IllegalStateException("Seed " + seed + " was accepted without an attempt");
      }
    }
    return new Snapshot(m, results, commits, conflicts);
  }

  void status(String id, boolean timeline) throws SQLException {
    var snap = read(id);
    int wanted = snap.manifest.seeds().size(), count = snap.results.size();
    try (var p =
            prepare(
                """
                WITH s AS (SELECT min(started) AS first FROM starts WHERE batch_id=?),
                p AS (SELECT max(published) AS latest FROM accepted WHERE batch_id=?),
                t AS (SELECT count(*) AS n, count(*) FILTER (WHERE outcome='replay') AS replays,
                  count(*) FILTER (WHERE recheck) AS rechecks FROM attempts WHERE batch_id=?),
                f AS (SELECT count(*) AS n FROM failures WHERE batch_id=?)
                SELECT t.n, replays, rechecks, f.n, coalesce(extract(epoch FROM first-submitted), 0),
                  coalesce(extract(epoch FROM latest-first), 0),
                  clock_timestamp()-coalesce(latest,submitted)>interval '30 seconds'
                FROM batches, s, p, t, f WHERE id=?
                """,
                id,
                id,
                id,
                id,
                id);
        var r = p.executeQuery()) {
      if (!r.next()) throw new IllegalStateException("Unknown batch");
      double seconds = r.getDouble(6);
      System.out.printf(
          Locale.ROOT,
          "seeds=%d/%d attempts=%d replays=%d rechecks=%d conflicts=%d failures=%d startup_s=%.6f"
              + " work_s=%.6f seeds_s=%.2f stalled=%s%n",
          count,
          wanted,
          r.getInt(1),
          r.getInt(2),
          r.getInt(3),
          snap.conflicts,
          r.getInt(4),
          r.getDouble(5),
          seconds,
          seconds <= 0 ? 0 : count / seconds,
          r.getBoolean(7) && count < wanted);
    }
    if (count < wanted) {
      var missing = new TreeSet<>(snap.manifest.seeds());
      missing.removeAll(snap.results.keySet());
      System.out.println("missing " + Manifest.brief(missing));
    }
    print(
        """
        SELECT format('failed %s time(s), last seed %s: %s', count(*), max(seed), reason)
        FROM failures WHERE batch_id=? GROUP BY reason ORDER BY count(*) DESC, reason LIMIT 5
        """,
        id);
    print(
        """
        SELECT format('conflict seed %s: accepted %s, later %s', seed, left(result, 200),
          left(divergent, 200)) FROM attempts JOIN accepted USING (batch_id, seed)
        WHERE batch_id=? AND outcome='conflict' ORDER BY n LIMIT 5
        """,
        id);
    if (timeline)
      print(
          """
          SELECT format('second=%s accepted=%s', floor(extract(epoch FROM published-submitted)),
            count(*)) FROM accepted JOIN batches ON batch_id=id WHERE id=?
          GROUP BY floor(extract(epoch FROM published-submitted))
          ORDER BY floor(extract(epoch FROM published-submitted))
          """,
          id);
  }

  private void print(String sql, Object... values) throws SQLException {
    try (var p = prepare(sql, values);
        var r = p.executeQuery()) {
      // Workload text reaches a terminal here, so control characters are dropped.
      while (r.next()) System.out.println(r.getString(1).replaceAll("\\p{Cntrl}", " "));
    }
  }

  void trace(String id, long seed) throws SQLException {
    try (var p =
            prepare(
                "SELECT outcome,crash,dense_rank() OVER (ORDER BY worker) FROM attempts WHERE"
                    + " batch_id=? AND seed=? ORDER BY n",
                id,
                seed);
        var r = p.executeQuery()) {
      Set<Integer> workers = new HashSet<>();
      boolean crash = false, replayed = false;
      while (r.next()) {
        int worker = r.getInt(3);
        workers.add(worker);
        System.out.printf(
            "seed=%d worker=%d outcome=%s crash=%s%n",
            seed, worker, r.getString(1), r.getBoolean(2));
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
