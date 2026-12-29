package catalog

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"regexp"
	"slices"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgtype"

	"github.com/BierDav/quay/server/internal/model"
	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/tmdb"
	"github.com/BierDav/quay/server/internal/tvdb"
)

// ErrEpisodeInput indicates an invalid IMDb identifier or episode number.
var ErrEpisodeInput = errors.New("invalid IMDb identifier or episode number")

var imdbIDPattern = regexp.MustCompile("^tt[0-9]{7,16}$")

// Episodes resolves existing and newly imported show slots.
type Episodes struct {
	DB   *store.Store
	TMDB *tmdb.Client
	// TVDB fills the gaps in TMDB's episode lists; nil leaves them.
	TVDB *tvdb.Client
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
	showEN, err := s.TMDB.GetShow(ctx, id, "en-US")
	if err != nil {
		return existing, err
	}
	showDE, err := s.TMDB.GetShow(ctx, id, "de-DE")
	if err != nil {
		return existing, err
	}
	if showEN.ID != id || showDE.ID != id {
		return existing, errors.New("TMDB returned mismatched metadata")
	}
	others, err := s.tvdbEpisodes(ctx, showEN, imdbID)
	if err != nil {
		return existing, err
	}
	seasonEN, seasonDE, err := s.season(ctx, showEN, season, others)
	if err != nil {
		return existing, err
	}
	listed := slices.ContainsFunc(seasonEN.Episodes, func(item tmdb.Episode) bool { return item.Number == episode })
	if !listed {
		if !mayBeUnlisted(showEN, seasonEN, episode) {
			return existing, tmdb.ErrNotFound
		}
		// Named as TMDB names an episode it knows no title of. The next sync
		// after TMDB or TheTVDB lists it fills in the rest.
		seasonEN.Episodes = append(seasonEN.Episodes, tmdb.Episode{Number: episode, Name: fmt.Sprintf("Episode %d", episode)})
		seasonDE.Episodes = append(seasonDE.Episodes, tmdb.Episode{Number: episode, Name: fmt.Sprintf("Folge %d", episode)})
	}
	return s.saveSeason(ctx, imdbID, showEN, showDE, seasonEN, seasonDE, episode)
}

// season fetches a season in English and German, with its gaps filled from TheTVDB's episodes. The season after
// TMDB's newest exists if TheTVDB has it.
func (s *Episodes) season(ctx context.Context, show tmdb.Show, number int32, others []tvdb.Episode) (en, de tmdb.Season, err error) {
	en, err = s.TMDB.GetSeason(ctx, show.ID, number, "en-US")
	if errors.Is(err, tmdb.ErrNotFound) && number == newestSeason(show)+1 {
		en = tmdb.Season{Number: number, Name: fmt.Sprintf("Season %d", number)}
		de = tmdb.Season{Number: number, Name: fmt.Sprintf("Staffel %d", number)}
		complete(show, &en, &de, others)
		if len(en.Episodes) == 0 {
			return en, de, tmdb.ErrNotFound
		}
		return en, de, nil
	}
	if err != nil {
		return en, de, err
	}
	if de, err = s.TMDB.GetSeason(ctx, show.ID, number, "de-DE"); err != nil {
		return en, de, err
	}
	if en.Number != number || de.Number != number {
		return en, de, tmdb.ErrNotFound
	}
	complete(show, &en, &de, others)
	return en, de, nil
}

// tvdbEpisodes lists the show's episodes at TheTVDB. While TheTVDB fails, the ones stored take their place, so what it
// filled in before stays.
func (s *Episodes) tvdbEpisodes(ctx context.Context, show tmdb.Show, imdbID string) ([]tvdb.Episode, error) {
	if s.TVDB == nil {
		return nil, nil
	}
	episodes, err := s.TVDB.Episodes(ctx, show.ExternalIDs.TVDB, cmp.Or(imdbID, show.ExternalIDs.IMDb))
	if err == nil {
		return episodes, nil
	}
	slog.WarnContext(ctx, "TheTVDB failed, so the stored episodes stay", "tmdb_id", show.ID, "err", err)
	stored, err := s.DB.Queries().ListEpisodesByTMDB(ctx, show.ID)
	if err != nil {
		return nil, err
	}
	for _, item := range stored {
		episodes = append(episodes, tvdb.Episode{
			Season: item.SeasonNumber, Number: item.EpisodeNumber, AirDate: item.AirDate, Runtime: item.RuntimeMinutes,
			En: tvdb.Text{Name: item.Name.En, Overview: item.Overview.En},
			De: tvdb.Text{Name: item.Name.De, Overview: item.Overview.De},
		})
	}
	return episodes, nil
}

// mayBeUnlisted reports whether episode can exist although nobody lists it:
// the members of TMDB and TheTVDB add the episodes of a running season by hand,
// often only after they came out. Any other unknown number is taken for a wrong one.
func mayBeUnlisted(show tmdb.Show, season tmdb.Season, episode int32) bool {
	return running(show, season.Number) && len(season.Episodes) > 0 &&
		!slices.ContainsFunc(season.Episodes, func(item tmdb.Episode) bool { return item.Number >= episode })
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
// for an existing show title so all seasons/episodes are visible even before download. A season that fails leaves the
// others to be synced.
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
	var imdbID string
	if row.ImdbID != nil {
		imdbID = *row.ImdbID
	}
	others, err := s.tvdbEpisodes(ctx, showEN, imdbID)
	if err != nil {
		return 0, err
	}
	numbers := make([]int32, 0, len(showEN.Seasons)+1)
	for _, summary := range showEN.Seasons {
		numbers = append(numbers, summary.Number)
	}
	if next := newestSeason(showEN) + 1; !slices.Contains(numbers, next) && slices.ContainsFunc(others, func(item tvdb.Episode) bool { return item.Season == next }) {
		numbers = append(numbers, next)
	}
	count := 0
	var failed error
	for _, number := range numbers {
		if number <= 0 {
			continue
		}
		seasonEN, seasonDE, err := s.season(ctx, showEN, number, others)
		if err != nil {
			if !errors.Is(err, tmdb.ErrNotFound) {
				failed = errors.Join(failed, fmt.Errorf("season %d: %w", number, err))
			}
			continue
		}
		if err := s.upsertSeasonEpisodes(ctx, titleID, seasonEN, seasonDE); err != nil {
			return count, err
		}
		count += len(seasonEN.Episodes)
	}
	return count, failed
}

// ImportTMDBTitle imports a movie or show (and all its seasons/episodes) from TMDB into titles.
func (s *Episodes) ImportTMDBTitle(ctx context.Context, kind model.TitleKind, tmdbID int32) (uuid.UUID, error) {
	id, err := s.importTitle(ctx, kind, tmdbID)
	if err == nil {
		// What is missing comes with the next visit to its page.
		_, _ = s.SyncShowSeasons(ctx, id)
	}
	return id, err
}

// importTitle imports a movie or show without its seasons.
func (s *Episodes) importTitle(ctx context.Context, kind model.TitleKind, tmdbID int32) (uuid.UUID, error) {
	if kind == model.TitleKindMovie {
		movieEN, err := s.TMDB.GetMovie(ctx, tmdbID, "en-US")
		if err != nil {
			return uuid.Nil, err
		}
		movieDE, err := s.TMDB.GetMovie(ctx, tmdbID, "de-DE")
		if err != nil {
			return uuid.Nil, err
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
		return uuid.Nil, err
	}
	var year *int32
	if date := metadataDate(showEN.FirstAirDate); date.Valid {
		v := int32(date.Time.Year()) //nolint:gosec // Four-digit year.
		year = &v
	}
	title, err := s.DB.Queries().UpsertTitle(ctx, sqlcgen.UpsertTitleParams{
		Kind: model.TitleKindShow, TmdbID: showEN.ID, ImdbID: present(showEN.ExternalIDs.IMDb),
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
