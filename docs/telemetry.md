# Telemetry

The apps and the server report to a [Sentry](https://sentry.io) of the
operator's choice: bugs, how long streams take to start, every time playback
stalls, and session replays. Without a Sentry nothing is recorded or sent.

## Where it goes

The apps are public and work with any Quay server, so no Sentry project is built
into them. They ask their server (`GET /v1/client-config`, public) and remember
its answer, so the next start reports from its first moment. An app that moves
to another server stops reporting to the first one's Sentry at once.

| Variable | Reports |
| --- | --- |
| `QUAY_SENTRY_DSN` | errors of the server and workers (set it on both) |
| `QUAY_SENTRY_ANDROID_DSN`, `QUAY_SENTRY_MACOS_DSN`, `QUAY_SENTRY_WEB_DSN`, `QUAY_SENTRY_TIZEN_DSN` | the apps (set them on the server). `TIZEN` is the app for Samsung TVs |
| `QUAY_SENTRY_TIZEN_NO_REPLAYS` | `true` has the app for Samsung TVs send no session replays, but all else. An app hears of it when it starts or somebody signs in |
| `QUAY_SENTRY_ENVIRONMENT` | the environment they all report as; `production` by default. Development builds of the apps say `development` |

Each is a project's public DSN. The Sentry needs session replay and application
metrics.

## Playback

`PlaybackMeter` (`client/core/player`) times every wait of a viewing. The
Android player and the shared one (macOS, browser) feed it what they show, so
their numbers compare.

| Metric | Measures |
| --- | --- |
| `playback.startup` | from opening the player to the first picture, in ms. `link_ms` of it went into getting the stream's link from the server |
| `playback.stall` | how long playback stood still after it had started, in ms, from 250 ms on |

Both carry `user.id`, `user.name`, `video.id`, `video.title` and:

- `source`: `stream`, `download`, `preloaded` (the next episode, loaded during
  the credits) or `trailer`
- `outcome`: `played`, `paused`, or `left`: the user gave up waiting
- `failures`: how often the stream failed meanwhile
- `slow`: whether it was bad enough to be an issue too, see below
- `cause` (stalls): `rebuffer` (the stream didn't keep up), `seek`, `track`, or
  `live_edge` (all of a video still uploading had played)
- `position_s` (stalls): where in the video

In Sentry, under Explore → Metrics:

- streams that took over 3 s to start: `playback.startup`, filter `value:>3000`
- one user's stalls: `playback.stall`, filter `user.name:… cause:rebuffer`

A start of 3 s or more, a `rebuffer` of 1 s or more, and a wait of 3 s or more
after a seek also become the issues *Stream was slow to start* and *Playback
stalled*. Their events link to the user's replay. *Playback failed* is an error
that stopped the stream; the player then retries on its own.

Android times playback on a Cast device too. The browser and the Mac don't: there
the receiver plays on its own.

## Samsung TV app

Sentry has no SDK that runs in it, so it has a small one of its own
(`client/app/tizen/clrMain/kotlin/quay/tizen/telemetry`). It sends the playback
metrics and issues above, and errors:

- **An error in a page or in the background**, after which the app goes on
  (level `error`; the mechanism says what caught it). It is reported once per
  run, by its type and place, and at most 20 are.
- **One that ends the app or its start** (level `fatal`): it is written down
  first and sent by the next start. That also holds for the TV host, which has a .NET
  of its own.

Reports wait as files in the app's data folder, in a folder for the Sentry
project they go to: at most 40 of up to 32 KB. When there are too many, playback
goes first and what ended the app last. An error with a longer way to it has
fewer calls. Sending starts 20 seconds after the start, except for what ended
the app or its start the last time, which goes at once: the app may end soon
again. After a failure the next try comes 10 minutes later, but 20 seconds after
the start if it was that first one. The folder exists only while the
server names a Sentry project for the TV; without it nothing is kept, and what
waits for another project is deleted.

The release is `quay-tv@` and the app's version. Every report has the TV's name,
as its owner set it, and its model. Unlike the other apps, it names the profile by
its id alone: `user.name` is missing, and the names of the profiles signed in on
the TV are taken out of every text but a video's title and the TV's name. Two
things can still name a person: a TV that is called after one ("Anna's TV"), and
a [replay](#replays), whose pictures show what the pages show. The account page
shows the names of all profiles on the TV.

What it does not report:

- a crash outside .NET, and on a TV a null dereference in the library: both end
  the app before any of its code runs
- errors that a library keeps to itself, such as those PowerSync only logs, and
  those of a view model's own scope. Home's is the only one, and
  `ReportingLibrary` reports what it reads; a new one needs the same
- a part of a long list, such as the library or the watchlist, that can't be
  read: Paging keeps the error as the list's state, which only the shared pages
  see
- errors of the graphics (Skia, OpenGL) outside `GuardedContent`: the TV only
  shows them
- the last seconds of a replay when the app ends in that moment: its pictures
  wait in memory only
- the last metric when the app ends in that moment, such as a stall of the film
  that was playing: it is written down off the caller's thread

An error is written to the TV's storage before the app goes on, on the thread it
happened on, which can be the one that draws. A page with an error has stopped
by then.

## Server

Everything the server and workers log as an error is an issue, with a panic of
theirs. What fixes itself on the next try is a warning in the log only.

## Replays

A replay records while the user touches, types, scrolls or moves the pointer, and
for 5 seconds after (`ReplayWindow`). The rest is left out, such as the film
someone watches: only the seconds around a touch of the controls show it. A
break of 5 minutes starts a new replay.

- **Android**: Sentry's own recorder.
- **macOS**: Sentry has no recorder for it, so `ReplayRecorder` makes one: a
  picture of the window a second, sent as a web page with one image. Menus and
  dialogs, which Compose draws outside the window's content, are missing.
- **Browser**: Sentry's recorder, given a picture of Compose's canvas a second.
  A browser's first visit has no replay: the page has to know about Sentry before
  it makes the canvas.
- **Samsung TV**: `ReplayRecorder` as on the Mac, with a picture a second at
  most, 540 pixels high. The film isn't in it, because the TV shows it behind the
  app: where it plays, the picture is black. Only the pages of a profile that is
  signed in are recorded, never the screens before, which show the code that signs
  the TV in and the server's address. The TV's keyboard
  isn't in the pictures either, but a text field that shows what was typed is.
  Pieces go from memory to Sentry, at the earliest 20 seconds after the start, and
  are forgotten after three tries. Another profile starts another replay.

A TV has little time to spare while someone scrolls, which is when it records. So
its GPU makes the picture smaller, and the app gets it in small steps, several
frames later (`client/app/tizen/app/library`). If that still holds up a frame by more
than 15 ms three times in a row, the app records no more until its next start.
The metric `replay.capture` says after the first 20 pictures, and once the app has
given up (`stopped`), how long the slowest one held up a frame, in ms.

Text and artwork are not masked. A password field shows dots, and signing in
happens on the identity provider's page.

## Secrets

A stream's URL contains the token that opens it, and errors like to quote URLs.
`redacted` takes these tokens and sign-in codes out of everything reported
(`Redact.kt`, `telemetry.mjs`, `server/internal/telemetry`); change all three
together.

The TV app also takes the values of the API's secret JSON keys (`token`,
`pollToken`, `code`, `codeVerifier`, `password`) and those of `username` and
`displayName` out of errors, since exceptions
may quote an answer, and all that kotlinx.serialization quotes of one
(`SentryEnvelope.kt`). A new secret in the API needs its name there.
