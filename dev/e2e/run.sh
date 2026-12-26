#!/bin/bash
# laser-show into sim preview on this machine, timed end to end (docs/performance.md, "End to end").
#   run.sh stages N LATENCY_MS SECS TAG   where the time goes, stage by stage
#   run.sh soak   N LATENCY_MS SECS TAG   how low the preview's buffer gets
# N is 1 or 4 lasers. LASER_SHOW is laser-show's checkout (default ../laser-idn-project).
# HEADLESS=1 opens no window. On a shared machine, run it under the GPU lock.
set -e
root=$(cd "$(dirname "$0")/../.." && pwd); here=$root/dev/e2e
kind=$1; n=$2; lat=$3; secs=$4; tag=$5
[ -n "$tag" ] || { sed -n 2,7p "$0"; exit 2; }
app=$(cd "${LASER_SHOW:-$root/../laser-idn-project}" && pwd)
case $kind in stages) rx=e2e-receiver; tx=e2e-sender;; soak) rx=soak-receiver; tx=soak-sender;; *) exit 2;; esac
case $(uname -sm) in Linux*) p=linux;; "Darwin arm64") p=mac-arm;; *) p=mac;; esac
out=$root/target/e2e; mkdir -p "$out/addons"; rm -f "$out/$tag.stop" "$out/$tag"-*
deps() { echo "{:aliases {:e2e {:extra-paths [\"$here\"] :main-opts [\"-m\" \"$1\"]}}}"; }
gc() { echo "-J-Xlog:gc*,safepoint:file=$out/$tag-$1.log:uptimenanos:filecount=0"; }
head=(); [ -z "$HEADLESS" ] || head=(-J-Dglass.platform=headless -J-Dprism.order=sw)
(cd "$root" && exec clojure "$(gc gcr)" ${head[@]+"${head[@]}"} -Sdeps "$(deps $rx)" -M:$p:sim:e2e "$here/scene$n.edn" "$lat" $((secs+120)) "$out/$tag") > "$out/$tag-receiver.log" 2>&1 &
receiver=$!
for _ in $(seq 240); do
  grep -q listening "$out/$tag-receiver.log" && break
  kill -0 $receiver 2>/dev/null || { cat "$out/$tag-receiver.log"; exit 1; }
  sleep 0.5
done
(cd "$app" && exec clojure "$(gc gcs)" -J-Dlaser-show.rig-file="$out/rig.edn" -J-Dlaser-show.addons-dir="$out/addons" \
  -Sdeps "$(deps $tx)" -M:$p:laser-show:test-ui-headless:e2e "$n" "$secs" "$out/$tag") > "$out/$tag-sender.log" 2>&1 || true
touch "$out/$tag.stop"; wait $receiver || true
grep -q SENDER-DONE "$out/$tag-sender.log" && grep -q RECEIVER-DONE "$out/$tag-receiver.log" || { tail -5 "$out/$tag"-{sender,receiver}.log; exit 1; }
if [ $kind = stages ]; then python3 "$here/stages.py" "$out" 15 "$tag"; else python3 "$here/soak.py" "$out" "$tag" "$lat" 30; fi
