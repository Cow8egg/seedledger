CREATE ROLE runner LOGIN;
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
CREATE TABLE accepted (
  batch_id text REFERENCES batches,
  seed integer NOT NULL,
  rush_wins integer NOT NULL CHECK (rush_wins >= 0),
  rounds integer NOT NULL CHECK (rounds > 0),
  checksum text NOT NULL,
  published timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(batch_id, seed)
);
CREATE TABLE attempts (
  n bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  batch_id text NOT NULL,
  seed integer NOT NULL,
  worker text NOT NULL,
  outcome text NOT NULL CHECK (outcome IN ('accepted','replay','conflict')),
  checksum text NOT NULL,
  crash boolean NOT NULL,
  FOREIGN KEY(batch_id, seed) REFERENCES accepted
);
CREATE UNIQUE INDEX one_crash ON attempts(batch_id) WHERE crash;
GRANT SELECT, INSERT ON batches, starts, accepted, attempts TO runner;
