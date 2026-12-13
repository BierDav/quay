# Quay

A small, private media server for films and shows, with its own apps for
Android, Android TV and macOS.

Quay keeps the metadata (from TMDB) in PostgreSQL and one web-ready copy of
each video (HLS, fMP4) in S3. Everyone signs in through OpenID Connect; there
are no local accounts and no anonymous access. Nothing is transcoded while
playing: a video is remuxed once, when it is uploaded.

**Status:** design. Nothing runs yet.

| | |
| --- | --- |
| [docs/design.md](docs/design.md) | data model, API, sign-in, upload and packaging, playback, clients |
| [docs/metadata.md](docs/metadata.md) | metadata sources compared; why TMDB, fetched on demand |
| [api/openapi.yaml](api/openapi.yaml) | the API contract between server and clients |

## Layout

```
api/       OpenAPI contract
server/    Go server (planned)
client/    Kotlin Multiplatform core, Android app, macOS app (planned)
docs/      design
```

## Metadata

This product uses the TMDB API but is not endorsed or certified by
[TMDB](https://www.themoviedb.org/).
