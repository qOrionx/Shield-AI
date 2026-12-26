#!/bin/sh
# Publishes a version: tools/release.sh <Shield-AI.apk> <notes.md> <version, for example 0.2.2-beta>
# The points of the list in the notes ("- ...") are what the application shows in its update window.
# update.json is what installed applications ask about; without it they fall back to the interface of GitHub.
set -e
apk="$1"; notes="$2"; version="$3"; repo=qOrionx/Shield-AI
[ -f "$apk" ] && [ -f "$notes" ] && [ -n "$version" ] || { sed -n 2p "$0"; exit 1; }
tmp=$(mktemp -d); cp "$apk" "$tmp/Shield-AI.apk"
python3 - "$tmp" "$notes" "$version" "$repo" <<'P'
import hashlib, io, json, sys
folder, notes, version, repo = sys.argv[1:]
data = open(folder + "/Shield-AI.apk", "rb").read()
json.dump({"tag_name": "v" + version, "body": io.open(notes, encoding="utf-8").read(), "assets": [{
    "name": "Shield-AI.apk", "size": len(data), "digest": "sha256:" + hashlib.sha256(data).hexdigest(),
    "browser_download_url": "https://github.com/%s/releases/download/v%s/Shield-AI.apk" % (repo, version)}]},
    io.open(folder + "/update.json", "w", encoding="utf-8"), ensure_ascii=False, indent=1)
P
# A draft first: nobody is offered a version whose files are still on the way.
gh release create "v$version" "$tmp/Shield-AI.apk" "$tmp/update.json" -R "$repo" --target shield-ai --title "Щит AI $version" --notes-file "$notes" --draft
gh release edit "v$version" -R "$repo" --draft=false --latest
