# Design

Quay is a private media server for films and shows. It keeps metadata in
PostgreSQL, keeps one streamable copy of each video in S3, and serves both to
its own apps. It does nothing else: no transcoding while playing, no plugins,
no local accounts, no music or photos.

```
                       ┌──────────── Quay (Go, one binary) ─────────────┐
 Android / TV / macOS ─┤ /v1 API  ── PostgreSQL (titles, profiles, ...) │
   (KMP core)          │ /stream  ── S3 (HLS: playlists, fMP4 segments) │── S3, cluster-internal only
 downloader (API token)┤ /v1/uploads ─► scratch ─► ffmpeg ─► S3        │
                       │ /auth    ── OIDC provider (sign-in)            │
                       └─────────── TMDB (metadata, on demand) ─────────┘
```

## Data model

PostgreSQL 18; IDs are `uuidv7()`. Localised text is `jsonb` keyed by
language (`{"de": "...", "en": "..."}`); clients pick the user's language
and fall back to the other, then to the original title.

| Table | Columns (abridged) | Notes |
| --- | --- | --- |
| `titles` | `id`, `kind` (`movie`/`show`), `tmdb_id`, `imdb_id`, `original_title`, `original_language`, `name`, `overview`, `tagline`, `genres`, `year`, `runtime_minutes`, `poster`, `backdrop`, `logo`, `status` (ended, returning), `fetched_at`, `added_at` | unique `(kind, tmdb_id)`. Only titles somebody added. |
| `seasons` | `id`, `title_id`, `number`, `name`, `overview`, `poster`, `air_date` | season 0 holds specials |
| `episodes` | `id`, `season_id`, `title_id`, `number`, `name`, `overview`, `still`, `air_date`, `runtime_minutes` | unique `(season_id, number)` |
| `videos` | `id`, `title_id`, `episode_id` (null for films), `state` (`uploading`, `packaging`, `ready`, `failed`), `size_bytes`, `received_bytes`, `duration_seconds`, `video` (codec, width, height, HDR), `audio` and `subtitles` (tracks with language), `error`, `uploaded_by`, `created_at` | at most one `ready` video per slot; a new one replaces the old once it is ready |
| `markers` | `video_id`, `kind` (`intro`, `recap`, `credits`, `preview`), `start_seconds`, `end_seconds`, `source` (`fingerprint`, `community`, `manual`) | per video, since timings differ between releases ([Skip markers](#skip-markers)) |
| `people` | `id`, `tmdb_id`, `name`, `profile_image`, `fetched_at` | only people credited in the library |
| `credits` | `person_id`, `title_id`, `episode_id` (null: whole film or show), `character`, `kind` (`cast`, `guest`, `director`, `writer`), `order` | from TMDB with the title ([Cast](#cast)) |
| `fingerprints` | `video_id`, `start_seconds`, `end_seconds`, `data` (Chromaprint) | audio of an episode's first and last minutes, for finding intros and outros |
| `profiles` | `id`, `oidc_subject` (unique), `username`, `display_name`, `created_at` | one per QuickMe account, created on first sign-in |
| `tokens` | `id`, `profile_id`, `kind` (`session`, `api`), `name`, `hash` (SHA-256), `created_at`, `last_used_at`, `expires_at` | sessions of the apps and API tokens, revocable |
| `progress` | `profile_id`, `title_id`, `episode_id` (null for films), `position_seconds`, `duration_seconds`, `watched`, `updated_at` | unique `(profile_id, title_id, episode_id)` `NULLS NOT DISTINCT` |

A *slot* is a film (`title_id`) or an episode (`episode_id`). Slots come from
TMDB and exist with or without a video; videos fill them. Progress belongs to
the slot, not the video, so it survives replacing or deleting the video.
Deleting a title from the library is refused while any of its slots has a
video.

## API

The contract is [`api/openapi.yaml`](../api/openapi.yaml) (OpenAPI 3.1). The
server's types and handler interface and the KMP client's models and calls
are generated from it; CI fails when generated code is out of date.

| Area | Endpoints |
| --- | --- |
| Sign-in | `GET /auth/login`, `GET /auth/callback` (browser), `POST /v1/auth/pairings`, `GET /pair` (browser), `POST /v1/auth/token`, `DELETE /v1/auth/session` |
| Profile | `GET /v1/me`, `GET`/`POST /v1/me/tokens`, `DELETE /v1/me/tokens/{id}` |
| Catalogue | `GET /v1/home` (continue watching, next up, recently added), `GET /v1/search` (TMDB), `POST /v1/titles` (add by TMDB or IMDb ID), `GET /v1/titles`, `GET`/`DELETE /v1/titles/{id}`, `GET /v1/titles/{id}/seasons/{number}` |
| Videos | `POST /v1/uploads`, `HEAD`/`PATCH /v1/uploads/{id}`, `GET`/`DELETE /v1/videos/{id}`, `POST /v1/videos/{id}/playback`, `PUT /v1/videos/{id}/markers` |
| People | `GET /v1/people/{id}` (in the library and on TMDB) |
| Progress | `GET /v1/progress?since=`, `PUT /v1/progress` (one or many) |
| Streaming | `GET /stream/{token}/{file}` |

Every endpoint needs a bearer token except `/healthz`, the browser sign-in
pages and `POST /v1/auth/token`. Lists use cursor pagination. Errors are
`application/problem+json`.

## Sign-in

Quay is a confidential OIDC client of QuickMe Logto ("Quay", traditional web
app) and issues its own opaque bearer tokens. The apps never talk to Logto
directly, so phones, TVs, the Mac and the downloader all end up with the same
kind of token, and signing out a device is deleting a row.

- **Phone and Mac:** the app opens `/auth/login?redirect_uri=quay://auth&code_challenge=…`
  in Custom Tabs or `ASWebAuthenticationSession`. Quay sends the browser
  through Logto, finds or creates the profile from the `sub` claim, and
  redirects to `quay://auth?code=…`. The app exchanges the one-time code and
  its PKCE verifier at `POST /v1/auth/token` for a session token.
- **TV:** the TV calls `POST /v1/auth/pairings` and shows a short code and a
  QR code for `/pair?code=…`. Opened on a phone, the page signs in through
  Logto and asks to confirm "Sign in on the TV?". The TV polls
  `POST /v1/auth/token` with its device code (RFC 8628 style) and gets a
  session token.
- **Who may sign in:** an account needs the Logto role `media` (the `roles`
  claim, checked at every sign-in). Without it the sign-in is refused and no
  profile is created.
- **Sessions** expire after 60 days without use. Removing the role does not
  end existing sessions; `DELETE /v1/me/tokens/{id}` (or the database) does.
- **API tokens** (for the downloader) are created by a signed-in profile,
  shown once, stored only as a hash and act as that profile: what the
  downloader marks watched is that profile's progress. They start with
  `quay_` so secret scanners recognise them.

## Upload and packaging

```
uploader ── POST /v1/uploads {titleId, episodeId?, fileName, size}
         ── PATCH /v1/uploads/{id} (Upload-Offset, chunks; HEAD to resume)
                                │ local scratch (one file)
                                ▼
           ffprobe ─► plan ─► ffmpeg (remux) ─► HLS in scratch ─► S3 videos/<video id>/
                                                              └─► videos.state = ready,
                                                                  older video of the slot deleted
```

- **Upload:** resumable, in the style of tus: the server keeps the received
  size; a client that lost the connection asks with `HEAD` and goes on from
  there. A restart of Quay fails unfinished uploads, and the client starts
  them again. Quay refuses an upload that would take the library past its
  storage limit (`QUAY_STORAGE_LIMIT`, summed from `videos.size_bytes`).
- **Packaging** runs in the same process, one job at a time (rows claimed
  with `FOR UPDATE SKIP LOCKED`), so a 4K remux does not starve the API.
  The plan per stream:
  - video H.264 or HEVC: copied (HEVC tagged `hvc1` for Apple); anything
    else is encoded to H.264 (`libx264 -crf 20`), which should be rare;
  - audio AAC: copied; AC-3, E-AC-3, DTS, and the rest: encoded to AAC,
    keeping the channel layout. Every audio track is kept as an HLS
    alternate rendition with its language;
  - text subtitles (SRT, ASS, mov_text): WebVTT renditions; picture
    subtitles (PGS, VobSub) are dropped and listed in `videos.error` as a
    warning.
- **Output:** HLS v7, fMP4 segments of about 6 s, a VOD playlist per
  rendition and `master.m3u8`, all with relative URIs. The original is
  deleted once the package is in S3. Nothing is ever encoded while playing.
- **Markers:** after packaging, the audio fingerprints and skip markers
  are computed ([Skip markers](#skip-markers)).
- **Delete:** `DELETE /v1/videos/{id}` removes the S3 prefix and the row;
  the slot stays.

## Playback

S3 is never reachable from outside, so Quay serves the files itself.

1. The app calls `POST /v1/videos/{id}/playback` and gets
   `/stream/<token>/master.m3u8` and the saved position.
2. The token is an HMAC over video, profile and expiry (12 h), so the
   stream URL works in any player without custom headers (ExoPlayer,
   AVPlayer, a cast receiver), and the relative URIs in the playlists carry
   it to every segment.
3. `/stream/<token>/<file>` checks the token and streams
   `videos/<video id>/<file>` from S3 with `Range` support and
   `Cache-Control: private`.
4. The app reports progress every 10 s and on pause and stop
   (`PUT /v1/progress`). Past 90 %, or once in the credits, a slot counts as
   watched.

A leaked stream URL gives access to that one video until it expires; every
other route needs a token that only a QuickMe sign-in or the owner can
create.

## Skip markers

No outside source has timings that fit our files. Timings depend on the
release: a German broadcast recording, a streaming rip and a Blu-ray of the
same episode can differ by seconds, and PAL sources run 4 % faster. So Quay
finds the markers itself, after packaging, and uses community databases
only where that cannot work.

- **Intros and outros of shows: audio fingerprints.** Packaging stores a
  Chromaprint fingerprint of the first 10 and the last 5 minutes of every
  episode (`fpcalc`, a few seconds of CPU per episode). The longest stretch
  of 15 s to 2 min that two episodes of a season share near the start is the
  intro; near the end, the outro. A new episode is compared with the ones
  already there, so its markers exist as soon as it can be played, from the
  second episode of a season on. This is the method of Jellyfin's Intro
  Skipper and of Plex.
- **Recaps and previews:** a stretch between the start and the intro that
  differs from episode to episode is a recap ("Previously on");
  after the outro, a preview.
- **Credits of films** (and of a show's first episode): no other episode to
  compare with. Quay asks the community databases, keyed by IMDb ID, and
  takes a timing only when the duration they recorded is within 2 s of ours:
  [IntroDB](https://introdb.app/) (reads without a key, daily dump),
  [SkipDB](https://github.com/SkipDB-TV/skipdb) (ODbL, 4 MB daily dump,
  shifts by the difference in duration) and
  [TheIntroDB](https://theintrodb.org/) (TVDB, TMDB or IMDb ID, rate
  limited). Failing that, the start of the last long run of near-black
  frames in the final 12 % (`blackdetect`) marks the credits.
- **Corrections:** any signed-in user can set or remove a marker in the
  player (`PUT /v1/videos/{id}/markers`). A `manual` marker is never
  overwritten.
- **In the player:** "Skip intro" or "Skip recap" while inside one; at the
  credits of an episode, "Next episode" with a countdown, and of a film, the
  credits count as the end (watched).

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

This is what Netflix shows: everyone in the episode, not who is on screen at
the moment. Prime Video's X-Ray ("in this scene") comes from IMDb's own
scene-by-scene tagging, which nobody publishes. It could be computed: sample
one frame per second, detect faces, and match them against the cast's TMDB
photos (ArcFace embeddings). That takes a few minutes of CPU per episode,
a model runtime the server otherwise does not need, and misses people in the
dark, in profile or decades younger than their photos. If wanted, it would be
a separate, optional worker image that claims jobs from PostgreSQL and fills
an `appearances (video_id, person_id, start, end)` table; the API and apps
would not change shape.

## Metadata

TMDB, fetched on demand and refreshed daily: [metadata.md](metadata.md).

## Clients

Kotlin Multiplatform for everything that is not UI; the UI is written twice.

| Module | Contents |
| --- | --- |
| `client/shared` (KMP: Android, macOS arm64) | generated API client (Ktor, kotlinx.serialization), sign-in and token storage (Android Keystore, macOS Keychain), repositories with a small cache, player state (resume, progress reports, next episode), image URLs |
| `client/android` | one app for phone (Compose, Material 3) and TV (Compose for TV), Media3 ExoPlayer for HLS; the launcher picks the UI |
| `client/macos` | SwiftUI app with AVPlayer, using `shared` as an XCFramework |

## Repository and builds

```
api/openapi.yaml       the contract
server/                Go module: cmd/quay, internal/{api,auth,catalog,tmdb,media,store}
client/                Gradle: shared/, android/; macos/ (Xcode project)
docs/
.github/workflows/     server: test, image to GHCR; client: build
```

- **Server:** Go standard library HTTP routing, `pgx`, `oapi-codegen`,
  `go-oidc`, `minio-go`; migrations are embedded SQL files applied at start.
  The image is distroless plus static `ffmpeg`/`ffprobe`.
- **Images** are built by GitHub Actions and pushed to
  `ghcr.io/bierdav/quay` as public packages, so the cluster pulls them
  without credentials. They contain no configuration: every hostname, client
  secret and S3 credential comes from the environment.
- **Deployment** (Deployment, Service, Ingress, secrets, database role,
  bucket) lives in the cluster's own GitOps repository, not here.

## Configuration

| Variable | Meaning |
| --- | --- |
| `QUAY_PUBLIC_URL` | the URL apps and browsers reach |
| `QUAY_DATABASE_URL` | PostgreSQL connection |
| `QUAY_OIDC_ISSUER`, `QUAY_OIDC_CLIENT_ID`, `QUAY_OIDC_CLIENT_SECRET`, `QUAY_OIDC_ROLE` | sign-in (`QUAY_OIDC_ROLE` defaults to `media`) |
| `QUAY_S3_ENDPOINT`, `QUAY_S3_BUCKET`, `QUAY_S3_ACCESS_KEY`, `QUAY_S3_SECRET_KEY` | video storage |
| `QUAY_STORAGE_LIMIT` | refuse uploads past this size |
| `QUAY_SCRATCH_DIR` | uploads and packaging |
| `QUAY_STREAM_KEY` | HMAC key for stream tokens |
| `QUAY_TMDB_TOKEN` | TMDB API read access token |

## Leaving Jellyfin

1. Deploy Quay next to Jellyfin.
2. `quay import` (a one-off subcommand) walks the existing library
   (`movies/`, `shows/<Title (Year)>/Season NN/`), matches each title by the
   IMDb ID in its NFO or by name and year, and uploads every file through the
   normal upload API. Watched state comes over from Jellyfin's API through
   the items' TMDB and IMDb IDs.
3. The downloader uploads to Quay instead of copying into the library, and
   syncs watched episodes with `GET`/`PUT /v1/progress` and an API token.
4. Retire Jellyfin once every device uses the Quay apps.
