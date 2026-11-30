"""#1122/#3014 — router deploy gate: forward-drop visibility via the nft drop maps.

Runs in the same Gate 2 (fake API + real router VM) lane as test_pause.py.
Validates the router-side half of blocked-traffic events:

  1. The deployed agent ships `drop_events.lua` and no longer ships the
     `wifihaven-nflog-tail` sidecar, and `render.lua` installs per-MAC drop
     rules each preceded by a rule that records the flow in the
     `wh_drop_seen4/6` maps, with the `wh_drop_reasons` set naming the code.
     This guards the data-plane contract end-to-end across the package build.

  2. With the snapshot pausing a MAC, the agent's poll of those maps posts a
     synthesized `connection_attempt(allowed=false, reason=Paused)` event for
     client traffic to the fake API, and the kernel log carries no `wh_drop:`
     line for it. This validates the full nft map → agent →
     /api/router/events path on the real OpenWRT VM, and that blocked traffic
     no longer reaches the syslog ring (#3014). Companion ingest coverage:
     RouterIngestSpec (#1116) and the agent-unit drop_events_spec poll tests.
"""
from __future__ import annotations

import json
import logging

import pytest

from lib.traffic import http_get
from lib.vm import router_ssh
from lib.wait import wait_until

from .snapshot_builder import snapshot_with_assigned_device

log = logging.getLogger(__name__)

pytestmark = pytest.mark.drop_events


def _reason_codes() -> dict[str, int]:
    """reason -> code from the live `wh_drop_reasons` set."""
    res = router_ssh(
        "nft -j list set inet wifihaven wh_drop_reasons 2>/dev/null || true",
        check=False, timeout=10,
    )
    try:
        items = json.loads(res.stdout or "{}").get("nftables", [])
    except ValueError:
        return {}
    out: dict[str, int] = {}
    for item in items:
        for e in (item.get("set") or {}).get("elem") or []:
            inner = e.get("elem") if isinstance(e, dict) else None
            if isinstance(inner, dict) and "comment" in inner:
                out[inner["comment"]] = int(inner["val"])
    return out


# ── static deploy contract ──────────────────────────────────────────────────


def test_drop_events_module_installed_and_nflog_sidecar_gone(router):
    """The agent package ships drop_events.lua, and the logread-tailing
    wifihaven-nflog-tail sidecar is gone (#3014).

    A package-build regression that drops drop_events.lua fails the agent boot
    via `require("wifihaven.drop_events")`; this catches it at deploy time."""
    res = router_ssh(
        "test -f /usr/lib/lua/wifihaven/drop_events.lua "
        "&& ! test -e /usr/sbin/wifihaven-nflog-tail "
        "&& ! test -e /usr/lib/lua/wifihaven/nflog.lua && echo ok || echo bad",
        check=False, timeout=10,
    )
    assert (res.stdout or "").strip() == "ok", (
        f"drop_events.lua missing or nflog leftovers present on router: "
        f"stdout={res.stdout!r} stderr={res.stderr!r}"
    )


def test_paused_snapshot_records_drops_in_the_seen_maps(router, client, fake_api):
    """With a paused profile, the live ruleset precedes the per-MAC
    `counter drop comment "wh_drop:<mac>:Paused"` with a rule that adds the flow
    to @wh_drop_seen4 / @wh_drop_seen6, wh_drop_reasons names `Paused`, and
    nothing in the table logs to the kernel ring."""
    mac = client.mac

    paused = snapshot_with_assigned_device(
        etag='"sha256:drop-events-paused-v1"',
        mac=mac,
        paused=True,
    )
    paused_etag = fake_api.serve_snapshot(paused)
    fake_api.wait_for_etag_served(etag=paused_etag, timeout_s=240)

    def _rules_landed():
        res = router_ssh(
            "nft list chain inet wifihaven wifihaven_block 2>/dev/null || true",
            check=False, timeout=10,
        )
        body = res.stdout or ""
        code = _reason_codes().get("Paused")
        if code is None:
            return None
        needles = [
            f"ether saddr {mac}",
            f"add @wh_drop_seen4 {{ ether saddr . ip daddr : 0x{code:08x} }}",
            f"add @wh_drop_seen6 {{ ether saddr . ip6 daddr : 0x{code:08x} }}",
            f'counter packets',
            f'comment "wh_drop:{mac}:Paused"',
        ]
        if all(n in body for n in needles):
            return body
        return None

    body = wait_until(
        _rules_landed,
        timeout_s=60,
        interval_s=2,
        description=f"seen-map rules + wh_drop comment for {mac}",
    )
    table = router_ssh("nft list table inet wifihaven", check=False, timeout=10).stdout or ""
    assert "log prefix" not in table, "wifihaven table still logs to the kernel ring"
    assert body


# ── dynamic event emission (#3014) ───────────────────────────────────────────


def test_paused_mac_https_traffic_surfaces_as_drop_event(router, client, fake_api):
    """Drive HTTPS (port 443) from a paused MAC and assert a synthesized
    `connection_attempt(allowed=false, reason=Paused)` arrives at the fake, and
    that no `wh_drop:` line for this MAC reached the kernel log.

    HTTPS specifically — port 80 has a DNAT redirect to the local block page,
    so a port-80 hit gets *forwarded* to uhttpd and is observed by the
    conntrack-confirmed path. Anything that isn't port 80 is dropped in the
    forward chain before conntrack confirms, so only the drop-map poll can
    surface it.
    """
    mac = client.mac

    paused = snapshot_with_assigned_device(
        etag='"sha256:drop-events-emit-v1"',
        mac=mac,
        paused=True,
    )
    fake_api.wait_for_etag_served(
        etag=fake_api.serve_snapshot(paused), timeout_s=240,
    )

    # Drop happens at the forward chain — the connect attempt is enough; we
    # don't care whether the TLS handshake completes (it won't).
    http_get(client, "https://example.com/", timeout_s=5)

    def _event_landed():
        evs = fake_api.events_for_mac(mac, allowed=False, reason="Paused")
        return evs or None

    wait_until(
        _event_landed,
        timeout_s=120,
        interval_s=2,
        description=f"drop-map Paused event for {mac}",
    )

    logged = router_ssh("logread", check=False, timeout=10).stdout or ""
    assert f"wh_drop:{mac}".lower() not in logged.lower(), (
        "blocked traffic reached the kernel log; it should only go through the drop maps"
    )
