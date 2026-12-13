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

## Decision: TMDB, fetched on demand

- **TMDB is the only source.** It is the only one with plots, artwork and
  episode data in both German and English, it is free for a private,
  non-commercial server, and it maps IMDb and TVDB IDs, so callers that only
  know an IMDb ID (a downloader matching a release) still find the title.
- **On demand, not a full import.** A full import is impossible (the exports
  hold only IDs) and pointless: the library holds hundreds of titles, not
  a million. The IMDb and Wikidata dumps could be imported, but give neither
  plots nor artwork, so they would only add a second source to keep in sync.
- **What is stored:** only titles somebody added to the library (by search
  in an app, or by a downloader resolving an IMDb or TMDB ID), with all
  their seasons and episodes, in German and English. Search itself goes
  straight to TMDB through the server and stores nothing.
- **Freshness and the 6-month rule:** a daily job reads TMDB's
  `/movie/changes` and `/tv/changes`, refetches the library titles in it, and
  refetches every title older than 30 days. No row is ever older than the
  limit, and new episodes of running shows appear as empty slots by
  themselves.
- **Images** are not copied. The API returns TMDB image paths, and the
  clients load them from TMDB's image CDN in the size they need. Posters are
  public artwork, so this reveals nothing about the library beyond the
  client's IP address to TMDB.
- **Attribution:** every client shows TMDB's logo and the notice "This
  product uses the TMDB API but is not endorsed or certified by TMDB" in its
  About screen.

TheTVDB stays the fallback if TMDB's episode numbering ever gets in the way
(anime, absolute numbering). That would add a second `source` value, not a
new model.
