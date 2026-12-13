package catalog

import (
	"context"
	"errors"
	"regexp"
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
			Backdrop: present(showEN.BackdropPath), Status: present(showEN.Status),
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

func localized(en, de string) model.LocalizedText { return model.LocalizedText{En: en, De: de} }

func present(value string) *string {
	if value == "" {
		return nil
	}
	return &value
}

func metadataDate(value string) pgtype.Date {
	date, err := time.Parse(time.DateOnly, value)
	return pgtype.Date{Time: date, Valid: err == nil}
}
