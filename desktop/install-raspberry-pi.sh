#!/bin/bash
# XR·LITE on a Raspberry Pi (or any Linux box) connected to the same router as the XR18.
# Runs the bridge in the background on every boot, so phones/computers just open http://<pi-ip>:8018
set -e
DIR="$(cd "$(dirname "$0")" && pwd)"
if ! command -v node >/dev/null 2>&1; then
  echo "Installing Node.js…"
  sudo apt-get update && sudo apt-get install -y nodejs
fi
NODE="$(command -v node)"
sudo tee /etc/systemd/system/xr-lite.service >/dev/null <<EOF
[Unit]
Description=XR-LITE mixer bridge
After=network-online.target
Wants=network-online.target

[Service]
WorkingDirectory=$DIR
ExecStart=$NODE $DIR/server.js
Environment=NO_OPEN=1
Restart=always
User=$USER

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable --now xr-lite
echo
echo "XR-LITE is running. Open on any phone/computer on this network:"
hostname -I | awk '{print "  http://"$1":8018"}'
