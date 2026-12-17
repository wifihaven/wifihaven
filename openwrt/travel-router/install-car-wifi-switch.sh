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

sed -i '/car-wifi-switch/d' /etc/crontabs/root
echo "* * * * * /usr/sbin/car-wifi-switch '$HOME_SSID'" >> /etc/crontabs/root
/etc/init.d/cron restart

for f in /usr/sbin/car-wifi-switch /etc/init.d/car-wifi-switch /etc/crontabs/root; do
  grep -qxF "$f" /etc/sysupgrade.conf || echo "$f" >> /etc/sysupgrade.conf
done
echo "car-wifi-switch installed for home network '$HOME_SSID'"
