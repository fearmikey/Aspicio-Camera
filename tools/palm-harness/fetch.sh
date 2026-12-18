#!/usr/bin/env bash
# Downloads the test photos listed in photos.txt (Unsplash, Unsplash License) into the
# git-ignored photos/, 1280 px wide, and writes photos/labels.txt for run.sh.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$here/photos"
: > "$here/photos/labels.txt"
grep -v '^#' "$here/photos.txt" | while read -r id label page; do
    [[ -n "$id" ]] || continue
    file="$here/photos/$id.jpg"
    if [[ ! -s "$file" ]]; then
        curl -sSfL --max-time 60 -o "$file" "https://images.unsplash.com/$id?fm=jpg&q=85&w=1280&fit=max" \
            || { echo "failed: $id ($page)"; rm -f "$file"; continue; }
    fi
    echo "$id.jpg $label" >> "$here/photos/labels.txt"
done
echo "$(wc -l < "$here/photos/labels.txt") photos in $here/photos"
