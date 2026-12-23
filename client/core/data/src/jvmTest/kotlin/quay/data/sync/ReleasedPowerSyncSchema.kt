package quay.data.sync

import com.powersync.db.schema.Column
import com.powersync.db.schema.Index
import com.powersync.db.schema.IndexedColumn
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table

/** What v0.1.337 synced, copied from it: it opens a database with these tables, whatever came later. */
internal val ReleasedPowerSyncSchema: Schema = Schema(
    Table(
        name = "credits",
        columns = listOf(
            Column.text("person_id"),
            Column.text("title_id"),
            Column.text("episode_id"),
            Column.text("character"),
            Column.text("kind"),
            Column.integer("billing_order"),
            Column.integer("episode_count"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "credits_episode_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("episode_id"),
                ),
            ),
            Index(
                name = "credits_person_id_title_id_episode_id_kind_key",
                columns = listOf(
                    IndexedColumn.ascending("person_id"),
                    IndexedColumn.ascending("title_id"),
                    IndexedColumn.ascending("episode_id"),
                    IndexedColumn.ascending("kind"),
                ),
            ),
            Index(
                name = "credits_title_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("title_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "episodes",
        columns = listOf(
            Column.text("season_id"),
            Column.text("title_id"),
            Column.integer("number"),
            Column.text("name"),
            Column.text("overview"),
            Column.text("still"),
            Column.text("air_date"),
            Column.integer("runtime_minutes"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "episodes_season_id_number_key",
                columns = listOf(
                    IndexedColumn.ascending("season_id"),
                    IndexedColumn.ascending("number"),
                ),
            ),
            Index(
                name = "episodes_title_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("title_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "image_placeholders",
        columns = listOf(
            Column.text("path"),
            Column.text("blurhash"),
        ),
        indexes = listOf(
            Index(
                name = "image_placeholders_path_key",
                columns = listOf(
                    IndexedColumn.ascending("path"),
                ),
            ),
        ),
    ),
    Table(
        name = "markers",
        columns = listOf(
            Column.text("video_id"),
            Column.text("kind"),
            Column.real("start_seconds"),
            Column.real("end_seconds"),
            Column.text("source"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "markers_video_id_kind_key",
                columns = listOf(
                    IndexedColumn.ascending("video_id"),
                    IndexedColumn.ascending("kind"),
                ),
            ),
        ),
    ),
    Table(
        name = "people",
        columns = listOf(
            Column.integer("tmdb_id"),
            Column.text("name"),
            Column.text("profile_image"),
            Column.text("fetched_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "people_tmdb_id_key",
                columns = listOf(
                    IndexedColumn.ascending("tmdb_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "profile_image_placeholders",
        columns = listOf(
            Column.text("path"),
            Column.text("blurhash"),
        ),
        indexes = listOf(
            Index(
                name = "profile_image_placeholders_path_idx",
                columns = listOf(
                    IndexedColumn.ascending("path"),
                ),
            ),
        ),
    ),
    Table(
        name = "profiles",
        columns = listOf(
            Column.text("username"),
            Column.text("display_name"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
    ),
    Table(
        name = "progress",
        columns = listOf(
            Column.text("profile_id"),
            Column.text("title_id"),
            Column.text("episode_id"),
            Column.real("position_seconds"),
            Column.real("duration_seconds"),
            Column.text("duration_updated_at"),
            Column.integer("watched"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "progress_profile_id_title_id_episode_id_key",
                columns = listOf(
                    IndexedColumn.ascending("profile_id"),
                    IndexedColumn.ascending("title_id"),
                    IndexedColumn.ascending("episode_id"),
                ),
            ),
            Index(
                name = "progress_profile_updated_idx",
                columns = listOf(
                    IndexedColumn.ascending("profile_id"),
                    IndexedColumn.descending("updated_at"),
                ),
            ),
            Index(
                name = "progress_title_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("title_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "seasons",
        columns = listOf(
            Column.text("title_id"),
            Column.integer("number"),
            Column.text("name"),
            Column.text("overview"),
            Column.text("poster"),
            Column.text("air_date"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "seasons_title_id_number_key",
                columns = listOf(
                    IndexedColumn.ascending("title_id"),
                    IndexedColumn.ascending("number"),
                ),
            ),
        ),
    ),
    Table(
        name = "title_preferences",
        columns = listOf(
            Column.text("profile_id"),
            Column.text("title_id"),
            Column.integer("watchlisted"),
            Column.integer("watched"),
            Column.integer("rating"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "title_preferences_profile_title_unique",
                columns = listOf(
                    IndexedColumn.ascending("profile_id"),
                    IndexedColumn.ascending("title_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "titles",
        columns = listOf(
            Column.text("kind"),
            Column.integer("tmdb_id"),
            Column.text("imdb_id"),
            Column.text("original_title"),
            Column.text("original_language"),
            Column.text("name"),
            Column.text("overview"),
            Column.text("tagline"),
            Column.text("genres"),
            Column.integer("year"),
            Column.integer("runtime_minutes"),
            Column.text("poster"),
            Column.text("backdrop"),
            Column.text("logo"),
            Column.text("status"),
            Column.text("fetched_at"),
            Column.text("added_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "titles_added_at_idx",
                columns = listOf(
                    IndexedColumn.descending("added_at"),
                ),
            ),
            Index(
                name = "titles_imdb_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("imdb_id"),
                ),
            ),
            Index(
                name = "titles_kind_tmdb_id_key",
                columns = listOf(
                    IndexedColumn.ascending("kind"),
                    IndexedColumn.ascending("tmdb_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "tokens",
        columns = listOf(
            Column.text("profile_id"),
            Column.text("kind"),
            Column.text("name"),
            Column.text("created_at"),
            Column.text("last_used_at"),
            Column.text("expires_at"),
        ),
        indexes = listOf(
            Index(
                name = "tokens_profile_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("profile_id"),
                ),
            ),
        ),
    ),
    Table(
        name = "videos",
        columns = listOf(
            Column.text("title_id"),
            Column.text("episode_id"),
            Column.text("state"),
            Column.integer("size_bytes"),
            Column.real("duration_seconds"),
            Column.text("video"),
            Column.text("audio"),
            Column.text("subtitles"),
            Column.text("created_at"),
            Column.text("updated_at"),
        ),
        indexes = listOf(
            Index(
                name = "videos_episode_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("episode_id"),
                ),
            ),
            Index(
                name = "videos_title_id_idx",
                columns = listOf(
                    IndexedColumn.ascending("title_id"),
                ),
            ),
        ),
    ),
)
