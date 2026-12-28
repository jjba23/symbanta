-- symbanta
--
-- SPDX-License-Identifier: MIT
-- Copyright © Josep Bigorra <jjbigorra@gmail.com>

-- Pre-aggregated analytics, maintained by StatsRollupRefresher. See the PostgreSQL migration of
-- the same version for what the two bucket grains and the dimension rows mean; the columns are
-- the same, in SQLite's representations (buckets and instants as epoch microseconds,
-- `value_is_null` as 0/1 because SQLite has no boolean type).

CREATE TABLE stats_session_bucket
(
    property_id  TEXT    NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    bucket_width TEXT    NOT NULL,
    bucket       INTEGER NOT NULL,
    session_id   TEXT    NOT NULL,
    events       INTEGER NOT NULL,
    page_views   INTEGER NOT NULL,
    active_us    INTEGER NOT NULL,
    first_at     INTEGER NOT NULL,
    last_at      INTEGER NOT NULL,
    PRIMARY KEY (property_id, bucket_width, bucket, session_id),
    CONSTRAINT stats_session_bucket_width_check CHECK (bucket_width IN ('hour', 'day'))
);

CREATE INDEX idx_stats_session_bucket_bucket ON stats_session_bucket (bucket_width, bucket);

CREATE TABLE stats_dimension_bucket
(
    property_id   TEXT    NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    dimension     TEXT    NOT NULL,
    bucket_width  TEXT    NOT NULL,
    bucket        INTEGER NOT NULL,
    value         TEXT    NOT NULL,
    value_is_null INTEGER NOT NULL,
    session_id    TEXT    NOT NULL,
    events        INTEGER NOT NULL,
    page_views    INTEGER NOT NULL,
    PRIMARY KEY (property_id, dimension, bucket_width, bucket, value, value_is_null, session_id),
    CONSTRAINT stats_dimension_bucket_width_check CHECK (bucket_width IN ('hour', 'day'))
);

CREATE INDEX idx_stats_dimension_bucket_bucket ON stats_dimension_bucket (bucket_width, bucket);

-- How far the rollups are valid, as in the PostgreSQL schema: rows before `covered_through` are
-- represented in the tables above, NULL when nothing has been rolled up yet.
CREATE TABLE stats_rollup_state
(
    name            TEXT PRIMARY KEY,
    covered_through INTEGER
);

INSERT INTO stats_rollup_state (name, covered_through) VALUES ('analytics', NULL);
