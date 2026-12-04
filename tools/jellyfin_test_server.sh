#!/bin/bash
# A throw-away Jellyfin server for testing Teluma's Jellyfin sources: test media (movies, a series with two seasons),
# the first-run setup done through the API, two libraries, two users (alice: admin, bob), Quick Connect on.
#
#   tools/jellyfin_test_server.sh media DIR     makes the media (ffmpeg)
#   tools/jellyfin_test_server.sh up DIR        starts the container on 8096 (+ 7359/udp discovery) and sets it up
#   tools/jellyfin_test_server.sh down          stops and removes the container
#   tools/jellyfin_test_server.sh qc CODE       authorises a Quick Connect code as alice
#
# On the emulator: adb -s emulator-XXXX reverse tcp:8096 tcp:8096, then add http://127.0.0.1:8096 in Teluma.
# Users: alice / alice-pw (admin), bob / bob-pw.
set -e
NAME=teluma-jf
URL=http://127.0.0.1:8096
AUTH='MediaBrowser Client="teluma-test", Device="host", DeviceId="teluma-test-script", Version="1.0"'

media() {
  D=${1:?media dir}; mkdir -p "$D/movies" "$D/shows"
  mk() { # out seconds source freq audio2 title
    local out=$1 t=$2 src=$3 f=$4 title=$6
    if [ "$5" = 2 ]; then
      printf '1\n00:00:01,000 --> 00:05:00,000\nHello (%s)\n' "$title" > /tmp/jf_en.srt
      printf '1\n00:00:01,000 --> 00:05:00,000\nBonjour (%s)\n' "$title" > /tmp/jf_fr.srt
      ffmpeg -loglevel error -y -f lavfi -i "$src" -f lavfi -i "sine=frequency=$f" -f lavfi -i "sine=frequency=$((f*2))" \
        -i /tmp/jf_en.srt -i /tmp/jf_fr.srt -t "$t" -map 0:v -map 1:a -map 2:a -map 3 -map 4 \
        -c:v libx264 -preset ultrafast -crf 38 -r 10 -pix_fmt yuv420p -c:a aac -b:a 32k -c:s srt \
        -metadata:s:a:0 language=eng -metadata:s:a:1 language=fra -metadata:s:s:0 language=eng -metadata:s:s:1 language=fra "$out"
    else
      ffmpeg -loglevel error -y -f lavfi -i "$src" -f lavfi -i "sine=frequency=$f" -t "$t" \
        -c:v libx264 -preset ultrafast -crf 38 -r 10 -pix_fmt yuv420p -c:a aac -b:a 32k "$out"
    fi
  }
  poster() { ffmpeg -loglevel error -y -f lavfi -i "gradients=size=400x600:c0=$2:c1=$3" -frames:v 1 "$1"; }
  backdrop() { ffmpeg -loglevel error -y -f lavfi -i "gradients=size=1280x720:c0=$2:c1=$3" -frames:v 1 "$1"; }
  movie() { # dir title year rating src freq tracks colour1 colour2
    local d="$D/movies/$1"; mkdir -p "$d"
    mk "$d/$1.mkv" 420 "$5" "$6" "$7" "$2"
    poster "$d/poster.jpg" "$8" "$9"; backdrop "$d/backdrop.jpg" "$9" "$8"
    cat > "$d/movie.nfo" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<movie><title>$2</title><year>$3</year><rating>$4</rating><plot>A test film called $2, made with ffmpeg for Teluma.</plot>
<genre>Test</genre><director>FFmpeg</director><actor><name>Ann Actor</name><role>Lead</role></actor><actor><name>Bob Builder</name><role>Friend</role></actor></movie>
EOF
  }
  movie "Big Test (2021)" "Big Test" 2021 7.4 "testsrc2=size=640x360:rate=10" 440 2 0xff4d5e 0x3d8bff
  movie "Color Bars (2019)" "Color Bars" 2019 6.1 "smptehdbars=size=640x360:rate=10" 520 1 0x3ddc97 0x101114
  movie "Mandelbrot (2023)" "Mandelbrot" 2023 8.2 "mandelbrot=size=640x360:rate=10" 600 1 0xf5c451 0x232629
  local s="$D/shows/Test Show"; mkdir -p "$s/Season 01" "$s/Season 02"
  poster "$s/poster.jpg" 0x8844ff 0x111111; backdrop "$s/backdrop.jpg" 0x111111 0x8844ff
  cat > "$s/tvshow.nfo" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<tvshow><title>Test Show</title><year>2020</year><rating>8.0</rating><plot>A small test series in two seasons.</plot><genre>Test</genre>
<actor><name>Carol Cast</name><role>Host</role></actor></tvshow>
EOF
  for e in 1 2 3; do mk "$s/Season 01/Test Show S01E0$e.mkv" 360 "testsrc=size=640x360:rate=10" $((300+e*40)) 1 "S1E$e"; done
  for e in 1 2; do mk "$s/Season 02/Test Show S02E0$e.mkv" 360 "rgbtestsrc=size=640x360:rate=10" $((700+e*40)) 2 "S2E$e"; done
}

api() { # method path [json] [token]
  local h="$AUTH"; [ -n "$4" ] && h="$AUTH, Token=\"$4\""
  curl -sf -X "$1" "$URL$2" -H "Authorization: $h" -H "Content-Type: application/json" ${3:+--data "$3"}
}

token() { api POST /Users/AuthenticateByName "{\"Username\":\"$1\",\"Pw\":\"$2\"}" | python3 -c 'import json,sys;print(json.load(sys.stdin)["AccessToken"])'; }

up() {
  D=$(realpath "${1:?media dir}")
  podman run -d --name $NAME -p 8096:8096 -p 7359:7359/udp -v "$D":/media:ro,Z docker.io/jellyfin/jellyfin:latest >/dev/null
  # the startup wizard, through its API (the server answers a little before it takes requests)
  for i in $(seq 90); do
    api POST /Startup/Configuration '{"UICulture":"en-US","MetadataCountryCode":"FR","PreferredMetadataLanguage":"fr"}' >/dev/null 2>&1 && break; sleep 1
  done
  api GET /Startup/User >/dev/null || true
  api POST /Startup/User '{"Name":"alice","Password":"alice-pw"}' >/dev/null
  api POST /Startup/RemoteAccess '{"EnableRemoteAccess":true,"EnableAutomaticPortMapping":false}' >/dev/null
  api POST /Startup/Complete >/dev/null
  T=$(token alice alice-pw)
  # libraries: local NFO and pictures only (no Internet fetchers)
  opts='{"LibraryOptions":{"EnableRealtimeMonitor":false,"MetadataSavers":[],"TypeOptions":[]}}'
  api POST "/Library/VirtualFolders?name=Films&collectionType=movies&paths=%2Fmedia%2Fmovies&refreshLibrary=false" "$opts" "$T" >/dev/null
  api POST "/Library/VirtualFolders?name=S%C3%A9ries&collectionType=tvshows&paths=%2Fmedia%2Fshows&refreshLibrary=false" "$opts" "$T" >/dev/null
  api POST /Users/New '{"Name":"bob","Password":"bob-pw"}' "$T" >/dev/null
  # Quick Connect on
  api GET /System/Configuration "" "$T" | python3 -c 'import json,sys;c=json.load(sys.stdin);c["QuickConnectAvailable"]=True;c["ServerName"]="Maison";print(json.dumps(c))' > /tmp/jf_conf.json
  curl -sf -X POST "$URL/System/Configuration" -H "Authorization: $AUTH, Token=\"$T\"" -H "Content-Type: application/json" --data @/tmp/jf_conf.json
  api POST /Library/Refresh "" "$T" >/dev/null
  for i in $(seq 120); do
    n=$(api GET "/Items?Recursive=true&IncludeItemTypes=Movie,Episode" "" "$T" | python3 -c 'import json,sys;print(json.load(sys.stdin)["TotalRecordCount"])')
    [ "$n" -ge 8 ] && break; sleep 2
  done
  echo "Jellyfin up on $URL: $n items; alice / alice-pw (admin), bob / bob-pw"
}

case "$1" in
  media) media "$2" ;;
  up) up "$2" ;;
  down) podman rm -f $NAME >/dev/null && echo removed ;;
  qc) T=$(token alice alice-pw); api POST "/QuickConnect/Authorize?code=$2" "" "$T"; echo ;;
  *) sed -n 2,12p "$0" ;;
esac
