#!/bin/bash
cd "$(dirname "$0")"
if ! command -v node >/dev/null 2>&1; then
  echo "Node.js is not installed. Opening nodejs.org — install the LTS version, then run this again."
  open https://nodejs.org
  read -p "Press Enter to close"
  exit 1
fi
node server.js
