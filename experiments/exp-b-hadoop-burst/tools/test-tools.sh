#!/usr/bin/env bash
# test-tools.sh - AWS-free self-test of the Experiment B import step (import-pipeline-evidence.sh,
# lib/redactor.py), the stand-in generator (make-stand-in-attempt.py), and derive.py, on SYNTHETIC
# stand-in attempts, inside throwaway git repositories under mktemp -d. Nothing in this checkout is
# written. Owner: experiment-engineer. Work order WO-15-EB-5. Needs bash 4+, git, jq 1.6+, sha256sum,
# gzip, python3 3.8+. WO-15-EB-6 adds the escape, relaxed-scan, directory-name, CORE and post-run-only scaling
# cases and runs the approval-bypass guard test in a throwaway full clone of this checkout. WO-15-EB-7 adds the
# steps-end boundary, steps-end list, lone-%, interpretation, and CORE-with-ungranted-TASK cases.
# The stand-in attempts are built from Experiment A's committed, redacted raw evidence with FAKE values
# (make-stand-in-attempt.py --print-fakes lists them: 123456789012 is the AWS documentation example
# account; 10.0.x.x and 54.10.20.x are fake addresses). No real value is used, read, or printed.
# USAGE: bash experiments/exp-b-hadoop-burst/tools/test-tools.sh   (exit 0 = all cases pass)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
t="$(mktemp -d)"
[ "${KEEP_TMP:-0}" = 1 ] || trap 'chmod -R u+w "$t" 2>/dev/null || true; rm -rf -- "$t"' EXIT
pass=0 fail=0
ok() { printf 'PASS %s\n' "$1"; pass=$((pass + 1)); }
ko() { printf 'FAIL %s\n' "$1"; fail=$((fail + 1)); }
gen="$here/make-stand-in-attempt.py"
A_RAW="$src/experiments/exp-a-pipeline-baseline/runs/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/raw"
eval "$(python3 -I "$gen" --print-fakes | sed -n 's/^\([A-Z0-9_]*\)=\(.*\)$/\1='"'"'\2'"'"'/p')"
FAKE_VALUES=("$FAKE_ACCT" "$B_ART" "$B_CUR" "$B_RAW" "$FAKE_USER" "$FAKE_PROFILE" "$IP_M" "$IP_C1" "$IP_C2" "$IP_T" "$IP_X" "$IP_E"
  "$PIP_M" "$PIP_C1" "$PIP_C2" "$PIP_T" "$PIP_X" "$DNS_M" "$DNS_C1" "$DNS_C2" "$DNS_T" "$DNS_X" "$PDNS_M" "$PDNS_C1" "$PDNS_C2"
  "$PDNS_T" "$PDNS_X" "ip-10-0-1-22" "10-0-1-40")

# ---- throwaway repository: the contract, B (manifest, inputs, tools), every path the manifest
# references (copied from this checkout's working tree), A's import records (cluster IDs), and a gate.
r0="$t/repo0"
mkdir -p "$r0/experiments" "$r0/docs/agent-runs/phase-15"
cp -R "$src/experiments/_contract" "$r0/experiments/"
mkdir -p "$r0/experiments/exp-b-hadoop-burst/tools/lib"
cp "$src/experiments/exp-b-hadoop-burst/manifest.json" "$src/experiments/exp-b-hadoop-burst/expected-inputs.tsv" "$r0/experiments/exp-b-hadoop-burst/"
cp "$here"/*.sh "$here"/*.py "$r0/experiments/exp-b-hadoop-burst/tools/"
cp "$here/lib/redactor.py" "$r0/experiments/exp-b-hadoop-burst/tools/lib/"
while IFS= read -r p; do
  [ -n "$p" ] || continue
  mkdir -p "$r0/$(dirname "$p")"; cp "$src/$p" "$r0/$p"
done < <(jq -r -L "$src/experiments/_contract/lib" 'include "manifest-rules"; sc_referenced_paths' "$src/experiments/exp-b-hadoop-burst/manifest.json")
for f in "$src"/experiments/exp-a-pipeline-baseline/runs/*/raw/import-record.json; do
  rel="${f#"$src/"}"; mkdir -p "$r0/$(dirname "$rel")"; cp "$f" "$r0/$rel"
done
printf 'synthetic gate\n' > "$r0/docs/agent-runs/phase-15/human-gate.md"
G() { git -C "$1" -c user.name=t -c user.email=t@t.invalid "${@:2}"; }
git -C "$r0" init -q
G "$r0" add -A && G "$r0" commit -qm base
base="$(git -C "$r0" rev-parse HEAD)"
m0="$r0/experiments/exp-b-hadoop-burst/manifest.json"
jq -S --arg c "$base" '.code.commitSha = $c | .approval = {status: "pending"}' "$m0" > "$t/m.json" && mv "$t/m.json" "$m0"
G "$r0" commit -qam "manifest names base"
r="$t/repo"; cp -a "$r0" "$r"
imp="$r/experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh"
der="$r/experiments/exp-b-hadoop-burst/tools/derive.py"
runs="$r/experiments/exp-b-hadoop-burst/runs"
refused="$r/experiments/exp-b-hadoop-burst/refused"
BCONF="$r/infra/runs/exp-b-hadoop.course.conf"
import() { AWS_PROFILE="$FAKE_PROFILE" bash "$imp" --phase 15 --repo "$r" --no-approval-check "$@"; }
# mk <stamp> [scenario] [cluster]: a stand-in attempt under $t/ev; prints its directory
mk() { python3 -I "$gen" --out "$t/ev" --stamp "$1" --template "$A_RAW/hadoop" --config "$BCONF" --repo "$r" \
  --scenario "${2:-scale}" --cluster-id "${3:-j-STANDINB00001}" --git-sha "$base"; }
sha_of() { sha256sum "$1" | cut -c1-64; }
reseal() { (cd "$1" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$1/SHA256SUMS"; }
# addr_oracle <dir>: an INDEPENDENT address check (shares no pattern with the redactor): every text and
# decompressed gzip member and every relative file name is split into tokens of digits and dots; a token
# of exactly four dot-separated numbers 0..255 is an IPv4 address; also any case-insensitive
# 'ec2.internal', 'compute.internal', '.compute-1.amazonaws.com', '.compute.amazonaws.com', or an
# 'ip-N-N-N-N' / 'ec2-N-N-N-N' label. Prints the number of hits.
addr_oracle() {
  python3 -I - "$1" <<'PY'
import gzip, os, re, sys
hits = 0
for root, _d, files in os.walk(sys.argv[1]):
    for n in files:
        if n == "redaction-record.json":
            continue  # its rule text names the host suffixes; the importer scans it fail-closed
        p = os.path.join(root, n)
        b = open(p, "rb").read()
        if b[:2] == b"\x1f\x8b":
            b = gzip.decompress(b)
        b += b"\n" + os.path.relpath(p, sys.argv[1]).encode()
        for tok in re.split(rb"[^0-9.]", b):
            parts = tok.strip(b".").split(b".")
            if len(parts) == 4 and all(x.isdigit() and int(x) <= 255 and (x == b"0" or not x.startswith(b"0")) for x in parts):
                hits += 1
                sys.stderr.write("oracle: dotted quad in %s\n" % os.path.relpath(p, sys.argv[1]))
        low = b.lower()
        for s in (b"ec2.internal", b"compute.internal", b".compute-1.amazonaws.com", b".compute.amazonaws.com"):
            if s in low:
                sys.stderr.write("oracle: host suffix in %s\n" % os.path.relpath(p, sys.argv[1]))
            hits += low.count(s)
        if re.search(rb"(?:ip|ec2)-\d+-\d+-\d+-\d+", low):
            sys.stderr.write("oracle: ip- label in %s\n" % os.path.relpath(p, sys.argv[1]))
        hits += len(re.findall(rb"(?:ip|ec2)-\d+-\d+-\d+-\d+", low))
print(hits)
PY
}
# leak_scan <dir>: every fake value found in contents, decompressed gzip members, or file names; and
# 'address' when the independent oracle finds an address. Empty = clean.
leak_scan() {
  local dir="$1" v
  { (cd "$dir" && find . -type f ! -name '*.gz' -exec cat {} + && find . -type f -name '*.gz' -exec gzip -dc {} + && find . -type f); } > "$t/scan.txt" 2> /dev/null || true
  for v in "${FAKE_VALUES[@]}"; do grep -qaiF -- "$v" "$t/scan.txt" && printf '%s ' "$v"; done
  [ "$(addr_oracle "$dir")" = 0 ] || printf 'address '
}
no_fake_in() { local s="$1" v; for v in "${FAKE_VALUES[@]}" "$t"; do ! grep -qiF -- "$v" <<< "$s" || return 1; done; }
run_count() { { find "$runs" -mindepth 1 -maxdepth 1 -type d 2> /dev/null || true; } | wc -l | tr -d ' '; }
refused_count() { { find "$refused" -mindepth 1 -maxdepth 1 -type f -name '*.json' 2> /dev/null || true; } | wc -l | tr -d ' '; }
newest_refusal() { { ls -1t "$refused"/*.json 2> /dev/null || true; } | head -n 1; }
# refuse_case <label> <expected stderr pattern> <import args>...: exit 2, no run directory, a new refusal
# record, no fake value or temp path in stderr.
refuse_case() {
  local label="$1" pat="$2" before rbefore err rc; shift 2
  before="$(run_count)"; rbefore="$(refused_count)"
  set +e; err="$(import "$@" 2>&1 > /dev/null < /dev/null)"; rc=$?; set -e
  if [ "$rc" = 2 ] && [ "$(run_count)" = "$before" ] && [ "$(refused_count)" -gt "$rbefore" ] && grep -qE -- "$pat" <<< "$err" &&
    no_fake_in "$err" && [ -z "$(leak_scan "$refused")" ]; then
    ok "$label"
  else
    ko "$label (rc=$rc)"; printf '%s\n' "$err" | sed "s#$t#<tmp>#g" | head -20
  fi
}
rid_of() { sed -n 's/^run_id=//p' <<< "$1"; }

# ======================================================================= tool pins and generator
pin_of_tool() { sed -n "s/^readonly $1='\\(.*\\)'.*\$/\\1/p" "$imp"; }
mj="$src/experiments/exp-b-hadoop-burst/manifest.json"
mpin() { jq -r --arg n "$1" '.dataset.inputs[] | select(.name == $n) | .sha256' "$mj"; }
crit="$(jq -r '.hypothesis.successCriteria | join("\n")' "$mj")"
[ "$(pin_of_tool B_CONFIG_SHA)" = "$(mpin hadoop-run-config)" ] && [ "$(pin_of_tool B_CONF_XML_SHA)" = "$(mpin hadoop-conf-xml)" ] &&
  [ "$(pin_of_tool B_INPUT_DIGEST)" = "$(mpin a-hadoop-input-manifest)" ] &&
  grep -qF "$(pin_of_tool B_CONFIG_SHA)" <<< "$crit" && grep -qF "$(pin_of_tool B_CONF_XML_SHA)" <<< "$crit" && grep -qF "$(pin_of_tool B_INPUT_DIGEST)" <<< "$crit" &&
  grep -qF "MinimumCapacityUnits 2, MaximumCapacityUnits 3, MaximumOnDemandCapacityUnits 2 and MaximumCoreCapacityUnits 2" <<< "$crit" &&
  [ "$(pin_of_tool B_POLICY)" = 2,3,2,2 ] && grep -qF "$(pin_of_tool A_HADOOP_CLUSTER)" <<< "$crit" &&
  grep -qF "$(pin_of_tool B_REDUCERS) configured reducers" <<< "$crit" && [ "$(jq -r .limits.emrMaxCapacityUnits "$mj")" = 4 ] &&
  ok "tool pins equal the manifest pins and success criteria (config, conf XML, input digest, policy 2,3,2,2, A's cluster, 16 reducers)" ||
  ko "tool pins equal the manifest pins and success criteria"
python3 -I -B -c 'import re, sys
sys.path.insert(0, sys.argv[1])
import importlib.util as u
def load(n, p):
    s = u.spec_from_file_location(n, p); m = u.module_from_spec(s); s.loader.exec_module(m); return m
red = load("red", sys.argv[2]); der = load("der", sys.argv[3])
same = (red.IPV4.pattern.decode() == der.IPV4_TEXT and red.HOST.pattern.decode() == der.HOST_TEXT and red.IPDASH.pattern.decode() == der.IPDASH_TEXT
        and red.RFC1918.pattern.decode() == der.RFC1918_TEXT)
sys.exit(0 if same else 1)' "$t" "$here/lib/redactor.py" "$here/derive.py" &&
  ok "derive.py leak guard uses the importer's exact address patterns (strict and relaxed RFC 1918)" || ko "derive.py leak guard uses the importer's exact address patterns"
a1="$(mk 20261122T200000Z)"
python3 -I "$gen" --out "$t/evdet" --stamp 20261122T200000Z --template "$A_RAW/hadoop" --config "$BCONF" --repo "$r" --git-sha "$base" > /dev/null &&
  diff -r "$t/ev/${a1#"$t/ev/"}" "$t/evdet/${a1#"$t/ev/"}" > /dev/null && ok "stand-in generator is byte-deterministic" || ko "stand-in generator is byte-deterministic"
[ -f "$a1/capacity/list-instances.steps-end.page-002.json" ] && grep -q "^NextToken\|\"NextToken\"" "$a1/capacity/list-instances.steps-end.page-001.json" &&
  [ "$(grep -c 'PrivateIpAddress' "$a1/capacity/list-instances.steps-end.page-001.json")" = 2 ] && grep -qF "$IP_M" "$a1/capacity/list-instances.steps-end.page-001.json" &&
  grep -qF "$FAKE_ACCT" "$a1/run-summary.txt" && grep -qF "$EV_ROOT" "$a1/run-summary.txt" && grep -qF "s3://$B_CUR/" "$a1/run-summary.txt" &&
  ! grep -rqF '<redacted:' "$a1" && [ "$(sed -n 's/^capacityComplete=//p' "$a1/run-summary.txt")" = 1 ] &&
  ok "stand-in: two steps-end pages with fake IPs and DNS names, fake account, buckets, home path, no placeholder left" ||
  ko "stand-in shape"
python3 -I "$gen" --out "$r/experiments/x" --stamp 20261122T200000Z --template "$A_RAW/hadoop" --config "$BCONF" --repo "$r" > /dev/null 2>&1 &&
  ko "generator refuses an --out inside experiments/" || ok "generator refuses an --out inside experiments/"

# ======================================================================= generic address rules
gcase() { printf '%s' "$1" | python3 -I "$here/lib/redactor.py" generic; }
g_ok=1
while IFS='|' read -r input want; do
  got="$(gcase "$input")"
  [ "$got" = "$want" ] || { g_ok=0; printf '  generic: %s -> %s (want %s)\n' "$input" "$got" "$want"; }
done <<'CASES'
v 2.39.6 and 7.0.0 emr-7.0.0 3.3.6-amzn-2 1.8.0.392 v1.2.3.4 1.2.3.4.5 256.1.1.1 01.02.03.04 10.0.0|v 2.39.6 and 7.0.0 emr-7.0.0 3.3.6-amzn-2 1.8.0.392 v1.2.3.4 1.2.3.4.5 256.1.1.1 01.02.03.04 10.0.0
at 10.0.0.1. and 255.255.255.255|at <redacted:ip-1>. and <redacted:ip-2>
http://10.0.1.10:8088/x http%3A%2F%2F10.0.1.10%3A8088 [10.0.0.9]:1|http://<redacted:ip-1>:8088/x http%3A%2F%2F<redacted:ip-1>%3A8088 [<redacted:ip-2>]:1
{"a":"\/10.0.1.11\/"}|{"a":"\/<redacted:ip-1>\/"}
ip-10-0-1-10.ec2.internal/10.0.1.10:8032 IP-10-0-1-10.EC2.INTERNAL|<redacted:dns-1>/<redacted:ip-1>:8032 <redacted:dns-1>
ip-10-0-1-10:8041 ec2-54-1-2-3 ip-999-0-0-1 ip-10-0-0|<redacted:dns-1>:8041 <redacted:dns-2> ip-999-0-0-1 ip-10-0-0
ip-10-0-1-20.us-west-2.compute.internal ec2-54-10-20-30.compute-1.amazonaws.com ec2-54-10-20-31.us-west-2.compute.amazonaws.com|<redacted:dns-1> <redacted:dns-2> <redacted:dns-3>
i-0abc.ec2.internal and search ec2.internal and metadata.ec2.internals|<redacted:dns-1> and search ec2.internal and metadata.ec2.internals
CASES
[ "$g_ok" = 1 ] && ok "strict IPv4 and EC2 host rules: version strings (2.39.6, 7.0.0, 1.8.0.392, v1.2.3.4, 1.2.3.4.5) and bad octets kept; URL-encoded, JSON-escaped, bracketed, upper-case, region and public host forms redacted" ||
  ko "strict IPv4 and EC2 host rules"
# WO-15-EB-6 findings 3 and 4: JSON escapes \t \n \r \uXXXX and URL escapes other than %2F %3A %40 %5B
# (%3D %2C %20 %22, double encoding %252F) before an IPv4 address; a URL-encoded host gets the SAME
# placeholder as the plain host (the host never swallows the escape's hex digits), and a bare encoded
# ip- label of a host not in any list is redacted.
g_ok=1
while IFS='|' read -r input want; do
  got="$(gcase "$input")"
  [ "$got" = "$want" ] || { g_ok=0; printf '  generic: %s -> %s (want %s)\n' "$input" "$got" "$want"; }
done <<'CASES'
a\t10.0.0.2 b\n10.0.0.3 c\u000910.0.0.4 d\r10.0.0.5|a\t<redacted:ip-1> b\n<redacted:ip-2> c\u0009<redacted:ip-3> d\r<redacted:ip-4>
k%3D10.0.0.6%2C10.0.0.7%2010.0.0.8%2210.0.0.9%22 %252F10.0.1.1|k%3D<redacted:ip-1>%2C<redacted:ip-2>%20<redacted:ip-3>%22<redacted:ip-4>%22 %252F<redacted:ip-5>
GET %2Fip-10-0-1-10.ec2.internal and ip-10-0-1-10.ec2.internal and %2Fip-10-0-1-11 and %252Fip-10-0-1-10.ec2.internal|GET %2F<redacted:dns-1> and <redacted:dns-1> and %2F<redacted:dns-2> and %252F<redacted:dns-1>
CASES
# WO-15-EB-7 finding B: a lone '%' (no valid escape, or an escape that decodes to a letter) never blocks a
# match: an undiscovered host after '%' and an undiscovered public IP after '%' are redacted; %201.2.3.4
# (an encoded space) gives the same placeholder as 1.2.3.4
while IFS='|' read -r input want; do
  got="$(gcase "$input")"
  [ "$got" = "$want" ] || { g_ok=0; printf '  generic: %s -> %s (want %s)\n' "$input" "$got" "$want"; }
done <<'CASES'
x %ip-10-0-9-9.us-west-2.compute.internal|x %<redacted:dns-1>
%54.10.20.99|%<redacted:ip-1>
x %ec2-54-10-20-99 and %201.2.3.4 and 1.2.3.4|x %<redacted:dns-1> and %20<redacted:ip-1> and <redacted:ip-1>
CASES
[ "$g_ok" = 1 ] && ok "escape boundaries: \\t \\n \\r \\u0009 and %3D %2C %20 %22 %252F before an IPv4 redacted; %2Fip-a-b-c-d.ec2.internal and %252F... share the plain host's placeholder; a bare %2Fip-a-b-c-d redacted; a lone % (x %ip-...compute.internal, %54.10.20.99) never blocks" ||
  ko "escape boundaries for IPv4 and EC2 hosts"
rel_ok=1
for input in 'node10.0.1.99' 'x172.16.0.1' 'v192.168.1.20' 'id=a10.20.30.40b'; do
  printf '%s' "$input" | python3 -I -B -c 'import sys
sys.path.insert(0, sys.argv[1])
import importlib.util as u
s = u.spec_from_file_location("red", sys.argv[2]); m = u.module_from_spec(s); s.loader.exec_module(m)
d = sys.stdin.buffer.read()
sys.exit(0 if (not m.IPV4.search(d) and m.RFC1918.search(d)) else 1)' "$t" "$here/lib/redactor.py" || { rel_ok=0; printf '  relaxed: %s not caught\n' "$input"; }
done
for input in 'v1.2.3.4' '1.8.0.392' '110.0.0.1' '172.15.0.1' '192.169.1.1'; do
  printf '%s' "$input" | python3 -I -B -c 'import sys
import importlib.util as u
s = u.spec_from_file_location("red", sys.argv[1]); m = u.module_from_spec(s); s.loader.exec_module(m)
sys.exit(1 if m.RFC1918.search(sys.stdin.buffer.read()) else 0)' "$here/lib/redactor.py" || { rel_ok=0; printf '  relaxed: %s wrongly caught\n' "$input"; }
done
[ "$rel_ok" = 1 ] && ok "relaxed RFC 1918 scan: 10/8, 172.16/12, 192.168/16 quads touching a letter are caught (the strict rule keeps them); v1.2.3.4, 110.0.0.1, 172.15.x, 192.169.x are not" ||
  ko "relaxed RFC 1918 scan"

# ======================================================================= clean import
out="$(import --hadoop-attempt "$a1" --spark-attempt "$a1" 2>&1)" && ko "unknown option --spark-attempt refused (B has no Spark arm)" || ok "unknown option --spark-attempt refused (B has no Spark arm)"
mkdir -p "$t/ev/metrics"
printf '{"MetricDataResults":[{"Id":"m0","Label":"ContainerPending Average JobFlowId=j-STANDINB00001","Values":[0,12,3]}]}\n' > "$t/ev/metrics/AWS_ElasticMapReduce.JobFlowId-j-STANDINB00001.data-1.json"
out="$(import --hadoop-attempt "$a1" --metrics-dir "$t/ev/metrics" 2>&1)" || true
rid="$(rid_of "$out")"; raw="$runs/$rid/raw"; rec="$raw/import-record.json"
if grep -q 'outcome=succeeded' <<< "$out" && grep -q 'capacityComplete=true' <<< "$out"; then
  ok "clean stand-in import: outcome succeeded, capacity record complete"
else
  ko "clean stand-in import: outcome succeeded"; printf '%s\n' "$out" | sed "s#$t#<tmp>#g"; jq -c '.failures' "$rec" 2> /dev/null || true
fi
[[ "$rid" =~ ^exp-b-hadoop-burst\.20261122T200000Z\.[0-9a-f]{12}$ ]] && ok "run ID form exp-b-hadoop-burst.<stamp>.<h12>" || ko "run ID form ($rid)"
want_h12="$(printf 'scholarchain-experiment-pipeline-burst-import-v1\n%s\n20261122T200000Z\n' "$(cd "$r" && bash experiments/_contract/validate-experiment-manifest.sh --checksum experiments/exp-b-hadoop-burst/manifest.json)" | sha256sum | cut -c1-12)"
[ "${rid##*.}" = "$want_h12" ] && ok "run ID h12 is the documented digest of the manifest checksum and the attempt stamp" || ko "run ID h12"
[ -f "$raw/SHA256SUMS" ] && (cd "$raw" && sha256sum -c --quiet SHA256SUMS) && ok "SHA256SUMS verifies" || ko "SHA256SUMS verifies"
[ ! -w "$rec" ] && [ ! -w "$raw/hadoop/capacity/instance-groups.tsv" ] && ok "raw/ is read-only (capacity/ included)" || ko "raw/ is read-only"
[ "$(jq -r .approval.verified "$rec")" = false ] && ok "test import records approval.verified=false" || ko "approval.verified=false"
need_checks='["hadoop.config-pinned","hadoop.conf-xml","hadoop.input-digest","hadoop.reducers-16","hadoop.output-parity","hadoop.exported-counters","hadoop.cluster-not-a","hadoop.cluster-one-run","hadoop.cost-estimate","hadoop.cluster-profile","hadoop.j01-input-records","capacity.policy","capacity.instance-bound","capacity.group-profile","capacity.list-instances","capacity.addresses-redacted","capacity.record-complete","capacity.instance-groups","capacity.config","redaction"]'
jq -e --argjson n "$need_checks" '[.checks[] | select(.passed == true) | .name] as $p | all($n[]; . as $x | $p | index($x)) and ([.checks[] | select(.passed != true)] | length == 0)' "$rec" > /dev/null &&
  ok "every B check present and passed (config, conf XML, input digest, 16 reducers, output parity, counters, cluster, cost, capacity)" ||
  { ko "every B check present and passed"; jq -c '[.checks[] | select(.passed != true)]' "$rec"; }
[ "$(cd "$raw/hadoop/capacity" && ls | LC_ALL=C sort | paste -sd' ')" = "capacity-config.txt instance-groups.tsv list-instances.post-run.page-001.json list-instances.post-run.pages.txt list-instances.steps-end.page-001.json list-instances.steps-end.page-002.json list-instances.steps-end.pages.txt managed-scaling-policy.submission.json" ] &&
  cmp -s "$raw/hadoop/capacity/instance-groups.tsv" "$a1/capacity/instance-groups.tsv" && cmp -s "$raw/hadoop/capacity/capacity-config.txt" "$a1/capacity/capacity-config.txt" &&
  ok "capacity/ copied file for file; instance-groups.tsv and capacity-config.txt byte-identical (no address)" || ko "capacity/ copied file for file"

# ======================================================================= redaction of every IP and DNS form
pg() { jq -r "$2" "$raw/hadoop/capacity/$1"; }
first="list-instances.post-run.page-001.json"
[ "$(pg "$first" '.Instances[0] | [.PublicDnsName, .PublicIpAddress, .PrivateDnsName, .PrivateIpAddress] | join(" ")')" = '<redacted:dns-1> <redacted:ip-1> <redacted:dns-2> <redacted:ip-2>' ] &&
  ok "placeholders numbered by first appearance in sorted file order (post-run page first: dns-1 ip-1 dns-2 ip-2)" ||
  { ko "placeholder numbering"; pg "$first" '.Instances[0]'; }
all_ph=1
for f in "$raw"/hadoop/capacity/list-instances.*.page-*.json; do
  jq -e '[.Instances[] | .PublicDnsName, .PublicIpAddress, .PrivateDnsName, .PrivateIpAddress] | all(test("^<redacted:(ip|dns)-[0-9]+>$"))' "$f" > /dev/null || all_ph=0
done
[ "$all_ph" = 1 ] && ok "every PublicIpAddress, PrivateIpAddress, PublicDnsName, PrivateDnsName on every page is a placeholder" || ko "every list-instances address field is a placeholder"
kept=1
for f in "$a1"/capacity/list-instances.*.page-*.json; do
  q='[.Instances[] | {Id, Ec2InstanceId, InstanceGroupId, Market, InstanceType, EbsVolumes, s: .Status.State, c: .Status.StateChangeReason.Code, tl: .Status.Timeline}]'
  [ "$(jq -cS "$q" "$f")" = "$(jq -cS "$q" "$raw/hadoop/capacity/$(basename "$f")")" ] || kept=0
  [ "$(jq -c '[.NextToken]' "$f")" = "$(jq -c '[.NextToken]' "$raw/hadoop/capacity/$(basename "$f")")" ] || kept=0
done
[ "$kept" = 1 ] && ok "Ec2InstanceId, Id, InstanceGroupId, Market, InstanceType, EbsVolumes, Status.State, Code, Timeline and NextToken untouched" || ko "kept fields untouched"
ph() { jq -r --arg id "$2" --arg k "$3" '.Instances[] | select(.Id == $id) | .[$k]' "$raw/hadoop/capacity/$1"; }
mdns="$(ph list-instances.steps-end.page-001.json ci-STANDINM00001 PrivateDnsName)"; mip="$(ph list-instances.steps-end.page-001.json ci-STANDINM00001 PrivateIpAddress)"
tdns="$(ph "$first" ci-STANDINT00001 PrivateDnsName)"; tip="$(ph "$first" ci-STANDINT00001 PrivateIpAddress)"
slog="$(for f in "$raw"/hadoop/step-logs/*/syslog.gz; do gzip -dc "$f"; done)"; clog="$(for f in "$raw"/hadoop/step-logs/*/controller.gz; do gzip -dc "$f"; done)"
[ "$mdns" = "$(ph "$first" ci-STANDINM00001 PrivateDnsName)" ] && grep -qF "Connecting to ResourceManager at $mdns/$mip:8032" <<< "$slog" &&
  grep -qxF "HOSTNAME=$mdns" <<< "$clog" &&
  grep -qF "host $tdns ($tip) was released" "$raw/hadoop/capacity/$first" &&
  ok "the same value has the same placeholder in both lists, the gzip step logs, and StateChangeReason.Message" ||
  { ko "same value, same placeholder"; grep -F 'ResourceManager' <<< "$slog" | tail -2; }
c1="$(ph list-instances.steps-end.page-001.json ci-STANDINC00001 PrivateDnsName)"; c2ip="$(ph list-instances.steps-end.page-002.json ci-STANDINC00002 PrivateIpAddress)"
grep -qF "nodes $c1:8041 and <redacted:dns-" <<< "$slog" && grep -qF "encoded http%3A%2F%2F$tip%3A8042%2Fnode and [$c2ip]:8042" <<< "$slog" &&
  grep -qE '\{"host":"<redacted:dns-[0-9]+>","addr":"\\/<redacted:ip-[0-9]+>\\/"\}' <<< "$slog" &&
  grep -qE 'public <redacted:dns-[0-9]+> \[<redacted:ip-[0-9]+>\] and <redacted:dns-[0-9]+>' <<< "$slog" &&
  grep -qF 'versions hadoop 3.3.6-amzn-2, emr-7.0.0, aws-cli 2.39.6, java 1.8.0.392, seq 1.2.3.4.5, octet 256.1.1.1' <<< "$slog" &&
  ok "step-log forms redacted (upper-case host, bare ip- label, URL-encoded, bracketed, JSON-escaped, region and public hosts); version strings kept" ||
  { ko "step-log address forms"; grep -F 'synthetic' <<< "$slog"; }
c2dns="$(ph list-instances.steps-end.page-002.json ci-STANDINC00002 PrivateDnsName)"
grep -qF "escaped GET%20%2F$c1%3A8041 bare %2F<redacted:dns-" <<< "$slog" && grep -qF " double %252F$c2dns" <<< "$slog" &&
  grep -qE 'k%3D<redacted:ip-[0-9]+> tab\\t<redacted:ip-[0-9]+> double' <<< "$slog" &&
  ok "import: %20%2F<host>%3A and %252F<host> get the list-instances host's own placeholder; bare %2Fip- label, %3D<ip>, JSON \\t<ip> redacted" ||
  { ko "import: escaped address forms"; grep -F 'escaped' <<< "$slog"; }
[ "$(addr_oracle "$raw")" = 0 ] && ok "independent oracle: no IPv4 address or EC2 host name anywhere in raw/ (A's template logs included)" || ko "independent oracle finds an address in raw/ ($(addr_oracle "$raw"))"
leaked="$(leak_scan "$raw")"
[ -z "$leaked" ] && ok "no fake account, bucket, home user, profile, IP, or DNS value anywhere in raw/ (gzip and file names included)" || ko "no fake value in raw/ (found: $leaked)"
grep -qx 'account=<redacted:account-id>' "$raw/hadoop/run-summary.txt" && grep -qx 'evidenceRoot=<redacted:local-evidence-root>' "$raw/hadoop/run-summary.txt" &&
  grep -q '^OUTPUT_S3_URI=s3://<redacted:bucket-[0-9]*>/scholarchain/dev/curated$' "$raw/hadoop/run-config.resolved.txt" &&
  grep -q '<redacted:local-home>' <<< "$clog" && ok "A's rules still apply (account, bucket, evidence root, home path)" || ko "A's rules still apply"
redrec="$raw/redaction-record.json"
jq -e --arg rid "$rid" '.runId == $rid and (.placeholderFamilies | index("ip-N") != null and index("dns-N") != null and index("account-id") != null)
  and .addressRedaction.listInstancesFieldsRedacted == ["PrivateDnsName","PrivateIpAddress","PublicDnsName","PublicIpAddress"]
  and (.addressRedaction.listInstancesFieldsKept | index("Ec2InstanceId") != null)
  and (.valuesFound.ipAddresses >= 11) and (.valuesFound.dnsNames >= 11) and .valuesFound.listInstancesPages == 3
  and (.failClosed.addressPatterns | keys == ["ec2-host-name","ec2-ip-host","ipv4-address"])
  and ([.files[].path] | index("hadoop/capacity/list-instances.post-run.page-001.json") != null)
  and (.resolvedConfig[0].originalMatchesResolvedConfigSha256 == true)' "$redrec" > /dev/null &&
  ok "redaction-record.json: ip-N and dns-N families, the four fields, address patterns, counts" || { ko "redaction-record.json shape"; jq -c '{placeholderFamilies, valuesFound, addressRedaction}' "$redrec"; }
jq -e '.toolVersions.redactorSha256 | test("^[0-9a-f]{64}$")' "$rec" > /dev/null && [ "$(jq -r .toolVersions.redactorSha256 "$rec")" = "$(sha_of "$here/lib/redactor.py")" ] &&
  ok "import-record.json records the redactor sha256" || ko "import-record.json records the redactor sha256"

# ======================================================================= never import twice
rb="$(refused_count)"
set +e; err="$(import --hadoop-attempt "$a1" --metrics-dir "$t/ev/metrics" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'evidence already imported' <<< "$err" && [ "$(refused_count)" = "$rb" ] &&
  ok "the same attempt is never imported twice (exit 2 before the evidence is read, no refusal record)" || ko "never import twice (rc=$rc)"

# ======================================================================= deterministic run ID and bytes
rA="$t/detA" rB="$t/detB"; cp -a "$r0" "$rA"; cp -a "$r0" "$rB"
oA="$(AWS_PROFILE="$FAKE_PROFILE" bash "$rA/experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh" --phase 15 --repo "$rA" --no-approval-check --hadoop-attempt "$a1" 2>&1)" || true
sleep 1
oB="$(AWS_PROFILE="$FAKE_PROFILE" bash "$rB/experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh" --phase 15 --repo "$rB" --no-approval-check --hadoop-attempt "$a1" 2>&1)" || true
dA="$rA/experiments/exp-b-hadoop-burst/runs/$(rid_of "$oA")/raw" dB="$rB/experiments/exp-b-hadoop-burst/runs/$(rid_of "$oB")/raw"
norm() { jq -S 'del(.importedAt) | .failures |= map(del(.at))' "$1"; }
[ -n "$(rid_of "$oA")" ] && [ "$(rid_of "$oA")" = "$(rid_of "$oB")" ] && diff -r -x import-record.json -x SHA256SUMS "$dA" "$dB" > /dev/null &&
  [ "$(norm "$dA/import-record.json")" = "$(norm "$dB/import-record.json")" ] &&
  [ "$(grep -v ' ./import-record.json$' "$dA/SHA256SUMS")" = "$(grep -v ' ./import-record.json$' "$dB/SHA256SUMS")" ] &&
  ok "two imports of the same attempt in two copies: same run ID, byte-identical raw/ except the import time" || ko "deterministic run ID and bytes"

# ======================================================================= refusals: leftover address, unknown field
a="$(mk 20261122T200100Z scale j-STANDINB00002)"
refuse_case "a leftover IP in a note (import-record.json) refuses in the final scan, before raw/ is written" \
  'record/import-record.json \(file [0-9]+\): ipv4-address remains' --hadoop-attempt "$a" --note "operator saw node $IP_E down"
jq -e '.recordForm == "full" and .reasonKind == "redaction-fail-closed" and .stage == "scan" and (.findings | any(.kind == "ipv4-address" and .category == "import-record.json"))' "$(newest_refusal)" > /dev/null &&
  ok "the refusal record names the kind and category, never the value" || ko "refusal record for a leftover IP"
a="$(mk 20261122T200200Z scale j-STANDINB00003)"; printf 'x\n' > "$a/step-logs/s-031385723GXWYSV2M8ZW/$DNS_C1.8041.log"
refuse_case "an EC2 host name in an evidence file name refuses (file names are never rewritten)" 'the file name holds a (dns-[0-9]+|ec2-host-name)' --hadoop-attempt "$a"
a="$(mk 20261122T200300Z scale j-STANDINB00004)"; printf 'ip %s\n' "$IP_E" > "$a/step-logs/s-031385723GXWYSV2M8ZW/node-$IP_E.txt"
refuse_case "an IPv4 address in an evidence file name refuses" 'the file name holds a (ip-[0-9]+|ipv4-address)' --hadoop-attempt "$a"
# WO-15-EB-6 finding 5: an EMPTY directory (cp -R copies it; no file path shows it) named for an address
a="$(mk 20261122T200310Z scale j-STANDINB00007)"; mkdir -p "$a/step-logs/node-$IP_E" "$a/step-logs/empty/$DNS_X"
refuse_case "an empty directory named with an IPv4 address or EC2 host refuses (directory names are scanned)" 'the directory name holds a' --hadoop-attempt "$a"
# WO-15-EB-6 finding 3: a JSON-escaped tab before an IP in import-record.json (the note), an RFC 1918 quad
# touching a letter (relaxed scan), and a fully URL-encoded IP (the scan of the URL-decoded text)
a="$(mk 20261122T200320Z scale j-STANDINB00008)"
refuse_case "a note with a tab before an IP (JSON \\t10.0.1.99 in import-record.json) refuses" \
  'record/import-record.json \(file [0-9]+\): ipv4-address remains' --hadoop-attempt "$a" --note "$(printf 'operator saw node\t%s down' "$IP_E")"
a="$(mk 20261122T200330Z scale j-STANDINB00008)"
refuse_case "a note with an RFC 1918 quad touching a letter (node10.0.1.99) refuses in the relaxed scan" \
  'record/import-record.json \(file [0-9]+\): private-ipv4-relaxed remains' --hadoop-attempt "$a" --note "operator saw node$IP_E down"
a="$(mk 20261122T200340Z scale j-STANDINB00008)"
refuse_case "a note with a fully URL-encoded IP (%31%30%2E...) refuses in the scan of the URL-decoded text" \
  'record/import-record.json \(file [0-9]+\): ipv4-address-url-decoded remains' --hadoop-attempt "$a" --note "operator saw %31%30%2E%30%2E%31%2E%39%39 down"
a="$(mk 20261122T200400Z scale j-STANDINB00005)"; p="$a/capacity/list-instances.steps-end.page-002.json"
jq --indent 4 '.Instances[0].Ipv6Address = "2001:db8::1"' "$p" > "$t/p.json" && mv "$t/p.json" "$p"
refuse_case "an unknown address field (Ipv6Address) on a list-instances page refuses" 'address or host field other than' --hadoop-attempt "$a"
a="$(mk 20261122T200500Z scale j-STANDINB00006)"; printf '{"Instances": [' > "$a/capacity/list-instances.post-run.page-001.json"
refuse_case "a list-instances page that is not JSON refuses (its address fields cannot be found)" 'not JSON with an Instances list' --hadoop-attempt "$a"

# ======================================================================= refusals: capacity layout
a="$(mk 20261122T200600Z)"; rm "$a/capacity/list-instances.steps-end.page-002.json"
refuse_case "a missing list-instances page (pages.txt says 2) refuses" 'page named by pages.txt is missing' --hadoop-attempt "$a"
jq -e '.recordForm == "full" and .reasonKind == "capacity-layout-refused" and .stage == "layout"' "$(newest_refusal)" > /dev/null &&
  ok "the layout refusal leaves a full refusal record (capacity-layout-refused, stage layout)" || ko "layout refusal record"
a="$(mk 20261122T200700Z)"; cp "$a/capacity/list-instances.steps-end.page-002.json" "$a/capacity/list-instances.steps-end.page-003.json"
refuse_case "an extra page beyond pages.txt refuses" 'beyond the count in pages.txt' --hadoop-attempt "$a"
a="$(mk 20261122T200800Z)"; printf 'operator notes\n' > "$a/capacity/notes.txt"
refuse_case "an unknown capacity file name refuses (name not shown)" 'the runner writes no file with this name' --hadoop-attempt "$a"
a="$(mk 20261122T200900Z)"; mkdir "$a/capacity/extra"
refuse_case "a subdirectory in capacity/ refuses" 'a subdirectory' --hadoop-attempt "$a"
a="$(mk 20261122T201000Z)"; rm "$a/capacity/list-instances.post-run.pages.txt"; mv "$a/capacity/list-instances.post-run.page-001.json" "$a/capacity/list-instances.post-run.page-002.json"
refuse_case "a page gap without pages.txt (page-002 only) refuses" 'not contiguous from page-001' --hadoop-attempt "$a"
a="$(mk 20261122T201100Z)"; printf 'pages=2\ninstances=4\n' > "$a/capacity/list-instances.steps-end.pages.txt"
refuse_case "a malformed pages.txt refuses" 'pages.txt is not' --hadoop-attempt "$a"
a="$(mk 20261122T201200Z)"; for n in 3 4 5; do cp "$a/capacity/list-instances.steps-end.page-002.json" "$a/capacity/list-instances.steps-end.page-00$n.json"; done
printf 'pages=5\ninstances=6\ncomplete=1\n' > "$a/capacity/list-instances.steps-end.pages.txt"
refuse_case "more than 4 pages refuses" 'more than 4 list-instances pages|pages.txt is not' --hadoop-attempt "$a"

# ======================================================================= incomplete capacity records (flagged, imported)
a="$(mk 20261122T202000Z incomplete-errors j-STANDINB00010)"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
ri="$runs/$(rid_of "$o")/raw"
[ "$rc" = 0 ] && grep -q 'outcome=partial' <<< "$o" && grep -q 'capacityComplete=false' <<< "$o" &&
  jq -e '.capacity.complete == false and .capacity.runnerRc2 == true and .capacity.errorsLines == 1
    and (.capacity.incompleteReasons | any(test("errors.txt has 1 line")) and any(test("rc 2")) and any(test("complete=0")))
    and ([.checks[] | select(.name == "capacity.record-complete")][0].passed == false)' "$ri/import-record.json" > /dev/null &&
  ok "errors.txt and complete=0: imported, flagged incomplete (runner rc 2, errors.txt), outcome partial" ||
  { ko "incomplete record flagged (rc=$rc)"; printf '%s\n' "$o" | sed "s#$t#<tmp>#g"; jq -c .capacity "$ri/import-record.json" 2> /dev/null || true; }
grep -qE "via <redacted:ip-[0-9]+>" "$ri/hadoop/capacity/errors.txt" && grep -qF '"https://<host>/" from <ip>' "$ri/hadoop/capacity/errors.txt" &&
  [ -z "$(leak_scan "$ri")" ] && ok "errors.txt: an unmasked IP is redacted, the runner's own <host>/<ip> masks are kept" || ko "errors.txt redaction"
a="$(mk 20261122T202100Z interrupted j-STANDINB00011)"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
ri="$runs/$(rid_of "$o")/raw"
[ "$rc" = 0 ] && jq -e '.capacity.complete == false and (.capacity.incompleteReasons | any(test("windowInterrupted=1")) and any(test("post-run.pages.txt missing"))
  and any(test("capacityWindowInterrupted=1")))' "$ri/import-record.json" > /dev/null &&
  ok "an interrupted post-run window (no post-run list): imported, flagged incomplete with each reason" || { ko "interrupted window flagged (rc=$rc)"; jq -c .capacity "$ri/import-record.json" 2> /dev/null || true; }
a="$(mk 20261122T202200Z scale j-STANDINB00012)"; rm "$a/capacity/list-instances.post-run.pages.txt"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
ri="$runs/$(rid_of "$o")/raw"
[ "$rc" = 0 ] && jq -e '.capacity.complete == false and (.capacity.incompleteReasons | any(test("post-run.pages.txt missing")))' "$ri/import-record.json" > /dev/null &&
  ok "a contiguous list without pages.txt (a list that failed mid-way) is not refused: flagged incomplete" || ko "missing pages.txt flagged (rc=$rc)"
a="$(mk 20261122T202300Z scale j-STANDINB00013)"; rm -rf "$a/capacity"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
ri="$runs/$(rid_of "$o")/raw"
[ "$rc" = 0 ] && jq -e '.capacity.present == false and .capacity.complete == false and ([.checks[] | select(.name == "capacity.present")][0].passed == false)' "$ri/import-record.json" > /dev/null &&
  ok "an attempt without capacity/ is imported with capacity.present false (a recorded failure)" || ko "missing capacity/ recorded (rc=$rc)"

# ======================================================================= B checks fail when the evidence differs
a="$(mk 20261122T203000Z scale j-0691913U7LESAC3WADU)"
o="$(import --hadoop-attempt "$a" 2>&1)" || true
ri="$runs/$(rid_of "$o")/raw"
jq -e '[.checks[] | select(.name == "hadoop.cluster-not-a")][0].passed == false' "$ri/import-record.json" > /dev/null && grep -q 'outcome=partial' <<< "$o" &&
  ok "A's cluster ID fails hadoop.cluster-not-a (recorded, data kept)" || ko "A's cluster fails cluster-not-a"
a="$(mk 20261122T203100Z scale j-STANDINB00001)"
o="$(import --hadoop-attempt "$a" 2>&1)" || true
ri="$runs/$(rid_of "$o")/raw"
jq -e '[.checks[] | select(.name == "hadoop.cluster-one-run")][0].passed == false' "$ri/import-record.json" > /dev/null &&
  ok "a cluster already used by another imported B run fails hadoop.cluster-one-run" || ko "cluster reuse fails cluster-one-run"
a="$(mk 20261122T203200Z scale j-STANDINB00020)"
for f in $(find "$a/reports" -name counters.json | LC_ALL=C sort | head -n 1); do jq '.reducers = 4' "$f" > "$t/c.json" && mv "$t/c.json" "$f"; done
f="$(find "$a/reports" -name export-manifest.json)"; jq '.tables[0].records += 1' "$f" > "$t/c.json" && mv "$t/c.json" "$f"
jq --indent 4 '.ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits = 4' "$a/capacity/managed-scaling-policy.submission.json" > "$t/c.json" && mv "$t/c.json" "$a/capacity/managed-scaling-policy.submission.json"
sed -i 's/^costEstimateUsd=.*/costEstimateUsd=2.60/' "$a/run-summary.txt"
o="$(import --hadoop-attempt "$a" 2>&1)" || true
ri="$runs/$(rid_of "$o")/raw"
jq -e '[.checks[] | select(.passed == false) | .name] as $f | ["hadoop.reducers-16","hadoop.output-parity","hadoop.exported-counters","capacity.policy","hadoop.cost-estimate","cost-bound"] | all(. as $x | $f | index($x))' "$ri/import-record.json" > /dev/null &&
  ok "4 reducers, an output count off by one, a policy maximum of 4, and a cost above the bound each fail their check" ||
  { ko "B checks fail on differing evidence"; jq -c '[.checks[] | select(.passed == false) | .name]' "$ri/import-record.json" 2> /dev/null || true; }

# ======================================================================= approval paths
# WO-15-EB-6 finding 6: the bypass guard is exercised in a throwaway FULL clone of this checkout (same
# history, so the ScholarChain root commit), with the working-tree tools copied in; a guard regression can
# then only write into the clone, never into this checkout.
src_state() { ls -A "$1/experiments/exp-b-hadoop-burst" "$1/experiments/exp-b-hadoop-burst/runs" "$1/experiments/exp-b-hadoop-burst/refused" 2>&1 || true; }
before_src="$(src_state "$src")"
cl="$t/fullclone"
git -c safe.directory='*' clone -q --no-hardlinks "$src" "$cl" 2> /dev/null || true
if [ -f "$cl/experiments/exp-b-hadoop-burst/manifest.json" ] && [ "$(git -C "$cl" rev-parse --is-shallow-repository 2> /dev/null)" = false ]; then
  cp "$here"/*.sh "$here"/*.py "$cl/experiments/exp-b-hadoop-burst/tools/"; cp "$here/lib/redactor.py" "$cl/experiments/exp-b-hadoop-burst/tools/lib/"
  before_cl="$(src_state "$cl")"
  set +e; err="$(bash "$cl/experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh" --phase 15 --no-approval-check --note x 2>&1 > /dev/null)"; rc=$?; set -e
  [ "$rc" = 2 ] && grep -q 'for tests only' <<< "$err" && [ "$(src_state "$cl")" = "$before_cl" ] && [ "$(src_state "$src")" = "$before_src" ] &&
    ok "the approval bypass is refused in a full clone of this checkout (root commit present); the clone and this checkout are left untouched" ||
    ko "bypass refused in a full clone of this checkout (rc=$rc)"
else
  ko "bypass test: a full clone of this checkout could not be made"
fi
git clone -q --depth 1 "file://$r0" "$t/shallow" 2> /dev/null
set +e; err="$(bash "$t/shallow/experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh" --phase 15 --repo "$t/shallow" --no-approval-check --note x 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q shallow <<< "$err" && [ ! -e "$t/shallow/experiments/exp-b-hadoop-burst/runs" ] && ok "the approval bypass is refused in a shallow clone" || ko "bypass refused in a shallow clone (rc=$rc)"
ra="$t/appr"; cp -a "$r0" "$ra"
gate_imp() { AWS_PROFILE="$FAKE_PROFILE" bash "$ra/experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh" --phase 15 --repo "$ra" "$@"; }
appr_refused() { # <label> <expected validator text>
  local err rc; set +e; err="$(gate_imp --hadoop-attempt "$a1" 2>&1)"; rc=$?; set -e
  if [ "$rc" = 2 ] && grep -qF -- "$2" <<< "$err" && grep -q 'the validator refused the manifest' <<< "$err" &&
     [ ! -e "$ra/experiments/exp-b-hadoop-burst/runs" ] && [ ! -e "$ra/experiments/exp-b-hadoop-burst/refused" ] && no_fake_in "$err"; then ok "$1"
  else ko "$1 (rc=$rc)"; printf '%s\n' "$err" | sed "s#$t#<tmp>#g" | head -8; fi
}
appr_refused "approval: a pending manifest is refused (no run directory, no refusal record)" "not \"approved\""
ma="$ra/experiments/exp-b-hadoop-burst/manifest.json"
msha="$(cd "$ra" && bash experiments/_contract/validate-experiment-manifest.sh --checksum experiments/exp-b-hadoop-burst/manifest.json)"
jq -S --arg s "$msha" '.approval = {status: "approved", approver: "tester", approvedOn: "2026-11-22", manifestSha256: $s, phase: "phase-15"}' "$ma" > "$t/m.json" && mv "$t/m.json" "$ma"
G "$ra" commit -qam "approve (synthetic)"
appr_refused "approval: an approved manifest without a gate line is refused" "no EXPERIMENT-APPROVED record"
printf -- '- `EXPERIMENT-APPROVED experiment_id=exp-b-hadoop-burst manifest_sha256=%s approver=tester approved_on=2026-11-22 cost_bound_usd=2.50`\n' "$msha" >> "$ra/docs/agent-runs/phase-15/human-gate.md"
G "$ra" commit -qam "gate (synthetic)"
printf 'x\n' > "$ra/untracked.txt"
appr_refused "approval: a dirty working tree is refused" "working tree is dirty"
rm "$ra/untracked.txt"
o="$(gate_imp --hadoop-attempt "$a1" 2>&1)" && rc=0 || rc=$?
rv="$ra/experiments/exp-b-hadoop-burst/runs/$(rid_of "$o")/raw/import-record.json"
[ "$rc" = 0 ] && grep -q 'outcome=succeeded' <<< "$o" && jq -e '.approval.verified == true and .approval.status == "approved"' "$rv" > /dev/null &&
  ok "approval: approved manifest, gate line, clean tree: imported with approval.verified=true" || { ko "approved import (rc=$rc)"; printf '%s\n' "$o" | sed "s#$t#<tmp>#g" | head; }
a2="$(mk 20261122T204000Z scale j-STANDINB00030)"
printf -- '- EXPERIMENT-REVOKED manifest_sha256=%s (synthetic)\n' "$msha" >> "$ra/docs/agent-runs/phase-15/human-gate.md"
G "$ra" commit -qam "revoke (synthetic)"
set +e; err="$(gate_imp --hadoop-attempt "$a2" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'revoked' <<< "$err" && ok "approval: a revoked approval is refused" || ko "revoked approval refused (rc=$rc)"
jq '.title = "changed after approval"' "$ma" > "$t/m.json" && jq -S . "$t/m.json" > "$ma"; G "$ra" commit -qam "change (synthetic)"
set +e; err="$(gate_imp --hadoop-attempt "$a2" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -qF "is not the canonical sha256" <<< "$err" && ok "approval: a manifest changed after approval (checksum mismatch) is refused" || ko "changed manifest refused (rc=$rc)"

# ======================================================================= derive
der_dir="$r/experiments/exp-b-hadoop-burst/derived"
run="$runs/$rid"
python3 -I "$der" --run-dir "$run" > "$t/der.out" && cp -R "$der_dir/$rid" "$t/d1" && python3 -I "$der" --run-dir "$run" > /dev/null &&
  diff -r "$t/d1" "$der_dir/$rid" > /dev/null && ok "derive is byte-identical on rerun" || { ko "derive is byte-identical on rerun"; cat "$t/der.out"; }
d="$t/d1"
col() { awk -F'\t' -v c="$2" 'NR > 1 { print $c }' "$1"; }
jq -e '.criteria["scale-out"] == {outcome: "scale-out", result: "pass"} and .criteria["scale-in"] == {outcome: "scale-in", result: "pass"}
  and .criteria["spot-interruption"].outcome == "none" and .criteria["scaling-bounds"].result == "pass" and .criteria["capacity-record"].result == "pass"
  and .capacity.scaleOut.requestRow == "2026-11-21T21:06:11Z" and .capacity.scaleOut.provisionedRow == "2026-11-21T21:08:11Z"
  and .capacity.scaleOut.requestLatencySeconds == 170 and .capacity.scaleOut.provisionLatencySeconds == 120 and .capacity.scaleOut.taskReadyLatencySeconds == 80
  and .capacity.scaleIn.releasedRow == "2026-11-21T21:22:50Z" and .capacity.scaleIn.instanceEnds == ["2026-11-21T21:22:55Z"]
  and .capacity.peakRequested == 4 and .capacity.peakRunning == 4 and .capacity.snapshots == 34
  and .capacity.events == {"total": 4, "scale-out-requested": 1, "scale-out-provisioned": 1, "scale-in-requested": 1, "scale-in-released": 1, "spot-reclaimed": 0}
  and .hadoop.reducersConfigured == [16] and .baseline.outputParity == true and .clusterIsA == false' "$d/summary.json" > /dev/null &&
  ok "derive: scale-out and scale-in observed from the rows (request 21:06:11, provisioned 21:08:11, released 21:22:50, task ended 21:22:55), 4 events, bounds held" ||
  { ko "derive scaling outcome"; jq -c '{criteria, capacity}' "$d/summary.json"; }
[ "$(head -n 1 "$d/capacity-timeline.tsv")" = $'utc\tlabel\tphase\tsecondsFromFirstStepStart\tgroupId\ttype\tmarket\tinstanceType\trequested\trunning\treleased\tstate' ] &&
  [ "$(awk 'NR > 1' "$d/capacity-timeline.tsv" | wc -l | tr -d ' ')" = 136 ] &&
  grep -qxF $'2026-11-21T21:22:50Z\tpost-run\tpost-window\t1169\tig-STANDINTASK001\tTASK\tSPOT\tm5.xlarge\t0\t0\t1\tRUNNING' "$d/capacity-timeline.tsv" &&
  grep -qxF $'2026-11-21T21:08:11Z\twait\tsteps\t290\t(total)\t\t\t\t4\t4\tabsent\t' "$d/capacity-timeline.tsv" &&
  ok "capacity-timeline.tsv: requested, running, and released per group and in total per snapshot (34 x 4 rows)" || { ko "capacity-timeline.tsv"; sed -n '1,3p;60,70p' "$d/capacity-timeline.tsv"; }
grep -qxF $'ci-STANDINT00001\ti-0a0000000000000a4\tig-STANDINTASK001\tTASK\tSPOT\tm5.xlarge\tTERMINATED\tabsent\tno\t2026-11-21T21:06:41Z\t2026-11-21T21:08:01Z\t2026-11-21T21:22:55Z\t80\t974\tpost-run,steps-end' "$d/instances.tsv" &&
  [ "$(awk 'NR > 1' "$d/instances.tsv" | wc -l | tr -d ' ')" = 4 ] && ok "instances.tsv: creation, ready, end, ready latency, lifetime per instance; no address" || { ko "instances.tsv"; cat "$d/instances.tsv"; }
grep -q $'^TOTAL_LAUNCHED_REDUCES\|^j0' "$d/baseline-comparison.tsv" && grep -qP '^j01-dblp-extract\treducersConfigured\t4\t16\t4\.0$' "$d/baseline-comparison.tsv" &&
  grep -qP '^hadoop-pipeline-full\tstepWallSeconds\t780\t780\t1\.0$' "$d/baseline-comparison.tsv" &&
  [ "$(awk -F'\t' 'NR > 1 && $4 != "equal"' "$d/output-parity.tsv" | wc -l | tr -d ' ')" = 0 ] && [ "$(awk 'NR > 1' "$d/output-parity.tsv" | wc -l | tr -d ' ')" = 16 ] &&
  ok "baseline-comparison.tsv against A's pinned tables (reducers 4 -> 16, step wall), output-parity.tsv 15 tables + total equal" || { ko "baseline comparison"; head -5 "$d/baseline-comparison.tsv"; cat "$d/output-parity.tsv"; }
grep -qF "Erratum (manifest successCriteria[4], output parity with A): the manifest says '16 tables', but A's pinned a-hadoop-outputs table" "$d/results.md" &&
  grep -qF "15 J09 export tables plus a (total) row" "$d/results.md" && jq -e '.errata | length == 1 and (.[0] | test("16 tables"))' "$d/summary.json" > /dev/null &&
  ok "results.md and summary.json carry the fixed erratum: the manifest's '16 tables' are 15 tables plus a (total) row" || ko "output-parity erratum line"
interp_ok=1
for want in "'a CORE row shows requested or running different from 2' is read as above 2; a CORE row below 2 is a capacity loss" \
  "the TASK request row must be taken after the submission snapshot and strictly before the latest step EndDateTime (E)" \
  "the later TASK running-1 row must be taken no later than the steps-end snapshot (that snapshot included)" \
  "the CORE scale-out path rests on the instance-groups.tsv rows only, because the list-instances clause names the task instance" \
  "when both the TASK and the CORE group scale out, both must return"; do
  grep -qF -- "- Interpretation (successCriteria[" "$d/results.md" && grep -qF -- "$want" "$d/results.md" &&
    jq -e --arg w "$want" '.interpretation | length == 5 and any(index($w) != null)' "$d/summary.json" > /dev/null || { interp_ok=0; printf '  interpretation missing: %s\n' "$want"; }
done
[ "$interp_ok" = 1 ] && ok "results.md limitations and summary.json carry the five fixed interpretation lines of successCriteria[6] and [7]" || ko "interpretation lines"
jq -e '.capacity.scaleOut.via == ["TASK"] and .capacity.scaleOut.stepsEndTaskInstances == ["ci-STANDINT00001"] and .capacity.scaleOut.provisionedAfterStepsEndRow == null
  and .capacity.scaleOut.coreScaleOutRow == null and .capacity.scaleOut.coreLossRow == null and .capacity.scaleIn.taskReleasedRow == "2026-11-21T21:22:50Z"' "$d/summary.json" > /dev/null &&
  ok "derive happy path: scale-out via TASK, the steps-end pages show the task instance, no CORE change, TASK released in the window" || { ko "derive happy path details"; jq -c '.capacity.scaleOut, .capacity.scaleIn' "$d/summary.json"; }
plots=1; for p in capacity-timeline instance-lifetimes step-durations hadoop-records; do [ -s "$d/plots/$p.svg" ] || plots=0; done
[ "$plots" = 1 ] && grep -q 'stroke-dasharray' "$d/plots/capacity-timeline.svg" && ok "plots written (capacity timeline, instance lifetimes, steps, records)" || ko "plots written"
[ -z "$(leak_scan "$d")" ] && ok "derived outputs hold no fake value and no address (independent oracle)" || ko "derived outputs leak ($(leak_scan "$d"))"
cp -R "$run" "$runs/tampered"; chmod -R u+w "$runs/tampered"; printf 'x' >> "$runs/tampered/raw/hadoop/capacity/instance-groups.tsv"
set +e; err="$(python3 -I "$der" --run-dir "$runs/tampered" 2>&1 > /dev/null)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'checksum mismatch' <<< "$err" && ok "derive refuses a tampered capacity file (exit 2, checksum mismatch)" || ko "derive refuses tampered raw (rc=$rc)"
rm -rf "$runs/tampered"
alt="$t/alt/experiments/exp-b-hadoop-burst/runs/$rid"; mkdir -p "$(dirname "$alt")"; cp -R "$run" "$alt"; chmod -R u+w "$alt"
jq --indent 4 --arg ip "$IP_E" '.Instances[0].Status.StateChangeReason.Code = $ip' "$alt/raw/hadoop/capacity/$first" > "$t/p.json" && mv "$t/p.json" "$alt/raw/hadoop/capacity/$first"
reseal "$alt/raw"
set +e; err="$(python3 -I "$der" --run-dir "$alt" --repo "$r" 2>&1 > /dev/null)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'unredacted IPv4 address' <<< "$err" && ! grep -qF "$IP_E" <<< "$err" && [ ! -e "$t/alt/experiments/exp-b-hadoop-burst/derived/$rid" ] &&
  ok "derive refuses a forged, resealed page with an unredacted IP (exit 2, value not printed, nothing written)" || ko "derive refuses a forged IP (rc=$rc: $err)"
# scenarios: each imported as its own run on its own cluster, then derived
scen() { # <stamp> <scenario> <cluster> <jq test on summary.json> <label>
  local a o ridx
  a="$(mk "$1" "$2" "$3")"; o="$(import --hadoop-attempt "$a" 2>&1)" || true; ridx="$(rid_of "$o")"; last_rid="$ridx"
  if [ -n "$ridx" ] && python3 -I "$der" --run-dir "$runs/$ridx" > /dev/null 2> "$t/scen.err" && jq -e "$4" "$der_dir/$ridx/summary.json" > /dev/null &&
     [ -z "$(leak_scan "$der_dir/$ridx")" ]; then ok "$5"
  else ko "$5"; cat "$t/scen.err"; jq -c '.criteria' "$der_dir/$ridx/summary.json" 2> /dev/null || printf '%s\n' "$o" | sed "s#$t#<tmp>#g" | tail -3; fi
}
scen 20261122T205000Z no-scale-out j-STANDINB00040 '.criteria["scale-out"] == {outcome: "no-scale-out", result: "FAIL"} and .criteria["scale-in"].outcome == "no-scale-in-within-window" and .capacity.events.total == 0' \
  "derive: TASK never requested -> no-scale-out (FAIL) and no-scale-in-within-window"
scen 20261122T205100Z spot-not-granted j-STANDINB00041 '.criteria["scale-out"] == {outcome: "spot-not-granted", result: "FAIL"} and .capacity.scaleOut.provisionedRow == null and .capacity.events["scale-out-requested"] == 1' \
  "derive: TASK requested but never running -> spot-not-granted (FAIL), recorded"
scen 20261122T205200Z spot-reclaimed j-STANDINB00042 '.criteria["spot-interruption"].outcome == "spot-reclaimed" and .capacity.spotReclaimed[0].instance == "ci-STANDINT00001" and .capacity.spotReclaimed[0].code == "INSTANCE_FAILURE" and .capacity.events["spot-reclaimed"] == 1 and .criteria["scale-in"].outcome == "no-scale-in-within-window"' \
  "derive: a Spot node ending before the steps end -> spot-reclaimed with its time and code (not hidden)"
scen 20261122T205300Z no-scale-in j-STANDINB00043 '.criteria["scale-out"].outcome == "scale-out" and .criteria["scale-in"] == {outcome: "no-scale-in-within-window", result: "FAIL"}' \
  "derive: TASK still running at the end of the window -> no-scale-in-within-window (FAIL)"
scen 20261122T205400Z incomplete-errors j-STANDINB00044 '.criteria["capacity-record"].result == "FAIL" and .criteria["scale-out"].outcome == "scale-out" and .capacity.snapshots == 33' \
  "derive: an incomplete record still reports its rows (33 snapshots) and fails the capacity-record criterion"
# WO-15-EB-6 findings 1 and 2 (E = 21:16:35Z, S = 21:03:21Z in the stand-in)
scen 20261122T205500Z core-loss j-STANDINB00045 '.criteria["scale-out"] == {outcome: "no-scale-out", result: "FAIL"} and .criteria["scale-in"] == {outcome: "no-scale-in-within-window", result: "FAIL"}
  and .capacity.scaleOut.coreLossRow == "2026-11-21T21:09:11Z" and .capacity.scaleOut.coreScaleOutRow == null and .capacity.scaleOut.via == []' \
  "derive: a CORE node loss (TASK 0/0, CORE 2/1 before E) is no-scale-out and no-scale-in-within-window, both FAIL (a loss is never a scale-out)"
scen 20261122T205600Z post-run-spot j-STANDINB00046 '.criteria["scale-out"] == {outcome: "spot-not-granted", result: "FAIL"} and .criteria["scale-in"] == {outcome: "no-scale-in-within-window", result: "FAIL"}
  and .capacity.scaleOut.requestRow == "2026-11-21T21:06:11Z" and .capacity.scaleOut.provisionedRow == null and .capacity.scaleOut.provisionedAfterStepsEndRow == "2026-11-21T21:17:50Z"
  and .capacity.scaleOut.stepsEndTaskInstances == []' \
  "derive: TASK requested before E, running 0 still at the steps-end snapshot and 1 only in the post-run window, instance only in the post-run list -> scale-out FAIL"
scen 20261122T205700Z core-scale-out j-STANDINB00047 '.criteria["scale-out"] == {outcome: "scale-out", result: "pass"} and .criteria["scale-in"] == {outcome: "scale-in", result: "pass"}
  and .capacity.scaleOut.via == ["CORE"] and .capacity.scaleOut.coreScaleOutRow == "2026-11-21T21:06:11Z" and .capacity.scaleIn.coreReleasedRow == "2026-11-21T21:18:50Z"
  and .capacity.scaleIn.releasedRow == "2026-11-21T21:18:50Z" and .capacity.scaleIn.taskReleasedRow == null' \
  "derive: a real CORE scale-out (CORE 3 before E, back to 2/2 at 21:18:50 in the window) passes scale-out and scale-in, citing the CORE return row"
scen 20261122T205800Z core-no-scale-in j-STANDINB00048 '.criteria["scale-out"] == {outcome: "scale-out", result: "pass"} and .criteria["scale-in"] == {outcome: "no-scale-in-within-window", result: "FAIL"}
  and .capacity.scaleIn.coreReleasedRow == null' \
  "derive: a CORE scale-out that never returns to 2/2 in the window -> no-scale-in-within-window (FAIL), although TASK stays 0/0"
# WO-15-EB-7 finding A: the running-1 row is bounded by the steps-end snapshot, that snapshot included
scen 20261122T205900Z ready-at-steps-end j-STANDINB00049 '.criteria["scale-out"] == {outcome: "scale-out", result: "pass"} and .criteria["scale-in"] == {outcome: "scale-in", result: "pass"}
  and .capacity.scaleOut.requestRow == "2026-11-21T21:06:11Z" and .capacity.scaleOut.provisionedRow == "2026-11-21T21:16:50Z"
  and .capacity.scaleOut.runningRowBoundUtc == "2026-11-21T21:16:50Z" and .capacity.scaleOut.stepsEndTaskInstances == ["ci-STANDINT00001"]
  and .capacity.scaleIn.taskReleasedRow == "2026-11-21T21:22:50Z" and .capacity.scaleIn.instanceEnds == ["2026-11-21T21:22:55Z"]' \
  "derive: every row before E shows running 0, the steps-end row (E+15) running 1, the instance ready at E-10 in the steps-end list -> scale-out pass, scale-in pass"
# WO-15-EB-7 finding C: the steps-end list requirement (no post-run-only instance, no ReadyDateTime from the post-run list)
scen 20261122T210000Z steps-end-unlisted j-STANDINB00050 '.criteria["scale-out"] == {outcome: "scale-out", result: "FAIL"} and .capacity.scaleOut.via == ["TASK"]
  and .capacity.scaleOut.provisionedRow == "2026-11-21T21:08:11Z" and .capacity.scaleOut.stepsEndTaskInstances == []' \
  "derive: TASK requested and running before E but the steps-end pages lack the instance (only the post-run list shows it) -> scale-out FAIL"
scen 20261122T210100Z steps-end-no-ready j-STANDINB00051 '.criteria["scale-out"] == {outcome: "scale-out", result: "FAIL"} and .capacity.scaleOut.via == ["TASK"]
  and .capacity.scaleOut.stepsEndTaskInstances == [] and .capacity.scaleOut.taskReadyLatencySeconds == null' \
  "derive: the steps-end pages show the task instance without ReadyDateTime (only the post-run list has it) -> scale-out FAIL"
# WO-15-EB-7 finding E: a never-granted TASK request is cited whatever the CORE outcome
scen 20261122T210200Z core-out-spot-not-granted j-STANDINB00052 '.criteria["scale-out"] == {outcome: "scale-out", result: "pass"} and .capacity.scaleOut.via == ["CORE"]
  and .capacity.scaleOut.taskRequestNotGrantedRow == "2026-11-21T21:06:11Z" and .criteria["scale-in"] == {outcome: "scale-in", result: "pass"}' \
  "derive: CORE scale-out with a TASK request that never ran -> scale-out pass via CORE, the request row recorded"
awk -F'\t' '$1 == "scale-out"' "$der_dir/$last_rid/scaling.tsv" | grep -qF 'TASK request 2026-11-21T21:06:11Z TASK ig-STANDINTASK001 requested 1 running 0 never reached running >= 1 by the steps-end snapshot (spot-not-granted)' &&
  awk -F'\t' '$1 == "scale-out"' "$der_dir/$last_rid/scaling.tsv" | grep -qF 'CORE scale-out 2026-11-21T21:06:11Z' &&
  ok "scaling.tsv scale-out evidence cites both the CORE scale-out row and the never-granted TASK request (spot-not-granted)" ||
  { ko "scaling.tsv cites the never-granted TASK request"; cat "$der_dir/$last_rid/scaling.tsv" 2> /dev/null | head -3; }

# ======================================================================= the whole test
leaked=''; for dd in "$runs"/*/raw; do leaked="$leaked$(leak_scan "$dd")"; done
[ -z "$leaked" ] && ok "no fake value and no address in any imported raw/ of this test" || ko "a fake value or address in an imported raw/ (found: $leaked)"
printf 'RESULT pass=%s fail=%s\n' "$pass" "$fail"
[ "$fail" = 0 ]
