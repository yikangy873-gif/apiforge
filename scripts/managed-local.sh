#!/usr/bin/env bash
# Use the installed local LaunchAgents; protected runtime configuration stays outside Git.
set -euo pipefail
action="${1:-status}"
case "$action" in start|status) ;; *) echo "Usage: $0 [start|status]" >&2; exit 2 ;; esac
domain="gui/$(id -u)"
labels=(com.lingye.backend com.lingye.boot com.lingye.shared-agent.local com.lingye.frontend com.lingye.agent-console)
if [[ "$action" == start ]]; then
  for label in "${labels[@]}"; do
    if ! launchctl print "$domain/$label" >/dev/null 2>&1; then
      plist="$HOME/Library/LaunchAgents/$label.plist"
      [[ -f "$plist" ]] || { echo "Missing local configuration: $plist" >&2; exit 1; }
      launchctl bootstrap "$domain" "$plist"
    fi
  done
fi
failed=0
for label in "${labels[@]}"; do
  if launchctl print "$domain/$label" >/dev/null 2>&1; then
    echo "$label: registered"
  else
    echo "$label: missing"; failed=1
  fi
done
for url in http://127.0.0.1:18080/api/apps http://127.0.0.1:18081/actuator/health/readiness http://127.0.0.1:18180/health/ready http://127.0.0.1:5173/ http://127.0.0.1:5180/; do
  if curl --fail --silent --output /dev/null --max-time 3 "$url"; then
    echo "$url: ready"
  else
    echo "$url: unavailable"; failed=1
  fi
done
exit "$failed"
