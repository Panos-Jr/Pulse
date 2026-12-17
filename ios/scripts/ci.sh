#!/usr/bin/env bash
# iOS CI: generate the project, start the real desktop sync hub, run unit + live-hub + UI tests on a simulator.
#   ios/scripts/ci.sh test     → tests (screenshots in ios/build/screenshots)
#   ios/scripts/ci.sh ipa      → unsigned Pulse-iOS.ipa in ios/build (sign/install with Sideloadly or AltStore)
set -euo pipefail
cd "$(dirname "$0")/.."
mode="${1:-test}"
command -v xcodegen >/dev/null || brew install xcodegen
xcodegen generate --quiet
mkdir -p build

annotate() {   # turn compiler/test failures into GitHub annotations
  grep -E "(error:|: failed|XCTAssert|Fatal error)" "$1" | grep -v "^warning" | head -40 | while IFS= read -r l; do
    f=$(echo "$l" | sed -nE 's#^(/[^:]+\.swift):([0-9]+):.*#\1#p'); n=$(echo "$l" | sed -nE 's#^/[^:]+\.swift:([0-9]+):.*#\1#p')
    msg=$(echo "$l" | sed -E 's#^/[^:]+:[0-9]+:([0-9]+:)? ##')
    if [ -n "$f" ]; then echo "::error file=ios/${f#*ios/},line=$n::$msg"; else echo "::error::$l"; fi
  done
}

if [ "$mode" = ipa ]; then
  set +e
  xcodebuild -project Pulse.xcodeproj -scheme Pulse -configuration Release -sdk iphoneos -destination 'generic/platform=iOS' \
    -derivedDataPath build/dd CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" build > build/ipa.log 2>&1
  rc=$?; set -e
  tail -5 build/ipa.log
  if [ $rc -ne 0 ]; then annotate build/ipa.log; exit $rc; fi
  rm -rf build/Payload && mkdir -p build/Payload
  cp -R build/dd/Build/Products/Release-iphoneos/Pulse.app build/Payload/
  (cd build && rm -f Pulse-iOS.ipa && zip -qry Pulse-iOS.ipa Payload)
  ls -la build/Pulse-iOS.ipa
  exit 0
fi

# the real desktop hub (Node), seeded with two songs and an open pairing code
(cd ../desktop && [ -d node_modules ] || npm ci --ignore-scripts --no-audit --no-fund)
node ../desktop/scripts/sync-test-server.js > build/hub.json 2> build/hub.err &
HUB=$!
trap 'kill $HUB 2>/dev/null || true' EXIT
for _ in $(seq 1 50); do [ -s build/hub.json ] && break; sleep 0.2; done
cat build/hub.json build/hub.err
PORT=$(python3 -c 'import json;print(json.load(open("build/hub.json"))["port"])')
CODE=$(python3 -c 'import json;print(json.load(open("build/hub.json"))["code"])')
# two more "computers" with their own songs, for the several-computers test
TAG=laptop PORT=47851 node ../desktop/scripts/sync-test-server.js > build/hub2.json 2>> build/hub.err &
HUB2=$!
TAG=studio PORT=47852 node ../desktop/scripts/sync-test-server.js > build/hub3.json 2>> build/hub.err &
HUB3=$!
trap 'kill $HUB $HUB2 $HUB3 2>/dev/null || true' EXIT
for _ in $(seq 1 50); do [ -s build/hub2.json ] && [ -s build/hub3.json ] && break; sleep 0.2; done
MULTI=$(python3 -c 'import json;print(",".join("%s:%s" % (h["port"], h["code"]) for h in [json.load(open("build/hub%d.json" % i)) for i in (2, 3)]))')
echo "multi-computer hubs: $MULTI"

UDID=$(xcrun simctl list devices available -j | python3 -c '
import json,sys,re
d=json.load(sys.stdin)["devices"]
best=None
for rt,devs in d.items():
  m=re.search(r"iOS-(\d+)-(\d+)",rt)
  if not m: continue
  v=(int(m.group(1)),int(m.group(2)))
  for x in devs:
    if x["name"].startswith("iPhone") and "SE" not in x["name"] and (best is None or v>best[0]): best=(v,x["udid"],x["name"])
print(best[1]); print("simulator:",best[2],best[0],file=sys.stderr)')

curl -sS -m 5 "http://127.0.0.1:$PORT/api/hello" && echo " ← hub answers before tests"
set +e
TEST_RUNNER_PULSE_SYNC="$PORT:$CODE" TEST_RUNNER_PULSE_SYNC_MULTI="$MULTI" TEST_RUNNER_SCREENSHOT_DIR="$PWD/build/screenshots" \
xcodebuild -project Pulse.xcodeproj -scheme Pulse -destination "id=$UDID" -derivedDataPath build/dd \
  -resultBundlePath build/Tests.xcresult CODE_SIGNING_ALLOWED=NO test > build/test.log 2>&1
rc=$?; set -e
kill -0 $HUB 2>/dev/null && echo "hub still running" || echo "hub had exited"
echo "--- hub log"; tail -30 build/hub.err
grep -E "Test Case .*(passed|failed|skipped)|Executed|sync 1 with|\*\* TEST" build/test.log | tail -40
if [ $rc -ne 0 ]; then annotate build/test.log; tail -60 build/test.log; exit $rc; fi
