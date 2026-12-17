-- V98__router_allow_unassigned_devices.sql
-- Per-router allowance for devices that have no profile yet (#3064).
--
-- ── What this adds ───────────────────────────────────────────────────────────
-- `routers.allow_unassigned_devices`: when TRUE, the policy snapshot served to
-- THIS router omits the `Unmanaged` whole-MAC block, so a device with no
-- profile can get online through it while the household's unmanaged-device
-- policy is `block`. Other routers in the household keep blocking. Shared
-- devices with no holder (`CheckedOut`) stay blocked. The decision stays
-- server-side in `PolicyService`; the router wire shape is unchanged. The code
-- PR turns it on for newly enrolled routers.
--
-- `devices.last_router_id`: the router a device was most recently seen on, so
-- the server can tell when every device on a router has a profile. NULL until
-- the device is next seen. ON DELETE SET NULL: deleting a router must not
-- delete devices (they are household-wide).
--
-- `devices.last_router_id` is a plain FK to `routers(id)`, not a composite
-- (household_id, id) one: its only writer is router ingest, which stamps the
-- authenticated router's own id on a device row it has already scoped to that
-- router's household, so a cross-household value cannot be written. The reader
-- (the code PR's "every device on this router has a profile" check) also pins
-- `devices.household_id = routers.household_id`.
--
-- ── Back-compat ──────────────────────────────────────────────────────────────
-- Both columns are additive. `allow_unassigned_devices` has a constant default
-- of FALSE, so every existing router keeps today's behaviour; `last_router_id`
-- is nullable with no default. Image-(N-1) never reads or writes either.
-- Constant-default / nullable ADD COLUMN is metadata-only in Postgres 11+.
-- `routers` is tiny. `devices` is one table across all households, holding one
-- row per discovered device — not a growth table like `traffic_reports` — so
-- validating the new FK (every value is NULL) and building the index below are
-- a single pass over it, well inside the deploy window.
ALTER TABLE routers ADD COLUMN allow_unassigned_devices BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE devices
  ADD COLUMN last_router_id UUID REFERENCES routers(id) ON DELETE SET NULL;

-- Serves the ON DELETE SET NULL on router delete and the per-router lookup in
-- the code PR; mirrors V87's index on block_events.router_id. Partial, since
-- most rows stay NULL until their device is next seen.
CREATE INDEX idx_devices_last_router ON devices(last_router_id)
  WHERE last_router_id IS NOT NULL;
