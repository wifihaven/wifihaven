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
-- ── Back-compat ──────────────────────────────────────────────────────────────
-- Both columns are additive. `allow_unassigned_devices` has a constant default
-- of FALSE, so every existing router keeps today's behaviour; `last_router_id`
-- is nullable with no default. Image-(N-1) never reads or writes either.
-- Constant-default / nullable ADD COLUMN is metadata-only in Postgres 11+.
-- `routers` and `devices` are small per-household tables, and every existing
-- `last_router_id` is NULL, so validating the new foreign key is instant.
ALTER TABLE routers ADD COLUMN allow_unassigned_devices BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE devices
  ADD COLUMN last_router_id UUID REFERENCES routers(id) ON DELETE SET NULL;
