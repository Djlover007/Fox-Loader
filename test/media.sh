#!/usr/bin/env bash
# Testvideos erzeugen
set -e
M="$(dirname "$0")/media"; mkdir -p "$M/ts" "$M/sep" "$M/br"; cd "$M"
F="ffmpeg -hide_banner -loglevel error -y"
$F -f lavfi -i testsrc2=size=640x360:rate=25:duration=20 -f lavfi -i sine=frequency=330:duration=20 -c:v libx264 -preset veryfast -pix_fmt yuv420p -g 50 -b:v 1500k -c:a aac -ac 2 -b:a 96k -movflags +faststart full.mp4
$F -i full.mp4 -map 0:v -c copy v.mp4 -map 0:a -c copy a.m4a
$F -i full.mp4 -c copy -f hls -hls_time 2 -hls_list_size 0 -hls_segment_filename 'ts/s%03d.ts' ts/index.m3u8
printf '#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\nindex.m3u8\n' > ts/master.m3u8
$F -i full.mp4 -map 0:v -c copy -f hls -hls_time 2 -hls_list_size 0 -hls_segment_filename 'sep/v%03d.ts' sep/v.m3u8
$F -i full.mp4 -map 0:a -c copy -f segment -segment_time 2 -segment_list sep/a.m3u8 -segment_format adts 'sep/a%03d.aac'
$F -i full.mp4 -map 0:v -c copy -f hls -hls_time 2 -hls_list_size 0 -hls_segment_type fmp4 -hls_flags single_file br/v.m3u8
$F -i full.mp4 -map 0:a -c copy -f hls -hls_time 2 -hls_list_size 0 -hls_segment_type fmp4 -hls_flags single_file br/a.m3u8
for d in sep br; do printf '#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Deutsch",DEFAULT=YES,AUTOSELECT=YES,URI="a.m3u8"\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="aud"\nv.m3u8\n' > $d/master.m3u8; done
$F -f lavfi -i "sine=frequency=440:duration=260:sample_rate=48000" -f lavfi -i "sine=frequency=660:duration=260:sample_rate=48000" -filter_complex "[0][1]join=inputs=2:channel_layout=stereo" -c:a aac -b:a 128k lang.m4a
$F -i lang.m4a -c copy -movflags +frag_keyframe+empty_moov+default_base_moof+dash+global_sidx -frag_duration 5000000 lang-dash.m4a
$F -f lavfi -i testsrc2=size=600x600:rate=1:duration=1 -frames:v 1 cover.jpg
ls -la . ts | head -30
