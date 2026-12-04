#!/bin/bash
# Test media with several audio and subtitle tracks, served by tools/mock_iptv.py under /tracks/ (playlist /tracks.m3u).
# Usage: tools/make_track_media.sh MEDIA_DIR   (the same directory tools/make_media.sh filled; writes MEDIA_DIR/tracks/)
#   multi.ts   live MPEG-TS: audio fra AAC stereo, eng AC-3 5.1, deu AAC mono; DVB subtitles fra + eng; CEA-608 captions
#   hls/       HLS: alternate audio renditions (fra, eng) and WebVTT subtitle renditions (fra, eng)
#   movie.mkv  VOD: audio fra AAC stereo, eng AC-3 5.1; subtitles SRT fra, ASS eng, SRT deu (forced)
#   movie.mp4  VOD: audio fra AAC stereo, eng AAC stereo; tx3g subtitles fra + eng
#   notag.ts   live MPEG-TS with two audio tracks and no language at all (numbering of unnamed tracks)
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
D=${1:?media dir}/tracks; mkdir -p "$D/hls"; cd "$D"
T=60
q="-loglevel error -y"

srt() { # srt FILE TEXT: one cue every 3 s
  : > "$1"; for n in $(seq 1 $((T / 3))); do
    s=$(((n - 1) * 3)); printf '%d\n00:00:%02d,000 --> 00:00:%02d,500\n%s %d\n\n' "$n" "$s" "$((s + 2))" "$2" "$n" >> "$1"; done
}
srt fr.srt "Sous-titre français"
srt en.srt "English subtitle"
srt de.srt "Erzwungener Untertitel"
# ASS with its own style (yellow, top of the picture): mpv keeps it, ExoPlayer reads the text
{ printf '[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n\n[V4+ Styles]\n'
  printf 'Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n'
  printf 'Style: Default,DejaVu Sans,44,&H0000FFFF,&H0000FFFF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2,0,8,20,20,40,1\n\n[Events]\n'
  printf 'Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n'
  for n in $(seq 1 $((T / 3))); do s=$(((n - 1) * 3)); printf 'Dialogue: 0,0:00:%02d.00,0:00:%02d.50,Default,,0,0,0,,{\\i1}ASS english{\\i0} line %d\n' "$s" "$((s + 2))" "$n"; done
} > en.ass

# picture + three tones
V="-f lavfi -i testsrc2=size=1280x720:rate=25"
ffmpeg $q $V -f lavfi -i "sine=frequency=440:sample_rate=48000" -f lavfi -i "sine=frequency=660:sample_rate=48000" \
  -f lavfi -i "sine=frequency=880:sample_rate=48000" -t $T \
  -filter_complex "[2:a]pan=5.1|FL=c0|FR=c0|FC=c0|LFE=c0|BL=c0|BR=c0[a51]" \
  -map 0:v -map 1:a -map "[a51]" -map 3:a \
  -c:v libx264 -preset veryfast -g 50 -bf 0 -b:v 1500k -maxrate 2M -bufsize 3M -pix_fmt yuv420p -c:a:0 aac -ac:a:0 2 -b:a:0 128k -c:a:1 ac3 -b:a:1 384k -c:a:2 aac -ac:a:2 1 -b:a:2 64k \
  -metadata:s:a:0 language=fra -metadata:s:a:1 language=eng -metadata:s:a:2 language=deu av.mkv

# DVB subtitles: text -> PGS bitmaps -> dvbsub
python3 -I "$HERE/make_sup.py" fr.sup 1280 720 "Sous-titre DVB français {n}" 3 $((T / 3))
python3 -I "$HERE/make_sup.py" en.sup 1280 720 "English DVB subtitle {n}" 3 $((T / 3))
# PGS cues end with the next display set: -fix_sub_duration gives them their real end (else each is stamped one cue late)
for l in fr en; do ffmpeg $q -fix_sub_duration -i $l.sup -c:s dvbsub -f mpegts ${l}_dvb.ts; done
# CEA-608 captions in the H.264 SEI (the picture has no B-frames, so decode order = display order)
ffmpeg $q -i av.mkv -map 0:v -c copy -bsf:v h264_mp4toannexb -f h264 v.h264
python3 -I "$HERE/add_cea608.py" v.h264 vcc.h264 25 "Closed caption {n}" 3 $((T / 3))
ffmpeg $q -framerate 25 -i vcc.h264 -c copy vcc.mkv
ffmpeg $q -i vcc.mkv -i av.mkv -i fr_dvb.ts -i en_dvb.ts -map 0:v -map 1:a -map 2:s -map 3:s -c copy \
  -metadata:s:a:0 language=fra -metadata:s:a:1 language=eng -metadata:s:a:2 language=deu \
  -metadata:s:s:0 language=fra -metadata:s:s:1 language=eng -t $T multi.ts

# no language anywhere
ffmpeg $q -i av.mkv -map 0:v -map 0:a:0 -map 0:a:2 -c copy -map_metadata -1 -metadata:s:a:0 language= -metadata:s:a:1 language= notag.ts

# VOD
ffmpeg $q -i av.mkv -i fr.srt -i en.ass -i de.srt -map 0:v -map 0:a:0 -map 0:a:1 -map 1 -map 2 -map 3 -c:v copy -c:a copy -c:s:0 srt -c:s:1 ass -c:s:2 srt \
  -metadata:s:s:0 language=fra -metadata:s:s:1 language=eng -metadata:s:s:2 language=deu -metadata:s:s:2 title=Forced -disposition:s:2 forced movie.mkv
ffmpeg $q -i av.mkv -i fr.srt -i en.srt -map 0:v -map 0:a:0 -map 0:a:0 -map 1 -map 2 -c:v copy -c:a copy -c:s mov_text \
  -metadata:s:a:0 language=fra -metadata:s:a:1 language=eng -metadata:s:s:0 language=fra -metadata:s:s:1 language=eng -movflags +faststart movie.mp4

# HLS: video, two audio renditions (fra, eng), two WebVTT renditions (fra, eng); the master playlist is written by hand
H="-f hls -hls_time 4 -hls_list_size 0 -hls_playlist_type vod"
ffmpeg $q -i av.mkv -map 0:v -c copy $H -hls_segment_filename "hls/v_%03d.ts" hls/v.m3u8
ffmpeg $q -i av.mkv -map 0:a:0 -c:a aac -ac 2 $H -hls_segment_filename "hls/fra_%03d.ts" hls/fra.m3u8
ffmpeg $q -i av.mkv -map 0:a:1 -c:a aac -ac 2 $H -hls_segment_filename "hls/eng_%03d.ts" hls/eng.m3u8
# subtitle cue times are relative to the first picture of the TS segments
PTS=$(ffprobe -v error -select_streams v:0 -show_entries packet=pts -of csv=p=0 hls/v_000.ts | head -1)
for l in fr en; do
  { printf 'WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:%s,LOCAL:00:00:00.000\n\n' "$PTS"; sed -e 's/,\([0-9][0-9][0-9]\)/.\1/g' -e 's/^\([0-9]*\)$/\1/' $l.srt | sed -e 's/^\(00:[0-9:.]*\) --> \(00:[0-9:.]*\)$/\1 --> \2/'; } > hls/sub_$l.vtt
  printf '#EXTM3U\n#EXT-X-TARGETDURATION:%d\n#EXT-X-VERSION:3\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:%d.0,\nsub_%s.vtt\n#EXT-X-ENDLIST\n' $T $T $l > hls/sub_$l.m3u8
done
cat > hls/master.m3u8 <<M3U
#EXTM3U
#EXT-X-VERSION:4
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Français",LANGUAGE="fr",DEFAULT=YES,AUTOSELECT=YES,URI="fra.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",DEFAULT=NO,AUTOSELECT=YES,URI="eng.m3u8"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Français",LANGUAGE="fr",DEFAULT=NO,AUTOSELECT=YES,URI="sub_fr.m3u8"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",DEFAULT=NO,AUTOSELECT=YES,URI="sub_en.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aud",SUBTITLES="subs"
v.m3u8
M3U
rm -f av.mkv v.h264 vcc.h264 vcc.mkv fr.sup en.sup fr_dvb.ts en_dvb.ts
ls -la "$D" "$D/hls" | head -40
