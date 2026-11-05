#!/usr/bin/env bash
# Shared bounded request loop for the DOI-driven subset fetchers (fetch-openalex-subset.sh,
# fetch-crossref-subset.sh, fetch-orcid-subset.sh). Owner: dataset-engineer. Sourced after lib.sh,
# never executed. Documentation: datasets/schemas/doi-subsets.md.
#
# Bounds (defaults, overridable per run by flags, never above the ceilings):
#   items requested per run     --max-dois / --max-orcids   default 50 / 25, ceiling 2000 / 500
#   spacing between requests    --min-interval-ms           default 1000, floor 250, ceiling 60000
#   attempts per item           --max-attempts              default 3, ceiling 5
#   backoff after a retryable   2 s, 4 s, 8 s ... capped at 60 s; a numeric Retry-After is honoured
#   failure (429, 5xx, no         up to 120 s
#   response)
#   consecutive failed items    5, then the run stops (exit 4)
#   response size               4 MiB per request (larger responses are discarded, not retried)
#
# Resumable and idempotent: <dir>/status.tsv records the latest state per item (ok, miss, or
# error-*). A re-run skips ok and miss items without a request and retries error items, so an
# interrupted run continues where it stopped and a completed run makes no request at all.
DS_SUBSET_INTERVAL_MS_DEFAULT=1000
DS_SUBSET_INTERVAL_MS_FLOOR=250
DS_SUBSET_INTERVAL_MS_CEILING=60000
DS_SUBSET_ATTEMPTS_DEFAULT=3
DS_SUBSET_ATTEMPTS_CEILING=5
DS_SUBSET_BACKOFF_BASE_S=2
DS_SUBSET_BACKOFF_CAP_S=60
DS_SUBSET_RETRY_AFTER_CAP_S=120
DS_SUBSET_MAX_CONSECUTIVE_ERRORS=5
DS_SUBSET_RESPONSE_MAX_BYTES=$((4 * 1024 * 1024))
# No contact address, name, or token is part of the User-Agent.
DS_SUBSET_USER_AGENT="ScholarChain-datasets/1 (bounded DOI subset fetch)"

# ds_subset_check_bounds <items> <items-ceiling> <items-flag> <interval-ms> <attempts>
ds_subset_check_bounds() {
  ds_is_uint "$1" && [ "$1" -ge 1 ] && [ "$1" -le "$2" ] || ds_die "$3 must be between 1 and $2, got '$1'"
  ds_is_uint "$4" && [ "$4" -ge "$DS_SUBSET_INTERVAL_MS_FLOOR" ] && [ "$4" -le "$DS_SUBSET_INTERVAL_MS_CEILING" ] \
    || ds_die "--min-interval-ms must be between $DS_SUBSET_INTERVAL_MS_FLOOR and $DS_SUBSET_INTERVAL_MS_CEILING, got '$4'"
  ds_is_uint "$5" && [ "$5" -ge 1 ] && [ "$5" -le "$DS_SUBSET_ATTEMPTS_CEILING" ] \
    || ds_die "--max-attempts must be between 1 and $DS_SUBSET_ATTEMPTS_CEILING, got '$5'"
}

# ds_subset_sleep_ms <ms>: every rate-limit and backoff wait goes through here (external sleep, so
# the validator can stub and count it).
ds_subset_sleep_ms() {
  [ "$1" -gt 0 ] || return 0
  sleep "$(awk -v m="$1" 'BEGIN { printf "%.3f", m / 1000 }')"
}

# ds_subset_run <plan.tsv> <dir> <max-items> <interval-ms> <max-attempts> <accept> <contact-param> <hook>
# plan.tsv lines: item<TAB>key<TAB>url. <hook> item key raw-file record-file returns 0 when the
# response is valid and the record was written. <contact-param> is the query parameter name for
# SCHOLARCHAIN_API_CONTACT ('' = never send one). Sets DS_SUBSET_REQUESTED, DS_SUBSET_ATTEMPTS,
# DS_SUBSET_SKIPPED, and DS_SUBSET_STOP (complete, max-items, or consecutive-errors).
ds_subset_run() {
  local plan="$1" dir="$2" max_items="$3" interval="$4" max_attempts="$5" accept="$6" cparam="$7" hook="$8"
  local status="$dir/status.tsv" item key url req_url attempt state http rc wait consec=0 first=1 contact it st
  local -A latest=()
  # Raw responses of a killed run are never kept (ORCID raw XML is personal data).
  rm -rf -- "$dir/tmp"
  mkdir -p "$dir/records" "$dir/tmp"
  touch "$status"
  while IFS=$'\t' read -r it st; do
    [ -n "$it" ] && latest["$it"]="$st"
  done < <(awk -F'\t' 'NF >= 2 { s[$1] = $2 } END { for (k in s) print k "\t" s[k] }' "$status")
  contact="$(ds_api_contact)"
  DS_SUBSET_REQUESTED=0
  DS_SUBSET_ATTEMPTS=0
  DS_SUBSET_SKIPPED=0
  DS_SUBSET_STOP=complete
  while IFS=$'\t' read -r -u 3 item key url; do
    [ -n "$item" ] || continue
    case "${latest[$item]:-}" in
      ok | miss) DS_SUBSET_SKIPPED=$((DS_SUBSET_SKIPPED + 1)); continue ;;
    esac
    if [ "$DS_SUBSET_REQUESTED" -ge "$max_items" ]; then DS_SUBSET_STOP=max-items; break; fi
    DS_SUBSET_REQUESTED=$((DS_SUBSET_REQUESTED + 1))
    req_url="$url"
    if [ -n "$contact" ] && [ -n "$cparam" ]; then
      case "$url" in *\?*) req_url="$url&$cparam=$contact" ;; *) req_url="$url?$cparam=$contact" ;; esac
    fi
    attempt=0
    state=error-retryable
    http=000
    while [ "$attempt" -lt "$max_attempts" ]; do
      if [ "$first" = 1 ]; then first=0; else ds_subset_sleep_ms "$interval"; fi
      attempt=$((attempt + 1))
      DS_SUBSET_ATTEMPTS=$((DS_SUBSET_ATTEMPTS + 1))
      rc=0
      ds_net_api_get "$req_url" "$dir/tmp/$key.raw" "$DS_SUBSET_RESPONSE_MAX_BYTES" "$accept" "$DS_SUBSET_USER_AGENT" || rc=$?
      http="$DS_HTTP_STATUS"
      if [ "$rc" = 2 ]; then state=error-too-large; break; fi
      case "$http" in
        200)
          if "$hook" "$item" "$key" "$dir/tmp/$key.raw" "$dir/records/$key.json" 2> "$dir/tmp/hook.err"; then
            state=ok
          else
            state=error-invalid
            ds_log "invalid response for item $((DS_SUBSET_REQUESTED)): $(tail -n 1 "$dir/tmp/hook.err")"
          fi
          break ;;
        404) state=miss; break ;;
        429 | 5[0-9][0-9] | 000) state=error-retryable ;;
        *) state=error-http; break ;;
      esac
      [ "$attempt" -lt "$max_attempts" ] || break
      wait=$((DS_SUBSET_BACKOFF_BASE_S << (attempt - 1)))
      [ "$wait" -le "$DS_SUBSET_BACKOFF_CAP_S" ] || wait="$DS_SUBSET_BACKOFF_CAP_S"
      if ds_is_uint "${DS_RETRY_AFTER:-}" && [ "$DS_RETRY_AFTER" -gt "$wait" ]; then
        wait="$DS_RETRY_AFTER"
        [ "$wait" -le "$DS_SUBSET_RETRY_AFTER_CAP_S" ] || wait="$DS_SUBSET_RETRY_AFTER_CAP_S"
      fi
      ds_log "HTTP $http, attempt $attempt of $max_attempts; backing off ${wait}s"
      ds_subset_sleep_ms $((wait * 1000))
    done
    rm -f "$dir/tmp/$key.raw" "$dir/tmp/$key.raw.part" "$dir/tmp/hook.err"
    # The status file records the request URL without any contact parameter (it is in the plan).
    printf '%s\t%s\t%s\t%s\t%s\n' "$item" "$state" "$http" "$attempt" "$(ds_now_utc)" >> "$status"
    case "$state" in
      ok | miss) consec=0 ;;
      *)
        consec=$((consec + 1))
        if [ "$consec" -ge "$DS_SUBSET_MAX_CONSECUTIVE_ERRORS" ]; then
          DS_SUBSET_STOP=consecutive-errors
          ds_log "stopping: $consec consecutive failed items (last HTTP $http)"
          break
        fi ;;
    esac
  done 3< "$plan"
  rmdir "$dir/tmp" 2> /dev/null || true
}

# ds_subset_finish <source> <plan> <dir> <jsonl> <extra provenance KEY=VALUE...>: assemble the
# JSON Lines output in plan order and write its provenance with the run counts. Exit 4 when the
# run stopped on consecutive errors.
ds_subset_finish() {
  local source="$1" plan="$2" dir="$3" out="$4" counts
  shift 4
  counts="$("${DS_PY[@]}" -I "$DS_LIB_DIR/subset_tools.py" assemble --source "$source" --plan "$plan" \
    --status "$dir/status.tsv" --records "$dir/records" --out "$out")" || ds_die "assemble failed for $source"
  local -a kv=()
  IFS=' ' read -r -a kv <<< "$counts"
  ds_write_provenance "$out" "kind=bounded-api-subset" "source=$source" "plan_sha256=$(ds_sha256 "$plan")" \
    "requests_this_run=$DS_SUBSET_REQUESTED" "attempts_this_run=$DS_SUBSET_ATTEMPTS" \
    "skipped_already_done=$DS_SUBSET_SKIPPED" "stop_reason=$DS_SUBSET_STOP" \
    "contact_param=$([ -n "${SCHOLARCHAIN_API_CONTACT:-}" ] && echo sent-not-recorded || echo none)" \
    "${kv[@]}" "$@"
  printf 'RESULT source=%s %s requests_this_run=%s attempts_this_run=%s skipped_already_done=%s stop_reason=%s bytes=%s\n' \
    "$source" "$counts" "$DS_SUBSET_REQUESTED" "$DS_SUBSET_ATTEMPTS" "$DS_SUBSET_SKIPPED" "$DS_SUBSET_STOP" "$(ds_size "$out")"
  [ "$DS_SUBSET_STOP" != consecutive-errors ] || exit 4
}
