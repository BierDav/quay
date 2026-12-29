# Metadata source

Quay keeps no metadata of its own: titles, seasons, episodes, plots and
artwork come from an outside database. Google TV was the starting point, but
it has no public API, so these were compared (December 2026):

| | TMDB | TheTVDB | IMDb datasets | Wikidata |
| --- | --- | --- | --- | --- |
| Films | yes, very good | yes, weaker | yes | yes, patchy for small titles |
| Shows, seasons, episodes | yes, with episode titles, plots, stills | yes, best for anime and alternative orderings | episode numbers only; no titles per language, no plots | rarely down to episodes |
| German and English | per-language titles, plots, taglines, posters (`language=de-DE`, `translations`) | yes | titles only (`title.akas`, region `DE`) | labels only |
| Artwork | posters, backdrops, logos, stills on a public image CDN | yes | none | few (Commons) |
| Licence for us | free for non-commercial use, attribution (logo and notice), **cache at most 6 months** | paid project licence, or a ~$12/year subscriber PIN | personal and non-commercial use only | CC0 |
| Whole database importable | no: the daily exports hold only IDs, and the cache rule forbids keeping copies | no | yes (daily TSV dumps) | yes (dumps of 100+ GB) |
| IDs to other sources | IMDb, TVDB, Wikidata (`external_ids`, `/find`) | IMDb, TMDB | — | all of them |

## Decision: TMDB, fetched on demand, with TheTVDB for its gaps

- **TMDB is the main source.** It is the only one with plots, artwork and
  episode data in both German and English, it is free for a private,
  non-commercial server, and it maps IMDb and TVDB IDs, so callers that only
  know an IMDb ID (a downloader matching a release) still find the title.
- **TheTVDB fills the gaps in its episode lists** ([below](#gaps-in-tmdbs-episodes)).
- **On demand, not a full import.** A full import is impossible (the exports
  hold only IDs) and pointless: the library holds hundreds of titles, not
  a million. The IMDb and Wikidata dumps could be imported, but give neither
  plots nor artwork, so they would only add a second source to keep in sync.
- **What is stored:** only titles somebody added to the library (by search
  in an app, or by a downloader resolving an IMDb or TMDB ID), with all
  their seasons and episodes, in German and English. Search itself goes
  straight to TMDB through the server and stores nothing.
- **Freshness and the 6-month rule:** the server refetches a show that goes on
  once a day and every other title once a month (`Refresh` in
  `server/internal/catalog`), and a show also when someone opens its page. No
  row is ever older than the limit, and new episodes of running shows appear as
  empty slots by themselves.
- **Images** load directly from TMDB’s CDN at the size each client needs.
  The worker fetches a small thumbnail for each distinct artwork path and
  keeps a 28-character BlurHash. PowerSync delivers completed library previews
  to everyone. Search and recommendation previews go only to the profile
  that received the results. The worker removes them from synced storage
  seven days after the last lookup. Each open library can keep up to 128
  decoded previews in memory until eviction or the end of the session.
  The server also generates private previews for profile photos on the HTTPS
  origin of the configured OIDC issuer. It declines redirects and other hosts.
  `/v1/me` returns the preview with the photo's URL. Each app keeps both beside
  the profile's session, so the profile picker can show them while no profile
  is open.
  Clients start loading the full image immediately, even when a preview has
  yet to arrive. Transparent wordmarks keep their existing treatment because
  BlurHash cannot represent transparency.
- **Reviews** are read on demand and never stored, only kept in the server's
  memory for half an hour like every TMDB list. TMDB's members write them,
  mostly in English: a title's page gets the newest 20, the ones in the
  viewer's language first and English ones after. TMDB's terms forbid
  derivatives, so the text shows as its author wrote it, Markdown and all,
  and each review links to its page on TMDB.
- **Attribution:** the settings of every app name TMDB, TheTVDB and SkipDB, with
  the link to TheTVDB.com that its licence asks for. The README has TMDB's notice.

## Gaps in TMDB's episodes

TMDB's members add the episodes of a running season by hand, often days after
they came out, and German shows often stay without names. TheTVDB had both in
the cases that came up (Match in Paradise, December 2026). With `QUAY_TVDB_KEY`
set, `complete` in `server/internal/catalog` merges the two:

- **What TMDB has stays:** its names, plots, dates and numbers. TheTVDB's only
  replace what is empty or just "Episode 4".
- **More episodes** come from TheTVDB only right after the last one of the newest
  season, or as the season after it, only with a date and none earlier than
  what TMDB lists, and not for a show that has ended.
- **A season they number differently** is left as TMDB has it: when fewer than
  half of the episodes both know aired on the same day.
- **While TheTVDB fails**, the stored episodes take its place, so nothing it
  filled in before is lost.
- **No pictures:** TheTVDB's API licence doesn't cover them.

The free API key is for projects with less than $50,000 of revenue a year that
credit TheTVDB. It is listed in the dashboard of the account that requested it.

When a downloader has an episode neither of them lists, Quay adds it as
"Episode 4" (`mayBeUnlisted`), again only after the last one of a running show's
newest season. The name follows once one of them has it.
