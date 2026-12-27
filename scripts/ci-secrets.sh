#!/bin/sh
# Stores the release key as secrets of the Forgejo repository, for .forgejo/workflows/release.yml.
#
#   FORGEJO_TOKEN=<token with write:repository> scripts/ci-secrets.sh
#
# The key (made once with keytool, alias teluma) and its password stay on this machine, outside git:
#   ~/.config/teluma/release.jks, ~/.config/teluma/release.pass
# Keep a backup of both: without them no update installs over the released app.
set -eu
DIR="${TELUMA_KEY_DIR:-$HOME/.config/teluma}"
SERVER="${FORGEJO_SERVER:-https://git.thoxy.xyz}"
REPO="${FORGEJO_REPO:-thoxy/teluma}"
: "${FORGEJO_TOKEN:?set FORGEJO_TOKEN (Forgejo > Settings > Applications, scope write:repository)}"
[ -f "$DIR/release.jks" ] && [ -f "$DIR/release.pass" ] || { echo "no release.jks / release.pass in $DIR" >&2; exit 1; }

put() { # name, file holding the value
    python3 -c 'import json,sys; print(json.dumps({"data": open(sys.argv[1]).read().strip()}))' "$2" |
        curl -sS -o /dev/null -w "$1: HTTP %{http_code}\n" -X PUT -H "Authorization: token $FORGEJO_TOKEN" \
            -H "Content-Type: application/json" --data-binary @- "$SERVER/api/v1/repos/$REPO/actions/secrets/$1"
}
TMP="$(mktemp)"; trap 'rm -f "$TMP"' EXIT
base64 -w0 "$DIR/release.jks" > "$TMP"
put SIGNING_KEYSTORE_B64 "$TMP"
put SIGNING_STORE_PASSWORD "$DIR/release.pass"
echo "201 = created, 204 = updated"
