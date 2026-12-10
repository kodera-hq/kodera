#!/usr/bin/env bash
# Hold every workspace copy of a contract to the bytes of the canonical one.
#
# packages/api-contract/ is the source. apps/server/contracts/ is what the
# contract change gate and the server tests read; apps/web/contracts/ is what
# the console generates its client and its mocks from. A copy that drifts by
# one byte gives one of them a contract nobody published, and each still
# passes its own checks against its own copy.
#
# Each contract has its own list of copies, the directories whose readers use
# it. The session exchange's contract (matrix-session.openapi.yaml) has no
# console copy: native clients call it and the console never does
# (SRV-ADR-0027). A copy of a published contract outside its list is refused,
# since nothing would hold it to the source, and so is a published contract
# with no list. A server-only contract with no published source
# (staff-api.openapi.yaml) is not a copy and is not read here.
#
# Every file is compared, and every difference is named, before the script
# exits: a run that stopped at the first one would hide a second drifted copy.
# A missing file is a failure, never a skipped comparison.
#
# Usage: check-contract-parity.sh [repository-root]   (default: this checkout)
# Exit status: 0 when every copy is byte-identical, 1 when any differs or is
# missing, 2 when the arguments are wrong.
set -uo pipefail

usage="usage: check-contract-parity.sh [repository-root]"
if [ $# -gt 1 ] || [[ "${1:-}" == -* ]]; then
  echo "$usage" >&2
  exit 2
fi

root="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)}"
canonical="packages/api-contract"
directories=("apps/server/contracts" "apps/web/contracts")
contracts=("core-api.openapi.yaml" "agent-api.openapi.yaml" "matrix-session.openapi.yaml")

# copies_of <contract>: the directories that must hold a byte-identical copy.
copies_of() {
  case "$1" in
    core-api.openapi.yaml | agent-api.openapi.yaml) echo "apps/server/contracts apps/web/contracts" ;;
    matrix-session.openapi.yaml) echo "apps/server/contracts" ;;
  esac
}

failed=0
compared=0

# A published contract with no list of copies.
for path in "$root/$canonical"/*.openapi.yaml; do
  [ -e "$path" ] || continue
  name="$(basename "$path")"
  if [ -z "$(copies_of "$name")" ]; then
    echo "PARITY: $canonical/$name has no list of copies in this script" >&2
    failed=1
  fi
done

# A copy of a published contract in a directory outside its list.
for name in "${contracts[@]}"; do
  for directory in "${directories[@]}"; do
    if [ -e "$root/$directory/$name" ] && [[ " $(copies_of "$name") " != *" $directory "* ]]; then
      echo "PARITY: $directory/$name is a copy no reader uses; delete it" >&2
      failed=1
    fi
  done
done

for name in "${contracts[@]}"; do
  if [ ! -f "$root/$canonical/$name" ]; then
    echo "PARITY: $canonical/$name is missing" >&2
    failed=1
    continue
  fi
  for copy in $(copies_of "$name"); do
    if [ ! -f "$root/$copy/$name" ]; then
      echo "PARITY: $copy/$name is missing" >&2
      failed=1
    elif ! cmp -s "$root/$canonical/$name" "$root/$copy/$name"; then
      echo "PARITY: $copy/$name differs from $canonical/$name" >&2
      failed=1
    else
      compared=$((compared + 1))
    fi
  done
done

if [ "$failed" -ne 0 ]; then
  echo "contract parity FAILED: copy $canonical/ over the named file, never the other way round" >&2
  exit 1
fi
echo "contract parity passed: $compared copies byte-identical to $canonical/"
