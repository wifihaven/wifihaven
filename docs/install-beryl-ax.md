# Installing WifiHaven on a GL.iNet Beryl AX (GL-MT3000) travel router

This is the hardware-specific install path for the **GL.iNet Beryl AX (GL-MT3000)**, a
pocket-sized Wi-Fi 6 travel router. It's a second router for a household
that already runs WifiHaven at home: a car router, or a router for a vacation
rental or a hotel room. Its internet comes from a phone, over a USB cable or the
phone's Wi-Fi hotspot, or from whatever Ethernet or Wi-Fi is available where you
are. It is not one of the home-router tiers in
[Choosing your hardware](install-openwrt.md#choosing-your-hardware); use a
Flint or Flint 2 for the main household router.

This doc covers everything you do to the box before and around the generic
[`install-openwrt.md`](install-openwrt.md) flow: flashing OpenWrt, setting up the travel-router
network, tethering a phone, and enrolling it in a household
that already has a home router.

> **Status (2026-12-16).** Verified on one GL-MT3000 with an iPhone: flashing
> OpenWrt 25.12.6, the router's own Wi-Fi, the WifiHaven agent install and
> enrollment on the production API, USB tethering, hotspot tethering, and
> failover between them. Android USB tethering is set up the same way but hasn't
> been tested yet.

> **Flash vanilla OpenWrt first.** Like every GL.iNet router, the Beryl AX ships
> GL.iNet's own forked firmware, which is not a verified agent target
> ([#2304](https://github.com/wifihaven/wifihaven/issues/2304)). §1 flashes it to
> vanilla OpenWrt.

## Hardware

| | |
|---|---|
| SoC | MediaTek MT7981 (filogic), dual-core ARM Cortex-A53, aarch64 |
| RAM / flash | 512 MB / 256 MB NAND (about 200 MB free for packages after the flash) |
| Wi-Fi | Dual-band Wi-Fi 6 (AX3000) |
| Ports | 1× 2.5G WAN (`eth0`), 1× gigabit LAN (`eth1`), 1× USB-A 3.0 |
| Power | USB-C, 5 V / 3 A. There is no power switch: it boots as soon as it has power. In a car, power it from a USB port or adapter that's only live while the car is running (§4.2). |
| OpenWrt target | `mediatek/filogic`, profile `glinet_gl-mt3000` |

The front LED can stay off after boot. That does not mean the router is
unpowered; check for a DHCP lease on the laptop instead.

## 1. Flash OpenWrt

### 1.1 Get the image

Use the **sysupgrade** image. The image used for the reference install
(2026-12-16) is:

```
File:    openwrt-25.12.6-mediatek-filogic-glinet_gl-mt3000-squashfs-sysupgrade.bin
SHA256:  c2965b9d49d2ff42bf00c4f04ef73eaae904f553c68af47332fec702b30bf6f4
Source:  https://downloads.openwrt.org/releases/25.12.6/targets/mediatek/filogic/
```

Check the SHA-256 of your download against the `sha256sums` file in that
directory (or the value the
[Firmware Selector](https://firmware-selector.openwrt.org/) shows for
"GL.iNet GL-MT3000") before uploading it:

```sh
shasum -a 256 openwrt-*-glinet_gl-mt3000-squashfs-sysupgrade.bin
```

For a newer release, pick the latest 25.12.x (or later) sysupgrade image for
`mediatek/filogic` / `glinet_gl-mt3000` and verify it the same way.

### 1.2 Reach the GL.iNet admin UI

1. Power the router with WAN unplugged and connect your laptop to the **LAN**
   port (the one not marked WAN).
2. The laptop gets a lease on `192.168.8.0/24`. Open `http://192.168.8.1`.
3. GL.iNet asks you to set an admin password. Set any password: the flash wipes
   it.

### 1.3 Upload the image

In the GL.iNet UI go to **System → Upgrade → Local Upgrade**, upload the image
from §1.1, **untick "Keep Settings"**, and accept the warning that this is not
GL.iNet firmware. The router reboots into OpenWrt in about three minutes. Don't
unplug it while it flashes.

### 1.4 First login

After the reboot the router is on stock OpenWrt defaults: `192.168.1.1/24`, DHCP
server on the LAN port, Wi-Fi off, **no root password**.

1. Renew the laptop's lease (unplug and replug the cable). It should get a
   `192.168.1.x` address.
2. `ssh root@192.168.1.1` and check the firmware:

   ```sh
   cat /etc/openwrt_release
   # Expect DISTRIB_RELEASE='25.12.6' and DISTRIB_TARGET='mediatek/filogic'
   cat /tmp/sysinfo/model
   # Expect: GL.iNet GL-MT3000
   ```

3. Set a root password with `passwd`. If you install your SSH key in
   `/etc/dropbear/authorized_keys`, SSH from that machine keeps logging in with
   the key and won't ask for the password. That's expected: the password is
   what LuCI and other machines use.

> **Laptop gotcha: two networks on the same subnet.** If your laptop is also on
> another network that uses `192.168.1.0/24` (an OpenWrt test router, for
> example), the router's default address collides with it, and the laptop may
> send all its traffic through the new router once it has a lease. §2.1 moves the
> LAN to its own subnet; until then you may need to turn the laptop's other
> network off.

## 2. Travel-router network setup

### 2.1 Move the LAN off 192.168.1.0/24

Pick a subnet that won't collide with the home network, with OpenWrt's default,
or with phone hotspots (iPhone hotspots use `172.20.10.0/28`). The reference
install uses `192.168.20.0/24`:

```sh
uci set system.@system[0].hostname='car'
uci set system.@system[0].zonename='America/Denver'          # your zone
uci set system.@system[0].timezone='MST7MDT,M3.2.0,M11.1.0'  # its POSIX TZ string
uci commit system
uci set network.lan.ipaddr='192.168.20.1/24'
uci commit network
/etc/init.d/system reload
/etc/init.d/network restart
```

Reconnect at `192.168.20.1`. The agent's LAN prefix is detected from
`network.lan.ipaddr` at install time, so change the subnet **before** §4.

### 2.2 Turn on Wi-Fi

Wi-Fi is off after the flash. Enable both radios with WPA2/WPA3:

```sh
for r in 0 1; do
  uci set wireless.radio$r.country='US'   # your country code
  uci set wireless.radio$r.disabled='0'   # radios ship disabled
  uci set wireless.default_radio$r.ssid='YourNetwork-Car'
  uci set wireless.default_radio$r.encryption='sae-mixed'
  uci set wireless.default_radio$r.key='your-wifi-password'
  uci set wireless.default_radio$r.disabled='0'
done
uci commit wireless
wifi reload
```

**Network name.** iPhones and iPads use a separate
private Wi-Fi address for each network name. If the travel router reuses the
home network's name and password, those devices join automatically and keep
the same MAC address, so WifiHaven recognizes them as the devices already
assigned to profiles at home. With a different name, each device shows up as a
new, unassigned device and has to be assigned again. A different name is easier
while you're testing. Switch to the home name once the router works, but first
read §4.2: other phones that know the name will join the car router too.

### 2.3 Install LuCI and the tethering packages

The router needs internet for this. Plug its **WAN** port into your home network.

> **If your home router already runs WifiHaven with the unmanaged-device policy
> set to `block`,** the travel router's WAN port is a new device to the home
> router and gets blocked. In the WifiHaven app, open **Devices**, find the
> travel router (its hostname, `car` here), and assign it to an unrestricted
> profile. That device is only the travel router's link to your home network.

```sh
apk update
apk add luci luci-ssl \
  kmod-usb-net-ipheth usbmuxd libimobiledevice-utils \
  kmod-usb-net-rndis kmod-usb-net-cdc-ncm kmod-usb-net-cdc-ether \
  travelmate luci-app-travelmate
```

- `kmod-usb-net-ipheth`, `usbmuxd`, `libimobiledevice-utils`: iPhone USB tethering.
- `kmod-usb-net-rndis`, `kmod-usb-net-cdc-ncm`, `kmod-usb-net-cdc-ether`: Android USB tethering.
- `travelmate`, `luci-app-travelmate`: joining a phone hotspot or another Wi-Fi
  network as the uplink, managed from LuCI.

## 3. Phone tethering

The router can use three uplinks. When more than one is connected, the lowest
`metric` wins: USB tethering first, then the WAN cable, then Wi-Fi.

```sh
uci set network.wan.metric='20'

# USB tethering. Android appears as usb0; an iPhone (ipheth) appears as the next
# ethN, which is eth2 on the GL-MT3000 (eth0 is WAN, eth1 is LAN).
uci set network.usbwan=interface
uci set network.usbwan.proto='dhcp'
uci set network.usbwan.device='usb0'
uci set network.usbwan.metric='10'
uci set network.iphonewan=interface
uci set network.iphonewan.proto='dhcp'
uci set network.iphonewan.device='eth2'
uci set network.iphonewan.metric='10'

# Wi-Fi uplink, managed by travelmate.
uci set network.trm_wwan=interface
uci set network.trm_wwan.proto='dhcp'
uci set network.trm_wwan.metric='30'
uci commit network

# All three go in the wan firewall zone so they're NATed like WAN.
WAN_ZONE=$(uci show firewall | sed -n "s/^firewall\.\([^.]*\)\.name='wan'$/\1/p")
for n in usbwan iphonewan trm_wwan; do uci add_list firewall.$WAN_ZONE.network=$n; done
uci commit firewall

uci set travelmate.global.trm_enabled='1'
uci set travelmate.global.trm_iface='trm_wwan'
uci commit travelmate

/etc/init.d/usbmuxd enable && /etc/init.d/usbmuxd start
/etc/init.d/network reload
/etc/init.d/firewall reload
/etc/init.d/travelmate enable && /etc/init.d/travelmate restart
```

**USB tethering.** Turn on the phone's hotspot (iPhone: Personal Hotspot;
Android: USB tethering) and plug the phone into the router's USB-A port. The
router gets an address from the phone on `iphonewan` or `usbwan`. Check with
`ifstatus iphonewan` or `ifstatus usbwan`.

An iPhone has to trust the router once before it shares its connection over
USB. The Trust prompt doesn't appear by itself: unlock the phone, then on the
router run

```sh
idevicepair pair
```

Until the phone is unlocked, the command fails with "a passcode is set"; run it again.
When "Trust This Computer?" appears, tap **Trust** and enter the passcode, and
`idevicepair pair` reports `SUCCESS`. The pairing record is saved in
`/etc/lockdown`, so it survives reboots; pair each tethering phone once.
If `iphonewan` is still down right after the first pairing, run `ifup iphonewan`.

Verified with an iPhone: after pairing, `iphonewan` got `172.20.10.3` and the
default route moved to `eth2` (metric 10), with the hotspot Wi-Fi uplink kept as
the backup route (metric 30). Unplugging the phone moved the default route to
the hotspot right away, and plugging it back in moved it back to USB within
about 30 seconds, with no manual steps.

**Wi-Fi tethering.** Turn on the phone's hotspot, then in LuCI open
**Services → Travelmate → Wireless Stations**, scan, and add the hotspot with
its password. Travelmate connects to it and falls back between saved networks
on its own. On an iPhone, turn on **Maximize Compatibility** under Personal
Hotspot so the hotspot is on 2.4 GHz, and add it on the 2.4 GHz radio
(`radio0`). That keeps the 5 GHz band free for the devices in the car. Don't
set `trm_radio`: it limits Travelmate to one radio, and an uplink saved on the
other radio then never connects.

Verified with an iPhone hotspot: from a cold start, Travelmate connected in
about 30 seconds, `trm_wwan` got `172.20.10.2`, and the default route moved to
`phy0-sta0`. Check with `/etc/init.d/travelmate status` (expect
`connected, net ok/100`) and `ip route | grep default`.

## 4. Install WifiHaven

Follow [`install-openwrt.md` §2](install-openwrt.md#2-install-with-the-one-shot-script-recommended).
A travel router joins the **same household** as your home router. Mint its
enrollment token from the same account (`https://app.wifihaven.net/routers?add=1`)
and give it a name you'll recognize, such as "Car".

The installer prompts, in order:

1. API server URL: `https://api.wifihaven.net` (the default).
2. Public SPA URL for the block page: `https://app.wifihaven.net` (the default).
3. Enrollment token: the `et_...` value.
4. LAN prefix: detected from `network.lan.ipaddr`, `192.168.20.` here. Accept it.

After enrolling, it may also offer to set DHCP `force=1` (y/N). Answering N is fine.

Verify per [`install-openwrt.md` §3](install-openwrt.md#3-verify). On OpenWrt 25.12.6, if you installed with an older `install.sh`, check [§5.1](#51-block-page-crash-loops-after-the-agent-install) too.

Profiles, schedules, and blocklists come from the household, so devices assigned
to a profile at home get the same rules on the travel router. A device the
travel router hasn't seen before (for example a laptop joining a differently
named network, §2.2) is unmanaged, and under a `block` household policy it is
blocked until you assign it.

> **Admin UI from an unassigned device.** While a device is blocked, the agent
> redirects its web traffic to the block page, but never traffic to the router's
> own addresses, so LuCI stays reachable
> ([#3052](https://github.com/wifihaven/wifihaven/issues/3052)). Agents older
> than that fix redirect LuCI too: update the agent, assign the laptop to a
> profile, or reach LuCI through SSH:
> `ssh -L 8080:127.0.0.1:80 root@192.168.20.1`, then open `http://localhost:8080`.

### 4.1 Daily time limits in the car

On the **Routers** page, turn off **Daily time limits apply on this router** for
the car router. Devices on it are then never blocked for running out of daily
minutes. Pause, schedules, app rules, and blocklists still apply, and the
minutes still count toward each profile's daily total, so time in the car shows
up at home.

### 4.2 Using the home network's name

If you give the car router your home network's name and password (§2.2), every
phone and laptop that knows that network joins the car router whenever it's on.
That causes two problems:

- When no phone is giving the car router internet, adults' phones join a
  network with no internet instead of staying on cellular.
- At home, a device that's over its daily limit could join the car router
  instead of the home router and get internet, because the car router doesn't
  enforce daily limits (§4.1).

Three things handle this:

1. **Power.** Run the router from a USB port or adapter that's only live while
   the car is running, so it's off whenever the car is parked.
2. **Car Wi-Fi only while a phone gives it internet.** Add the home Wi-Fi as a
   Travelmate uplink (Services → Travelmate → Wireless Stations, on `radio0`)
   and move it to the top of the list, so at home it's chosen over a phone's
   hotspot. Then install a small cron job that keeps the car router's own Wi-Fi
   on only while a phone gives it working internet, over USB or a hotspot. A
   phone link alone isn't enough: every minute the router checks that it can
   reach the WifiHaven API through the phone, and a WAN cable doesn't count. The
   car Wi-Fi is off while the router is on the home Wi-Fi and while it has no
   working internet. A boot script
   also turns it off at every power-on, so the car router doesn't broadcast at
   home while it starts up:

   ```sh
   uclient-fetch -qO /tmp/install-car-wifi-switch.sh \
     https://raw.githubusercontent.com/wifihaven/wifihaven/main/openwrt/travel-router/install-car-wifi-switch.sh
   sh /tmp/install-car-wifi-switch.sh 'YourNetwork'
   ```

   Use the home network's name in place of `YourNetwork`. The installer puts
   [`car-wifi-switch`](../openwrt/travel-router/car-wifi-switch) in
   `/usr/sbin`, adds a cron entry that runs it every minute, enables the
   [boot script](../openwrt/travel-router/car-wifi-switch.init), and adds them
   and the switch history (below) to `/etc/sysupgrade.conf` so they survive a
   firmware upgrade. It also
   pins the home uplink's MAC address (next paragraph), so add the home Wi-Fi
   uplink first; the installer warns if it can't find one. It's safe to re-run, for
   example after changing the home network's name.

   The car's Wi-Fi comes on within about a minute of a phone giving the router
   internet. It goes off about two minutes after the router joins the home
   Wi-Fi, or three minutes after the router loses internet. Each switch
   and each change in what the router sees (no uplink, a phone with or without
   internet, the home Wi-Fi) is written to `/root/car-wifi-switch.log`. It keeps the last 100
   lines and survives the car turning off, so you can check after a drive what
   happened. The router has no clock battery, so for the first minutes after a
   power-on its times can be off until it syncs the time; the order is still
   right. A self-hosted install needs an API address that's reachable from the
   internet, because the check goes through the phone.

   Travelmate turns a saved uplink off, and saves that, after it sees the
   network but fails to join it three times, and then never uses it again. A
   phone hotspot that shuts down partway through a join can cause that.
   `car-wifi-switch` turns such uplinks back on whenever the router has no
   internet, so it keeps trying during a drive. This also turns back on an
   uplink you turned off by hand in Travelmate; delete one instead to stop
   using it.

3. **A phone that gives the router internet.** In the car the phone can use
   USB or its hotspot. The router prefers USB when both are up, and switches
   between them without turning the car Wi-Fi off.

   - **USB.** Plug the phone into the router's USB-A port, not the USB-C port
     that powers it, with a cable that carries data. An iPhone has to trust the
     router the first time (§3). If the car uses wired CarPlay, the phone's
     port is taken, so use the hotspot.
   - **Hotspot.** An iPhone turns its hotspot's Wi-Fi off when it's locked, the
     Personal Hotspot screen is closed and nothing is connected to it. The
     router can't find it then, even by asking for the network by name. Apple's
     own devices can still join through Instant Hotspot, which needs Bluetooth;
     the router has no way to do that. A shortcut that turns Personal Hotspot
     off and then on makes it joinable while the phone is locked, and once the
     router has joined, the hotspot stays up while it's connected. To run the
     shortcut when the phone connects to the car:
     1. In the Shortcuts app, make a shortcut with two **Set Personal Hotspot**
        actions: **Off**, then **On**.
     2. Under **Automation**, add a **CarPlay** automation for **Connects** (or
        **Bluetooth**, choosing the car), set it to **Run Immediately**, and
        have it run the shortcut.

     Add the hotspot as a Travelmate uplink below the home Wi-Fi (§3).

The car router's Wi-Fi uplink has its own MAC address, so your home router sees
it as a new device the first time it connects. Under a `block` household policy
it's blocked until you assign it to the same unrestricted profile as the car
router's WAN port. Left alone, the uplink's MAC changes when the car Wi-Fi switches on
or off: the uplink takes the radio's base address when it's the only network on
the radio and a derived one otherwise, and your home router then blocks it as a
new device. The installer pins it to the derived address and prints it, so
assign that one. `uci show wireless | grep macaddr` shows it again later.

This was verified on the GL-MT3000 at home with the installer from this repo.
The router booted with its own Wi-Fi off, joined the home Wi-Fi with the pinned
MAC, and reached HTTPS sites through the home router. The cron job kept the
router's Wi-Fi off. The phone and no-uplink cases are covered by
[`car-wifi-switch.test.sh`](../openwrt/travel-router/car-wifi-switch.test.sh),
which runs the script against stubbed OpenWrt commands; the switching itself
was tested at home with an earlier version of the script. On the first drive,
with an earlier version that treated any default route as internet, the car
Wi-Fi was on but the router never got online. On OpenWrt, BusyBox's
`ip route show default` lists every route, so that check passed at every boot;
the script now checks for working internet instead.

The phone side was tested on the GL-MT3000 with an iPhone, with nothing on the
router but what the installer and §3 set up. With the phone locked and nothing
connected to its hotspot, the router couldn't see the hotspot for six minutes.
After a power cycle, the router joined the hotspot about a minute after the
shortcut ran, the car Wi-Fi came on the next minute, and an iPad on the car
Wi-Fi got online with its WifiHaven profile applied. Plugging the phone in by
USB then moved the traffic to the cable, and the car Wi-Fi stayed on. Not yet
tested: the CarPlay automation in the car and how long the hotspot stays
joinable after the shortcut runs with nothing connected.

## 5. Known issues on OpenWrt 25.12.6

### 5.1 Block page crash-loops after the agent install

The agent depends on `uhttpd-mod-lua`, and `apk` installs the feed's newer build
without upgrading the image's `uhttpd`. The two don't match; the block-page
uhttpd instance crash-loops (`Error loading <garbage> Lua handler` in
`logread`), and blocked devices get "connection refused" instead of the block
page ([#3053](https://github.com/wifihaven/wifihaven/issues/3053)).

The current `install.sh` upgrades `uhttpd` and its modules together before it
installs the agent, and its self-check fails the install if the block page
isn't answering on 8081 and 8443. On a router installed with an older
`install.sh`, fix it by hand:

```sh
apk add -u uhttpd uhttpd-mod-ubus uhttpd-mod-lua
/etc/init.d/uhttpd restart
/etc/init.d/uhttpd status   # expect: running
```

## 6. Troubleshooting

| Symptom | Cause and fix |
|---|---|
| The travel router has no internet while connected to your home network (cable or Wi-Fi). | Your home router's WifiHaven agent is blocking it as an unmanaged device. Assign it to an unrestricted profile in the app. Its WAN port and its Wi-Fi uplink are separate devices with different MACs (§4.2). |
| Your laptop loses internet while it's plugged into the travel router during setup. | The laptop is sending all its traffic through the travel router, which has no internet yet. Unplug the laptop once you can reach the router another way (for example over its WAN address from the home network), or finish §2.3 first. |
| LuCI shows the WifiHaven block page, or the browser says "connection refused". | The agent predates [#3052](https://github.com/wifihaven/wifihaven/issues/3052) and the laptop is unassigned, so it's blocked and its traffic to the router is redirected. "Refused" means the block page itself is down too (§5.1). Update the agent, assign the laptop to a profile, or use `ssh -L 8080:127.0.0.1:80 root@192.168.20.1` and open `http://localhost:8080`. |
| The car router loses internet at home after its Wi-Fi switches on or off. | The home uplink's MAC changed and your home router is blocking the new one. Re-run the installer in §4.2, which pins it, and assign the printed MAC at home. |
| Phones join the car Wi-Fi but get no internet. | No phone is giving the car router working internet, and the car Wi-Fi is still on. Run the installer in §4.2, which turns the car Wi-Fi off while there's no working internet. |
| SSH logs in without asking for the root password. | Your SSH key is in `/etc/dropbear/authorized_keys`, so key login wins. The password is still required for LuCI and for machines without the key. |
| Travelmate says `not connected` and never connects to the hotspot. | `trm_radio` limits Travelmate to one radio and the uplink is saved on the other. Remove it with `uci delete travelmate.global.trm_radio; uci commit travelmate; /etc/init.d/travelmate restart`. |
| The iPhone hotspot doesn't appear in the 2.4 GHz scan. | Turn on **Maximize Compatibility** under Personal Hotspot and keep the Personal Hotspot screen open while scanning. |
| The car Wi-Fi doesn't come on, and the phone's hotspot is on. | A locked iPhone hides its hotspot until something connects. Run the hotspot shortcut in §4.2, or open the Personal Hotspot screen. `/root/car-wifi-switch.log` shows what the router saw. |
| The phone is plugged in, but the router doesn't use USB. | It's in the USB-C power port, or the cable only charges. Use the USB-A port and a data cable. `lsusb` lists the phone once the router sees it. |

## 7. Using a different travel router

This setup is verified only on the GL-MT3000, but it should work on any travel
router that runs vanilla OpenWrt and has enough free flash for the packages in
§2.3 and the agent (about 8 MB of the overlay on our GL-MT3000). Only the flash
procedure (§1) and the interface names in §3 should change per model. To find
the USB uplink's name, run `ls /sys/class/net` with the phone plugged in, and use
that name as the `device` of `usbwan` or `iphonewan`. Everything from §4 on
should be the same.

## Recovery if the flash fails

A failed flash is recoverable. The GL-MT3000 has GL.iNet's U-Boot web recovery:

1. Unplug power. Hold the reset button, plug power back in, and keep holding
   until the LED has flashed several times (about 10 seconds).
2. Connect the laptop to the LAN port and give it a static address of
   `192.168.1.2/24`.
3. Open `http://192.168.1.1`. The U-Boot recovery page loads.
4. Upload either the OpenWrt sysupgrade image from §1.1 or GL.iNet's stock
   firmware from <https://dl.gl-inet.com/router/mt3000/>, and wait for the
   reboot.

## References

- [`install-openwrt.md`](install-openwrt.md): the generic agent install.
- OpenWrt GL-MT3000 page: <https://openwrt.org/toh/gl.inet/gl-mt3000>
- GL.iNet GL-MT3000 docs: <https://docs.gl-inet.com/router/en/4/user_guide/gl-mt3000/>
- Travelmate: <https://github.com/openwrt/packages/blob/master/net/travelmate/README.md>
