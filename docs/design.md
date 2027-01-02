# Design

Quay is a private media server for films and shows. It keeps metadata in
PostgreSQL, keeps one streamable copy of each video in S3, and serves both to
its own apps. It does nothing else: no transcoding while playing, no plugins,
no local accounts, no music or photos.

One Go binary runs in two roles, like Immich's server and microservices,
and PowerSync keeps a copy of the library in every app:

```
 apps (local SQLite) ◄── PowerSync service ◄── logical replication ──┐
   │  writes, search, playback, uploads                              │
   ▼                                                                 │
 quay server ── /v1 API, /auth, /stream ────────────────────► PostgreSQL ◄── TMDB, TheTVDB, SkipDB
   │  uploads/<id> (S3)                                              ▲
   ▼                                                                 │
 quay worker ── packages ─► videos/<id>/ (S3, HLS) ── jobs, state ───┘
 downloader ── API token ─► quay server
```

S3 (SeaweedFS) is reachable only inside the cluster; the server is the only
way in from outside.

## Data model

PostgreSQL 18; IDs are `uuidv7()`. Localised text is `jsonb` keyed by
language (`{"de": "...", "en": "..."}`); clients pick the user's language
and fall back to the other, then to the original title.

| Table | Columns (abridged) | Notes |
| --- | --- | --- |
| `titles` | `id`, `kind` (`movie`/`show`), `tmdb_id`, `imdb_id`, `original_title`, `original_language`, `name`, `overview`, `tagline`, `genres`, `year`, `runtime_minutes`, `poster`, `backdrop`, `logo`, `status` (ended, returning), `fetched_at`, `added_at` | unique `(kind, tmdb_id)`. Only titles somebody added. |
| `seasons` | `id`, `title_id`, `number`, `name`, `overview`, `poster`, `air_date` | season 0 holds specials |
| `episodes` | `id`, `season_id`, `title_id`, `number`, `name`, `overview`, `still`, `air_date`, `runtime_minutes` | unique `(season_id, number)` |
| `videos` | `id`, `title_id`, `episode_id` (null for films), `state` (`uploading`, `queued`, `packaging`, `ready`, `failed`), `attempts`, `lease_until`, `size_bytes`, `received_bytes`, `live_packaging`, `duration_seconds`, `video` (codec, width, height, kind of HDR), `audio` (tracks with language, group, channels, Atmos) and `subtitles` (tracks with language), `error`, `uploaded_by`, `created_at` | at most one `ready` video per slot; a new one replaces the old once it is ready |
| `video_processing` | `id` (the video's), `title_id`, `episode_id`, `state` (`uploading`, `queued`, `packaging`, `failed`), `stage` (`probing`, `packaging`, `encoding`, `analyzing`, `publishing`), `progress` (0-1, null while unknown), `duration_seconds`, `playable_seconds` | what the apps show of a video until it is ready: a trigger on `videos` keeps state and upload progress, and the first playable publication is recorded so any API replica can start playback. Stage, encoding progress and subsequent playable extent are delivered over the live connection ([Upload and packaging](#upload-and-packaging)); gone once the video is ready |
| `markers` | `id`, `video_id`, `kind` (`intro`, `recap`, `outro`, `preview`), `start_seconds`, `end_seconds`, `source` (`skipdb`, `manual`) | unique `(video_id, kind)`; per video, since timings differ between releases ([Skip markers](#skip-markers)) |
| `video_thumbnails` | `video_id`, `package_prefix`, `published_at`, `retry_at` | which package's thumbnails are in S3, or when to try again ([Thumbnails](#thumbnails)); not synced |
| `video_masters` | `video_id`, `package_prefix`, `master_playlist`, `retry_at` | the master playlist a package plays with, once checked, or when to try again ([Master playlist](#master-playlist)); not synced |
| `people` | `id`, `tmdb_id`, `name`, `profile_image`, `fetched_at` | only people credited in the library |
| `credits` | `id`, `person_id`, `title_id`, `episode_id` (null: whole film or show), `character`, `kind` (`cast`, `guest`, `director`, `writer`), `billing_order`, `episode_count` | from TMDB with the title ([Cast](#cast)) |
| `profiles` | `id`, `oidc_subject` (unique), `username`, `display_name`, `autoplay_next`, `skip_tools`, `share_usage`, `created_at` | one per OIDC account (`sub`), created on first sign-in |
| `tokens` | `id`, `profile_id`, `kind` (`session`, `api`), `name`, `hash` (SHA-256), `created_at`, `last_used_at`, `expires_at` | sessions of the apps and API tokens, revocable |
| `progress` | `id`, `profile_id`, `title_id`, `episode_id` (null for films), `position_seconds`, `duration_seconds`, `watched`, `updated_at` | unique `(profile_id, title_id, episode_id)` `NULLS NOT DISTINCT` |

A *slot* is a film (`title_id`) or an episode (`episode_id`). Slots come from
TMDB and exist with or without a video; videos fill them. Progress belongs to
the slot, not the video, so it survives replacing or deleting the video.
Deleting a title from the library is refused while any of its slots has a
video.

## API

The apps read through PowerSync ([Sync](#sync)); the HTTP API carries their
writes and everything that needs the server at that moment, and is the whole
interface for other clients such as the downloader. The contract is
[`api/openapi.yaml`](../api/openapi.yaml) (OpenAPI 3.1), **generated code-first**
from the Go Huma v2 route and schema definitions (`quay openapi`) and also
served live at `/docs`. The Kotlin Multiplatform client SDK (`client/core/api`)
is generated from `api/openapi.yaml`; CI fails when any generated artifact is
out of date. See [data-layer.md](data-layer.md) for the full contract, sync
codegen, and testing architecture.

| Area | Endpoints |
| --- | --- |
| Sign-in | `GET /auth/login`, `GET /auth/callback` (browser), `POST /v1/auth/pairings`, `POST /v1/auth/pairings/{poll,lookup,approve,deny}`, `GET /pair` (browser), `POST /v1/auth/token`, `DELETE /v1/auth/session`, `POST /v1/auth/sync-token`, `GET /.well-known/jwks.json` |
| Profile | `GET /v1/me`, `PUT /v1/me/settings`, `GET`/`POST /v1/me/tokens`, `DELETE /v1/me/tokens/{id}` |
| Catalogue | `GET /v1/home` (continue watching, next up, recently added), `GET /v1/search` (TMDB), `POST /v1/titles` (add by TMDB or IMDb ID), `GET /v1/titles`, `GET`/`DELETE /v1/titles/{id}`, `GET /v1/titles/{id}/seasons/{number}` |
| Videos | `POST /v1/uploads`, `HEAD`/`PATCH /v1/uploads/{id}`, `GET`/`DELETE /v1/videos/{id}`, `POST /v1/videos/{id}/playback`, `PUT`/`DELETE /v1/videos/{id}/markers/{kind}`, `POST /v1/videos/{id}/markers/{kind}/contribution` |
| People | `GET /v1/people/{id}` (in the library and on TMDB) |
| Progress | `GET /v1/progress?since=`, `PUT /v1/progress` (one or many) |
| Sync | `POST /v1/sync/upload` (PowerSync's upload queue) |
| Streaming | `GET /stream/{token}/{file}` |
| Connect | `GET /v1/connect/socket` (WebSocket), `GET /v1/connect/events` (Server-Sent Events), `GET /v1/connect/devices`, `PUT /v1/connect/devices/{id}/playback`, `POST /v1/connect/devices/{id}/commands`, `PUT /v1/connect/active`, `POST /v1/connect/transfer` |

Every endpoint needs a bearer token except `/livez`, `/readyz`,
`/.well-known/jwks.json`, the browser sign-in/pairing pages,
`POST /v1/auth/pairings`, `POST /v1/auth/pairings/poll` and `POST /v1/auth/token`. Lists use cursor
pagination. Errors are `application/problem+json`.

## Sign-in

Quay is a confidential client of an OpenID Connect provider (for Logto: a
"traditional web" app) and issues its own opaque bearer tokens. The apps never talk to Logto
directly, so phones, TVs, the Mac and the downloader all end up with the same
kind of token, and signing out a device is deleting a row.

- **Phone and Mac:** the app opens `/auth/login?redirect_uri=quay://auth&code_challenge=…`
  in Custom Tabs or `ASWebAuthenticationSession`. Quay sends the browser
  through Logto, finds or creates the profile from the `sub` claim, and
  redirects to `quay://auth?code=…`. The app exchanges the one-time code and
  its PKCE verifier at `POST /v1/auth/token` for a session token.
- **TV:** the TV calls `POST /v1/auth/pairings` and shows a short code
  (`XXXX-XXXX`, 32 letters and digits without 0/O and 1/I) and a QR code for
  `/pair?code=…`. Opened on a phone or computer, the browser app signs in
  as usual if it has to and asks "Sign in on the TV?"; the apps' settings
  take the code typed in. Approving needs an app session (not an API
  token). The TV polls `POST /v1/auth/pairings/poll` with a secret poll token
  that never leaves it (only its SHA-256 is stored) and collects a session
  for the approving profile once; the pairing row is deleted as it does.
  Pairings expire after ten minutes, approved or not. At most 500 are open
  at once and 5 per client address (checked under one advisory lock), and
  each replica rate-limits starting and polling per address before touching
  the database. The address is the connection's peer; only when that peer
  is listed in `QUAY_TRUSTED_PROXIES` (none by default) is it the nearest
  address in `X-Forwarded-For`, all its fields, read from the right, that
  is not a trusted proxy. Behind Traefik on the host network that list is
  the nodes, such as `QUAY_TRUSTED_PROXIES=10.240.0.0/16,10.250.0.0/16`
  (not the pod network, or any pod could claim an address). A poll reads and acts on
  its pairing under a row lock. A profile that looks up ten unknown codes in
  ten minutes is refused for the rest of that window, counted under a
  per-profile lock, so codes can't be tried one after another.
- **Who may sign in:** an account needs the Logto role `media` (the `roles`
  claim, checked at every sign-in). Without it the sign-in is refused and no
  profile is created.
- **Sessions** expire after 60 days without use. Removing the role does not
  end existing sessions; `DELETE /v1/me/tokens/{id}` (or the database) does.
- **Profiles on one device:** an app can hold sessions of several accounts
  and asks "Who's watching?" on start, unless one of them is the default
  profile, which then opens at once. Each profile keeps its own progress,
  and adding one goes through the normal sign-in or pairing. The settings
  pick the default and sign any of them out, open or not. Only the open
  profile reaches the server, with one exception: a request of an assistant
  can be for another one
  ([Assistants on the phone](#assistants-on-the-phone)).
- **PowerSync** gets a short-lived JWT (`POST /v1/auth/sync-token`, 15
  minutes, `sub` = profile) signed with Quay's key; the service checks it
  against `/.well-known/jwks.json`.
- **API tokens** (for the downloader) are created by a signed-in profile,
  shown once, stored only as a hash and act as that profile: what the
  downloader marks watched is that profile's progress. They start with
  `quay_` so secret scanners recognise them.

## Upload and packaging

```
uploader ── POST /v1/uploads (Upload-Length, Upload-Metadata)
         ── PATCH /v1/uploads/{id} (Upload-Offset, up to 64 MiB per request; HEAD to resume)
                    │ server: each chunk is an object of its own
                    ▼
            S3 uploads/<video id>.chunks/000000, 000001, …
                    │ first chunk in: a worker claims it (live)      last chunk in: queued, NOTIFY
                    ▼
   worker ── reads the chunks front to back, waiting for each ── ffprobe ─► plan ─► ffmpeg
                    │                                   │ EVENT playlists into its scratch
                    ▼                                   ▼ every finished segment, then the playlists
            deletes the chunks  ◄── state = ready ── S3 videos/<video id>/<attempt>/ ◄── players
                                      playlists VOD, older video of the slot deleted, markers set
```

- **Upload:** tus 1.0 with the creation extension. Use OPTIONS on
  /v1/uploads for discovery. Send Tus-Resumable: 1.0.0 on POST, HEAD and
  PATCH. Creation takes Upload-Length and base64-encoded Upload-Metadata
  entries named titleId, filename, optional episodeId and optional clientKey.
  A repeated clientKey returns the same Location for a matching upload.
  PATCH takes application/offset+octet-stream at the offset returned by
  HEAD. The server writes no source bytes to
  local disk: every chunk goes straight into S3 as an object of its own
  under `uploads/<id>.chunks/`, and a client that lost the connection asks
  with `HEAD` and carries on from the last complete chunk (a chunk sent
  again replaces the one stored). When the last byte is in, the server
  queues the video. Uploads begun before chunks were stored on their own
  (one S3 multipart upload, `s3_upload_id`) finish as they began, and are
  packaged once complete. Quay refuses an upload
  that would take the bucket past its limit (`QUAY_STORAGE_LIMIT`). Each
  unfinished upload reserves its declared size for the package. Ordinary
  uploads reserve the same amount again for the source stored in S3.
  Fragmented uploads reserve up to 128 MiB extra for the opening batches,
  capped at the declared upload size. Ready videos count at their actual
  package size. A conversion to HEVC reserves the size of its new package.
  With the archive ([Archive](#archive)), packages already on Google Drive
  do not count: the worker evicts them from S3 to make room.
- **Packaging while it uploads:** besides the queue, every worker packages
  one upload at a time as it arrives. It claims an upload once its first
  chunk is in (the video stays `uploading`; `live_packaging` true) under
  a 3-minute lease it renews every 30 s, so another worker carries on
  promptly after one dies, serves
  the chunks to ffmpeg on the loopback interface as one file whose reads
  wait for the next chunk, and has ffmpeg read it front to back
  (`-seekable 0`) into EVENT playlists. Every 500 ms it checks for and stores each segment
  that a playlist lists (ffmpeg lists one once it is complete), then the
  playlists (without `#EXT-X-ENDLIST`, which only finishing adds, once
  the worker checked that it read the whole upload), then the master
  playlist, and records how many seconds play
  (`video_processing.playable_seconds`, beside the probe's
  `duration_seconds`). ffmpeg writes the master playlist late and without
  the codec of a copied picture, so until the end the worker stores one with
  the same variants, their codecs and a bandwidth estimated from the
  upload's size ([Master playlist](#master-playlist)). When the last chunk
  arrives the video turns `packaging`
  under the same attempt; once ffmpeg ends, the playlists become VOD,
  subtitles are added, the rest is stored, and the video is `ready` at the
  prefix it played from. The worker checks the opening for black bars
  before making the first segment and keeps the same crop throughout
  both renditions. Matroska and WebM,
  MPEG-TS and MP4 with its index (`moov`) first can be read front to back;
  any other source (an MP4 with its index at the end, AVI) is released at
  once (`live_packaging` false) and packaged from the queue once complete.
  An upload with no new chunk for 10 minutes is released the same way. A
  released attempt does not count against the three, and its prefix is
  deleted. Players read the package of a live attempt through `/stream`
  like any other; archive and eviction only ever see `ready` packages.
- **Fragmented uploads:** the server packages an `fmp4-fragments-v1` upload
  itself, batch by batch. A PATCH is answered once its segments of the full
  picture and the sound are stored. The first one that publishes also makes the
  beginning of the 720p rendition. After that the workers make it from the
  stored segments of the full picture, at most a minute at a time and the oldest
  upload first (`video_fragment_fallbacks`). They read one segment more, because
  the first pictures of a segment can need the one before it. Until they are
  done, a complete upload is `packaging` and plays to its end. If a part fails
  three times, or hangs for 20 minutes each time, the video becomes `ready`
  without the 720p rendition. While both slots of every worker package other
  films, it waits. Until the video is `ready`, its master playlist lists only
  the full picture: a player would stop where the 720p rendition ends so far,
  and the Android app drops what it has loaded when a master playlist loses a
  rendition. A player that started before then gets the 720p rendition when it
  opens the video again.
  Each batch is placed where its pictures play in the source, not where the
  batch before it ended. An encoder drops the pictures it cannot decode without
  that batch, and everything after them would play too early.
- **Worker:** `quay worker`, the same image as a second Deployment, so
  packaging never slows the API and can run on the node with the most CPU.
  It waits on `LISTEN`, claims a queued video with `FOR UPDATE SKIP LOCKED`
  (oldest first, except that a film or a season with nothing ready yet goes
  ahead, so a new season's first episode does not wait for a whole season
  queued before it) and keeps a lease on it; a worker that dies leaves the lease to run out,
  and the job starts again from the upload (three attempts, then `failed`; a file
  without a picture fails at once).
  `ffprobe` and `ffmpeg` read the upload with range requests from S3 (the
  chunks served on the loopback interface, or a short-lived internal S3 URL
  for an upload from before chunks), so the worker's scratch only holds the
  output. A segment's space there is given back as soon as it is stored, so a
  film may be larger than the scratch volume.
- **Video:** H.264 or HEVC is copied (HEVC tagged `hvc1` for Apple, HDR10
  metadata kept). FFmpeg 5.1 does not signal Dolby Vision in HLS segments, so
  such a film plays its HDR10 or HLG base layer. Anything else is encoded to
  H.264
  (`libx264 -crf 20`), which should be rare. Every video also gets a 720p
  H.264 rendition (about 3 Mbit/s, SDR) for weak connections; HLS players
  switch between the two by bandwidth. It costs about a tenth more storage
  and some minutes of CPU per film. A converter later replaces
  both ([Conversion to HEVC](#conversion-to-hevc)). `videos.video` records the kind of HDR a
  player gets (`hdr10`, `hlg`, `dolby_vision`), read from the finished init
  segment. `quay fill-hdr [-dry-run]` does that for packages from before it
  was recorded.
- **Black bars:** Quay looks for black bars burned into the picture, such
  as a 2.39:1 film letterboxed in a 16:9 frame or a pillarboxed 4:3 show.
  Before publishing, Quay samples keyframes from the opening,
  skipping the first ten seconds and spacing samples at least three seconds
  apart. It needs six pictures with visible content. Shorter uploads use
  the pictures available when they finish. An opening that fills the whole
  sample can still have a different shape from the rest of the film.
  - The worker samples the first 75 seconds and reports `analyzing` while
    the opening arrives. It allows
    three minutes overall and waits up to 35 seconds for each missing chunk.
    If either limit expires, packaging continues with the full picture.
  - For `fmp4-fragments-v1` uploads the first PATCH contains only the MP4
    initialization. Quay saves the opening media batches under the upload's
    chunk prefix and commits their offsets without advertising playback.
    Quay waits for 40 seconds of video or the end of the upload. With
    14-second batches the third media PATCH publishes all 42 seconds.
    The sample gets up to 15 seconds of the two-minute PATCH budget.
    To keep the opening encode within that budget, Quay only crops H.264
    up to 1920×1080 when the combined opening covers at most 45 seconds.
    HEVC, larger sources and longer openings keep the full picture on
    this path. The worker retains its wider codec and resolution support.
    The checkpoint keeps the decision for every subsequent batch.
    Quay holds at most 32 batches or 128 MiB. If another batch would exceed
    either limit before the sample is complete, playback starts with the
    full picture. Successful publication schedules cleanup of the held
    batches in the same transaction. Failed requests can replay them, and
    abandoned uploads use the usual chunk cleanup.
  - Quay decodes each sample to grey and measures the dark band at each
    edge. An edge is a bar when 90 % of frames are dark at least that far
    and half end their dark band on that line. Only pairs of bars are cut.
    For a live decision every sampled picture must also fit inside the
    proposed crop. Quay encodes the cropped picture from the first segment
    in both renditions (`libx264 -crf 18` for the main rendition, or
    `libx265 -crf 20` for HEVC, retaining 10-bit video). Dolby Vision
    keeps its bars. Live detection also skips videos with a display matrix
    because rotation can change the coordinates of the crop.
  - Once the package is complete Quay checks keyframes from up to 40
    segments spread over the middle 80 % of the video, sampling shorter
    videos whole. A seekable upload with nothing published can still be
    packaged again. Published segments stay in place for existing players.
    `videos.crop` keeps the rectangle applied to the original picture.
    A timed-out or insufficient live sample, an inconclusive final check or
    remaining removable bars leave `crop_checked_at` empty for
    `quay trim-bars [-dry-run] [-video id] [-limit n] [-recheck]`.
    That command checks stored packages and swaps in a cropped replacement
    when needed. The archive then copies it anew.
- **Audio:** every track in every language is kept, each as HLS alternate
  renditions with its language and name, in two groups:
  - `stereo` (`audio-N.m3u8`): AAC for every track, copied if it already is
    stereo AAC, otherwise downmixed; every device plays it.
  - `surround` (`ac3-N.m3u8`, `eac3-N.m3u8`): tracks with more than two
    channels. AC-3 and E-AC-3 are copied, up to 7.1. DTS, DTS-HD, DTS:X,
    TrueHD and others become E-AC-3 at 640 kbit/s with up to 5.1 channels,
    the most FFmpeg encodes, since HLS players do not take them. Atmos in
    E-AC-3 survives as it is; Atmos in TrueHD and DTS:X objects do not.

  `videos.audio` lists what is stored, with a track in both groups if it has
  both, and says `atmos` where the packaged frames carry it (E-AC-3's joint
  object coding). Quay writes the master playlist of a package with surround
  sound itself: every video rendition with either group, `CHANNELS="6"` or
  `"16/JOC"` (the number of sound objects), and Atmos in the init segment's
  `dec3` box, which FFmpeg 5.1 leaves out. A track
  without surround sound is in both groups with its stereo playlist, so every
  language is there whichever a player takes. Packages from before this have
  one group without a name and stay as they are: to get their surround sound,
  the original has to be uploaded again.

  A surround track adds 200-350 MB an hour (448-768 kbit/s), beside 72 MB for
  its stereo version. Which one plays is up to the app
  ([Surround sound](#surround-sound)).
- **Subtitles:** every track is kept, with language and the forced flag.
  Text subtitles (SRT, ASS, mov_text) become WebVTT (ASS loses its styling).
  Picture subtitles (PGS from Blu-rays, VobSub from DVDs) are read with
  Tesseract (language data for the track's language) into WebVTT and marked
  `ocr`, since HLS players only show text.
- **Output:** HLS v7, fMP4 segments of about 6 s, a VOD playlist per
  rendition and `master.m3u8`, all with relative URIs (EVENT playlists
  while a package is published as it is made). Nothing is ever encoded
  while playing.
- **Done:** the worker uploads the package to `videos/<video id>/<attempt>/`
  (segments first, the master playlist last), marks the video `ready`,
  deletes the upload's chunks and an older video of the slot, and sets the
  skip markers ([Skip markers](#skip-markers)).
- **Delete:** `DELETE /v1/videos/{id}` removes the S3 prefix, the
  thumbnails, the archive pack and the row; the slot stays.

### Master playlist

Players choose a variant by the `BANDWIDTH`, `AVERAGE-BANDWIDTH` and `CODECS`
it states, so Quay states them itself, from the package's files, whichever way
it was made:

- **`CODECS`** comes from the init segments of the video playlist and of its
  audio group. FFmpeg 5.1 leaves it out for a copied H.264 picture, and hls.js
  never switches between a variant with codecs and one without: it stayed on
  720p on any connection. Nor does it switch between HEVC and H.264, so an
  HEVC film stays on its H.264 small rendition until it is converted. Players
  refuse a variant with a wrong name, so if one can't be read, the playlist
  keeps what FFmpeg wrote.
- **`BANDWIDTH`** is the peak segment bit rate of
  [RFC 8216](https://www.rfc-editor.org/rfc/rfc8216#section-4.1): the largest
  of segments in a row that last 0.5 to 1.5 target durations together. A copied
  picture can have segments of a single frame, which alone came to 74 Mbit/s in
  a film of 5. The full picture always states more than the small rendition,
  since downloads and some players take the highest for the best.
- **`AVERAGE-BANDWIDTH`** is the average segment bit rate, under the same rule.
  Without it, hls.js goes by the peak, and a film of 6 Mbit/s with scenes at 17
  stayed on 720p even at 25 Mbit/s. ExoPlayer goes by the peak alone, as does
  AVPlayer's limit (`preferredPeakBitRate`). While a worker still makes a
  package, it states only `BANDWIDTH`, an estimate from the size of the source.

hls.js goes by the average once twice the last segment is buffered. After one of
720p that is 4 s, but one of the full picture can last 10 s and take longer than
that to load, so films stalled at 10 to 12 Mbit/s. In the browser app
(`surround.mjs`), it goes by the peak until 20 of the 30 s it loads ahead are
there. Buffer and bandwidth count in seconds of the film there, as hls.js leaves
out that double speed takes twice the bandwidth. A browser whose buffer can't
hold 20 s of a demanding scene keeps to the peak after it. A resolution chosen
by hand isn't affected.

The `all` worker goes once through every ready video, the one played last
first, and keeps the playlist it measured in `video_masters`, where playback
looks first. So films packaged before get theirs without a change to their
package, and an evicted one starts without reading the playlist from Drive. It
reads only playlists and init segments; the sizes are in the archive's index. A
video whose files can't be read is tried again after an hour and plays with its
old playlist meanwhile. One in `video_masters` without an average is checked
again, as an older server put it there.

### Thumbnails

The seek bar shows small pictures of the video. The worker makes them once a
video is ready, the most recently played or added first, so the library's
older videos get theirs in the background.

- **Pictures:** the first keyframe of segments at least 5 s apart, 320 px on
  the longer side, from the smaller rendition where there is one. The start
  of a segment (256 KB) holds it nearly always, so the worker reads only that,
  from S3 or, for an evicted package, from Drive.
- **Files:** sheets of 5 × 5 pictures (`thumbnails-000.jpg`, …) and a WebVTT
  index, `thumbnails.vtt`, whose cues name a sheet and the part of it
  (`thumbnails-000.jpg#xywh=320,0,320,180`), as web players know it. They
  lie in S3 under `thumbnails/<video id>/<attempt>/`, outside the package,
  so they stay when it is evicted.
- **Served** as `/stream/<token>/thumbnails.vtt` beside the playlists. A
  player that finds none (a package still being made, an older server) shows
  the time alone; downloads and trailers have none either.
- **Limits:** a video that fails is tried again after a day. HDR pictures are
  not tone-mapped, so they look flat.

## Conversion to HEVC

Packaging is made for speed: an upload plays while it arrives. A `quay worker`
with `QUAY_WORKER_ROLE=convert` then makes finished uploads small, one at a
time, on a graphics chip (`QUAY_VAAPI_DEVICE`, VA-API) or, without one, with
libx265 on the processor.

- **Queue:** a trigger adds a row to `video_conversions` when a video becomes
  ready. Videos from before that migration have none and stay as they are.
  Jobs have leases like packaging; three failures leave the video as it is.
  The `all` worker ends an attempt whose converter died and deletes its files.
- **Room:** S3 holds both packages until the swap. Once the new one is made, the
  converter reserves its size within `QUAY_STORAGE_LIMIT`. If it must, it waits
  up to three days until uploads finish and packages are archived; other videos
  wait behind it. One that does not fit even then leaves the video as it is.
- **Picture:** everything but HEVC is encoded to HEVC, at any resolution, with
  3.5 Mbit/s for 1080p, 10 Mbit/s for 4K, half as much again for 60 pictures a
  second, and never more than 65 % of the source's bitrate. HEVC is encoded
  again, with the same rates, only if it takes more than 1.5 times as much, as
  films from discs do (60 Mbit/s and more). Otherwise it is copied: it would
  lose quality and save little. HDR10 and HLG stay either way; encoding again
  drops the scene data of HDR10+ and Dolby Vision. Ten-bit HEVC that names no
  transfer function is always copied: it may be Dolby Vision profile 5, whose
  colours would be wrong for good.
- **Small rendition:** 720p HEVC with about 1 Mbit/s (1.5 for 60 pictures a
  second), in ten bits and HDR when the source is. Players do not switch between codecs, or between HDR and SDR,
  so it always has those of the full picture. Dolby Vision profile 5 gets none.
- **Scaling:** the chip skips pixels when it shrinks a picture a lot, so it only
  brings 4K down to 1080p and the processor does the rest. In a test with one
  clip that raised the VMAF score of the 720p picture from 74 to 88.
- **Check:** both renditions must have as many pictures as the source and decode
  without an error, picture and sound must last as long as in the old package's
  files, and no track or kind of HDR may be missing. The old playlists are no
  measure: those of a fragmented upload can list seconds less than a film lasts.
  Only then does the new package replace the old one, like after `trim-bars`,
  and not while a profile is watching the video (for at most four hours). A
  player that still holds the old link asks for a new one and resumes. A
  download running at that moment stops and has to be started again.
- **Browsers** without an HEVC decoder cannot play converted videos; the web
  app says so.

## Archive

With `QUAY_DRIVE_*` set, every package also goes to Google Drive, and S3
becomes a cache of the packages played most recently. Drive has terabytes;
the cluster's disks do not. `QUAY_STORAGE_LIMIT` bounds packages, uploads and
conversions together, and so the largest upload: all of it for a fragmented one,
half for an ordinary one. `QUAY_CACHE_LIMIT` bounds the archived packages alone,
so that the room for a large upload stays free until one arrives. A package
larger than the cache leaves S3 once it is archived and plays from Drive.

```
ready package in S3 ── worker ──► Drive: <video id>.pack (files back to back)
                                   video_archives, video_archive_entries (name, offset, size)
over the limit ── worker evicts the least recently played archived package from S3
playback of an evicted package ── each file is a ranged read of the pack
                               └─ worker restores the package to S3 (and the next episode)
```

- **Pack:** one Drive file per package, its files in name order, so an
  episode is one Drive object instead of a thousand segments. The worker
  streams it from S3 to a resumable upload in 32 MiB chunks, resumes a
  dropped chunk from what Drive kept, and checks Drive's size and MD5
  against what it sent. Playlists and URIs do not change, so apps and their
  downloads see the same package.
- **Drive API, not rclone:** Quay reads by file ID with one ranged GET
  (`supportsAllDrives`, an OAuth refresh token), about 0.5-2 s to the first
  byte and a 6 s segment in 2-3 s. Through rclone's union and `serve s3`
  the same read took 11-36 s, too slow for playback.
- **Evict:** whenever archived packages exceed the cache limit, or packages,
  unfinished uploads and conversions the storage limit, the worker deletes the
  archived package played longest ago from S3, but first one that is larger
  than the cache. Packages not archived yet are never evicted; they still count
  against the limit for new uploads.
- **Play:** `POST /v1/videos/{id}/playback` marks the package played. If it
  is evicted, `/stream` serves each file as a ranged read of the pack (the
  player's `Range` maps into it) and the worker restores the package to S3
  with 16 parallel reads, after evicting others if needed; without room it
  keeps playing from Drive. For an episode it restores the next episode as
  well. A restore never evicts a package played (or archived) in the last
  two hours: with room for one, the episode being played and the next one
  evicted each other in turn and copied 1.7 GB from Drive every 90 seconds.
  A file evicted while a stream looks it up is read from Drive.
- **Convert or crop:** both first join each track of the package into one
  file. For an evicted package, files that are adjacent in the pack come in
  one request of about 32 MiB, up to eight at once. In a pack a track is one
  run of segments, or one for each batch of a fragmented upload. A request
  for each segment took 37 minutes for one audio track of a long film. A
  track with several init segments still comes file by file, eight at once.
- **Restore order:** the worker copies playlists, init segments and
  subtitles first, then the media segments by their place in the video,
  every rendition side by side. `/stream` serves each file from S3 as soon
  as its copy is complete, not only once the whole package (1-3 min) is
  back; a file not copied yet (after a seek ahead, say) still comes from
  Drive.
- **Delete:** a removed video's pack goes into `archive_cleanup`, which the
  worker deletes from Drive.
- **One archiver:** only the worker with `QUAY_WORKER_ROLE=all` (the
  default) archives, restores and evicts; two would upload a pack to Drive
  twice, restore a package twice, or evict one the other is restoring. Its
  Deployment has one replica and the `Recreate` strategy, so a new one
  starts only once the old one is gone. Workers with
  `QUAY_WORKER_ROLE=package`, in a Deployment of their own, add packaging
  capacity only.

## Playback

S3 is never reachable from outside, so Quay serves the files itself.

1. The app calls `POST /v1/videos/{id}/playback` and gets
   `/stream/<token>/master.m3u8` and the saved position. A video whose
   package is still being made plays too once some of it is published
   (`playable_seconds` > 0): the response says `live` and gives the whole
   video's `durationSeconds`.
2. The token is an HMAC over video, profile and expiry (12 h), so the
   stream URL works in any player without custom headers (ExoPlayer,
   AVPlayer, a cast receiver), and the relative URIs in the playlists carry
   it to every segment.
3. `/stream/<token>/<file>` checks the token and streams
   `videos/<video id>/<file>` from S3 with `Range` support and
   `Cache-Control: private`.
4. The app reports progress every 10 s and on pause and stop
   (`PUT /v1/progress`). Past 90 %, or once in the outro, a slot counts as
   watched.
5. A live package has EVENT playlists that grow until they end. The apps
   offer Play as soon as the live connection reports a playable segment
   (with the upload's progress beside it), start from the saved position or
   the start rather than the end, show the whole video's duration on the
   seek bar, and keep seeks a few seconds short of the end of what exists.
   When playback reaches that end, the player waits for more rather than
   failing: Android gives such a playlist 100 target durations (ten minutes,
   as long as the worker waits on the upload) before it counts as stuck,
   where Media3 would give up after 3.5.
   Media3 and AVPlayer reload the playlists themselves; the stream cache
   reads them again whenever the player asks and every second, and fetches
   ahead only the segments they list. Such a video is neither downloaded
   nor cast until it is ready. Its subtitles join once it is ready.

6. The Mac hands a stream with two renditions straight to AVPlayer, which
   gives a segment about its own duration to arrive. While other downloads
   fill the connection that passes even for the 720p rendition, and AVPlayer
   would then ask for the original, stall behind it and in the end stop. So
   the Mac opens `master.m3u8?failover=true`, which lists the 720p rendition
   and its audio a second time for AVPlayer to fail over to, and prefers that
   rendition from a timeout with under 10 s buffered until none happened for
   20 s and 20 s are buffered (`StreamBandwidth.m`).

### One video codec

A film uploaded as HEVC has its 720p rendition in H.264 until the converter
gets to it. A player that cannot change the decoder inside a stream asks for
`master.m3u8?video=hevc` (or `h264`) and gets only the renditions in that
codec. A film without any, or with a codec the server cannot tell, is listed
in full. A Samsung TV's own player needs it: seen in the TV app in December
2026, it kept the last H.264 picture while the sound went on, and stopped 26
seconds later without an error. On such a film it then has no smaller
rendition for a weak connection.

### Surround sound

`master.m3u8` lists stereo sound only, as every app before surround sound, and
every Cast device, expects. An app that can play more asks for it:
`?surround=true` lists both groups, `?surround=only` just the variants with
the surround group. Players choose the picture by bandwidth but not the
sound: AVPlayer and hls.js settle on a group when they open a stream. So the
apps ask only where the connection carries it, from 5 Mbit/s
(`SURROUND_BANDWIDTH`). Below that a surround track delays the start by many
seconds (AVPlayer at 2.3 Mbit/s: 11 s instead of 3 s) or stalls a connection
that plays the 720p rendition in stereo well. A connection nobody measured
yet counts as fast enough.

- **Android and Android TV** ask when the device decodes AC-3 or E-AC-3 or
  passes it on over HDMI. Media3 picks the surround version of a track where
  the output has a use for it, and stereo otherwise.
  `SurroundPlaylistParserFactory` tells it each track's codec from the name of
  its playlist, as HLS states codecs only for a whole variant. Once Media3
  measures a slow connection, the video goes on in stereo; so it does at any
  speed but the normal one, which a receiver cannot change.
- **The Mac** always decodes it. It remembers how fast the last video
  streamed and whether requests timed out, and opens the next one accordingly.
  A stream that stalls for 15 s is opened again, then in stereo. AirPlay TVs
  get the same.
- **Browsers and Samsung TVs** ask for `only` when Media Source Extensions
  take both codecs (Safari does; Chrome and Firefox on a computer do not),
  and remember what hls.js measured. One that takes a single codec asks for
  `ac3` or `eac3`, and gets surround sound if all of a film's is in it. If a
  browser fails on it all the same, it gets stereo until the page is loaded
  again. A browser without Media Source Extensions, such as Safari on an
  iPhone before iOS 17.1, gets stereo: nothing measures its connection.
- **Downloads** keep both versions on a device that plays surround sound.

The audio menu lists a language once: the version is not a choice.

### Choosing the resolution

The playback settings offer "Auto", where the player picks the picture by the
connection, and each resolution the stream has, once and by the name the title
page gives it. A video with one, a trailer and a video on a Cast device have no
such choice. It lasts for the open video, as the speed does, also when the
stream opens again. A chosen resolution stays on a slow connection too: the
video then waits for it.

- **Android and Android TV** hold Media3 to the track. The stream cache then
  fetches only that picture ahead. Where the full picture still states no
  `CODECS` ([Master playlist](#master-playlist)), as in an older download,
  Media3 would leave it out; `SurroundPlaylistParserFactory` gives it those
  of the smaller one. In Auto, the cache fetches ahead at the resolution
  Media3 requests. When a finished stream runs dry, Android switches to
  the lowest available bitrate. Media3 can switch up again after 20 s
  without another stall and with 20 s buffered at the current speed.
  Starting and seeking do not trigger this. Android ignores stalls in
  the first second after enabling a track, while its decoder starts.
- **Browsers and Samsung TVs** hold hls.js to the level, also after a failed
  request. The player's `<video>` isn't on the page, and Chrome doesn't wait
  for the picture of such a one while it has sound; `surround.mjs` makes it.
- **The Mac:** AVPlayer takes only an upper limit, plays what it has loaded
  first, and never leaves the 720p rendition for a picture without `CODECS`.
  So the video opens again where it stands, with a master playlist of the
  chosen resolution alone. `LocalHlsServer` makes that from the server's, with
  every sound and `EXT-X-START` at the position; the media still comes
  straight from the server. That playlist's address is the Mac's loopback one,
  which an AirPlay receiver can't reach, so AirPlay needs "Auto".

A leaked stream URL gives access to that one video until it expires; every
other route needs a token that only an OIDC sign-in or the owner can
create.

## Connect

Quay Connect works like Spotify Connect: every signed-in app is a device
that the profile's other apps see and control, wherever they are, since
the server relays everything (no LAN discovery).

- **Presence:** an app opens a WebSocket at /v1/connect/socket and sends
  its session token in the first frame. The socket relays device presence,
  playback commands and the library's live processing state. The server
  rechecks the token every five minutes and sends a heartbeat every 15 s.
  The client reconnects after a disconnect or 45 s of silence. The Connect
  bar shows the local device name with “Offline” while disconnected.
- **State:** a device reports what it plays (`PUT …/playback`: title,
  episode, video, position, duration, paused, volume) on every change and
  every 5 s while playing. Others advance the position themselves from the
  time it arrived.
- **One active device:** at most one device plays. The one that loads
  something becomes the active device, and the server tells every other
  device that still has something loaded to stop. Apps start playback on the
  active device, wherever they are: Continue watching on the phone, while
  the laptop plays, switches what the laptop plays. Picking a device
  (`PUT /v1/connect/active`) makes it active and moves whatever plays there
  at the same position (`POST /v1/connect/transfer`: the target plays, the
  source stops). Until a device told to stop reports that nothing plays,
  the server ignores its reports of playback, so one already on its way
  cannot take playback back.
  A device reconnecting during local playback only claims the active
  session when it is vacant. A paused player holds its claim until it
  closes. When it closes, one waiting device can claim the session and
  share the playback it already has open.
- **Commands:** play (title, episode, video, position), pause, resume, seek
  and stop. The target applies each to its own player and reports its new
  state.
- **In the apps:** one Connect button replaces AirPlay and Cast in the
  players and opens the Connect panel: the profile's devices, then the
  platform's own receivers (AirPlay on the Mac, Cast on Android and in
  Chrome). While another device plays, a mini player sits at the bottom
  (phone: above the navigation bar; Mac and browser: bottom right) and opens
  into the full controller with a drag or a tap.
- **Replicas:** presence lives in the process, so all of a profile's
  streams must reach the same replica. With more than one replica the hub
  needs a fan-out between them (PostgreSQL `LISTEN`/`NOTIFY`), which Quay
  does not have yet.

## Assistants on the phone

On Android 16 and later, assistant apps can use Quay through Android's
[AppFunctions](https://developer.android.com/ai/appfunctions): find a title,
play it on the phone or on another device, and control what plays.
`QuayAppFunctions` declares the functions, with descriptions for a language
model that knows nothing of Quay; the AppFunctions compiler turns them into
the metadata Android indexes. Android decides which apps may call them. On
older Android and on TVs the service is disabled.

- **Same logic as the app:** the search is the app's offline one, and a
  series goes on with the episode that Watch now plays. Before choosing, and
  before a search finds nothing, Quay waits up to 3 s for sync, so what was
  watched or added elsewhere counts; up to 10 s for a profile that isn't open,
  which may not have synced for weeks.
- **Whose request it is:** the profile it names, else the one open in Quay,
  else the default, else the only one signed in. If that profile doesn't have
  the device the request names, but exactly one other does, the request is
  for that one, with its history. If it has one but can't reach it, the
  request stays with it, since "the television" doesn't mean someone else's,
  unless that same device is now signed in as the other profile, or the
  request gives the full name of the other's. If this doesn't settle it, the
  error lists the profiles, so the assistant can ask and pass the name. Every
  answer about playback names its profile, and `listDevices` names all
  profiles and whose each device is.
- **A profile that isn't open** used to be out of reach: only the open one
  talked to the server, so with several profiles and none open, no request
  got through, and a television signed in as someone else couldn't be used.
  Now such a profile is lent to the request (`PhoneAuth.lend`): its own token,
  its own database with sync, and its own Connect stream, on which the phone
  shows as a remote that plays nothing. All of it closes when the request
  ends, and whatever asks the server as that profile later is refused. The
  open profile, what it plays on the phone and what Quay shows go on.
  Opening or signing out the lent profile goes first and stops the request,
  since a database must not be open twice. To list all devices, or to find one
  that the request's own profile can't reach, the phone asks for the other
  profiles' devices once, each with its own token.
- **Playing on the phone as another profile** opens that profile in Quay,
  since the player belongs to the open one. This happens once the title is
  found, so a mistaken name changes nothing. A video open on the phone for
  someone else closes for it only if the request names the profile; otherwise
  the answer is an error.
- **"Continue"** means what the profile plays or has paused on any device. A
  player that stands still on the phone gives way to another device that
  plays: the phone may have been offline when it was told to stop. Out of
  view, it gives way to one that is paused as well if that was watched last,
  by when the two positions were saved: the server lets only one device hold
  playback, which may be one that was paused long before. After an episode
  that played to its end, the next one plays, on the same device; that follows
  from what the device reports, since its history may not have synced yet.
- **Small answers:** titles are looked up in the phone's own copy of the
  library, without a request to TMDB. An answer holds a title's Quay ID, name,
  year and kind, season and episode numbers, whether it can be played, the
  profile's own progress, devices, and the names of profiles. It holds no
  plots, people, ratings, artwork, names of episodes or TMDB IDs.
- **On the phone** a background app may not open a window. So a play request
  answers `ready_to_open` with a `PendingIntent` that opens the player, and
  the assistant, which is in front, launches it. If the player already has
  the video, it plays on at once where it can be seen, picture in picture and
  casting included. Behind another app it would be sound alone, so there the
  answer is `ready_to_open` as well.
- **On another device** the request goes through Quay Connect, which needs no
  window. The answer is `playing` once the device reports that the video
  plays, or `requested` after 15 s without such a report. It never plays on
  the phone instead.
- **Devices** are those online in Connect and the TVs they cast to. An
  Apple TV is found while Quay is open on a Mac in the same network; the
  Connect bar need not be open. The first time it shows a code, which Quay on
  the phone asks for. The phone remembers devices for 90 days, so one that is
  off is told apart from one that doesn't exist. A kind of device ("TV")
  means every device of that kind, and the call asks which one if several can
  be reached. Chromecasts that only the
  phone itself finds are left out: Quay looks for them only while its device
  list is on screen, and casts to them from the phone's open player.
- **Errors** use Android's types, and their message starts with a name such as
  `TITLE_NOT_FOUND` or `DEVICE_UNREACHABLE` (`AssistantError`).
- **Knowing when the viewer pauses:** an assistant that steps aside follows
  the player's media session. `PAUSED` means that playback waits for someone
  to resume it. Loading is `BUFFERING`, the end of a film `STOPPED`, and
  closing the player ends the session without a pause before it. While another
  app takes the sound for a moment the session stays `PLAYING` at speed 0.
  While another device plays, the phone has no media session. Before Android
  16 the session behaves as it did without assistants.

## Skip markers

Skip times come from [SkipDB](https://github.com/SkipDB-TV/skipdb):
community-submitted intro, recap, outro and preview times, keyed by IMDb ID
(season and episode for shows). On 2026-12-12 it held 134,000 approved
segments for 3,900 titles (1,900 films, 69,000 episodes), mostly popular
English-language shows, and 60 % of them record the duration of the video
they were timed on.

- **Sync:** the worker queries the live SkipDB API in the background using the
  IMDb ID, episode numbers and runtime of ready videos. It caches the result
  for 30 minutes per lookup and saves matched markers in PostgreSQL.
  Playback history and user information stay in Quay.
- **Matching:** SkipDB picks a segment of each kind for the requested runtime and
  adjusts them for short differences between cuts. For a result SkipDB returns
  as out of range, Quay still checks for a PAL speedup or a runtime difference
  of up to 30 seconds. A match needs a comparable source runtime and timestamps
  within the video.

  The IMDb ID comes from TMDB; seasons and episodes are matched by number,
  which fits all but shows that TMDB and IMDb number differently.
- **In the player:** one button at the end of the timeline's row: "Skip
  intro", "Skip recap", "Skip credits" or "Skip preview" while inside one, and
  "Next episode" with a countdown in an episode's credits. It belongs to the
  HUD, but shows without it for the first 8 seconds, and while the countdown
  runs, at exactly the spot it has in the HUD, so it never moves away from
  the pointer that brings the HUD up. "Autoplay" in the playback settings
  turns the countdown off. The setting belongs to the profile
  (`profiles.autoplay_next`, on by default) and syncs to all its devices.
- **Set by hand:** "SkipDB tools" in the playback settings
  (`profiles.skip_tools`, off by default) puts them beside the time. "Skip
  starts here" (`I`) marks a start and fills in the end: the video's for the
  credits, else as far on as the same skip is long in the nearest episode.
  Without one to go by, "Ends here" (`O`) marks it. Skipping something by
  hand (15 s to 5 min) offers just that as a skip. With both ends known the
  player plays the skip as it will be, from 2 s before it on past its end,
  and again after every change, and shows pictures of what it takes out, so
  nobody saves a skip unseen. Nothing else of the HUD shows meanwhile, and
  the next episode waits.
- **Precedence:** any signed-in user can set or remove a manual skip of each
  kind (`PUT` or `DELETE /v1/videos/{id}/markers/{kind}`), for everyone on
  the server. Manual skips take precedence over SkipDB's; once one is
  removed, the next sync brings SkipDB's back. `/v1/videos/{id}/intro` does
  the same for the intro alone, for apps from before the other kinds.
- **Contributing:** `POST /v1/videos/{id}/markers/{kind}/contribution` sends a
  manual skip to SkipDB with the title's IMDb ID, the episode's numbers and
  the video's duration, and nothing about who watches. It needs an API key
  of a SkipDB account (`QUAY_SKIPDB_KEY`); without one the apps leave
  "Contribute" out (`skipContributions` in `/v1/client-config`). SkipDB takes
  it at once or after a moderator looked at it, or says why it doesn't.
- **Licence:** the data is ODbL 1.0; the apps' About screen credits SkipDB.
  Its "service provider reciprocity" applies to public services, which Quay
  is not, and read-only use to show skip times is exempt anyway. What is
  contributed becomes part of the data under the same licence.

## Cast

TMDB has the cast of every film, show and episode, with character names and
photos; Quay stores it with the title, under the same refresh and 6-month
rule as the rest.

- **Films:** `credits` (cast in billing order, director, writers).
- **Shows:** `aggregate_credits` (everyone across all seasons, with the number
  of episodes), and per episode its `credits` (regulars of that season and
  guest stars), fetched with the season.
- **In the apps:** the cast row on a title, and when paused, the people of
  that episode or film: photo, name, character. A person opens what of
  theirs is in the library, plus their TMDB filmography to add more.

## Reviews

What TMDB's members wrote about a film or a show, on its page in every app: a
row of cards with the author, the date, their rating if they gave one and how
the review starts. A card opens the whole review, with the way to the original
(on a TV, a QR code for the phone). Profiles don't write reviews in Quay.

- **Strangers' text:** it is drawn as plain text, so Markdown, HTML and links
  in it do nothing.
- **Spoilers:** TMDB doesn't mark them. The row says that reviews may contain
  some, and a review whose author mentions spoilers (other than to promise
  there are none) shows none of its text until it is opened.
- **On their own:** the page doesn't wait for reviews. One line says when there
  are none, or that they didn't load, with a Retry.

## Metadata

TMDB, fetched on demand and refreshed daily, with its missing episodes from
TheTVDB: [metadata.md](metadata.md).

## Sync

PowerSync replicates PostgreSQL into a SQLite database in every app, so the
apps work offline and react to every change at once: the UI observes local
queries (`watch()`), and a change made on any device or by the worker shows
up everywhere within a second.

- **What every profile gets:** the whole library (titles, seasons,
  episodes, ready videos with their tracks and markers, people and credits),
  a few MB, plus its own profile, progress and tokens. Sync rules live in
  `sync/` next to the migrations.
- **Offline-capable writes:** watch progress (`progress`) writes locally and
  goes through PowerSync's upload queue (`POST /v1/sync/upload`) when online.
  Quay enforces the profile from the bearer token, preserves client row IDs,
  validates invariants, and writes it; the result replicates back through sync
  so progress made offline arrives once the device reconnects.
- **Online-only RPCs:** TMDB search, adding or removing a title, deleting a
  video, manual skip marker edits, starting playback, uploads, token
  management, and sign-in go directly to the HTTP API; catalog and marker
  mutations replicate back to all apps via PowerSync. The apps indicate offline
  state cleanly instead of failing silently.
- **Service:** PowerSync runs as one replication process and stateless API
  replicas; its bucket storage is a schema in the same PostgreSQL. It needs
  logical replication (`wal_level=logical`, a replication slot capped with
  `max_slot_wal_keep_size`).

## Clients

Kotlin Multiplatform with Compose Multiplatform for all UI, on the newest
libraries: Material 3 adaptive (navigation suite, list-detail panes, window
size classes), Navigation 3, Compose resources, Ktor, kotlinx.serialization,
PowerSync's Kotlin SDK. The Android phone app comes first, then Android TV
and macOS.

- **Phone and Mac** share adaptive screens; **Android TV** gets its own
  10-foot screens with D-pad focus, built from the same components and view
  models.
- **Samsung TVs** run the browser app in TV mode: a small Tizen package
  opens the hosted web app, which then takes D-pad focus, the remote's Back
  and media keys, and 10-foot sizing, reusing the shared screens (see
  [samsung-tv.md](samsung-tv.md)).
- **Look:** modelled closely on the Google TV app: dark, content first,
  artwork carries the colour.
  - *Home* opens on a full-bleed hero carousel (backdrop fading into the
    surface, the title's logo instead of text, one line of metadata, Play
    or Resume), with filter chips under it (All, Films, Shows). Below it,
    horizontal rows: Continue watching (landscape stills with a progress
    bar), Next up, Recently added, then poster rows per genre.
  - *A title* opens with the same full-bleed backdrop and logo, a metadata
    line (year · runtime or seasons · genres · age rating), a large filled
    Play/Resume button with tonal icon buttons beside it (download, watched,
    cast), the overview, a season selector as chips, episodes as rows with
    still, number, title, runtime and progress, and the cast as round
    photos.
  - Colour: a near-black surface and Material 3 tonal colours, with
    accents taken from the backdrop on detail screens (Material's
    content-based dynamic colour). Motion: shared-element transitions from
    a card to its detail screen, and the hero crossfading.
  - Type: **Google Sans** (OFL 1.1, variable weight, optical size and
    grade), bundled unmodified in `core/ui` with its licence, upright only.
    The name is used only for the font, never for anything of Quay's.
- **Navigation** has four destinations: Home (continue watching, next up,
  recently added, the library), Search (the library offline, TMDB to add
  titles when online), Downloads, and Account ("Who's watching?", with
  the settings behind its button at the top). Below 600dp wide (a phone held upright) they are a bottom
  navigation bar. Wider, on every platform (phones in landscape, tablets,
  the Mac, the browser), they are one side rail: main destinations at the
  top, Account pinned to the bottom when at least 160dp would open up above
  it, otherwise every item centred as one group (a phone in landscape). The
  rail has no surface: pages draw under it to the window's edge, rows
  scroll under it, and an eased scrim from the page background keeps its
  icons and labels readable (WCAG 3:1 and 4.5:1 over white). Its items sit
  inside the safe area, past a display cutout and between the system bars,
  while the scrim and the pages run under the cutout to the physical edge.
  Pages start their content beside the rail through `LocalPagePadding`.
- **Coming back after a restart:** each app keeps, per server and profile
  and on the device only (SharedPreferences, a file in the Mac's
  Application Support, `localStorage`), its open pages, how far each is
  scrolled (and the key of the row at the top), the season and search on
  them, the item focused on a TV, and the open player's video, position and
  whether it played (`UiStateKeeper`). It saves on every navigation, once a
  scroll settles, every few seconds while a video plays, at once on play
  and pause, and on the way down, when it also notes the time it went down
  (Android: the last activity stopping; the Mac: the window closing and
  again the JVM shutdown hook for the fleet's SIGTERM; the browser:
  `pagehide`). Writes are numbered so a save that overlaps the shutdown
  hook never replaces what the hook wrote. On launch the pages and the
  player come back; the player plays on by itself only if it was playing
  and the app went down at most a minute ago (the fleet's update restart),
  and otherwise, or with no exit on record (a crash), opens paused where it
  was. A title or video gone since (or that the server says is gone) is
  left out; state that can't be read, or that another version wrote, is
  ignored and the app opens on Home. Downloads note on disk that they are
  wanted as they are queued and carry on after a restart from wherever
  they waited; ones that failed or were removed stay so.
- **Playback:** Media3 ExoPlayer on Android (HLS, surround passthrough,
  picture-in-picture); on macOS AVPlayer through Nucleus's media player
  (`VideoPlayerSurface`, zero-copy GPU video), since Compose Desktop has
  none.
- **The Mac app is built on [Nucleus](https://nucleusframework.dev/en/)**:
  `nucleusApplication` with its native (Tao, no AWT) window runtime and the
  system title bar, `quay://` deep links for sign-in, Now Playing and media
  keys, and Nucleus's Gradle plugin for packaging an arm64 DMG. It starts on
  the JVM; Nucleus's GraalVM native image (faster start, a third of the
  memory) is worth trying once PowerSync's native SQLite works in it.
  Updates come from the release pins, not Nucleus's updater.
- **The browser app** (`client/app/web`) is the same shared UI compiled to
  Kotlin/Wasm and served by `quay server` at the site root (`QUAY_WEB_DIR`,
  baked into the image). It signs in through the same OIDC flow with the
  server root as its return address, keeps its PowerSync database in the
  browser (PowerSync's SQLite web worker, OPFS or IndexedDB) and plays videos
  in an HTML `<video>` over the canvas (hls.js wherever the browser has Media
  Source Extensions, native HLS elsewhere). It streams only: no downloads, no hero previews.
- **Downloads** (Android first): Media3's DownloadManager fetches the
  original rendition with every audio and subtitle track into app-private
  storage. A data source puts a fresh stream token into each request, so a
  download outlives the token it started with. Downloads are deleted when
  their profile signs out or the server rejects its session.
- **Casting** works like YouTube's: on a Google TV or Android TV with the
  Quay app, casting opens that app (Cast Connect); on any other Cast device
  a small web receiver page served by Quay (`/cast/`, the Cast framework's
  standard player) plays the stream. Both report position back, and skip
  intro and next episode work from the phone. This needs a Cast application
  ID (Google Cast SDK Developer Console, a one-off $5) with the TV app's
  package name; since the TV app is not installed from Google Play, each TV
  is registered there by its Cast serial number.
- **Empty slots:** seasons list every episode and dim the ones without a
  video; library grids show titles with at least one video, with a filter
  for the rest.
- **Languages:** the UI is written in English as Compose resources
  (`client/core/ui/.../values/strings.xml`); translations come at runtime from
  Schmäh (`-PschmaehUrl`, project `quay`, channel `stable`) through its
  Kotlin SDK, and are cached for offline use. Schmäh's Gradle plugin turns
  `strings.xml` into a catalog whose digest is compiled into the app. Screens
  read strings through `quayString(Res.string.x)`. After editing the resources,
  run `./gradlew :core:ui:updateSchmaehCatalog` from `client` and commit the
  root `catalog.json` with the change. CI checks the catalog against the app's
  and runs Detekt's `UntranslatedText` rule on UI text and accessibility labels.
  Schmäh reads the catalog from `main` every 15 minutes. A reviewer translates
  and publishes it in Schmäh's workspace without an app rebuild.
  Each device picks its language in the settings (or follows the system), stored
  per device. `LanguageMapping` (`client/core/ui/.../i18n/AppLanguage.kt`)
  is the one place that maps that BCP 47 tag to Schmäh's locale, the
  `de`/`en` key of catalog text, and the TMDB `language` the API forwards.
  Schmäh's SDK has no browser (wasmJs) build yet, so the web app shows the
  English strings while still following the chosen language for catalog
  text.
- **Releases:** GitHub Actions publishes the signed Android APK (phone and
  TV) and the arm64 macOS DMG as a GitHub release each night, and after a push
  to `main` that a [native update](../README.md#native-updates) cannot deliver.
## Repository and builds

```
api/                    openapi.yaml: generated HTTP contract (Go Huma -> Kotlin SDK, downloader)
sync/                   PowerSync edition 3 sync streams (sync-config.yaml), what the apps read of them
                        (local-tables.yaml)
docs/                   design.md, data-layer.md, metadata.md
server/                 Go module, one binary `quay` (server | worker | migrate | openapi)
  cmd/quay/
  cmd/schemagen/        introspects migrated Postgres 18 + sync/*.yaml -> PowerSync schema & Room tables
  internal/
    api/                Huma v2 router, bearer auth, RFC 9457 Problem Details, OpenAPI export & /docs
    auth/               OIDC client, PKCE and TV pairing, sessions and API tokens, stream HMACs, PowerSync JWTs
    catalog/            titles, seasons, episodes, people, credits; adding and refreshing
    config/             QUAY_* environment, per role
    media/              worker: ffprobe, packaging plan, ffmpeg, OCR, HLS output
    model/              shared domain value types (sqlc + Huma)
    s3/                 multipart uploads, internal range reads, stream proxy
    skipdb/             live marker sync and matching, contributions
    store/              pgx pool, sqlc queries, job queue and leases, LISTEN/NOTIFY, advisory-lock leader
      migrations/       SQL, embedded, applied with goose under an advisory lock (linted with squawk)
      sqlcgen/          generated type-safe query code from sqlc
      storetest/        ephemeral PostgreSQL 18 cluster helper for integration tests
    sync/               PowerSync write endpoint
    tmdb/               TMDB client
    tvdb/               TheTVDB client, for the episodes TMDB lacks
client/                 Gradle root (wrapper, gradle/libs.versions.toml)
  build-logic/          included build: convention plugins quay.kmp.library, quay.cmp.library,
                        quay.android.library, quay.android.application, quay.lint
  core/api/             KMP: Ktor client generated from api/openapi.yaml (OpenAPI Generator), chunked uploader
  core/data/            KMP: generated PowerSync schema + Room tables, per-profile database, upload connector,
                        offline-first repositories, profiles and token storage
  core/player/          KMP + CMP: player controller and surface (Media3, downloads, Cast, PiP on Android;
                        AVPlayer on macOS)
  core/ui/              KMP + CMP: Material 3 theme, Google Sans (OFL 1.1), shared components, English strings
  ui/shared/            KMP + CMP: view models, Koin graph, Navigation 3, adaptive phone and Mac screens
  ui/tv/                Android library: 10-foot screens (Compose for TV), reusing ui/shared's view models
  app/shared/           KMP + CMP: everything of the Android app that an update can change (activities, player,
                        services), and what starts the updates of both apps
  app/android/          Android app (not KMP, as AGP 9 requires): manifest, icons, signing; one APK
  app/desktop/          macOS app (Nucleus 3.0): Tao window, quay:// links, Now Playing, arm64 DMG
.github/workflows/      server: Postgres 18 tests, golangci-lint, squawk, drift check, GHCR image;
                        client: Spotless, Detekt, KMP tests, APK and macOS DMG
```

- **Server:** Go standard library `net/http` with Huma v2 (code-first OpenAPI
  3.1, live `/docs`, RFC 9457 Problem Details), `pgx` + `sqlc`, `goose` +
  `squawk`, `golangci-lint` v2, `go-oidc`, `minio-go`. The image is Debian slim
  with `ffmpeg` and `tesseract` (German and English language data, more as
  needed); server and worker share it.
- **Client:** Kotlin, Compose Multiplatform, AGP 9 with the
  `com.android.kotlin.multiplatform.library` plugin for KMP modules, Android
  and `jvm()` targets. Navigation 3 and Material 3 adaptive come from
  JetBrains' multiplatform builds (`org.jetbrains.androidx.navigation3`,
  `org.jetbrains.compose.material3.adaptive`); the plain AndroidX artifacts
  have only JVM stubs and would break the Mac app. Versions live only in the
  version catalog.
- **Single-source schemas:** PostgreSQL migrations and the two files in `sync/`
  are the sole hand-written schema sources; `cmd/schemagen` introspects a live
  migrated Postgres 18 catalog and generates `GeneratedPowerSyncSchema.kt` as
  well as Room's entities and the SQL that fills them. CI fails on any drift. See
  [data-layer.md](data-layer.md).
- **Updates:** installed Android and macOS releases are built with
  [Overdub](https://github.com/BierDav/overdub), which replaces functions of
  the app without a new install. It can only change multiplatform modules, and
  only if every module above them has it too. So the Android app's code is in
  `app/shared` and not in `app/android`. `core/api` and `core/data` stay out:
  the generated client is large, and the database belongs to one release.
  `ui/tv` stays an Android library because Samsung TVs build its sources, so
  Overdub builds compile those within `app/shared`. Development builds, tests
  and the web app leave Overdub out, which a Gradle property starting with
  `overdub.` turns on.
- **Images** are built by GitHub Actions and pushed to
  `ghcr.io/bierdav/quay` as public packages. They contain no configuration:
  every hostname, client secret and S3 credential comes from the
  environment.
- **Deployment** (two Deployments, PowerSync, Service, Ingress, secrets,
  database role, bucket) lives with the deployment, not here.
- **Rollout:** a push to `main` is a release. The deployment follows the
  image's `main` tag and rolls each new one out without asking: the server
  with its migrations, then the sync rules, then the workers, and last the
  converter outside the cluster, which moves to the version
  `/v1/client-config` reports. The version before runs beside the new
  database until its turn, so a migration must leave it working; drop a
  column only once no running version reads it.

## Statelessness and high availability

Every replica of `quay server` and `quay worker` is interchangeable and
keeps nothing between requests; all state is in PostgreSQL and S3, so both
scale and fail over by replica count alone.

- **Sign-in state** (OIDC `state` and nonce, one-time app codes, TV
  pairings) is rows in PostgreSQL with an expiry, never process memory, so
  the callback may land on a different replica than the login.
- **Sessions and API tokens** are looked up by hash in PostgreSQL; stream
  tokens are HMACs every replica can check with the shared key.
- **Uploads** go chunk by chunk into S3, one object per chunk, so each
  chunk may reach a different replica, and a worker on any node can read
  each chunk as soon as it is stored.
- **Jobs** are claimed with `FOR UPDATE SKIP LOCKED` and leases; periodic
  tasks (SkipDB sync, expiring rows and abandoned uploads) run on whichever
  replica holds a PostgreSQL advisory lock. The server refreshes the metadata.
- **Live updates:** PostgreSQL logical replication feeds PowerSync, which
  streams catalog and progress changes directly to all connected apps;
  PostgreSQL `LISTEN`/`NOTIFY` wakes `quay worker` replicas when new upload
  jobs are queued.
- **Workers** package one queued video each at a time, plus one upload
  still arriving ([Packaging while it uploads](#upload-and-packaging)), so
  replicas on several nodes package several at once; every role does both. The
  720p rendition of fragmented uploads takes either place. Archiving, restoring, evicting, making
  thumbnails and the SkipDB sync run only in the single `all` worker ([Archive](#archive));
  `package` workers only package and delete scheduled S3 objects (a second
  delete changes nothing).
- **Scratch** of a worker is an `emptyDir`: losing it only restarts the job.
  Each job packages into a directory of its own there.

## Configuration

| Variable | Meaning |
| --- | --- |
| `QUAY_PUBLIC_URL` | the URL apps and browsers reach |
| `QUAY_DATABASE_URL` | PostgreSQL connection |
| `QUAY_OIDC_ISSUER`, `QUAY_OIDC_CLIENT_ID`, `QUAY_OIDC_CLIENT_SECRET`, `QUAY_OIDC_ROLE` | sign-in (`QUAY_OIDC_ROLE` defaults to `media`) |
| `QUAY_S3_ENDPOINT`, `QUAY_S3_BUCKET`, `QUAY_S3_ACCESS_KEY`, `QUAY_S3_SECRET_KEY` | video storage |
| `QUAY_STORAGE_LIMIT` | server and worker: the most S3 may hold; refuses uploads and holds back conversions that do not fit (thumbnails and files awaiting deletion come on top) |
| `QUAY_CACHE_LIMIT` | worker, with the archive: the most the archived packages in S3 may take (default: `QUAY_STORAGE_LIMIT`) |
| `QUAY_DRIVE_CLIENT_ID`, `QUAY_DRIVE_CLIENT_SECRET`, `QUAY_DRIVE_REFRESH_TOKEN`, `QUAY_DRIVE_FOLDER_ID` | archive on Google Drive (all or none; server and worker) |
| `QUAY_SCRATCH_DIR` | worker: packaging output before it goes to S3 |
| `QUAY_WORKER_ROLE` | worker: `all` (default; packages, archives, restores, evicts, makes thumbnails and syncs SkipDB; one replica only), `package` (packages only; any number) or `convert` (only converts finished uploads to HEVC); other values stop the worker at startup |
| `QUAY_VAAPI_DEVICE` | worker with the `convert` role: the graphics chip to encode on, such as `/dev/dri/renderD128`; without it, the processor encodes |
| `QUAY_STREAM_KEY` | HMAC key for stream tokens |
| `QUAY_JWT_KEY` | Ed25519 key that signs PowerSync's JWTs |
| `QUAY_TMDB_TOKEN` | TMDB API read access token |
| `QUAY_TVDB_KEY` | server: API key for TheTVDB, for the episodes TMDB lacks; without one they stay missing ([metadata.md](metadata.md#gaps-in-tmdbs-episodes)) |
| `QUAY_SKIPDB_KEY` | server: API key of a SkipDB account, for contributing skips; without one they can't be ([Skip markers](#skip-markers)) |
| `QUAY_SENTRY_DSN`, `QUAY_SENTRY_ANDROID_DSN`, `QUAY_SENTRY_MACOS_DSN`, `QUAY_SENTRY_WEB_DSN`, `QUAY_SENTRY_TIZEN_DSN`, `QUAY_SENTRY_TIZEN_NO_REPLAYS`, `QUAY_SENTRY_ENVIRONMENT` | where the server and the apps report; nowhere by default ([telemetry.md](telemetry.md)) |
| `QUAY_TRUSTED_PROXIES` | reverse proxies whose `X-Forwarded-For` names the client, as addresses or CIDRs; none by default. Behind Traefik on the host network: the node ranges, e.g. `10.240.0.0/16,10.250.0.0/16` |

## Leaving Jellyfin

Quay starts empty; nothing is imported. The downloader uploads to Quay
instead of copying into the old library. Quay optionally syncs watched
episodes with SerienStream for the associated profile ([watch-sync.md](watch-sync.md)).
The old server is retired once
every device uses the Quay apps.
