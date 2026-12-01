-- Tests for openwrt/files/usr/lib/lua/wifihaven/drop_events.lua (#3014)
--
-- Forward-chain drops never reach the postrouting confirm hook, so they never
-- emit IPCT_NEW and the conntrack -E NEW watcher cannot see them (#1103). Until
-- #3014 the agent learned about them from `wh_drop:` kernel LOG lines tailed off
-- `logread -f` (#1126), which made the shared syslog ring the transport for
-- blocked-traffic events and let them crowd everything else out of it.
--
-- Now every drop rule is preceded by a verdict-less rule that records the flow
-- in an nft map:
--   <predicate> add @wh_drop_seen4 { ether saddr . ip daddr : <code> }
-- The map has a 60s timeout and `add` does not refresh it, so each
-- (mac, destination) pair is one map element per window. <code> is looked up
-- in the `wh_drop_reasons` set, whose element comments carry the reason
-- string. drop_events polls the maps and turns each NEW element into one
-- connection_attempt(allowed=false) event. Nothing is written to syslog.

local drop_events = require("drop_events")
local jsonc       = require("luci.jsonc")

-- ── JSON fixtures in the shape `nft -j list map|set` prints ───────────────
-- Shape captured from nft 1.1.x: a map element is a two-item array of
-- { elem = { val = { concat = { mac, ip } }, expires, counter } } and its data.
local function seen_json(name, elems, opts)
  opts = opts or {}
  local family_type = (name == "wh_drop_seen6") and "ipv6_addr" or "ipv4_addr"
  local out = {}
  for _, e in ipairs(elems) do
    out[#out + 1] = {
      { elem = {
          val     = { concat = { e.mac, e.ip } },
          expires = e.expires,
          counter = { packets = e.packets or 1, bytes = (e.packets or 1) * 60 },
      } },
      e.code,
    }
  end
  local map = {
    family = "inet", name = name, table = "wifihaven",
    type = { "ether_addr", family_type }, handle = 7, map = "mark",
    size = opts.size or 256, flags = { "timeout", "dynamic" },
    timeout = opts.timeout or 60,
  }
  if #out > 0 then map.elem = out end
  return jsonc.stringify({ nftables = {
    { metainfo = { version = "1.1.6", json_schema_version = 1 } },
    { map = map },
  } })
end

local function reasons_json(codes)
  local elems = {}
  for code, reason in pairs(codes) do
    elems[#elems + 1] = { elem = { val = code, comment = reason } }
  end
  table.sort(elems, function(a, b) return a.elem.val < b.elem.val end)
  local set = {
    family = "inet", name = "wh_drop_reasons", table = "wifihaven",
    type = "mark", handle = 5,
  }
  if #elems > 0 then set.elem = elems end
  return jsonc.stringify({ nftables = {
    { metainfo = { version = "1.1.6", json_schema_version = 1 } },
    { set = set },
  } })
end

local CMD4 = "nft -j list map inet wifihaven wh_drop_seen4"
local CMD6 = "nft -j list map inet wifihaven wh_drop_seen6"
local CMDR = "nft -j list set inet wifihaven wh_drop_reasons"

-- A fake `exec` over canned command outputs, recording every command it ran.
local function fake_exec(outputs)
  local ran = {}
  local fn = function(cmd)
    ran[#ran + 1] = cmd
    return outputs[cmd]
  end
  return fn, ran
end

describe("drop_events.parse_seen", function()
  it("reads timeout, size and every element's mac, ip, code, expires and packets", function()
    local parsed = drop_events.parse_seen(seen_json("wh_drop_seen4", {
      { mac = "AA:BB:CC:11:22:33", ip = "1.2.3.4", code = 3, expires = 54, packets = 5 },
      { mac = "aa:bb:cc:11:22:33", ip = "5.6.7.8", code = 1, expires = 12, packets = 2 },
    }))
    assert.is_not_nil(parsed)
    assert.equal(60,  parsed.timeout)
    assert.equal(256, parsed.size)
    assert.equal(2,   #parsed.elems)
    assert.same({ mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 3, expires = 54, packets = 5 },
                parsed.elems[1])
    assert.same({ mac = "aa:bb:cc:11:22:33", ip = "5.6.7.8", code = 1, expires = 12, packets = 2 },
                parsed.elems[2])
  end)

  it("reads a v6 element", function()
    local parsed = drop_events.parse_seen(seen_json("wh_drop_seen6", {
      { mac = "aa:bb:cc:11:22:33", ip = "2001:db8::1", code = 2, expires = 30, packets = 1 },
    }))
    assert.equal("2001:db8::1", parsed.elems[1].ip)
    assert.equal(2, parsed.elems[1].code)
  end)

  it("returns an empty element list for an empty map", function()
    local parsed = drop_events.parse_seen(seen_json("wh_drop_seen4", {}))
    assert.is_not_nil(parsed)
    assert.same({}, parsed.elems)
  end)

  it("returns nil for empty or malformed output (map missing mid render swap)", function()
    assert.is_nil(drop_events.parse_seen(nil))
    assert.is_nil(drop_events.parse_seen(""))
    assert.is_nil(drop_events.parse_seen("not json"))
  end)
end)

describe("drop_events.parse_reasons", function()
  it("maps each code to the reason string in its element comment", function()
    local r = drop_events.parse_reasons(reasons_json({
      [1] = "Paused", [2] = "host:tiktok.com", [3] = "category:ads", [4] = "CheckedOut",
    }))
    assert.same({ [1] = "Paused", [2] = "host:tiktok.com", [3] = "category:ads", [4] = "CheckedOut" }, r)
  end)

  it("returns an empty table for a set with no elements, nil for bad output", function()
    assert.same({}, drop_events.parse_reasons(reasons_json({})))
    assert.is_nil(drop_events.parse_reasons(""))
  end)
end)

describe("drop_events.take_new", function()
  local function el(ip, expires, packets)
    return { mac = "aa:bb:cc:11:22:33", ip = ip, code = 1, expires = expires, packets = packets }
  end

  it("treats a first sighting as new and a later sighting of the same element as old", function()
    local prev = {}
    assert.equal(1, #drop_events.take_new(prev, { el("1.2.3.4", 58, 1) }))
    -- Same element, timer counting down, more packets: the kernel has already
    -- collapsed the retries into it.
    assert.equal(0, #drop_events.take_new(prev, { el("1.2.3.4", 50, 9) }))
  end)

  it("treats an element whose timer went UP as new (it expired and was added again)", function()
    local prev = {}
    drop_events.take_new(prev, { el("1.2.3.4", 3, 4) })
    assert.equal(1, #drop_events.take_new(prev, { el("1.2.3.4", 59, 1) }))
  end)

  it("treats an element whose counter went DOWN as new (table recreated by an apply)", function()
    local prev = {}
    drop_events.take_new(prev, { el("1.2.3.4", 40, 7) })
    assert.equal(1, #drop_events.take_new(prev, { el("1.2.3.4", 40, 1) }))
  end)

  it("forgets elements that are gone, so prev stays bounded by the map size", function()
    local prev = {}
    drop_events.take_new(prev, { el("1.2.3.4", 40, 1), el("5.6.7.8", 40, 1) })
    drop_events.take_new(prev, { el("5.6.7.8", 30, 1) })
    local n = 0
    for _ in pairs(prev) do n = n + 1 end
    assert.equal(1, n)
  end)
end)

describe("drop_events.build_event", function()
  it("builds a connection_attempt with allowed=false and the reason", function()
    local ev = drop_events.build_event({
      mac      = "aa:bb:cc:11:22:33",
      dst_ip   = "1.2.3.4",
      hostname = "youtube.com",
      reason   = "Paused",
      ts       = "2026-05-27T12:00:00Z",
    })
    assert.equal("connection_attempt", ev["type"])
    assert.equal("aa:bb:cc:11:22:33",  ev.mac)
    assert.equal(false,                ev.allowed)
    assert.equal("Paused",             ev.reason)
    assert.equal("1.2.3.4",            ev.destIp)
    assert.equal("2026-05-27T12:00:00Z", ev.ts)
    assert.same({ type = "fqdn", value = "youtube.com" }, ev.host)
  end)

  it("falls back to an ipv4 / ipv6 host tag when there is no hostname", function()
    local v4 = drop_events.build_event({ mac = "aa:bb:cc:11:22:33", dst_ip = "1.2.3.4",
                                         reason = "TimeLimit", ts = "t" })
    assert.same({ type = "ipv4", value = "1.2.3.4" }, v4.host)
    local v6 = drop_events.build_event({ mac = "aa:bb:cc:11:22:33", dst_ip = "2001:db8::1",
                                         reason = "Schedule", ts = "t" })
    assert.same({ type = "ipv6", value = "2001:db8::1" }, v6.host)
  end)
end)

describe("drop_events.poll (end to end over canned nft output)", function()
  local NOW = 1764500000 -- epoch seconds

  local function run(outputs, state, extra)
    local exec, ran = fake_exec(outputs)
    local batched, results = {}, {}
    local cfg = {
      exec            = exec,
      state           = state,
      now             = NOW,
      batcher         = { add = function(ev) batched[#batched + 1] = ev end },
      lookup_hostname = function(ip) if ip == "1.2.3.4" then return "youtube.com" end end,
      on_result       = function(result, n) results[result] = (results[result] or 0) + (n or 1) end,
    }
    for k, v in pairs(extra or {}) do cfg[k] = v end
    drop_events.poll(cfg)
    return batched, results, ran
  end

  local outputs = {
    [CMD4] = seen_json("wh_drop_seen4", {
      { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 2, expires = 50, packets = 5 },
      { mac = "aa:bb:cc:11:22:33", ip = "9.9.9.9", code = 1, expires = 59, packets = 1 },
    }),
    [CMD6] = seen_json("wh_drop_seen6", {
      { mac = "de:ad:be:ef:00:01", ip = "2001:db8::1", code = 3, expires = 20, packets = 2 },
    }),
    [CMDR] = reasons_json({ [1] = "CheckedOut", [2] = "host:youtube.com", [3] = "Unmanaged" }),
  }

  it("emits one event per new element, labelled from wh_drop_reasons", function()
    local batched, results = run(outputs, {})
    assert.equal(3, #batched)
    local by_ip = {}
    for _, ev in ipairs(batched) do by_ip[ev.destIp] = ev end
    assert.equal("host:youtube.com", by_ip["1.2.3.4"].reason)
    assert.same({ type = "fqdn", value = "youtube.com" }, by_ip["1.2.3.4"].host)
    assert.equal("CheckedOut",       by_ip["9.9.9.9"].reason)
    assert.same({ type = "ipv4", value = "9.9.9.9" }, by_ip["9.9.9.9"].host)
    assert.equal("Unmanaged",        by_ip["2001:db8::1"].reason)
    assert.equal("de:ad:be:ef:00:01", by_ip["2001:db8::1"].mac)
    for _, ev in ipairs(batched) do assert.equal(false, ev.allowed) end
    assert.equal(3, results.emitted)
  end)

  it("stamps ts with the time the element was added, not the poll time", function()
    local batched = run(outputs, {})
    local by_ip = {}
    for _, ev in ipairs(batched) do by_ip[ev.destIp] = ev end
    -- expires 50 of a 60s timeout: added 10s before the poll.
    assert.equal(os.date("!%Y-%m-%dT%H:%M:%SZ", NOW - 10), by_ip["1.2.3.4"].ts)
    assert.equal(os.date("!%Y-%m-%dT%H:%M:%SZ", NOW - 40), by_ip["2001:db8::1"].ts)
  end)

  it("emits nothing for elements it already reported, and skips the reasons read", function()
    local state = {}
    run(outputs, state)
    local batched, results, ran = run(outputs, state)
    assert.equal(0, #batched)
    assert.is_nil(results.emitted)
    for _, cmd in ipairs(ran) do
      assert.are_not.equal(CMDR, cmd, "reasons set read with nothing new to label")
    end
  end)

  -- Review of #3022: every policy apply deletes and recreates the table, which
  -- empties the maps, so the next drop of an ongoing blocked flow re-adds an
  -- element that take_new rightly sees as new. That must not become a second
  -- event inside the window the map itself would have collapsed it into.
  it("does not re-report a flow that an apply re-added within the map timeout", function()
    local state = {}
    local first = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 55, packets = 9 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    assert.equal(1, #run(first, state))
    -- 20s later an apply has recreated the table; the flow is still blocked.
    local after_apply = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 59, packets = 1 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    assert.equal(0, #run(after_apply, state, { now = NOW + 20 }))
  end)

  it("keeps its record of recent reports through a poll where no map could be read", function()
    local state = {}
    local out = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 59, packets = 3 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    assert.equal(1, #run(out, state))
    -- Mid-apply: the table is being recreated and neither map lists.
    run({}, state, { now = NOW + 5 })
    local after_apply = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 59, packets = 1 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    assert.equal(0, #run(after_apply, state, { now = NOW + 6 }))
  end)

  it("reports the flow again once a full map timeout has passed", function()
    local state = {}
    local out = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 59, packets = 1 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    assert.equal(1, #run(out, state))
    local later = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 59, packets = 1 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    -- The element went away in between (expired), then came back.
    run({ [CMD4] = seen_json("wh_drop_seen4", {}), [CMD6] = seen_json("wh_drop_seen6", {}) },
        state, { now = NOW + 61 })
    assert.equal(1, #run(later, state, { now = NOW + 62 }))
  end)

  it("only ever runs `nft -j list` on the wifihaven maps and set, never logread", function()
    local _, _, ran = run(outputs, {})
    assert.is_true(#ran > 0)
    for _, cmd in ipairs(ran) do
      assert.is_truthy(cmd == CMD4 or cmd == CMD6 or cmd == CMDR, "unexpected command: " .. cmd)
    end
  end)

  it("drops an element whose code has no reason, and counts it as unlabeled", function()
    local out = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 7, expires = 50, packets = 1 },
      }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    local batched, results = run(out, {})
    assert.equal(0, #batched)
    assert.equal(1, results.unlabeled)
  end)

  it("counts a map at capacity as map_full, once per full map per poll", function()
    local out = {
      [CMD4] = seen_json("wh_drop_seen4", {
        { mac = "aa:bb:cc:11:22:33", ip = "1.2.3.4", code = 1, expires = 50, packets = 1 },
        { mac = "aa:bb:cc:11:22:33", ip = "5.6.7.8", code = 1, expires = 50, packets = 1 },
      }, { size = 2 }),
      [CMD6] = seen_json("wh_drop_seen6", {}),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    local batched, results = run(out, {})
    assert.equal(2, #batched)
    assert.equal(1, results.map_full)
  end)

  it("counts an unreadable map as read_failed and still reads the other family", function()
    local out = {
      [CMD6] = seen_json("wh_drop_seen6", {
        { mac = "de:ad:be:ef:00:01", ip = "2001:db8::1", code = 1, expires = 20, packets = 2 },
      }),
      [CMDR] = reasons_json({ [1] = "Paused" }),
    }
    local batched, results = run(out, {})
    assert.equal(1, #batched)
    assert.equal(1, results.read_failed)
  end)

  it("canonicalizes the destination before the hostname lookup (#1793)", function()
    local host_norm = require("host_norm")
    local cache = { [host_norm.canon_ip("2607:f8b0:400f:801::2002")] = "pagead2.googlesyndication.com" }
    local out = {
      [CMD4] = seen_json("wh_drop_seen4", {}),
      [CMD6] = seen_json("wh_drop_seen6", {
        { mac = "04:72:ef:d6:e4:5a", ip = "2607:f8b0:400f:801::2002", code = 1, expires = 59, packets = 1 },
      }),
      [CMDR] = reasons_json({ [1] = "category:ads" }),
    }
    local batched = run(out, {}, {
      lookup_hostname = function(ip) return cache[host_norm.canon_ip(ip)] end,
    })
    assert.equal(1, #batched)
    assert.same({ type = "fqdn", value = "pagead2.googlesyndication.com" }, batched[1].host)
    assert.equal("category:ads", batched[1].reason)
  end)
end)

describe("drop_events.pipeline_interval (#2620)", function()
  it("keeps the HTTP-path interval when the ws link is not healthy", function()
    assert.are.equal(5, drop_events.pipeline_interval(5, 1, false))
  end)

  it("drops to the agent tick interval on the ws path", function()
    assert.are.equal(1, drop_events.pipeline_interval(5, 1, true))
  end)

  -- The ws path must never be SLOWER than the HTTP path it exists to beat, no
  -- matter what conntrack_tick_interval has been tuned to.
  it("never lets the ws path come out slower than the HTTP cadence", function()
    assert.are.equal(5, drop_events.pipeline_interval(5, 30, true))
    assert.are.equal(5, drop_events.pipeline_interval(5, 5, true))
  end)
end)

describe("drop_events.due (#2620)", function()
  it("is false before the interval has elapsed and true at/after it", function()
    assert.is_false(drop_events.due(103, 100, 5))
    assert.is_true(drop_events.due(105, 100, 5))
    assert.is_true(drop_events.due(140, 100, 5))
  end)

  it("fires on the first tick against the zero anchor the agent boots with", function()
    assert.is_true(drop_events.due(3600, 0, 5))
    assert.is_false(drop_events.due(0, 0, 5))
  end)

  it("runs once per ws interval across a burst of on_tick calls", function()
    local anchor, runs = 0, 0
    local interval = drop_events.pipeline_interval(5, 1, true)
    for i = 1, 10 do
      local mono = i * 0.1
      if drop_events.due(mono, anchor, interval) then
        anchor = mono
        runs = runs + 1
      end
    end
    assert.are.equal(1, runs)
  end)
end)
