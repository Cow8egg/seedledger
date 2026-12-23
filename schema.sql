-- Applied once by `seedledger init`. The runner role can add rows and read them, never change them.
CREATE SCHEMA seedledger;
SET LOCAL search_path = seedledger;
CREATE TABLE batches (
  id text PRIMARY KEY,
  manifest text NOT NULL,
  submitted timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE starts (
  batch_id text REFERENCES batches,
  worker text NOT NULL,
  started timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(batch_id, worker)
);
-- The scientific record: one row per seed, first valid commit wins.
CREATE TABLE accepted (
  batch_id text REFERENCES batches,
  seed bigint NOT NULL CHECK (seed >= 0),
  result text NOT NULL,
  checksum text NOT NULL,
  published timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(batch_id, seed)
);
-- The operational record: every commit, including repeats. Divergent results are kept verbatim.
CREATE TABLE attempts (
  n bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  batch_id text NOT NULL,
  seed bigint NOT NULL,
  worker text NOT NULL,
  outcome text NOT NULL CHECK (outcome IN ('accepted','replay','conflict')),
  checksum text NOT NULL,
  divergent text CHECK ((outcome = 'conflict') = (divergent IS NOT NULL)),
  recheck boolean NOT NULL,
  crash boolean NOT NULL,
  FOREIGN KEY(batch_id, seed) REFERENCES accepted
);
CREATE INDEX attempts_by_seed ON attempts(batch_id, seed);
CREATE UNIQUE INDEX one_crash_per_seed ON attempts(batch_id, seed) WHERE crash;
-- Executions that ended without a usable result, so a missing seed has a stated reason.
CREATE TABLE failures (
  n bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  batch_id text NOT NULL REFERENCES batches,
  seed bigint NOT NULL,
  worker text NOT NULL,
  reason text NOT NULL,
  happened timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX failures_by_batch ON failures(batch_id);
GRANT USAGE ON SCHEMA seedledger TO seedledger_runner;
GRANT SELECT, INSERT ON batches, starts, accepted, attempts, failures TO seedledger_runner;
