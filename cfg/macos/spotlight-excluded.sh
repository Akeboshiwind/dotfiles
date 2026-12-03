#!/bin/bash
# Usage: spotlight-excluded.sh DIR...
# Exits 0 when Spotlight has nothing indexed under any DIR.
# The whole disk must have something indexed, or a zero proves nothing.

q='kMDItemContentTypeTree == "public.item"'
count() { mdfind -onlyin "$1" -count "$q" 2>/dev/null; }

[ "$(count /)" -gt 0 ] || { echo "Spotlight has nothing indexed" >&2; exit 1; }

status=0
for d in "$@"; do
  [ -d "$d" ] || continue
  n=$(count "$d")
  if [ "$n" != 0 ]; then
    echo "$d: $n items indexed" >&2
    status=1
  fi
done
exit $status
