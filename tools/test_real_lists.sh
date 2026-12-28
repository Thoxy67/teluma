#!/usr/bin/env bash
# Teluma's own parsers over real Xtream lists: channels, groups, similar channels, guide, sport, films, series.
#
#   tools/test_real_lists.sh [number of lists, default 2]
#
# Asks for each account in the terminal (the password is not shown), saves its answers ONCE, scrubbed of the account
# (tools/xtream_dump.py), then runs RealListTest and SportRealListTest over the files. Started again, it asks the
# server for nothing: it only tests again. To read a list anew, delete its folder.
# Folder: $TELUMA_LISTS, default ~/.cache/teluma-lists (outside the repository; never commit it).
set -euo pipefail
cd "$(dirname "$0")/.."
n=${1:-2}
root=${TELUMA_LISTS:-$HOME/.cache/teluma-lists}
mkdir -p "$root" && chmod 700 "$root"
unset XTREAM_URL XTREAM_USER XTREAM_PASS
dumps=() studies=()
for i in $(seq 1 "$n"); do
  echo; echo "=== List $i / $n"
  python3 tools/xtream_dump.py "$root/list$i" --vod --details 5
  dumps+=("$root/list$i"); studies+=("$root/report/sport$i")
done
echo; echo "=== Parsers (no request to any server)"
join() { local IFS=:; echo "$*"; }
export TELUMA_DUMP=$(join "${dumps[@]}") TELUMA_STUDY=$(join "${studies[@]}") TELUMA_REPORT="$root/report"
./gradlew testDebugUnitTest --rerun --tests '*.RealListTest' --tests '*.SportRealListTest' -q || echo "Some checks failed: see the report."
echo; cat "$root/report/report.txt"
echo; echo "Reports: $root/report"
