#!/bin/bash
# laser-show into sim preview on this machine, both recorded, then a report of
# where each frame's time went (docs/performance.md, "End to end").
#
#   dev/e2e/run.sh TAG [--lasers 1|4] [--latency-ms N] [--seconds N] [--warm-up N]
#                      [--headless] [--sim-opts "-J… -J…"]
#   dev/e2e/run.sh report TAG         the report again, from its recordings
#   dev/e2e/run.sh compare TAG TAG    two runs side by side
#
# Defaults: 4 lasers, 50 ms, 60 s, 15 s of warm-up. LASER_SHOW is laser-show's
# checkout (default ../laser-idn-project). Runs land in target/e2e/TAG/. On a
# shared machine, run it under the machine's GPU lock.
set -e
root=$(cd "$(dirname "$0")/../.." && pwd); runs=$root/target/e2e
report() { (cd "$root" && clojure -M:e2e-report "$@"); }
case $1 in
  ""|-*) sed -n 2,14p "$0"; exit 2;;
  report) report "$runs/$2"; exit;;
  compare) report compare "$runs/$2" "$runs/$3"; exit;;
esac
tag=$1; shift
lasers=4 lat=50 secs=60 warm=15 headless= simopts=
while [ $# -gt 0 ]; do case $1 in
  --lasers) lasers=$2; shift 2;; --latency-ms) lat=$2; shift 2;; --seconds) secs=$2; shift 2;;
  --warm-up) warm=$2; shift 2;; --headless) headless=1; shift;; --sim-opts) simopts=$2; shift 2;;
  *) echo "Unknown option: $1"; exit 2;; esac; done
app=$(cd "${LASER_SHOW:-$root/../laser-idn-project}" && pwd)
case $(uname -sm) in Linux*) p=linux;; "Darwin arm64") p=mac-arm;; *) p=mac;; esac
dir=$runs/$tag; rm -rf "$dir"; mkdir -p "$dir/addons"
commit() { echo "$(git -C "$1" rev-parse --short=9 HEAD 2>/dev/null || echo none)$([ -z "$(git -C "$1" status --porcelain 2>/dev/null)" ] || echo +changes)"; }
load() { uptime | sed 's/.*load average[s]*: //; s/,/ /g; s/  */ /g'; }
# 2 GB on disk: Flight Recorder drops the oldest past 250 MB by default
record() { echo "-J-XX:StartFlightRecording:name=e2e,settings=default,maxsize=2g,jdk.GCPhasePause#threshold=0ms"; }
before=$(load); app_commit=$(commit "$app"); mock_commit=$(commit "$root"); ready=
head=(); [ -z "$headless" ] || head=(-J-Dglass.platform=headless -J-Dprism.order=sw)
(cd "$root" && exec clojure "$(record)" $simopts ${head[@]+"${head[@]}"} \
  -Sdeps '{:aliases {:e2e {:extra-paths ["dev"] :main-opts ["-m" "e2e.sim"]}}}' \
  -M:$p:sim:e2e "$dir" --scene "$root/dev/e2e/scene$lasers.edn" --host 127.0.0.1 --latency-ms "$lat") > "$dir/sim.log" 2>&1 &
sim=$!
trap 'kill $sim 2>/dev/null || true' EXIT
for _ in $(seq 240); do
  grep -q "listening on 127.0.0.1:$((7299 + lasers))" "$dir/sim.log" && { ready=1; break; }
  kill -0 $sim 2>/dev/null || { cat "$dir/sim.log"; exit 1; }
  sleep 0.5
done
[ -n "$ready" ] || { echo "The preview wasn't listening after 2 minutes:"; tail -20 "$dir/sim.log"; exit 1; }
(cd "$app" && exec clojure "$(record)" -J-Dlaser-show.rig-file="$dir/rig.edn" -J-Dlaser-show.addons-dir="$dir/addons" \
  -Sdeps "{:aliases {:e2e {:extra-paths [\"$root/dev\"] :main-opts [\"-m\" \"e2e.app\"]}}}" \
  -M:$p:laser-show:test-ui-headless:e2e "$lasers" "$((secs + warm))" "$dir") > "$dir/app.log" 2>&1 || true
touch "$dir/stop"; wait $sim || true
for f in app sim; do [ -s "$dir/$f.jfr" ] || { echo "No $f.jfr:"; tail -20 "$dir/$f.log"; exit 1; }; done
java=$(java -version 2>&1 | sed -n 's/.*version "\(.*\)".*/\1/p')
cat > "$dir/run.edn" <<END
{:tag "$tag" :date "$(date -u +%FT%TZ)" :lasers $lasers :latency-ms $lat :warm-up-s $warm :sim-opts "$simopts" :headless? $([ -n "$headless" ] && echo true || echo false)
 :machine "$(uname -nsm)" :java "$java" :load-before "$before" :load-after "$(load)"
 :app-commit "$app_commit" :mock-commit "$mock_commit"}
END
report "$dir"
