-- drop_events.lua — blocked-traffic events from the nft drop maps (#3014).
--
-- Why this module exists
-- ----------------------
-- conntrack -E NEW only fires for flows that are *confirmed* at the
-- postrouting hook (IPCT_NEW is emitted from __nf_conntrack_confirm). A
-- forward-chain drop (whole-MAC, eb_<host>, bl_<id>, blockIpOnly, global)
-- happens before that, so dropped flows never emit IPCT_NEW and the conntrack
-- watcher never sees them (#1103).
--
-- How the agent learns about them
-- -------------------------------
-- render.lua precedes every drop rule with a verdict-less rule that records
-- the flow in an nft map:
--   `<predicate> add @wh_drop_seen4 { ether saddr . ip daddr : <code> }`
-- (`wh_drop_seen6` for v6). `add` does not refresh an existing element's
-- timeout, so the kernel keeps one element per (mac, destination) per map
-- timeout (60s), however many packets were dropped. <code> names the reason
-- through the static `wh_drop_reasons` set, whose element comments carry the
-- reason strings (`Paused`, `CheckedOut`, `host:<host>`, `category:<id>`,
-- `ip_only`, ...).
--
-- poll() lists both maps, and turns every element it has not reported yet into
-- one connection_attempt(allowed=false) event, which goes into the same
-- batcher the conntrack watcher uses (#330). Nothing touches syslog.
--
-- Before #3014 the same events came from `log prefix "wh_drop:…"` lines tailed
-- off `logread -f` by the wifihaven-nflog-tail sidecar (#1126), which made the
-- shared 128 KiB syslog ring the transport and let a single blocked device
-- push everything else out of it.
--
-- Public API
-- ----------
--   drop_events.parse_seen(json)      -> { timeout, size, elems } | nil
--   drop_events.parse_reasons(json)   -> { [code] = reason } | nil
--   drop_events.take_new(prev, elems) -> { elem, ... }   (mutates prev)
--   drop_events.build_event(opts)     -> connection_attempt event table
--   drop_events.poll(cfg)             -> nil (adds events to cfg.batcher)
--   drop_events.pipeline_interval(http_interval, ws_interval, ws_healthy)
--   drop_events.due(mono, last_run, interval)

local M = {}

local host_norm = require("wifihaven.host_norm")

local TABLE  = "inet wifihaven"
local MAPS   = { "wh_drop_seen4", "wh_drop_seen6" }
local REASONS_SET = "wh_drop_reasons"

-- Defer to conntrack.gen_event_id for the idempotency-key generator so drop
-- events stamp event ids exactly the way flow events do (and tests can stub it
-- via the same package.loaded indirection conntrack uses).
local function default_gen_event_id()
  local ok, conntrack = pcall(require, "wifihaven.conntrack")
  if ok and conntrack and conntrack.gen_event_id then
    return conntrack.gen_event_id()
  end
  return nil
end

local function parse_json(s)
  if type(s) ~= "string" or s == "" then return nil end
  local ok, jsonc = pcall(require, "luci.jsonc")
  if not ok then return nil end
  local ok2, doc = pcall(jsonc.parse, s)
  if not ok2 or type(doc) ~= "table" or type(doc.nftables) ~= "table" then
    return nil
  end
  return doc.nftables
end

-- ---------------------------------------------------------------------------
-- parse_seen(json) -> { timeout, size, elems = { {mac, ip, code, expires,
--                       packets}, ... } } | nil
--
-- Reads `nft -j list map inet wifihaven wh_drop_seen4|6`. Each map element is
-- a two-item array: the key object ({ elem = { val = { concat = {mac, ip} },
-- expires, counter } }) and the mapped code. Returns nil when the output is
-- missing or unreadable (the map is briefly absent while an apply recreates
-- the table), so the caller can tell "no map" from "empty map".
-- ---------------------------------------------------------------------------
function M.parse_seen(json)
  local items = parse_json(json)
  if not items then return nil end
  for _, item in ipairs(items) do
    local map = type(item) == "table" and item.map
    if type(map) == "table" then
      local out = {
        timeout = tonumber(map.timeout),
        size    = tonumber(map.size),
        elems   = {},
      }
      for _, pair in ipairs(type(map.elem) == "table" and map.elem or {}) do
        local key, code = pair[1], tonumber(pair[2])
        local inner = type(key) == "table" and type(key.elem) == "table" and key.elem or nil
        local val   = inner and inner.val or key
        local concat = type(val) == "table" and val.concat
        if type(concat) == "table" and type(concat[1]) == "string"
           and type(concat[2]) == "string" and code then
          local counter = inner and type(inner.counter) == "table" and inner.counter or {}
          out.elems[#out.elems + 1] = {
            mac     = concat[1]:lower(),
            ip      = concat[2],
            code    = code,
            expires = tonumber(inner and inner.expires) or 0,
            packets = tonumber(counter.packets) or 0,
          }
        end
      end
      return out
    end
  end
  return nil
end

-- ---------------------------------------------------------------------------
-- parse_reasons(json) -> { [code] = reason } | nil
--
-- Reads `nft -j list set inet wifihaven wh_drop_reasons`, whose elements are
-- { elem = { val = <code>, comment = <reason> } }.
-- ---------------------------------------------------------------------------
function M.parse_reasons(json)
  local items = parse_json(json)
  if not items then return nil end
  for _, item in ipairs(items) do
    local set = type(item) == "table" and item.set
    if type(set) == "table" then
      local out = {}
      for _, e in ipairs(type(set.elem) == "table" and set.elem or {}) do
        local inner = type(e) == "table" and e.elem
        if type(inner) == "table" and tonumber(inner.val)
           and type(inner.comment) == "string" then
          out[tonumber(inner.val)] = inner.comment
        end
      end
      return out
    end
  end
  return nil
end

-- ---------------------------------------------------------------------------
-- take_new(prev, elems) -> { elem, ... }
--
-- prev: { [mac|ip] = { expires, packets } } from the previous poll, updated in
-- place. An element is NEW when we have not seen its key, or when it was
-- replaced since: its remaining time went UP (it expired and the next drop
-- added it again) or its packet count went DOWN (an apply recreated the table).
-- A key missing from `elems` is forgotten, so prev never outgrows the maps.
-- ---------------------------------------------------------------------------
function M.take_new(prev, elems)
  local fresh, seen = {}, {}
  for _, e in ipairs(elems) do
    local key = e.mac .. "|" .. e.ip
    seen[key] = true
    local p = prev[key]
    if not p or e.expires > p.expires or e.packets < p.packets then
      fresh[#fresh + 1] = e
    end
    prev[key] = { expires = e.expires, packets = e.packets }
  end
  for key in pairs(prev) do
    if not seen[key] then prev[key] = nil end
  end
  return fresh
end

-- ---------------------------------------------------------------------------
-- build_event(opts) -> connection_attempt event table
--
-- opts: { mac, dst_ip, hostname?, reason, ts, gen_event_id_fn? }
--
-- Mirrors conntrack.build_event's wire shape (#391 HostId tagged union, #338
-- eventId idempotency key) so the API ingest path can't tell synthesized
-- drop events from organically-observed flows.
-- ---------------------------------------------------------------------------
function M.build_event(opts)
  local host
  if opts.hostname then
    -- #1761: strip a trailing :<port> — see host_norm.lua.
    host = { type = "fqdn", value = host_norm.strip_port_suffix(opts.hostname) }
  else
    local kind = (opts.dst_ip and opts.dst_ip:find(":", 1, true)) and "ipv6" or "ipv4"
    host = { type = kind, value = opts.dst_ip }
  end
  local gen = opts.gen_event_id_fn or default_gen_event_id
  return {
    ["type"] = "connection_attempt",
    mac      = opts.mac,
    host     = host,
    destIp   = opts.dst_ip,
    allowed  = false,
    reason   = opts.reason,
    ts       = opts.ts,
    eventId  = gen(),
  }
end

-- ---------------------------------------------------------------------------
-- poll(cfg) — one pass over both maps.
--
-- cfg: {
--   exec            function(cmd) -> string|nil   runs a command, returns stdout
--   state           table          persistent across polls (prev elements per map)
--   now             number         wall-clock epoch seconds
--   batcher         { add(event) }
--   lookup_hostname function(ip) -> string|nil   dns-tail cache lookup (optional)
--   on_result       function(result, n)          optional; result is one of
--                                                emitted | unlabeled | map_full
--                                                | read_failed
-- }
--
-- The reasons set is read only when there is something new to label, so a
-- quiet poll is two `nft -j list` calls. ts is when the element was added:
-- now - (timeout - expires).
--
-- state.reported remembers when each (mac, ip) was last reported. Every policy
-- apply deletes and recreates the table, which empties the maps, so the next
-- drop of a flow that is still blocked adds an element take_new rightly sees as
-- new. Without this record each apply would re-report every active blocked
-- flow. A (mac, ip) reported less than one map timeout ago is skipped, which is
-- the window the map would have collapsed it into anyway. Entries older than
-- the timeout are pruned, so the record never outgrows one timeout's worth of
-- new elements.
-- ---------------------------------------------------------------------------
function M.poll(cfg)
  local state  = cfg.state
  local lookup = cfg.lookup_hostname or function(_) return nil end
  local report = cfg.on_result or function(_, _) end
  state.prev = state.prev or {}
  state.reported = state.reported or {}
  local window = 0

  local pending = {}
  for _, name in ipairs(MAPS) do
    local parsed = M.parse_seen(cfg.exec("nft -j list map " .. TABLE .. " " .. name))
    if not parsed then
      report("read_failed", 1)
    else
      if parsed.size and #parsed.elems >= parsed.size then report("map_full", 1) end
      state.prev[name] = state.prev[name] or {}
      window = math.max(window, parsed.timeout or 0)
      for _, e in ipairs(M.take_new(state.prev[name], parsed.elems)) do
        local key = e.mac .. "|" .. e.ip
        local last = state.reported[key]
        if not last or cfg.now - last >= (parsed.timeout or 0) then
          pending[#pending + 1] = { elem = e, timeout = parsed.timeout or 0 }
        end
      end
    end
  end
  -- Skip the prune when no map could be read (window stays 0): that is the
  -- moment an apply is recreating the table, and pruning then would forget
  -- every flow and re-report them all on the next poll.
  if window > 0 then
    for key, t in pairs(state.reported) do
      if cfg.now - t >= window then state.reported[key] = nil end
    end
  end
  if #pending == 0 then return end

  local reasons = M.parse_reasons(cfg.exec("nft -j list set " .. TABLE .. " " .. REASONS_SET)) or {}
  local emitted, unlabeled = 0, 0
  for _, p in ipairs(pending) do
    local e = p.elem
    local reason = reasons[e.code]
    if not reason then
      unlabeled = unlabeled + 1
    else
      local added = cfg.now - math.max(0, p.timeout - e.expires)
      cfg.batcher.add(M.build_event({
        mac      = e.mac,
        dst_ip   = e.ip,
        hostname = lookup(e.ip),
        reason   = reason,
        ts       = os.date("!%Y-%m-%dT%H:%M:%SZ", added),
      }))
      state.reported[e.mac .. "|" .. e.ip] = cfg.now
      emitted = emitted + 1
    end
  end
  if emitted > 0 then report("emitted", emitted) end
  if unlabeled > 0 then report("unlabeled", unlabeled) end
end

-- ---------------------------------------------------------------------------
-- pipeline_interval(http_interval, ws_interval, ws_healthy) -> seconds  (#2620)
--
-- The cadence of the agent's drop-event pipeline step (poll the drop maps,
-- then flush the shared events batcher) on each transport.
--
-- `drop_poll_interval` (and the batcher's `event_flush_interval` behind it)
-- exist to bound HTTP REQUEST volume: each flush is one
-- POST /api/router/events. When the ws link is healthy the outbound tee
-- (ws_outbound.make) hands the same bodies to the sidecar's spool instead, and
-- they ride an already-open persistent socket — so the request-volume argument
-- buys nothing there and the interval is pure added latency (up to
-- poll interval + event_flush_interval = 15s of the ~26s drop→SPA delay
-- measured on prod 2026-08-06). On the HTTP fallback path the interval still
-- holds, unchanged.
--
-- Returning an INTERVAL rather than a bare "run now" is the point. The caller
-- lives in on_tick, which fires once per conntrack line (conntrack.lua's read
-- loop) — `conntrack_tick_interval` is a FLOOR from the TICK_SENTINEL, not a
-- ceiling — so an unconditional true would run the whole step once per outbound
-- flow. That matters twice over: the flush ends in ws_spool.append_bounded,
-- which re-reads and (at the 1 MiB cap) rewrites the entire spool per call, and
-- each poll forks `nft -j list` twice. Sub-second is all #2620 needs, so the ws
-- path gets the agent's own tick interval, not "always".
--
-- `ws_healthy` MUST come from ws_outbound.is_healthy — the same predicate the
-- outbound tee and the policy-poll dormancy gate use — so this cadence cannot
-- disagree with which transport the events actually take. Pure.
-- ---------------------------------------------------------------------------
-- `math.min` on the ws branch: the whole point of the ws path is to be FASTER,
-- so it must never come out slower than the HTTP cadence it replaces, whatever
-- the operator has done to conntrack_tick_interval.
function M.pipeline_interval(http_interval, ws_interval, ws_healthy)
  if ws_healthy then return math.min(http_interval, ws_interval) end
  return http_interval
end

-- due(mono, last_run, interval) -> bool. Plain elapsed-cadence check, the same
-- `(now - anchor) >= interval` shape every other on_tick block uses. Pure.
function M.due(mono, last_run, interval)
  return (mono - last_run) >= interval
end

return M
