-- symbanta
--
-- SPDX-License-Identifier: MIT
-- Copyright © Josep Bigorra <jjbigorra@gmail.com>

-- #7: coarse client location and an allow-listed subset of request headers.
-- No IP address, cookie or authorization header is ever stored.
ALTER TABLE events ADD COLUMN country VARCHAR(2);
ALTER TABLE events ADD COLUMN headers TEXT;

CREATE INDEX IF NOT EXISTS idx_events_property_country ON events (property_id, country);
CREATE INDEX IF NOT EXISTS idx_events_property_name_created ON events (property_id, event_name, created_at DESC);

-- #4: per-application event type registry. Event names stay free-form in events.event_name;
-- this table exists so dashboards can discover and describe the events an application emits.
CREATE TABLE IF NOT EXISTS event_types
(
    id          TEXT    NOT NULL PRIMARY KEY,
    property_id TEXT    NOT NULL REFERENCES properties (id) ON DELETE CASCADE,
    name        TEXT    NOT NULL,
    description TEXT,
    created_at  INTEGER NOT NULL,
    CONSTRAINT event_types_property_name_unique UNIQUE (property_id, name)
);

CREATE INDEX IF NOT EXISTS idx_event_types_property ON event_types (property_id);

-- Backfill the registry from the events already stored, so existing deployments immediately
-- expose their known event names. The registry is empty here, so no conflict is possible; the id
-- is a version 4 UUID built with the arithmetic SQLite has (it has no `gen_random_uuid`).
INSERT INTO event_types (id, property_id, name, description, created_at)
SELECT lower(hex(randomblob(4))) || '-' || lower(hex(randomblob(2))) || '-4' ||
           substr(lower(hex(randomblob(2))), 2) || '-' ||
           substr('89ab', abs(random()) % 4 + 1, 1) || substr(lower(hex(randomblob(2))), 2) || '-' ||
           lower(hex(randomblob(6))),
       e.property_id,
       e.event_name,
       NULL,
       MIN(e.created_at)
FROM events e
GROUP BY e.property_id, e.event_name;
