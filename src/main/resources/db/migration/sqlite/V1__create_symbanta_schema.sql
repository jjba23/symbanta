-- symbanta
--
-- SPDX-License-Identifier: MIT
-- Copyright © Josep Bigorra <jjbigorra@gmail.com>

-- The SQLite schema: the same tables as the PostgreSQL one, with the two representations SQLite
-- needs. Identifiers are text and instants are microseconds since the epoch, matching what
-- `SymbantaSqliteDialect` binds and what `SqliteAnalyticsSql` does its arithmetic in. `props` is a
-- json document in a text column (SQLite has no jsonb type, and the queries here only read it as
-- text).

CREATE TABLE properties
(
    id         TEXT    NOT NULL PRIMARY KEY,
    domain     TEXT    NOT NULL UNIQUE,
    created_at INTEGER NOT NULL,
    updated_at INTEGER
);

CREATE TABLE events
(
    id            TEXT    NOT NULL PRIMARY KEY,
    property_id   TEXT    NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    session_id    TEXT,
    event_name    TEXT    NOT NULL,
    url           TEXT,
    referrer      TEXT,
    screen_width  INTEGER,
    screen_height INTEGER,
    language      VARCHAR(32),
    user_agent    TEXT,
    props         TEXT,
    created_at    INTEGER NOT NULL
);

CREATE INDEX idx_events_property_created ON events (property_id, created_at DESC);
CREATE INDEX idx_events_session_created ON events (session_id, created_at DESC);
CREATE INDEX idx_events_event_name ON events (event_name);
