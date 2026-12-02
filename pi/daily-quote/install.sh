#!/bin/bash
# Installs the quote-of-the-day service. Run on the Pi:  bash ~/daily-quote/install.sh
# The Readwise token goes in /etc/daily-quote/readwise_token (scripts\set-readwise-token.ps1 from the PC).
set -e
cd "$(dirname "$0")"
sudo mkdir -p /etc/daily-quote /var/lib/daily-quote
sudo chown "$(whoami)" /etc/daily-quote /var/lib/daily-quote
touch /etc/daily-quote/readwise_token
chmod 600 /etc/daily-quote/readwise_token
sed -e "s/^User=.*/User=$(whoami)/" -e "s#/home/pi/daily-quote#$(pwd)#" daily-quote.service \
  | sudo tee /etc/systemd/system/daily-quote.service >/dev/null
sudo systemctl daemon-reload
sudo systemctl enable --now daily-quote.service
sleep 2
systemctl --no-pager --lines=5 status daily-quote.service | head -8
