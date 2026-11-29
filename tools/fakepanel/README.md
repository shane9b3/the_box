# fakepanel

A fake Xtream Codes panel + stream server for The Box developers and instrumented tests
(master plan section 7; review experiments D3, D4, D5, D10). Python 3.12, standard library only.
Dev tool: no admin authentication, do not expose it beyond a trusted LAN.

## Run

```
python3 tools/fakepanel/fakepanel.py --port 8080
python3 tools/fakepanel/fakepanel.py --port 8080 --quirks --timezone Asia/Tokyo --epg-offset +0900
python3 tools/fakepanel/fakepanel.py --config tools/fakepanel/config.example.json
```

On first start, with `ffmpeg` on PATH, it generates into `tools/fakepanel/media/` (gitignored): 10 s H.264+AAC 1280x720 25 fps
(`testsrc2`+`sine`), an MP2-audio variant, a 50 fps variant, an HDR10-signalled variant (`h264_aac_25_hdr10.ts`: 8-bit H.264
whose VUI says BT.2020 + PQ, only served through `media_override`), the `multi` clip (below), 2 s HLS segments of each, and a
`vod.mp4`. Takes ~15 s once.

`multi` (`h264_multi_25.ts`, M4 pickers and subtitles): H.264 25 fps without B-frames, **two audio PIDs** (AAC `eng` 440 Hz,
MP2 `deu` 880 Hz, ISO-639 descriptors from `-metadata:s:a:N language=`) and **CEA-608 captions** (CC1, roll-up 2 rows,
"CC1 line N" every 2 s). ffmpeg has no CEA-608 encoder, so `fakepanel.py` writes the captions itself as ATSC A/53 `cc_data`
in an H.264 SEI (`user_data_registered_itu_t_t35`, `GA94`) before the first slice of every access unit, then muxes with
`-c:v copy` (`build_multi`; check with `ffmpeg -f lavfi -i "movie=media/h264_multi_25.ts[out0+subcc]" -map 0:s -f srt -`).
The PMT carries no caption descriptor, so players expose the 608 track speculatively (API notes §1.3). Over HLS the clip gets
a **WebVTT** rendition instead, built at request time from the committed `multi_subs.srt` (7 cues inside the 10 s loop).
**DVB bitmap subtitles are not generated**: ffmpeg's `dvbsub` encoder needs bitmap input and nothing here rasterises text,
so DVB stays a manual check on a real stream (design §8 Q5). The HLS segments of `multi` lose the audio language tags.
Without ffmpeg (or with `--no-ffmpeg`) it serves the checked-in `fallback_null.ts` (null packets: valid 0x47 framing, no decodable video).

Point The Box at it: Xtream server `http://<mac-ip>:8080`, user `test`, password `test`.
M3U: `http://<mac-ip>:8080/get.php?username=test&password=test&type=m3u_plus&output=ts`,
XMLTV: `http://<mac-ip>:8080/xmltv.php?username=test&password=test`.
Tokenised redirect targets are served on a second port (default main port + 1, `--redirect-port`).

Catalog: live 1-13 (cat 1 News, 2 Sports, 3 Movies, 4 Radio; 13 "Radio Test" is AAC-audio-only (`media/aac_only_25.ts`, no video PID; M3U carries `radio="true"` and `group-title="Radio"`); 3 and 12 have MP2 audio, 4 is 50 fps, 5 uses `#EXTVLCOPT` UA, 6 uses a `|User-Agent=` pipe URL,
archive on 1,2,3,4,7,9; catch-up variants xc/default/shift/flussonic on 1-4), movies 101-106 (`.mp4`), series 201-203 (episode ids 3xxx).

## Flags

`--port --host --redirect-port --config FILE --username --password --timezone IANA --quirks --series-episodes-array --epg-plain
--epg-offset +HHMM --epg-gzip --strict-timeshift-tz --max-connections N --auth-mode ok|auth0|empty|array|401|403|513
--status Active|Expired|Banned|Disabled --fault K=JSON --stream-fault ID:K=JSON --set K=JSON --synthetic N --synthetic-days-back D --synthetic-days-ahead D --media-dir --no-ffmpeg --no-pace --verbose`

Examples: `--fault linger=10 --fault linger_status=458 --max-connections 1`, `--stream-fault 3:redirect=true`.
All are changeable at runtime through `/admin`. See `config.example.json` for every config key.

## Config keys (top level)

`username password timezone quirks series_episodes_array epg_plain auth_mode bad_creds_mode status max_connections
active_cons_override exp_days allowed_output_formats epg_offset epg_gzip strict_timeshift_tz timeshift_expect timeshift_ranges
hls_timeout hls_window token_ttl token_single_use pace faults stream_faults media_override synthetic synthetic_days_back synthetic_days_ahead epg_version epg_status
timeshift_mode timeshift_window archive_lag_sec timeshift_future timeshift_chunked timeshift_reject_forms timeshift_range_ignored player_fixtures long_desc`

`long_desc` (bool, default false; catalog mode): programmes on channels 1 and 2 carry a ~900-character description in
both `xmltv.php` and the Xtream EPG calls, for the guide panel's scrolling description (owner request 2026-11-09). Set it
with `--set long_desc=true` or `POST /admin/config {"long_desc":true}`, then refresh the guide.

`epg_status` (int, default 0): when ≥ 400, `xmltv.php` answers that status with a short text body (after the auth checks;
counted as rejection `epg_status`), in both catalog and synthetic mode. `POST /admin/config {"epg_status":500}` reproduces a
provider whose guide server fails (owner finding 2026-11-01: the guide chip's "HTTP 500 · guide from …"); `0` restores normal
answers.

`media_override`: `{"<stream id>": "std|mp2|50fps|radio|hdr|multi"}` serves another clip for that stream, live and archive
(Q-1: `{"1": "hdr"}` makes ch1 HDR10 for the HDR-poster test). `multi` on a live `.m3u8` serves the master playlist with
the WebVTT rendition (see "Player fixtures").

`--quirks`: numbers as strings (`stream_id`, `tv_archive:"1"`, `max_connections`...), `exp_date` string, `category_id` null for stream 5,
`backdrop_path` string for vod 103 / series 202, `info: []` for vod 102, `seasons: []` with populated `episodes`.
EPG titles are base64 unless `epg_plain`. `epg_gzip` returns a gzip file body from `xmltv.php` (Content-Type `application/gzip`, no Content-Encoding).

## Synthetic mode

`--synthetic N` (or config `synthetic`, N <= 60000; `--synthetic-days-back 3`, `--synthetic-days-ahead 7`) replaces the 13 catalog live channels
with N generated ones (VOD and series unchanged), for the guide's instrumented tests (docs/design/m3-guide.md section 5.6).
- Ids and Xtream `num` are 1..N; groups ("categories") of 50 with ids `1000+g` and names `News 1`, `Sports 2`, `Movies 3`... (8 themes cycling);
  channel names are `<theme> <id>`.
- 30 % of channels carry a prefix by `id % 10`: 3 `UK: `, 5 `[DE] `, 7 `FR | `. 20 % (`id % 5 == 1`) have `tv_archive = 1`
  with 3 or 7 days (channel 1: 7), catch-up through the plain Xtream timeshift URL (`catchup="xc"` in the M3U). All streams serve the "std" clip.
- EPG for 95 % of channels (all but `id % 20 == 9`; channel 1 always) from start-hour minus back days to start-hour plus ahead days, durations from
  {5, 10, 30, 60, 120, 360} min, about 10 % of titles over 60 characters, some titles contain "News". Whole-minute boundaries. Seeded per channel
  and anchored to the server start time, so every request in one run returns the identical schedule. No-EPG channels have an empty `epg_channel_id`.
- Channel 1 also has programmes starting exactly 2 min and 5 min after the server start (floored to the minute): `... -> [S+2, S+5) -> [S+5, S+35) -> ...`.
  `GET /admin/stats` returns `synthetic: {n, start_unix, reminder_starts: [S+2, S+5], epg_window: [from, to], epg_version, days_back, days_ahead, group_size}`
  (only in synthetic mode).
- `xmltv.php` is generated while streaming (64 KB chunks, no Content-Length, nothing held in memory); `epg_gzip` is gzip-streamed and `epg_offset` applies.
  Cost: roughly 4 MB and 0.25 s per 200 channels over the default 10 days (N=2000: ~43 MB, ~1.5 s; N=20000: ~430 MB, ~25 s; N=50000 for the phone editor: ~1.1 GB, ~60 s, so pair it with `--synthetic-days-back 1 --synthetic-days-ahead 1`). `get_short_epg` / `get_simple_data_table`,
  `get.php` and `get_live_streams` use the same lineup. `epg_plain` still selects base64 for the player_api listings.
- `epg_version` (int, default 0): `POST /admin/config {"epg_version":1}` appends ` v2` to every programme title (` v<N+1>`), so the next EPG import differs
  (generation-swap test). The schedule times do not change.
- Limits: all archive channels use the plain Xtream `xc` variant (Flussonic/SHIFT URLs are accepted for synthetic ids but not advertised); the window is fixed at server start, so a server left running for days drifts away from "now".

## Faults (in `faults` for all streams, `stream_faults[<id>]` per stream; per-stream overrides global)

| key | effect |
|---|---|
| `redirect` | 302 to `http://host:<redirect-port>/<same path>?token=T`; token valid `token_ttl` seconds (fault `token_ttl` or config), expired/unknown -> 403 |
| `linger` + `linger_status` | closed connection still counts toward `max_connections` for N s; a rejected open gets 403 (default), 458, 509, 503, or `"close"` = 200 headers then immediate close |
| `close_every` | server closes the socket N s into a live TS |
| `reconnect_mode` | on reconnect after a close: `continue` (keep byte position, timestamp offset and CCs: as if nothing happened), `reset` (restart the clip and the timestamp offset at 0: PTS/PCR go back to the clip start), `jump` (timestamp offset +5 s, i.e. PTS/DTS/PCR jump forward 5 s; the clip position and CCs continue) |
| `stall` | accept, send nothing for N s, then serve normally |
| `stall_after` | `[after_s, duration_s]`: serve live TS normally for `after_s` s, then hold the socket open writing nothing for `duration_s` s, then continue (timestamps stay continuous; paced output resumes at real-time speed, no catch-up burst). Fires once per connection |
| `slow` | throttle to N bytes/sec |
| `ua_whitelist` | list of substrings; 403 unless User-Agent contains one |
| `wrong_content_type` | serve with `text/html` |
| `html_splash` | 200 HTML "subscription expired" instead of media |
| `405_on_m3u8` | `.m3u8` gets 405 (also whenever `allowed_output_formats` lacks `m3u8`) |
| `range_rejects` | `true`/`416` -> 416, `400` -> 400 when a live `.ts` request carries `Range`; always logged loudly and counted |
| `timeshift_range_rejects` | `true` (458) or a status (400, 416, 458, 509, 503...): a **timeshift** request with a `Range` other than `bytes=0-` (the tail/head reopens of a finite-TS prepare, a native seek) is refused; reason `timeshift_range_rejects` |
| `strip_rai` | `true`: clear the adaptation-field random-access indicator on every live-TS packet (M6 I-TS-17: seeks must still reach a first frame) |
| `pts_offset` | 90 kHz integer in `[0, 2^33)`: the clip's lowest PTS starts here and the PCR keeps its lead (`--set 'faults={"pts_offset":8589844592}'` wraps about 1 s into the run; I-TS-16). Applies to every connection, so a `reset` reconnect restarts at the offset. 33-bit wrap handled; continuity unchanged |
| `inline_jump_after` | `[s, ms]`: `s` s of media time into one connection, step PTS/DTS and then PCR by `ms` (negative allowed), no reconnect. The first stepped PTS packet precedes the first stepped PCR packet in byte order (the PCR steps at the first PCR packet after it). Fires once per connection; the step stays in the saved state, so `reconnect_mode: continue` carries it on (I-TS-8) |
| `psi_every_s` | seconds: the clip's own PAT/PMT are dropped and replaced by a generated PAT+PMT at connection start and every N s of media time (own CRC and continuity counters; I-TS-18). Needs a clip with a PAT/PMT (the ffmpeg clips; not the null fallback, where it is a no-op) |
| `pmt_change_after` | `s`: after `s` s of media time bump the PMT version and move the first audio stream to a new PID (old PID + 0x10); the new PAT+PMT are emitted before the first packet of the new PID. Without `psi_every_s` the clip's own PMT packets keep their cadence but carry the current version / PID map |
| `pad_bps` | bytes/s of null packets (PID 0x1FFF) added on top of the content, spread per chunk (the content keeps its pacing, so the wire rate rises) |
| `timeshift_redirect` | like `redirect`, for timeshift requests only (live stays direct); the `Location` keeps the original query (`timeshift.php`, `?utc=`) |
| `token_kill` | on the redirect port, an open body is closed when its token expires (`token_ttl`): mid-play token expiry; counts `token_expired` |
| `timeshift_reject_forms` | per stream (`stream_faults`), as the config key below; wins over it |
| `playlist_token_ttl` | s (live `.m3u8` only): the measured HLS shape (docs/design/m6-hls-edge-handover.md §1.2). The main port answers each tune with a 302 to `http://host:<redirect-port>/hls/<token>/<id>.m3u8` (a new token per request); that media playlist lists absolute-path segments `/hls/<token>/<id>_<n>.ts` on the same host. After N s the token's **playlist** answers per `token_expire_mode`; its segments keep answering inside the window. A new request to the main port gets a new token. Counts `edge_tokens_issued`, `edge_token_expired` in `/admin/stats` |
| `token_expire_mode` | with `playlist_token_ttl`: `redirect_dead` (default: 302 to `10.255.255.1`, a non-routable address, so following it times out on connect, as measured), `redirect_refused` (302 to a closed local port), `redirect_moved` (302 to a **working** new token on the *main* port, and from then on the main port's tunes hand out main-port tokens: "the edge moved to another host:port", whose redirect today's code follows), `403`, `404` |
| `edge_blip_every` / `edge_blip_s` | with `playlist_token_ttl`: every `edge_blip_every` s (wall clock), for `edge_blip_s` s (default 2), the stream's tune redirect and every `/hls/` request get no response at all (connection closed before the status line): a short network blip. Counts `edge_blips` |
| `token_msn` | with `playlist_token_ttl`: `continue` (default: every token's playlist lists the same wall-clock media sequence and segment names, so a new token simply continues), `restart` (each token's sequence counts from 0 at its issue: a "restarted segmenter") |

Time for `inline_jump_after`, `psi_every_s` and `pmt_change_after` is media time (clip bytes sent / clip rate): wall time when paced (`pace: true`, the default), deterministic when not.
Shaping applies to live TS (`/live/.../N.ts` and the live-shifted archive forms); with every key off the output is byte-identical to the unshaped generator.
Set them like any fault: `--set 'faults={"strip_rai":true}'` or `POST /admin/config {"faults":{"inline_jump_after":[20,1500]}}`.

`linger`/`linger_status` and `max_connections` apply to timeshift opens too, so `{"max_connections":1,"faults":{"linger":5,"linger_status":458}}`
refuses the ranged reopen a finite-TS prepare makes right after its first open (I-M4-10 linger variant).

Non-`Active` `status` and `auth_mode` 401/403/513 make streams 403/401/513 as well. HLS counts as one session per (user, stream), freed `hls_timeout` s after the last request.

## Timeshift

`/timeshift/{u}/{p}/{minutes}/{YYYY-MM-DD:HH-MM}/{id}.ts|.m3u8` and `/streaming/timeshift.php?username&password&stream&start&duration`.
Also served as archive (start = unix UTC seconds, no zone): Flussonic `/live/{u}/{p}/{id}/{archive|index|video|mono}-{FROM}-{DUR|now}.m3u8|.ts`
(catalog ch4) and SHIFT `/live/{u}/{p}/{id}.ts?utc={FROM}&lutc={NOW}` (catalog ch3). Redirected live HLS playlists carry the token on segment URLs.
The XC start must be server-zone wall time. If `timeshift_expect` is set (list of unix instants or server-zone strings, e.g. the programme start the test fixture just
selected), the start is compared against it (tolerance 90 s) and the log says whether the client sent UTC. Without it, starts in the future or outside the 3-day window are flagged.
A WARNING is logged on mismatch; with `strict_timeshift_tz` the response is 404. The `.ts` form returns `Content-Length` + `Accept-Ranges` + 206 support (set `timeshift_ranges:false` to emulate panels that do not, for D10).

### Archive behaviour for the player (M4, docs/design/m4-player-ux.md §5.6)

URL forms the panel tells apart (`form` in the request log, keys of `timeshift_reject_forms`): `path` (`/timeshift/.../YYYY-MM-DD:HH-MM/id`,
the `xc-path` variant), `path_sec` (`...:HH-MM-SS`, `xc-path-sec`), `php` (`/streaming/timeshift.php`, `xc-php`; also what catalog ch2's
`default` source expands to), `shift` (`/live/u/p/id.ts?utc=`), `flussonic_range` (`.../{archive|index|video|mono}-FROM-DUR.{ts,m3u8}`),
`flussonic_now` (`...-FROM-now...`), `timeshift_abs` (`/live/u/p/id/[index-|video-|mono-]timeshift_abs-FROM.{ts,m3u8}`), `timeshift_rel`
(`...timeshift_rel-N.m3u8`, start = now − N, anchored at the first request). Aliases `xc-path`, `xc-php`, `xc-path-sec`, `flussonic-range`,
`flussonic-abs`, `flussonic-kodi` are accepted. A `default`/`append` template reaches the panel as whatever URL it expands to.

| key | default | effect |
|---|---|---|
| `timeshift_mode` | `"clip3"` | `clip3`: the `.ts` archive is the clip × 3 (30 s, byte-identical loops), `.m3u8` the clip's segments once (M2/M3 behaviour). `"duration"`: the `.ts` body is **sized to the requested duration** (`{minutes}` × 60 for `path`/`php`, seconds for Flussonic `DUR`), the clip looped with the live rewriter so **PCR/PTS/CC run on** across loops (a 30-min request is a 30-min file; `TsDurationReader` reads the true length); exact `Content-Length`, `Range`/206/416 as before; rendered on demand (`LoopedTs`), so ranged reopens start mid-file with the right timestamps. `.m3u8`: a VOD playlist of `ceil(D/2)` continuous-timestamp segments (`/tseg/{id}_{n}.ts`). Open-ended forms (`shift`, `flussonic_now`) stream **paced like live, without Content-Length** from the clip start |
| (always) | | `timeshift_abs`/`timeshift_rel` `.ts` stream live-like; their `.m3u8` and (duration mode) `-now.m3u8` are **EVENT** playlists (`#EXT-X-PLAYLIST-TYPE:EVENT`, no `ENDLIST`) listing `/tseg/` segments from the start up to now, growing with wall time (≤ 3 h) |
| `timeshift_window` | `true` | **404** (`timeshift_window`) for a channel without archive, a start older than its `archive_days` (+120 s slack; catalog 3 days, synthetic per channel), or later than now + 60 s. Independent of `timeshift_expect`/`strict_timeshift_tz`; evaluated against each request's wall clock, so a long-running panel does not drift. `false` restores the old warn-only behaviour |
| `archive_lag_sec` | `0` | **404** (`archive_lag`) for a start within N s of now: the archive's last minutes are not written yet (I-M4-14) |
| `timeshift_future` | `"clamp"` | (code review 2026-10-16, U-S9) `duration` mode only. `"clamp"`: the body ends at what the panel has written, `now − archive_lag_sec − start`, as a real Xtream panel (an xc request is `ceil((now − S)/60)` minutes, so its end is up to 59 s past now); the log notes `CLAMPED{n}s/{D}s`. `"serve"`: the whole requested duration at once (the 2026-10-15 behaviour) |
| `timeshift_chunked` | `false` | (U-S9) `duration` mode only: no `Content-Length` and no `Accept-Ranges`, a close-delimited body (HTTP/1.0), `Range` ignored (200 from byte 0), as many panels serve archive; the log notes `NO-LENGTH` |
| `timeshift_reject_forms` | `{}` | `{form: status}`: the panel does not serve that form. Status: any HTTP code (`404`, `400`, `403`, `500`...), `"200-html"` (200 + the HTML splash), `"200-empty"` (200, empty body). Per channel through `stream_faults["<id>"].timeshift_reject_forms` (I-M4-11/12/21) |
| `timeshift_range_ignored` | `false` | `Content-Length` of the whole body, no `Accept-Ranges`, `Range` ignored (200 from byte 0): the `bytesToSkip` path a native seek hits on real panels |

Order of checks for a timeshift request: auth/account, redirect/token, `ua_whitelist`, `html_splash`, `timeshift_reject_forms`,
unparseable start (404 `timeshift_bad_start`), `timeshift_window`, `archive_lag_sec`, `timeshift_expect`/`strict_timeshift_tz`,
`timeshift_range_rejects`, then the connection slot (`max_connections`, `linger`).

### Player fixtures (`player_fixtures: true`, synthetic mode only)

`--synthetic N --set player_fixtures=true` changes five generated channels (`/admin/stats.synthetic.player_fixtures` lists them):

| id | role | what |
|---|---|---|
| 2 | `short` | **1-minute programmes** from server start − 3 h to + 4 h (`synthetic.short_window`; the generated schedule outside, cut at the edges; title "Minute Programme"), archive 1 day, `catchup="xc"` (I-M4-9) |
| 3 | `plus2` | `catchup-correction="+2"` in the M3U, archive 1 day, `xc` (I-M4-13b) |
| 4 | `minus15` | `catchup-correction="-1.5"`, archive 1 day, `xc` |
| 7 | `multi_ts` | the `multi` clip (two audio languages + CEA-608), archive 1 day, `xc` (I-M4-7, I-M4-23) |
| 8 | `multi_hls` | the `multi` clip as **live HLS**: its M3U URL is `.m3u8`, a master playlist with `#EXT-X-MEDIA:TYPE=SUBTITLES` (`LANGUAGE="en"`, `NAME="English"`) whose WebVTT segments (`8_vtt{n}.vtt`, `X-TIMESTAMP-MAP` per loop) share the media playlist's sequence numbers; media segments `8_tseg{n}.ts` have continuous timestamps (I-M4-8) |

The correction exists only in the M3U (`get.php`): the Xtream API has no such field, so a client must import the panel as an
M3U URL playlist to see it (the M4 suite does, `m3u=1` on the debug seed link). The panel's zone stays `timezone`
(default `Europe/Berlin`, ≠ UTC). With the flag off, the synthetic lineup is exactly the M3 one.

## HLS playlist-token expiry (the half-hour "Reconnected" toast in minutes)

The owner's provider expires the post-redirect HLS playlist URL after 30 minutes (docs/design/m6-hls-edge-handover.md §1.2).
`playlist_token_ttl` reproduces it in seconds. Live channel 1 as HLS, token 90 s, expired playlists redirected to a dead
address:

```
python3 tools/fakepanel/fakepanel.py --port 8080 --set 'allowed_output_formats=["m3u8"]' \
    --stream-fault 1:playlist_token_ttl=90
```

(`allowed_output_formats` m3u8-only makes the app use HLS for the playlist; alternatively set the playlist's stream
format to HLS in the app.) Play channel 1 for about 4 minutes (two expiries). Expected in the app log (`HlsRenewal`,
info level, also in release builds), once per expiry and nothing else:

```
HlsRenewal: renewed t=<tune> pl=#<hash> trigger=redirect:302 in=<ms>ms edge=ip#<hash>:8081 msn=<a>><b> td=2>2 n=<k>
```

and **absent**: `failure Network`, `ErrorLadder: row=`, `Reconnecting`/`Reconnected` notices, a second `zap … ok`.
`/admin/stats` shows `edge_tokens_issued` = 1 + number of expiries, `edge_token_expired` = number of expiries.

Fallback check (`--stream-fault 1:token_msn='"restart"'`, or `POST /admin/config
{"stream_faults":{"1":{"playlist_token_ttl":90,"token_msn":"restart"}}}`): each expiry logs
`HlsRenewal: misaligned:msn_back …`, then (the 302 is re-sent with redirects followed, into the dead address)
`HlsRenewal: follow_failed:connect …`, then at once `hls playlist renewal misaligned:msn_back: asking the ladder`,
`ErrorLadder: row=L19p signal=PlaylistExpired -> ReResolve(delayMs=0 …)` and a quiet re-resolve (no notice when playback
is back within 3 s; the third such series within 10 minutes of one visit shows "Reconnecting" at once).
`token_expire_mode: "403"` exercises `trigger=status:403`.

Code review 2026-11-26 checks (all with `--set 'allowed_output_formats=["m3u8"]'`, or Stream format set to HLS):

```
# A redirect to a working address is still followed (no restart): renewal declines (other host:port), the followed
# redirect plays. Expect per expiry `declined:host` then `followed … other_host`; later expiries: nothing (the route
# follows redirects, today's request). Absent: `asking the ladder`, `ErrorLadder: row=`, notices.
python3 tools/fakepanel/fakepanel.py --port 8080 --set 'allowed_output_formats=["m3u8"]' \
    --stream-fault 1:playlist_token_ttl=90 --stream-fault 1:token_expire_mode='"redirect_moved"'

# A 2-second network blip does not restart playback: every 60 s the token paths drop for 2 s. Expect at most one
# `failed:… trigger=io:…` (or `renewed … trigger=io:…`) line per blip and Media3's own retries; absent: `asking the
# ladder`, `ErrorLadder: row=`, a second `zap … ok`, notices. (With a short TTL too, expiries still renew.)
python3 tools/fakepanel/fakepanel.py --port 8080 --set 'allowed_output_formats=["m3u8"]' \
    --stream-fault 1:playlist_token_ttl=3600 --stream-fault 1:edge_blip_every=60 --stream-fault 1:edge_blip_s=2
```

The stats overlay's HTTP line counts `n renewals (visit m)` across restarts, and its Restarts line `n (q quiet) · visit m`.

## Admin API

```
curl localhost:8080/admin/config                                   # current config
curl -X POST localhost:8080/admin/config -d '{"max_connections":1,"faults":{"linger":10,"linger_status":458}}'
curl -X POST localhost:8080/admin/config -d '{"stream_faults":{"3":{"redirect":true,"token_ttl":5}}}'
curl -X POST localhost:8080/admin/config -d '{"faults":{"linger":null}}'   # null inside faults deletes the key
curl -X POST localhost:8080/admin/config -d '{"status":"Expired","quirks":true}'
curl -X POST localhost:8080/admin/config -d '{"timeshift_expect":[1791900000],"strict_timeshift_tz":true}'
curl localhost:8080/admin/stats        # requests, stream_requests (monotonic), request_log[{path,ua,token_present,end_reason}] (last 200), client_eof, rejections by reason, range_requests_seen, connections{active,open,lingering,max_open_seen}, ...
curl localhost:8080/admin/faults       # documented fault keys and current faults
curl localhost:8080/admin/now          # {"unix", "panel_wall", "timezone"}: the panel's clock (live-anchored expectations)
curl -X POST localhost:8080/admin/timeshift_expect -d '{"start_unix":1791900000,"channel":3,"padding_before":60,"strict":true}'
#   sets timeshift_expect to start_unix - correction(channel)*3600 - padding_before; returns {expect_unix, correction_h, panel_wall, xc_start}.
#   For a live-anchored instant (pause, RW: no EPG component) pass "apply_correction": false, so the panel's own clock is expected.
curl -X POST localhost:8080/admin/config -d '{"timeshift_mode":"duration","archive_lag_sec":120}'
curl -X POST localhost:8080/admin/config -d '{"timeshift_reject_forms":{"path":404},"stream_faults":{"3":{"timeshift_reject_forms":{"php":"200-html"}}}}'
curl -X POST localhost:8080/admin/config -d '{"max_connections":1,"faults":{"timeshift_range_rejects":458}}'
curl -X POST localhost:8080/admin/config -d '{"stream_faults":{"1":{"playlist_token_ttl":90}}}'   # HLS playlist token expiry
curl -X POST localhost:8080/admin/kick # close every open stream
curl -X POST localhost:8080/admin/reset
```

`/admin/stats` also has `timeshift_requests` (last 50, oldest first; M4 tests assert request sequences from it):
`{form, channel, start (raw token), start_unix (as the panel read it, in its zone), duration_s (null when open-ended), range (the Range
header or null), status (set when the response starts, 302/404/... included), bytes, at (unix), ext, lb (served on the redirect port)}`,
and `timeshift_request_count` (monotonic). `/admin/reset` restores the start configuration (CLI flags and `--set` values survive it).

## M4 player suite

`python3 tools/fakepanel/fakepanel.py --port 18080 --synthetic 2000 --set player_fixtures=true --set timeshift_mode=duration`
(the suite also POSTs both keys after every reset, so a panel started without them works for every class except the M4 seed,
which must see the fixture M3U).

## M5 additions (docs/design/m5-setup-settings.md §6.4)

| Key / endpoint | What |
|---|---|
| `adult_category: true` | catalog: category 5 "Adult 18+" and channel 14 "Late Night 18+" (`is_adult: "1"`, in the M3U and XMLTV); synthetic mode: the last group is "Adult 18+" with `is_adult: "1"`. Off by default (the M2–M4 suites count 13 catalog channels) |
| `sleep_login: N` | `player_api.php` login (no `action`) waits N s before answering (the onboarding busy state) |
| `api_fault` | on `player_api.php`: `html_splash` (200 HTML page), `timeout` (no answer for 120 s), `429` (`Retry-After: 2`), `redirect` (one 302 to the same URL + `_redirected=1`) |
| `dns_records: {"panel.test": "10.0.2.2"}` + `/dns-query` | RFC 8484 DoH, GET (`?dns=` base64url) and POST (`application/dns-message`): A records from the map, an empty NOERROR for other types of a known name, NXDOMAIN otherwise; `dns_queries` in `/admin/stats` |
| `/update/update.json`, `/update/update.json.sig`, `/update/<name>.apk`, `/update/pubkey` | the updater's manifest (signed over its exact bytes with Ed25519, `ed25519.py`), its raw 64-byte signature and the APKs uploaded with `POST /admin/update_apk?name=<name>` (raw bytes). Manifest defaults: `app.thebox.debug`, versionCode 2, sequence 1, the uploaded APK's SHA-256 and size; `update_manifest: {...}` overrides fields (`signingCertSha256`, `versionCode`, `sequence`, …); `update_apk` picks the APK; `update_mode`: `valid`, `bad_signature` (one bit flipped), `wrong_hash`, `wrong_cert` (the manifest lists another certificate digest) |
| update key | `--update-key FILE` (hex seed), else `tools/fakepanel/update_test_key` when present (gitignored; the private half of the debug key whose public half is compiled into debug builds), else a fresh key per run: the suite reads `/admin/update_key` (or `/update/pubkey`) and registers it through `thebox-debug://guide?update_key=…` |
| `/admin/hold_connection?stream=ID`, `POST /admin/release_holds` | hold one connection slot of the panel user (I-M5-6), 409 when none is free |
| `/admin/occupy?user=&sid=&mode=hold\|kick_oldest\|release` | another device on the account (M6 I-TS-4, I-TS-25). `hold` (default) takes a free slot of `user` (default: the panel user) until `mode=release` / `POST /admin/release_occupy`; 409 `{"occupied":false}` when none is free. `kick_oldest` closes the oldest open connection of `user` when it is full (the victim's handler stops, its log row ends `kicked_by_occupy`) and takes its slot; that occupier is evictable: the next client open that finds the panel full takes the slot back (`kicked_by_client_open`) instead of getting `linger_status`, and a second `occupy` call kicks the client again (ping-pong). A `hold` occupier is never evicted (the client's reconnect is refused) |
| `connection_log` in `/admin/stats` | last 500 rows `{id, kind: stream\|occupier, user, stream, path, open_unix, close_unix (null while open), bytes (live while open), close_reason, rejected}`; `close_reason`: `client_eof`, `forced_close`, `kicked` (`/admin/kick`), `kicked_by_occupy`, `kicked_by_client_open`, `released`, `server_close`, `server_stop`, `rejected_max_connections`, `rejected_no_free_slot`. HLS playlist/segment requests are not rows. Cleared by `/admin/reset` |
| `media_override: {"<id>": "ac3"}` | an H.264 + AC-3 clip for the "Always passthrough" test (I-M5-27) |

`make_update_apk.py IN.apk OUT.apk --version-code N [--new-key]` rewrites `versionCode` in a debug APK and re-signs it
(debug key, or a throwaway key for the "another signer" case); `run-instrumented.sh --update-fixtures` builds both fixtures,
pushes them to `/data/local/tmp`, installs the app and grants it "Install unknown apps" before the run (I-M5-19).

## Sports: the fake NHL score API (docs/design/m6-score-bug.md §8)

`--sports` (config `sports: true`; `--sports-timeline S` = `sports_timeline_s`, default 360; `--sports-pp` = `sports_pp`, see
below) serves the NHL's own paths
from `sports.py`, so the app only swaps the origin:

- `GET /v1/score/now` → 307 to `/v1/score/{today}` (the panel's Eastern date); `GET /v1/score/{yyyy-MM-dd}`: the day
  list (yesterday: two finals, one in OT; today: five games; tomorrow: two scheduled; any other day: no games);
  `GET /v1/gamecenter/{id}/landing` (404 JSON for an unknown id); `GET /logos/nhl/svg/{ABBR}_{dark|light}.svg`: a neutral
  placeholder badge of ours (paths only, 960 × 640 viewBox; no NHL art in the repo).
- CDN behaviour: every answer is the state at the start of the current 20 s bucket, `Date` = now, `Age` = seconds since
  the bucket start, `Cache-Control: max-age=19`, a bucket ETag (the app must ignore it).
- The featured game (CGY @ EDM, id `{season}020901`) runs FUT → PRE → LIVE 1st (10 s stoppage) → INT → LIVE 2nd (CGY
  goal) → INT → CRIT 3rd (EDM goal) → OT → SO → OFF → FINAL (EDM wins the shootout) in about 6 min from the server start;
  clocks run at 1 s/s. `POST /admin/sports {"restart": true}` (or `{"anchor_unix": T}`) re-anchors it; `GET /admin/sports`
  lists the slate with each game's current state. `/admin/stats` carries `sports: {requests, by_path, log}` (zero-traffic
  checks on a device).
- `sports_script`: `{"<game id>": {gameState, period, periodType, secondsRemaining, running, inIntermission, away, home,
  scheduleState, lastPeriodType, gone}}` overrides a game (`"scheduleState": "PPD"` postpones it; `"gone": true` makes the
  landing 404 and drops it from the day list). Power-play keys (docs/design/m6-power-play.md §8): `situationCode` (a
  string of exactly 4 digits: away goalie, away skaters, home skaters, home goalie; `"1571"` or `"0331"` are allowed, that
  is how a bad code is scripted; `null` clears the timeline's situation; it works with `sports_pp` on or off),
  `situationSeconds` (int 0..599; default the timeline's, else 60 when a code is scripted) and `goalStrength`
  (`"ev"`/`"pp"`/`"sh"`: overrides the latest `summary.scoring` entry, `sports_pp` only). `GET /admin/sports` shows the
  derived `situationCode`/`situationSeconds` in each game's state.
- `sports_faults`: `status` (every `/v1` answer), `score_status`, `landing_status`, `html_404` (404s carry HTML),
  `retry_after`, `pad_bytes` (a filler field; over 524288 trips the app's body cap), `age` (fixed), `no_date`, `stall_s`,
  `stall_ms` (a fractional stall, to fake a slow box for the update-interval meter), `max_age` (replaces 19 in
  `max-age`/`s-maxage`).

**Power-play timeline** (`--sports-pp`, config `sports_pp: true`, also through `POST /admin/config`; default off, and
off every body is byte-for-byte as before). The featured game then plays `PP_SEGMENTS`, the landing and the day list carry
`situation` (the feed's shape: `homeTeam`/`awayTeam` with `abbrev` and `strength` = skaters, `situationDescriptions:
["PP"]` on the side with more skaters, `situationCode`, `timeRemaining`, `secondsRemaining`; no key when none), and the
landing carries `summary.scoring` (one entry per started period, goals so far with the score after each, `timeInPeriod`
= the goal's segment second as `MM:SS`, `situationCode` = the code just before the goal, `1551` at even strength; the
shootout winner is not an entry). Times are segment seconds at 360 (they scale with `sports_timeline_s`); the 3rd period
runs **110 s** instead of 60, and a 20 s `OVER` step precedes OFF (the timeline is 70 s longer: about 415 s at 360).

| Segment | Events |
|---|---|
| 1st LIVE (60) | CGY goal at 15 (`ev`); EDM `1451` 35–60, secs 30 → 5 |
| 1st INT (30) | EDM `1451`, secs frozen at 5 |
| 2nd LIVE (60) | EDM `1451` 0–5 (5 → 0); CGY `1541` 8–30 (100 → 78); CGY goal at 30 (`pp`), the situation gone from that instant |
| 2nd INT (20) | none |
| 3rd CRIT (110) | EDM `1451` 0–20 (120 → 100); EDM `1351` 20–40 (40 → 20); EDM goal at 40 (`pp`); EDM `1451` 40–85 (80 → 35); EDM goal at 100 (`ev`) |
| OT (30) | CGY `1431` 5–25 (60 → 40) |
| SO, OFF, FINAL | as before (EDM wins the shootout; 2–2 into it, final 2–3) |

Seconds count down 1 s/s with the clock (`ceil`) and freeze in an intermission.

**Stacked scenario** (`--sports-stacked`, config `sports_stacked: true`; default off; needs `sports`; docs/design/m6-score-bug-stacked-theme.md
§10.4). The featured game plays the power-play timeline (it implies `--sports-pp`) with `STACKED_SEGMENTS`' windows added, in
segment seconds at 360:

| Where | What |
|---|---|
| 1st and 3rd periods, last 8 s | end of period: `secondsRemaining` 0, `running` false, `inIntermission` false |
| 1st INT | EDM `1451`, frozen (a PP carried into intermission; from the PP timeline) |
| 2nd LIVE, 40-50 | `awaySog` and `homeSog` null: both teams' `sog` omitted |
| 2nd INT (90 instead of 20) | CGY `1541` frozen at 20 s; stale in 10-80: every `/v1` answer is 503 (the bug goes "NO UPDATE") |

Shots on goal: `sog` = 3 + 2 x (score without the shootout winner's +1) + 4 x min(period, 4), so it does not rise from the
3rd period into the shootout or the final (the NHL counts no shootout attempts). `sports_script` takes `awaySog` / `homeSog`
(an integer 0..199, or `null` to omit that team's `sog`).

Point a **debug** build at it (the override is read only in debug builds, at app start):

```
adb shell run-as app.thebox.debug sh -c 'mkdir -p files/debug && echo http://10.0.2.2:8080 > files/debug/sports_base'
adb shell am force-stop app.thebox.debug   # then start the app; delete the file to go back to api-web.nhle.com
```

## Sports Hub: board facts, game detail, video and the channel link (docs/design/m6-sports-hub.md §10.3)

All default off, so every body above stays as it was:

- `--set sports_hub=true` (needs `--sports`; `sports.py`): the day list gains `gameWeek`, `tvBroadcasts`, goals with
  `highlightClip` ids and finals' recap / condensed-game paths, plus a pre-game, a postponed game, VGK @ EDM live and
  LAK @ ANA ahead; the landing gains records, `summary.scoring`, `threeStars` and `matchup`. `GET
  /v1/gamecenter/{id}/right-rail` and `/boxscore` answer with `--sports` whatever the switch (faults `right_rail_status`,
  `boxscore_status`). NFL (`--sports-nfl`) and CHL (`--sports-chl`) boards carry records, quarters, leaders, broadcasts and
  shots for the new panel.
- `--sports-video` (needs `--sports`; `sports_video.py`): the fake NHL video service under `/bc/`: the player script (an
  empty `policyKey:""` default, then `FAKE-KEY-FOR-TESTS-ONLY-0001`), the lookup (wants that key in `Accept`) and the
  media: a 2 s-segment VOD HLS whose master lists an English `SUBTITLES` rendition with `DEFAULT=NO` (the real master's
  shape), its MP4 with `Range`, and a WebVTT file. Modes through `POST /admin/sports_video {"mode": ...}`: `ok`,
  `refuse`, `rotate`, `geo`, `missing`, `slow`, `expire` (see the module's docstring). A video id ending in 404 is a 404.
- `--sports-hub-catalog` (`catalog.py`): the channel-link catalog channels ("CA| SPORTSNET ONTARIO HD", "SN - Ontario",
  "US: TNT", "US: ABC 7 NEW YORK", a hidden and a locked channel, …) and their XMLTV for VGK @ EDM and LAK @ ANA.
- `--event-catalog` (config `event_catalog: true`; `events.py`; docs/design/m6-event-channels.md §11.3): event and team
  channels, ids 80–129 in categories 30–42, with **names generated at request time** around the featured game VGK @ EDM
  (sports.py's hub game 0908, 30 min before the server start), so they always read "today". Use it with
  `--sports --sports-hub-catalog` for the hub's channel link:
  - team channels without guide data: `Sports | NHL Teams` (Vegas Golden Knights, Edmonton Oilers, Montreal Canadiens,
    Utah Mammoth with tvg id `UtahHockeyClub.nhl`), `Sports | NHL Teams (2)` (a second Edmonton Oilers: "Also in"),
    `Sports | NFL Teams` (NYJ, NE, KC, BUF). Config `event_team_channels: false` leaves them out;
  - seven guide-listed channels for the featured game in `CA | Sports` (Sportsnet Oilers / Pacific / East / One, truTV,
    TSN 2, ESPN); with the hub catalog also "US: TNT" (given tvg id `ev.tnt.test`), Sportsnet West and Ontario;
  - `Sports | Sportsnet+` (shape A, ET): `Sportsnet+ 09: Vegas @ Edmonton` at the game's minute, an NBA decoy, a morning
    show, `NO EVENT`, `Sportsnet+ 12:`, `Sportsnet+ 29 :`, a game that ended 2 h ago, one from yesterday and the owner's
    `… OM ET`; `Sports | NHL` and `Sports | NHL (2)`: two `NHL 01` slots with different events (shapes B and A);
  - BossSports-style `Sports | ESPN+` slots (shape D, tvg ids `fake.boss.espnplus.0N`) whose XMLTV is 4 h blocks: "No
    Event Today", one "Next Event: <title> at <h:mm>PM EST on <Mon D>" before the event, one "Signing Off" after it,
    and on slots 02 / 03 a real 4 h listing at the name's minute (02 spelled differently: "FAU vs. SIUE" against
    "Florida Atlantic vs. SIU Edwardsville");
  - shape E (`Sports | NCAA Basketball (2)`), shape C tagged and the 2098 placeholder (`Sports | TSN+ (2)`), untagged
    shape C and `| Offline` (`Sports | NBA League Pass`), London (`UK | Sky Sports+`), `Sports | NBA`, and
    `Sportsnet Oilers` (never a team channel).

  Admin: `POST /admin/events {"shift_min": n}` moves every event by n minutes (cumulative); `{"names": "next"}` swaps
  the slots to the next set (after a playlist refresh `Sportsnet+ 09`'s event is on `Sportsnet+ 10`); `{"names":
  "reset"}` restores both. `GET /admin/events` lists the state and the current names.

The debug override `files/debug/sports_base` (above) also sends both video hosts to `{origin}/bc/...`. A panel on another
port is reached from the emulator as `http://10.0.2.2:<port>`.

## Sports: the fake ESPN NFL scoreboard (docs/design/m6-nfl.md §9)

`--sports --sports-nfl` (config `sports_nfl: true`; needs `sports`) adds ESPN's own paths from `sports_nfl.py`, so the same
debug origin (`files/debug/sports_base`) serves both leagues:

- `GET /apis/site/v2/sports/football/nfl/scoreboard`: this week (week 9 of 2026: a Thursday final NYJ @ NE, the featured game, a
  Sunday SF @ SEA and a Monday LV @ DEN), with `leagues[0].calendar`. `?seasontype=2&week=N`: a week (8 and 10 carry one game each, any
  other week none). `?dates=YYYYMMDD`: one Eastern day (the featured game's day has it and SF @ SEA; every other day is empty;
  a bad value is HTTP 400 `{code, message}`). `GET /combiner/i?img=/i/teamlogos/nfl/500-dark/scoreboard/{abbr}.png&h=&w=`: a
  generated placeholder PNG. Anything else: 404 HTML. `Date` and `Cache-Control: max-age=5`; no `Age`, no `ETag`.
- `GET /apis/site/v2/sports/football/nfl/scoreboard/{eventId}` (docs/design/m6-sports-update-interval.md §6): ESPN's per-event
  endpoint, the app's NFL follow poll. One event object (the board's `events[]` entry, no `leagues`) at the request instant,
  `Cache-Control: max-age=1`. Unknown digits (or a `gone` event): 404 JSON `{"code":404,"message":"No event found for
  eventId: …"}`, `max-age=3600`. Non-digits: 400 JSON, gzip-encoded as ESPN's is, `max-age=3019`.
- The featured game (KC @ BUF, id `401899001`) plays the §9.2 timeline, about 985 s (`sports_nfl_timeline_s`, 30..86400):
  coin toss, kick-off (no `possession`), drive, red zone, a TD with the 10 s score-before-play window, try, extra point, FG,
  a +7 pair in one body, halftime, a safety (BUF receives the free kick), a defensive TD with a two-point try drawn as a real
  down, a second FG, a KC safety, 16-16, overtime and a walk-off TD on a `post` body (period 5). Every window is 25 s or more
  except the 10 s and 15 s windows below. Clocks run 1 s/s in running windows and are frozen in breaks, tries and kick-offs.
  `situation.yardLine` is home-relative (BUF's goal line).
- The change of ends (S1, docs/design/m6-nfl-stacked-yds.md 1.12): "end 1st" and "end 3rd" are 10 s `STATUS_END_PERIOD` windows,
  each followed by a 15 s "q2 change of ends" / "q4 change of ends" window: `STATUS_IN_PROGRESS`, the next period, the clock
  frozen at 15:00, `lastPlay` type 2 "End Period" with the text "END QUARTER n", the situation kept (as ESPN's live bodies).
  The next window's first play ends it. The timeline is still 985 s (10 + 15 = the old 25 s break).
- `GET /v2/sports/football/leagues/nfl/events/{eid}/competitions/{eid}/competitors/{tid}/statistics` (ESPN's core API, the NFL
  yards column; the app reaches it through the same `sports_base` origin): the team's statistics for this game (per event, not season-to-date) in ESPN's shape,
  `splits.categories[].stats[]`, with `totalYards` (float `value`, string `displayValue`) repeated in `passing`, `rushing` and
  `receiving` among filler stats (about 40 KB). `Cache-Control: max-age=10`. Team ids are the scoreboard's (KC `12`, BUF `2`).
  404 JSON `{"error":{"code":404,"message":"no instance found"}}` before kick-off (`pre`), for an unknown event or team, for a
  `gone` event and for a null scripted total. The global `status`, `stall_s` / `stall_ms`, `pad_bytes` and `max_age` faults apply;
  every request is in `sports.log`.
- The totals are the script keys `awayYards` / `homeYards` (integers -99..999, or `null` for a 404), carried from window to
  window. Defaults (KC / BUF): 0 / 0 to "q1 3rd and 2, OPP 38" 41 / 0, "q1 BUF 2nd and 7" 75 / -2, "q2 field goal, dead ball"
  75 / 48, "q2 BUF ball" 142 / 51, "q3 KC ball" 251 / 187, "end 3rd" 268 / 187, "end 4th" 355 / 312, "ot KC 1st and goal at 8"
  381 / 312, the post windows 389 / 312: one, two and three digits and a negative.
- `POST /admin/sports-nfl {"restart": true}` (or `{"anchor_unix": T}`) re-anchors the NFL timeline; `POST /admin/sports
  {"restart": true}` restarts both (N8); `GET /admin/sports-nfl` shows the slate and `"windows"`: every window as `{label,
  start_s, len_s, start_unix, current}` (seconds from the anchor at the current `sports_nfl_timeline_s` scale).
- `POST /admin/sports-nfl {"jump": "<window label>"}` moves the script clock to that window's start (it began 1 s ago, at the
  current scale), forward or back; an unknown label is a 400 that lists the labels. Useful labels: "q2 BUF kick-off" (type 74
  official timeout), "q2 KC red zone, two-minute warning" (75), "q2 BUF ball" (team timeout), "halftime", "end 1st", "q2 change
  of ends", "end 3rd", "end 4th", "ot KC 1st and goal at 8", "ot walk-off touchdown (post)", "final". **Jump forward only**: the
  app treats a backward jump as an older body and ignores it (its newer-play-id guard), so to repeat a step restart the timeline
  (`{"restart": true}`) and the app, then follow again.
- `sports_nfl_script`: `{"<event id>": {state, name, period, clock, away, home, possession, down, distance, yardLine,
  possessionText, shortDownDistanceText, isRedZone, lastPlayType, lastPlayScoreValue, lastPlayTeam, awayTimeouts,
  homeTimeouts, lastPlayText, lastPlayId, situation: null, gone}}`
  overrides a game. A +8 pair is one body: `POST /admin/config {"sports_nfl_script": {"401899001": {"away": 16}}}` while the
  timeline shows 8 (script values replace the timeline's). `lastPlayType` is an ESPN play type id ("67" passing TD, "59" FG,
  "36" interception-return TD, "20" safety, "53" kick-off, "70" coin toss).
- NFL Stacked keys (docs/design/m6-nfl-stacked.md §9.4), all in `sports_nfl_script`: `awayTimeouts` / `homeTimeouts` (0..3, or
  `null` to leave the count out of the body; the timeline's own value when unset, 3/3 at the start of each half), `lastPlayText`
  (the play's text; the type's name when unset) and `lastPlayId` (digits; unset = event id + window number, numeric and strictly
  increasing, so use this key to re-send or send an older id). Type ids added: "8" Penalty, "21" Timeout, "3" Pass
  Incompletion, "52" Punt, "75" Two-minute warning. A team timeout is type 21 with the caller's count dropping in the same
  body; a penalty is type 8 or a normal play whose text holds upper-case "PENALTY on"; a declined foul is mixed-case
  "Penalty on …, declined." and is never type 8. No new CLI flag: the scripted timeline already reaches overtime (counts
  2/2), so there is no `--nfl-overtime`.
- What the default timeline does for the Stacked bug (Q-times are seconds into the quarter; every window is 25 s or more
  except the one 10 s window):

  | Time in script (window) | Scripted feed | What the bug should show |
  |---|---|---|
  | Q1 50-75 (KC 1st & 10) | type 24, text "... PENALTY on BUF-...", play stands | flag bar for 8 s, then the normal bar |
  | Q1 75-100 (KC 3rd & 2) | type 8 "Penalty", no-play text | flag bar for 8 s |
  | Q1 125-135 (the 10 s window) | score 6-0, `lastPlay` still the old play, text holds the mixed-case declined "Penalty on BUF-..., declined." (as ESPN writes it) | TOUCHDOWN takeover only; no flag (declined) |
  | Q1 160-185 (KC kick-off) | score 7-0, type 74 Official Timeout, down -1, `isRedZone` true, text holds an ACCEPTED upper-case "PENALTY on KC-..., Unnecessary Roughness, ... enforced on the kickoff." | KC KICKOFF, never RED ZONE; no timeout bar; no flag (a flagged score never shows a flag: score wins) |
  | Q1 185-210 (BUF ball) | type 53 kick-off return, no `possession` | no possession mark; no flicker or error |
  | Q1 210-235 (BUF 2nd & 7) | type 3, "Penalty on KC-..., declined." | no flag bar |
  | Q2 75-100 (KC red zone, two-minute warning) | type 75 "Two-minute warning", clock starts at 2:00, counts unchanged (3/3) | no bar (75 never marks) |
  | Q2 125-175 (BUF ball) | type 21, `homeTimeouts` 3 -> 2 in the same body, held all window | TIMEOUT BUF, 2 LEFT while that type-21 play is the last play (a timeout bar, not 8 s); home pips 2 of 3 |
  | halftime / end of quarter | situation kept, counts kept | break bar; pips held |
  | Q3 0-25 | counts back to 3/3 (the half reset) | pips refill; no timeout bar |
  | Q4 0-25 (KC 3rd & 9) | type 21, `awayTimeouts` 3 -> 2 | TIMEOUT KC, 2 LEFT |
  | Q4 25-50 | `awayTimeouts` 3 (a flap), type 26 | no bar |
  | Q4 50-75 (BUF 2nd & 6) | `awayTimeouts` 3 -> 2 again, a live non-scoring rush (type 5, no 21) | no bar (not below the low-water mark of 2) |
  | Q4 75-100 (FG dead ball) | score +3, type 59, counts unchanged (away 2) | no timeout bar |
  | Q4 100-125 (BUF 3rd & 9) | `homeTimeouts` 3 -> 2, type 5 (no 21) | fallback: TIMEOUT BUF, 2 LEFT for 8 s (a lost challenge) |
  | OT 0-25 | counts 2/2 | 2 pips per side |
  | OT 25-50 (KC 1st & goal) | type 21, `homeTimeouts` 2 -> 1 | TIMEOUT BUF, 1 LEFT, 2 pip slots drawn |

  Flag bar: 8 s. No bar for official timeouts or the two-minute warning. A script `lastPlayId` lower than one already shown
  must never start a bar.
- `sports_nfl_faults`: the NHL keys (`status`, `score_status`, `html_404`, `retry_after`, `pad_bytes`, `age`, `no_date`, `stall_s`,
  `stall_ms`, `max_age`), plus `stats_status` (HTTP status for the statistics route only, e.g. 404, 429, 503) and
  `stats_stall_ms` (delay in ms before the statistics route answers; the board and event routes are untouched), plus two for the
  per-event route only: `event_status` (400 or a JSON 404 → the app falls back to
  the dated board after two; 403 or 429 → the app slows to 10 s or more; with `html_404` a 404 is HTML, which never
  switches) and `event_older_s` (the event as it was N s ago: an older body the app must not show).
- NFL API requests are noted in `/admin/stats` → `sports.log` (`path`, `status`, `unix`) with the NHL ones, so poll gaps can be
  read: e.g. `curl -s localhost:8080/admin/stats | python3 -c 'import json,sys; [print(r["unix"], r["path"]) for r in json.load(sys.stdin)["sports"]["log"]]'`.
  The panel does not gzip, so the app's MB/h figure reads higher here than against ESPN.
- Compact yards test (NFL Stacked YDS column): run `fakepanel.py --port 8080 --sports --sports-nfl`, write
  `files/debug/sports_base` = `http://10.0.2.2:8080`, `POST /admin/config {"sports_nfl_timeline_s": 2955}` (x3), follow KC @ BUF
  in Stacked, then walk forward: `{"jump": "q1 BUF 2nd and 7"}` (YDS 75 / -2, then "END OF 1ST" through the change of ends),
  `{"jump": "q2 BUF ball"}` (142 / 51), `{"jump": "halftime"}`, `{"jump": "end 3rd"}` (268 / 187), `{"jump": "end 4th"}`. Faults:
  `{"sports_nfl_faults": {"stats_status": 404}}` (column stays closed), `{"stats_stall_ms": 4000}` (closed, the break bar on
  time), `{"stats_status": 429}` (closed, no further stats requests). Watch the stats requests in `/admin/stats` `sports.log`.
- `sample_espn.py --event {id} --out {dir}` records the real ESPN board for one event (§1.6): a JSONL log plus the raw body of
  every state change.

## Sports: the NFL hub's ESPN summary and clips (docs/design/m6-nfl-hub.md §8.4)

With `--sports --sports-nfl` (no extra flag) the panel also serves what the NFL hub reads, under the same debug origin
(`files/debug/sports_base`; `EspnEndpoints.fromOverride` maps the clip records to `{origin}/espn-core/…`):

- `GET /apis/site/v2/sports/football/nfl/summary?event={id}` (`sports_nfl.handle_summary`) for every board game, in the
  shapes `EspnSummaryDto` reads: `header` (home first), `boxscore.teams` / `players` (away first; season averages
  pre-game, totals that grow with the timeline's yards live), `scoringPlays` (live and final; the featured game replays
  its timeline: TD with the kick folded in, FG, safety, the interception-return TD with its two-point try), `leaders`,
  `injuries` (home first, IR included), `lastFiveGames` (pre-game only), `gameInfo.venue`, `article` (Preview / Recap),
  `videos`, plus a padded `drives` of `sports_nfl_summary_pad_kb` KB (default 400; live and final only, as ESPN's) and
  one-item `news` / `winprobability` / `pickcenter` stubs for the app to skip. The key order differs by event (`header`
  first for odd ids, last for even). gzip-encoded when the client asks (OkHttp does). Pre-game: SF @ SEA, LV @ DEN;
  live: the featured KC @ BUF (no clips ever: the no-clip game, also after its end); final with clips: NYJ @ NE; final
  with an expired highlight: week 8's DEN @ SEA (`401898001`).
- `sports_nfl_clips` (config / `POST /admin/config`): NYJ @ NE's clips. `espn` a Final Game Highlight + 3 OnePlay clips;
  `single` the highlight; `none`; `expired` (expired 1 h ago: never offered); `expiring` (2 min from now: inside the
  5 min margin, never offered); `gone` (listed, but the media answer 403 and the record 404: play from the catalog →
  master 403 = CLIP_EXPIRED → one fresh record lookup → 404 → the "removed" toast); `slow_records` (records answer after 8 s);
  `board_only` (NFL hub §20: the board's `highlights[]` lists the highlight, the summary's `videos[]` only the 3 OnePlay
  clips, the record answers; as ESPN did for GB @ LAR: slot 1, the picture, the chip and the Scoring sheet's Game
  highlights row must all offer it, and it plays from the catalog with no record request). The board's `highlights[]`
  carries each final's highlight (the card chip and slot 1 before the summary loads).
- `GET /espn-core/v1/video/clips/{id}` (`sports_video.handle_espn`): ESPN's one-item `{resultsCount, …, videos: [ … ]}`
  wrapper. `GET /espn-media/{id}/master.m3u8`: 4 variants (360p / 480p / 720p declared 29.97 fps from the 25 fps `std`
  clip, 720p declared 59.94 fps from the `50fps` clip), an English WebVTT `SUBTITLES` rendition `DEFAULT=YES`; then the
  variant playlists, TS segments, `subs.m3u8`, `text.vtt` and a `thumb.png`. Unsigned, as ESPN's (http here only because
  the debug origin is http; the app accepts http media only from the override).
- Summary faults in `sports_nfl_faults`: `summary_status` (`503`, `429` with `retry_after`, `403` an HTML block, `202`
  ESPN's WAF challenge with `x-amzn-waf-action: challenge`: the app treats 403 and the 202 as rate-limited),
  `summary_pad_kb` (e.g. `2100`: over the app's 2 MiB decoded cap → "ESPN changed how it sends game stats"),
  `summary_stall_ms`; `no_date` and `max_age` apply too.
- `GET /admin/sports_video` counts `espn_record` and `espn_media` requests beside the NHL ones.
- The app's contract with these summaries is pinned (docs/design/m6-nfl-hub.md §18): `test_nfl_summary_golden.py`
  checks that the panel still produces the shape of the three samples in
  `core/src/testFixtures/resources/sports/nfl/hub/fakepanel-summary-{pre,live,final}.json`, which the app's
  `NflHubPipelineDataTest` decodes through the real DTO and mapper. After a deliberate change, regenerate them with
  `FAKEPANEL_WRITE_GOLDEN=1 python3 -m unittest test_nfl_summary_golden` (from `tools/fakepanel`) and rerun the Kotlin test.

## Sports: the fake HockeyTech CHL feeds (docs/design/m6-chl-leagues.md §7.3)

`--sports --sports-chl` (config `sports_chl: true`; needs `sports`) adds `sports_chl.py`'s routes under the same debug origin
(`files/debug/sports_base`): a debug build with that file sends the app's CHL requests to `{origin}/hockeytech/feed/index.php`,
`{origin}/firebase/svf/` and `{origin}/leaguestat/`, **with the fake keys `fakepanel-ohl`, `fakepanel-whl`,
`fakepanel-lhjmq`**. The real HockeyTech keys never reach the panel (they are in one app source file only).

- `GET /hockeytech/feed/index.php?feed=modulekit&view=gamesbydate|teamsbyseason|seasons&key=…&client_code=ohl|whl|lhjmq&…`:
  a wrong key is a 200 `text/html` "Invalid key.", another client's fake key "Client access denied." (as HockeyTech). The body
  echoes the key in `SiteKit.Parameters`; `max-age=240`.
- `GET /firebase/svf/{client}/runningclock/games/{id}.json` and `/{node}/1/games/{id}.json` for `publishedclock`,
  `goalssummary`, `shotssummary`, `penalties`, `goals`, `shootouts`: the node at the request instant. With
  `X-Firebase-ETag: true` a content ETag; a matching `If-None-Match` is a 304 with no body. Unknown games are `null`.
  The date queries (`games.json?orderBy="DatePlayed"&equalTo="YYYY-MM-DD"`, the Today overlay) answer `{id: node}`; with
  `X-Firebase-ETag` they are Firebase's 400 "Mixing querying parameters and ETag requests". `/firebase/svf.json` is 401.
- `GET /leaguestat/{client}/logos/{file}`: an RGBA PNG (transparent corners); WHL `222.png` is RGB (WEN falls back); OHL
  `18.png` is 404 (BRAM, the capsule); a `.jpg` is a JPEG marker body (the app swaps every JPEG for `{id}.png`).
- Slate per league, on the league's "today" (05:00 rollover): the **featured** game (OHL LDN @ KIT `900001`, WHL CGY @ EDM
  `9100001`, QMJHL NFL @ CHA `92001`) plays 19 segments in 520 s (`--chl-timeline S` = `sports_chl_timeline_s`): pre-game
  "-", puck drop, a minor, a 5-on-3, a PP goal (the goal row one segment before the released minor's `TimeOn`), a double
  minor, the S1 fighting major against an unflagged minor, a 0:00 break then "20:00 2nd", a tie, a 3-on-3 OT power play, the
  tied 0:00 OT, shootout attempts with `Shootout` false (WHL and QMJHL only), Final SO with the winner's +1. The **S3** game
  (`900002` …) is 4-1 at 0:30, holds 0:00 at status 2 for 60 s, then goes final. An **evening** game (status 1, three hours
  ahead) and an **evicted final** are on the board but not in Firebase (board mode). `GET /admin/sports-chl` shows the slate
  and each game's segment; `POST /admin/sports-chl {"restart": true}` (or `/admin/sports`) re-anchors it.
- Switches (also `POST /admin/config`): `--chl-refuse` (`sports_chl_refuse`: every keyed request "Invalid key."),
  `--chl-firebase-refuse` (`sports_chl_firebase_refuse`: every Firebase request 401), `--chl-null-live`
  (`sports_chl_null_live`, S5: the featured game's nodes are `null` while live), `--chl-drop-penalties N`
  (`sports_chl_drop_penalties`, B3: every Nth `penalties` request 503), `--chl-time-tbd` (`sports_chl_time_tbd`: the
  evening game, scheduled in every league, is "Time TBD": `time_tbd` `"1"`, `schedule_time` `"00:00:00"`; the app shows
  "Time TBD" and keeps the follow until 8 h after the league day's end).
- Start times: every game's `date_played` + `schedule_time` in its `timezone` is its real start instant, on the league day
  (05:00 rollover in the league's reference zone; Firebase `DatePlayed` is the same day). A start outside that day is
  clamped to it. **Run after the game zone's midnight but before 05:00, the featured game is listed at 23:59 (game zone)
  of the league day, up to ~6–7 h before its puck drop, and the evening "scheduled" game is listed at 23:59, in the
  past.** In that window the featured timeline is capped so the game reaches Final at least 30 min before listed start
  + 8 h (the app's hard expiry), and the panel logs one line when the cap shortens `--chl-timeline`. **For normal
  behaviour, run the panel between 05:00 and 21:00 league time.** (Before this fix the panel listed the next calendar
  day's wall clock under the league day's date, ~24 h in the past, so a follow expired at once.)
- CHL live screen (docs/design/m6-chl-hub.md §15.10; the app reads it since `CHL_HUB_LIVE_ENABLED` is on): a game at
  status 2 answers `feed=gc&tab=gamesummary` with a live body shaped like the three live captures: `goals` null until the
  first goal, `periods` / `goalsByPeriod` / `shotsByPeriod` up to the current period only, shots and faceoff attempts
  growing with the clock, `meta.period`, `meta.game_clock` ("00:MM:SS"; "00:00:00" in a break) and `meta.started`, the
  segment's `penalties`, `mvps` `[null,null,null]`, lineup goalies whose seconds, shots against and saves grow, the feed's
  provisional `game_winning` "1" on the goal that decides the lead, and a `totalShotsOn` that differs from `totalShots`.
  Two config keys (no CLI flag, like the hub's `sports_chl_hub` / `sports_chl_detail` / `sports_chl_playoff`; set them with
  `POST /admin/config`):
  - `sports_chl_live`: "" (default) or one fault on every **live** `gamesummary` (finals and pre-game bodies are as
    before): `bad_body` (a truncated JSON body: BAD_BODY, the failure text with its next step), `refused` (200 "Invalid key.": the
    limited text, no Retry), `fail_once` (the first live read of each game after a restart is a 503: Retry, then the
    rows), `stuck` (the featured game stays at status 2 for ever, listed 5 h before the anchor: the app's start + 4 h cap,
    one read per 5 min). Example: `curl -X POST localhost:8080/admin/config -d '{"sports_chl_live": "stuck"}'`.
  - `sports_chl_live_shootout` (default false): during the featured game's shootout segment the body carries
    `meta.shootout` "1" (no live shootout has been captured, O3): the panel says "Shootout in progress." and the detail
    has no score, so the board's shows.
  What to watch in the log: one `gamesummary` a minute for the shown live game (two minutes in the "break" segment), none
  with the hub closed, the app in the background or a channel tuned, and none for an open Goals or Box score sheet.
- `tools/chl/record_live.py` records a game's seven nodes every 5 s (the S8 recorder; `--firebase` / `--feed` point it at the
  panel for a dry run, with `HOCKEYTECH_KEY=fakepanel-ohl` for the board). The S8 gate on a recording is the Kotlin
  `ChlLiveGateTest` (`tools/chl/README.md`); `pp_replay.py live <folder>` is a quick Python check only.
- A matching `If-None-Match` is a 304 with or without `X-Firebase-ETag`, as the real database; the `ETag` header is sent
  only with `X-Firebase-ETag: true`.
- What the switches show in the app (CHL integration): `--chl-refuse` turns the CHL day list into "OHL scores stopped
  letting this app in…" (retried only after 5 min); `--chl-firebase-refuse` while a CHL game is followed keeps the board but
  puts the same text on the followed card (in place of its team rows) and under the followed game in the quick-bar Score bug
  sheet, and the bug dims, then hides.
- The app accepts the panel's `{origin}/leaguestat/…` logo URLs (and runs the CHL no-alpha check on them) only in a debug
  build whose `files/debug/sports_base` names that origin; a release build accepts `https://assets.leaguestat.com/…` only.

## Logging

One line per request: timestamp, client, method+path, UA, status, bytes, `cons[user]=active/max`, notes (`REJECT:reason`, `REDIRECT`, `FORCED-CLOSE`, `TZ-WARN`...).
Streams log when they end. `--verbose` adds request headers.

## Tests

From the repo root: `python3 -m unittest tools/fakepanel/test_fakepanel.py`.
With `-I` (which drops the cwd from `sys.path`) use `python3 -I -m unittest discover -s tools/fakepanel -p test_fakepanel.py`.
The sports routes: `python3 -I -m unittest discover -s tools/fakepanel -p 'test_sports*.py'` (about 10 s; the NHL golden is in it).
The event catalog: `python3 -I -m unittest discover -s tools/fakepanel -p test_events.py`.
Tests start the server on ephemeral ports with the null-packet media and need neither ffmpeg nor network.

## Live TS timestamps

The live endpoint loops the 10 s clip and makes the loop invisible: on every loop it adds `loop_count x clip_duration` (90 kHz, measured
from the clip: last minus first PTS of the lowest-frame-rate PID plus one frame interval) to every PES PTS/DTS and to the PCR base
(33-bit fields, modulo 2^33; the 9-bit 27 MHz PCR extension is untouched), and rewrites the continuity counter per PID so it keeps
counting (AF-only packets repeat the previous value). The first loop is byte-identical to the clip. It works on any 188-aligned TS;
`fallback_null.ts` (PID 0x1FFF only) has nothing to rewrite and is served as is. One 10 s loop rewrites in ~15 ms.
Each connection's position, timestamp offset and CCs are saved per stream when it ends, so `reconnect_mode` decides what the next connection sees (see Faults).

## Limitations

- Clip loop continuity is exact for video; audio frames are not re-cut, so at a loop point the audio can overlap or gap by up to
  ~1 AAC frame plus the difference between the audio and video clip lengths (a few hundred ms in the ffmpeg-generated clips).
  PCR spacing at the loop point can likewise be larger than elsewhere (the clip's last PCR precedes the end of its last frame); it never goes backwards.
- Timestamps are rewritten for live TS (`/live/.../N.ts`), for timeshift in `duration` mode and the live-shifted forms, and for
  `/tseg/` and multi-HLS segments. VOD, `clip3` timeshift and `/vodseg/` are served unmodified.
- Live-shifted archive forms start at the clip's first frame, whatever the requested start; only the request log records the start.
- HLS live playlists use `#EXT-X-DISCONTINUITY` at each loop; segments are 2 s keyframe-aligned cuts of the clip.
- Client disconnects (peer FIN/RST) are detected within ~50 ms by polling the socket for readability (`select` + `MSG_PEEK`), also while the server is not writing (`stall`, `stall_after` hold, `slow` naps, pacing sleeps). The stream stops, the slot is released (the `linger` fault still applies), the log says `CLIENT-EOF`, `client_eof` in `/admin/stats` increments and the request's `end_reason` is `client_eof` (others: `server_close`, `forced_close`, `error`; `null` while open). A client that stays connected and sends nothing is not EOF; a client that half-closes its write side (`shutdown(SHUT_WR)`) after the request is.
- Audio-only ch13: the loop length comes from the audio PTS span plus one median PES step (ffmpeg packs ~15 AAC frames per PES), so the loop point can have an audio gap of up to one PES (< ~0.4 s); timestamps never go backwards. Manual check: `curl -m 25 -o /tmp/r.ts http://localhost:8080/live/test/test/13.ts` and scan PTS (see `pid_pts`/`parse_psi` in `test_fakepanel.py`).
- HTTP only (no TLS), HTTP/1.0 close-delimited responses, no HTTP keep-alive.
