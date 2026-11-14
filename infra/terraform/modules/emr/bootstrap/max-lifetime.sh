#!/bin/bash
# max-lifetime.sh - EMR bootstrap action: hard upper bound on cluster lifetime.
#
# Owner: infra-engineer (infra/**). Uploaded to the artifacts bucket by modules/emr and run by EMR
# on every node at provisioning time with one argument: the lifetime in minutes.
# On the primary node only it schedules an OS halt after that many minutes; losing the primary
# terminates the cluster. It is the backstop behind the client wall-clock bound of
# scripts/run-bounded-pipeline.sh and the Step Functions timeout (see their headers).
# It makes no AWS call and reads no credentials.
set -euo pipefail

minutes="${1:-}"
if ! [[ "$minutes" =~ ^[0-9]+$ ]] || [ "$minutes" -lt 30 ] || [ "$minutes" -gt 360 ]; then
  echo "max-lifetime: expected minutes 30..360, got '${minutes}'" >&2
  exit 2
fi

info=/mnt/var/lib/info/instance.json
if [ -f "$info" ] && grep -Eq '"isMaster"[[:space:]]*:[[:space:]]*true' "$info"; then
  sudo shutdown -h "+${minutes}" "ScholarChain max-lifetime bound (${minutes} min) reached"
  echo "max-lifetime: primary node halts in ${minutes} minutes"
else
  echo "max-lifetime: not the primary node; nothing scheduled"
fi
