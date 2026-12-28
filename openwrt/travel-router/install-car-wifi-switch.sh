#!/bin/sh
# Install car-wifi-switch on an OpenWrt travel router.
#   sh install-car-wifi-switch.sh 'YourNetwork'
# The argument is the home network's name (SSID). Safe to re-run.
# See docs/install-beryl-ax.md §4.2.
set -e
HOME_SSID="${1:?usage: install-car-wifi-switch.sh <home-ssid>}"
case "$HOME_SSID" in *"'"*) echo "SSIDs containing ' aren't supported" >&2; exit 1 ;; esac
BASE="${CAR_WIFI_SWITCH_BASE:-https://raw.githubusercontent.com/wifihaven/wifihaven/main/openwrt/travel-router}"

uclient-fetch -qO /usr/sbin/car-wifi-switch "$BASE/car-wifi-switch"
uclient-fetch -qO /etc/init.d/car-wifi-switch "$BASE/car-wifi-switch.init"
chmod 755 /usr/sbin/car-wifi-switch /etc/init.d/car-wifi-switch
/etc/init.d/car-wifi-switch enable

touch /etc/crontabs/root
sed -i '/car-wifi-switch/d' /etc/crontabs/root
echo "* * * * * /usr/sbin/car-wifi-switch '$HOME_SSID'" >> /etc/crontabs/root
/etc/init.d/cron restart

# Pin the MAC of the home Wi-Fi uplink. Without this, the uplink takes the
# radio's base MAC when the car Wi-Fi is off and a derived one when it's on, so
# the home router sees a different device after every switch.
found=0
base=$(cat /sys/class/ieee80211/phy0/macaddress)
first=$(printf '%02x' $(( 0x${base%%:*} | 0x02 )))
pinned="$first:${base#*:}"
for sec in $(uci show wireless | sed -n "s/^wireless\.\([^.]*\)\.mode='sta'$/\1/p"); do
  [ "$(uci -q get "wireless.$sec.ssid")" = "$HOME_SSID" ] || continue
  found=1
  if [ -z "$(uci -q get "wireless.$sec.macaddr")" ]; then
    uci set "wireless.$sec.macaddr=$pinned"
    uci commit wireless
    echo "pinned the home uplink ($sec) to $pinned; assign this MAC at home"
  fi
done
if [ "$found" = 0 ]; then
  echo "warning: no saved Wi-Fi uplink named '$HOME_SSID'. Add the home Wi-Fi in" >&2
  echo "Travelmate first, then re-run this installer so it can pin the uplink's MAC." >&2
fi

for f in /usr/sbin/car-wifi-switch /etc/init.d/car-wifi-switch \
         /etc/rc.d/S15car-wifi-switch /etc/crontabs/root /root/car-wifi-switch.log; do
  grep -qxF "$f" /etc/sysupgrade.conf || echo "$f" >> /etc/sysupgrade.conf
done
echo "car-wifi-switch installed for home network '$HOME_SSID'"
