package catalog

import (
	"context"
	"errors"
	"regexp"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgtype"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/tmdb"
)

// ErrEpisodeInput indicates an invalid IMDb identifier or episode number.
var ErrEpisodeInput = errors.New("invalid IMDb identifier or episode number")

var imdbIDPattern = regexp.MustCompile("^tt[0-9]{7,16}$")

// Episodes resolves existing and newly imported show slots.
type Episodes struct {
	DB   *store.Store
	TMDB *tmdb.Client
}

// Resolve finds an episode by IMDb show ID and TMDB season and episode numbers.
func (s *Episodes) Resolve(ctx context.Context, imdbID string, season, episode int32) (sqlcgen.FindShowEpisodeByIMDbRow, error) {
	if !imdbIDPattern.MatchString(imdbID) || season < 0 || episode < 0 {
		return sqlcgen.FindShowEpisodeByIMDbRow{}, ErrEpisodeInput
	}
	existing, err := s.DB.Queries().FindShowEpisodeByIMDb(ctx, sqlcgen.FindShowEpisodeByIMDbParams{
		ImdbID: &imdbID, SeasonNumber: season, EpisodeNumber: episode,
	})
	if !store.IsNotFound(err) {
		return existing, err
	}
	id, err := s.TMDB.FindShow(ctx, imdbID)
	if err != nil {
		return existing, err
	}
	seasonEN, err := s.TMDB.GetSeason(ctx, id, season, "en-US")
	if err != nil {
		return existing, err
	}
	found := false
	for _, item := range seasonEN.Episodes {
		if item.Number == episode {
			found = true
			break
		}
	}
	if seasonEN.Number != season || !found {
		return existing, tmdb.ErrNotFound
	}
	showEN, err := s.TMDB.GetShow(ctx, id, "en-US")
	if err != nil {
		return existing, err
	}
	showDE, err := s.TMDB.GetShow(ctx, id, "de-DE")
	if err != nil {
		return existing, err
	}
	seasonDE, err := s.TMDB.GetSeason(ctx, id, season, "de-DE")
	if err != nil {
		return existing, err
	}
	if showEN.ID != id || showDE.ID != id || seasonDE.Number != season {
		return existing, errors.New("TMDB returned mismatched metadata")
	}
	return s.saveSeason(ctx, imdbID, showEN, showDE, seasonEN, seasonDE, episode)
}

func (s *Episodes) saveSeason(ctx context.Context, imdbID string, showEN, showDE tmdb.Show, seasonEN, seasonDE tmdb.Season, episode int32) (sqlcgen.FindShowEpisodeByIMDbRow, error) {
	var slot sqlcgen.FindShowEpisodeByIMDbRow
	logo := s.titleLogo(ctx, model.TitleKindShow, showEN.ID)
	translated := make(map[int32]tmdb.Episode, len(seasonDE.Episodes))
	for _, item := range seasonDE.Episodes {
		translated[item.Number] = item
	}
	err := s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		var year *int32
		if date := metadataDate(showEN.FirstAirDate); date.Valid {
			value := int32(date.Time.Year()) //nolint:gosec // Parsing time.DateOnly restricts the year to four digits.
			year = &value
		}
		title, err := q.UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind: model.TitleKindShow, TmdbID: showEN.ID, ImdbID: &imdbID,
			OriginalTitle: showEN.OriginalName, OriginalLanguage: showEN.OriginalLanguage,
			Name: localized(showEN.Name, showDE.Name), Overview: localized(showEN.Overview, showDE.Overview),
			Tagline: localized(showEN.Tagline, showDE.Tagline), Genres: model.LocalizedTextList{},
			Year: year, Poster: localized(showEN.PosterPath, showDE.PosterPath),
			Backdrop: present(showEN.BackdropPath), Logo: logo, Status: present(showEN.Status),
		})
		if err != nil {
			return err
		}
		seasonID, err := q.UpsertSeason(ctx, sqlcgen.UpsertSeasonParams{
			TitleID: title.ID, Number: seasonEN.Number, Name: localized(seasonEN.Name, seasonDE.Name),
			Overview: localized(seasonEN.Overview, seasonDE.Overview), Poster: present(seasonEN.PosterPath),
			AirDate: metadataDate(seasonEN.AirDate),
		})
		if err != nil {
			return err
		}
		slot.TitleID = title.ID
		for _, item := range seasonEN.Episodes {
			de := translated[item.Number]
			id, err := q.UpsertEpisode(ctx, sqlcgen.UpsertEpisodeParams{
				SeasonID: seasonID, TitleID: title.ID, Number: item.Number,
				Name: localized(item.Name, de.Name), Overview: localized(item.Overview, de.Overview),
				Still: present(item.StillPath), AirDate: metadataDate(item.AirDate), RuntimeMinutes: item.Runtime,
			})
			if err != nil {
				return err
			}
			if item.Number == episode {
				slot.EpisodeID = id
			}
		}
		if slot.EpisodeID == uuid.Nil {
			return tmdb.ErrNotFound
		}
		return nil
	})
	return slot, err
}

// SyncShowSeasons fetches and upserts every regular season (season_number > 0) and episode
// for an existing show title from TMDB so all seasons/episodes are visible even before download.
func (s *Episodes) SyncShowSeasons(ctx context.Context, titleID uuid.UUID) (int, error) {
	row, err := s.DB.Queries().GetTitleByID(ctx, titleID)
	if err != nil {
		return 0, err
	}
	if row.Kind != model.TitleKindShow {
		return 0, nil
	}
	showEN, err := s.TMDB.GetShow(ctx, row.TmdbID, "en-US")
	if err != nil {
		return 0, err
	}
	count := 0
	for _, summary := range showEN.Seasons {
		if summary.Number <= 0 {
			continue
		}
		seasonEN, err := s.TMDB.GetSeason(ctx, row.TmdbID, summary.Number, "en-US")
		if err != nil {
			continue
		}
		seasonDE, err := s.TMDB.GetSeason(ctx, row.TmdbID, summary.Number, "de-DE")
		if err != nil {
			seasonDE = seasonEN
		}
		if err := s.upsertSeasonEpisodes(ctx, titleID, seasonEN, seasonDE); err != nil {
			return count, err
		}
		count += len(seasonEN.Episodes)
	}
	return count, nil
}

// ImportTMDBTitle imports a movie or show (and all its seasons/episodes) from TMDB into titles.
func (s *Episodes) ImportTMDBTitle(ctx context.Context, kind model.TitleKind, tmdbID int32) (uuid.UUID, error) {
	if kind == model.TitleKindMovie {
		movieEN, err := s.TMDB.GetMovie(ctx, tmdbID, "en-US")
		if err != nil {
			return uuid.Nil, err
		}
		movieDE, err := s.TMDB.GetMovie(ctx, tmdbID, "de-DE")
		if err != nil {
			movieDE = movieEN
		}
		var year *int32
		if date := metadataDate(movieEN.ReleaseDate); date.Valid {
			v := int32(date.Time.Year()) //nolint:gosec // Four-digit year.
			year = &v
		}
		title, err := s.DB.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
			Kind: model.TitleKindMovie, TmdbID: movieEN.ID,
			OriginalTitle: movieEN.OriginalTitle, OriginalLanguage: movieEN.OriginalLanguage,
			Name: localized(movieEN.Title, movieDE.Title), Overview: localized(movieEN.Overview, movieDE.Overview),
			Tagline: localized(movieEN.Tagline, movieDE.Tagline), Genres: localizedGenres(movieEN.Genres, movieDE.Genres),
			Year: year, RuntimeMinutes: movieEN.Runtime, Poster: localized(movieEN.PosterPath, movieDE.PosterPath),
			Backdrop: present(movieEN.BackdropPath), Logo: s.titleLogo(ctx, model.TitleKindMovie, movieEN.ID),
			Status: present(movieEN.Status),
		})
		if err != nil {
			return uuid.Nil, err
		}
		return title.ID, nil
	}

	showEN, err := s.TMDB.GetShow(ctx, tmdbID, "en-US")
	if err != nil {
		return uuid.Nil, err
	}
	showDE, err := s.TMDB.GetShow(ctx, tmdbID, "de-DE")
	if err != nil {
		showDE = showEN
	}
	var year *int32
	if date := metadataDate(showEN.FirstAirDate); date.Valid {
		v := int32(date.Time.Year()) //nolint:gosec // Four-digit year.
		year = &v
	}
	title, err := s.DB.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: showEN.ID,
		OriginalTitle: showEN.OriginalName, OriginalLanguage: showEN.OriginalLanguage,
		Name: localized(showEN.Name, showDE.Name), Overview: localized(showEN.Overview, showDE.Overview),
		Tagline: localized(showEN.Tagline, showDE.Tagline), Genres: localizedGenres(showEN.Genres, showDE.Genres),
		Year: year, Poster: localized(showEN.PosterPath, showDE.PosterPath),
		Backdrop: present(showEN.BackdropPath), Logo: s.titleLogo(ctx, model.TitleKindShow, showEN.ID),
		Status: present(showEN.Status),
	})
	if err != nil {
		return uuid.Nil, err
	}
	_, _ = s.SyncShowSeasons(ctx, title.ID)
	return title.ID, nil
}

func (s *Episodes) upsertSeasonEpisodes(ctx context.Context, titleID uuid.UUID, seasonEN, seasonDE tmdb.Season) error {
	translated := make(map[int32]tmdb.Episode, len(seasonDE.Episodes))
	for _, item := range seasonDE.Episodes {
		translated[item.Number] = item
	}
	return s.DB.InTx(ctx, func(ctx context.Context, q *sqlcgen.Queries) error {
		seasonID, err := q.UpsertSeason(ctx, sqlcgen.UpsertSeasonParams{
			TitleID: titleID, Number: seasonEN.Number, Name: localized(seasonEN.Name, seasonDE.Name),
			Overview: localized(seasonEN.Overview, seasonDE.Overview), Poster: present(seasonEN.PosterPath),
			AirDate: metadataDate(seasonEN.AirDate),
		})
		if err != nil {
			return err
		}
		for _, item := range seasonEN.Episodes {
			de := translated[item.Number]
			if _, err := q.UpsertEpisode(ctx, sqlcgen.UpsertEpisodeParams{
				SeasonID: seasonID, TitleID: titleID, Number: item.Number,
				Name: localized(item.Name, de.Name), Overview: localized(item.Overview, de.Overview),
				Still: present(item.StillPath), AirDate: metadataDate(item.AirDate), RuntimeMinutes: item.Runtime,
			}); err != nil {
				return err
			}
		}
		return nil
	})
}

func localizedGenres(en, de []tmdb.Genre) model.LocalizedTextList {
	deMap := make(map[int32]string, len(de))
	for _, g := range de {
		deMap[g.ID] = g.Name
	}
	out := make(model.LocalizedTextList, 0, len(en))
	for _, g := range en {
		out = append(out, model.LocalizedText{En: g.Name, De: deMap[g.ID]})
	}
	return out
}

// titleLogo looks up the English and German TMDB title logos. Logos are decoration, so lookup failures leave
// the title without one instead of failing the import.
func (s *Episodes) titleLogo(ctx context.Context, kind model.TitleKind, tmdbID int32) model.LocalizedText {
	mediaType := "movie"
	if kind == model.TitleKindShow {
		mediaType = "tv"
	}
	en, _ := s.TMDB.Logo(ctx, mediaType, tmdbID, "en-US")
	de, _ := s.TMDB.Logo(ctx, mediaType, tmdbID, "de-DE")
	return localized(en, de)
}

// BackfillLogos stores TMDB logos on titles imported before Quay saved them, so detail screens can show the
// title treatment instead of plain text. Titles TMDB has no logo for stay empty and are retried next time.
func (s *Episodes) BackfillLogos(ctx context.Context) (int, error) {
	titles, err := s.DB.Queries().ListTitlesMissingLogo(ctx)
	if err != nil {
		return 0, err
	}
	updated := 0
	for _, title := range titles {
		logo := s.titleLogo(ctx, title.Kind, title.TmdbID)
		if logo == (model.LocalizedText{}) {
			continue
		}
		if err := s.DB.Queries().SetTitleLogo(ctx, sqlcgen.SetTitleLogoParams{ID: title.ID, Logo: logo}); err != nil {
			return updated, err
		}
		updated++
	}
	return updated, nil
}

func localized(en, de string) model.LocalizedText { return model.LocalizedText{En: en, De: de} }

func present(value string) *string {
	if value == "" {
		return nil
	}
	return &value
}

// ParseYear parses a 4-digit year string into int32.
func ParseYear(s string) (int32, error) {
	v, err := strconv.ParseInt(s, 10, 32)
	return int32(v), err
}

func metadataDate(value string) pgtype.Date {
	date, err := time.Parse(time.DateOnly, value)
	return pgtype.Date{Time: date, Valid: err == nil}
}
