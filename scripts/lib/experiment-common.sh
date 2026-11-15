# shellcheck shell=bash
# experiment-common.sh - AWS-free helpers of run-experiment.sh, kept in a library so that the
# runner's decisions are tested in isolation by scripts/tests/run-tests.sh (the runner itself is
# executed only by experiment-engineer, docs/agents.md section 6).
#
# Owner: infra-engineer (scripts/**). Sourced, never executed. Needs lib/deploy-common.sh first
# (dc_record_line, dc_sensitive_name, dc_counters_problem, dc_counters_breach).
#   er_gate_cost_bound      cost_bound_usd of the anchored EXPERIMENT-APPROVED record
#   er_profile_var_problem  refuses a target.awsProfileFrom NAME that marks a secret
#   er_masked_lines         prints a stderr file with the profile value masked
#   er_driver_dir           the driver's own directory (live counters, temporaries)
#   er_finish_counters      the one post-driver copy of the live counters into raw/
#   er_uncopied_counters_note  the on_exit note for a run that ended before that copy
#   er_execute_outcome      the EXECUTE exit code, outcome reason, and failure message
# Nothing here calls AWS, reads a secret, or prints a variable's value.

# er_gate_cost_bound <gate text> <experiment id> <64-hex manifest sha>: prints the cost_bound_usd
# of the first line of <gate text> that is exactly one EXPERIMENT-APPROVED record (dc_record_line
# grammar) for this experiment and checksum, or nothing. A quoted, rejected, or annotated copy of
# the record is not a record and is never read.
er_gate_cost_bound() {
  local text="$1" id="$2" sha="$3" rec line
  [[ "$id" =~ ^[a-z][a-z0-9-]{2,63}$ ]] && [[ "$sha" =~ ^[0-9a-f]{64}$ ]] || return 0
  rec="EXPERIMENT-APPROVED experiment_id=$id manifest_sha256=$sha approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2}) cost_bound_usd=((0|[1-9][0-9]{0,5})\.[0-9]{2})"
  while IFS= read -r line || [ -n "$line" ]; do
    if dc_record_line "$line" "$rec"; then printf '%s' "${DC_RECORD_FIELDS[2]}"; return 0; fi
  done <<< "$text"
}

# er_profile_var_problem <variable name>: prints why <name> may not be used as the profile
# variable, or nothing. Called with the NAME before its value is read (and before any AWS call).
er_profile_var_problem() {
  if dc_sensitive_name "$1"; then
    printf 'target.awsProfileFrom names %s, whose name contains KEY, SECRET, TOKEN, PASSWORD, CREDENTIAL, or SESSION; a profile variable must not name a secret' "$1"
  fi
}

# er_masked_lines <file> <value> <variable name> [max lines, default 5]: prints at most <max>
# lines of <file>, each prefixed '    sts stderr: ', with every occurrence of <value> replaced by
# '<value of NAME>'. An empty <value> masks nothing (there is nothing to hide).
er_masked_lines() {
  local f="$1" val="$2" name="$3" max="${4:-5}" l
  [ -f "$f" ] || return 0
  while IFS= read -r l || [ -n "$l" ]; do
    [ -z "$val" ] || l="${l//"$val"/<value of $name>}"
    printf '    sts stderr: %s\n' "$l"
  done < <(head -n "$max" -- "$f")
}

# er_driver_dir <runner work dir>: creates <work>/driver (mode 700) and prints it. The driver's
# live counters file (SC_EXP_COUNTERS_FILE) is the only runner-named file in it, so a driver that
# cleans or writes temporaries next to that file can never reach the runner's own state
# (<work>/failures.jsonl, the validator outputs, sts.err), which stays one level up.
er_driver_dir() {
  local d="$1/driver"
  mkdir -m 700 -- "$d"
  printf '%s' "$d"
}

# er_finish_counters <live file> <raw counters file> <request budget> <model-call budget>
#                    <token budget>
# The post-driver copy, run once after the driver exited. When <live file> exists it is copied to
# <raw counters file> with noclobber (an existing raw file, for example one the driver wrote
# itself, is never overwritten), the copy is made read-only, checked with dc_counters_problem, and
# its final budget breach is computed. Sets:
#   ER_COUNTERS_ATTEMPTED 1 when the live file existed and the copy was tried, else 0
#   ER_COUNTERS_COPIED    1 when the copy succeeded, else 0
#   ER_COUNTERS_PROBLEM   why the counters cannot prove budget compliance, or empty
#   ER_COUNTERS_BREACH    the first breached budget of the copy, or empty
# A missing live file leaves all four at 0 or empty (er_execute_outcome reports it). Always 0.
# shellcheck disable=SC2034 # the ER_COUNTERS_* results are read by the callers
er_finish_counters() {
  local live="$1" dest="$2" had_noclobber=0
  ER_COUNTERS_ATTEMPTED=0
  ER_COUNTERS_COPIED=0
  ER_COUNTERS_PROBLEM=''
  ER_COUNTERS_BREACH=''
  [ -f "$live" ] || return 0
  ER_COUNTERS_ATTEMPTED=1
  [[ "$-" != *C* ]] || had_noclobber=1
  set -o noclobber
  if cat -- "$live" > "$dest"; then ER_COUNTERS_COPIED=1; fi
  [ "$had_noclobber" = 1 ] || set +o noclobber
  if [ "$ER_COUNTERS_COPIED" = 0 ]; then
    ER_COUNTERS_PROBLEM="could not copy the counters to raw/counters.json (it may already exist; raw files are write-once)"
    return 0
  fi
  chmod a-w -- "$dest"
  ER_COUNTERS_PROBLEM="$(dc_counters_problem "$dest")"
  [ -z "$ER_COUNTERS_PROBLEM" ] || return 0
  if ! ER_COUNTERS_BREACH="$(dc_counters_breach "$dest" "$3" "$4" "$5")"; then
    ER_COUNTERS_BREACH=''
    ER_COUNTERS_PROBLEM="the budget check could not read raw/counters.json"
  fi
  return 0
}

# er_uncopied_counters_note <ER_COUNTERS_ATTEMPTED of this run> <live file>: prints the run-record
# failure for a run that ended BEFORE the post-driver copy was tried (an abort while the driver may
# still run) and left a live counters file, or nothing. A run whose copy was tried, whether it
# succeeded or failed, gets nothing here: EXECUTE already recorded the outcome of the copy.
er_uncopied_counters_note() {
  [ "$1" = 0 ] && [ -n "$2" ] && [ -f "$2" ] || return 0
  printf 'counters not copied into raw/: the run ended before the post-driver copy (for example an abort while the driver may still run)'
}

# er_execute_outcome <driver exit code> <breach, or empty> <live file existed: 1|0>
#                    <counters problem, or empty> <duration cap minutes>
# Prints one line '<exec rc><US><outcome reason><US><failure message>' (US = 0x1f; the reason and
# the message are empty when the run succeeded, and the message is empty for unusable counters,
# which the runner records separately). The first matching rule decides: the duration cap (driver
# exit 124) is 3; a budget breach, a driver failure, no counters file, or unusable counters are 1.
ER_US=$'\x1f'
er_execute_outcome() {
  local drc="$1" breach="$2" live="$3" problem="$4" cap="$5"
  if [ "$drc" = 124 ]; then
    _er_outcome 3 "duration cap reached" "duration cap of ${cap} minutes reached; the driver was stopped"
  elif [ -n "$breach" ]; then
    _er_outcome 1 "budget breached" "budget breached: $breach"
  elif [ "$drc" != 0 ]; then
    _er_outcome 1 "driver exited $drc" "driver exited $drc"
  elif [ "$live" != 1 ]; then
    _er_outcome 1 "no counters" "the driver wrote no counters file; budget compliance cannot be shown"
  elif [ -n "$problem" ]; then
    _er_outcome 1 "counters unreadable or incomplete" ''
  else
    _er_outcome 0 '' ''
  fi
}
_er_outcome() { printf '%s%s%s%s%s\n' "$1" "$ER_US" "$2" "$ER_US" "$3"; }
