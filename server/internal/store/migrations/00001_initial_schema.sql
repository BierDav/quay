-- +goose Up
-- +goose StatementBegin
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Core identity and stateless auth tables
CREATE TABLE IF NOT EXISTS profiles (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    oidc_subject TEXT NOT NULL UNIQUE,
    username TEXT NOT NULL,
    display_name TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS tokens (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    profile_id UUID NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('session', 'api')),
    name TEXT NOT NULL,
    hash BYTEA NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS tokens_profile_id_idx ON tokens (profile_id);
COMMENT ON COLUMN tokens.kind IS 'quay:type=TokenKind';

-- Stateless browser PKCE login state (never synced to clients)
CREATE TABLE IF NOT EXISTS oidc_states (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    state TEXT NOT NULL UNIQUE,
    nonce TEXT NOT NULL,
    code_challenge TEXT NOT NULL,
    redirect_uri TEXT NOT NULL,
    auth_code_hash BYTEA UNIQUE,
    profile_id UUID REFERENCES profiles (id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS oidc_states_expires_at_idx ON oidc_states (expires_at);

-- Stateless TV pairing state (RFC 8628 style; never synced to clients)
CREATE TABLE IF NOT EXISTS pairings (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    device_code_hash BYTEA NOT NULL UNIQUE,
    user_code TEXT NOT NULL UNIQUE,
    profile_id UUID REFERENCES profiles (id) ON DELETE CASCADE,
    confirmed_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS pairings_expires_at_idx ON pairings (expires_at);

-- Catalogue tables (TMDB metadata)
CREATE TABLE IF NOT EXISTS titles (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    kind TEXT NOT NULL CHECK (kind IN ('movie', 'show')),
    tmdb_id INTEGER NOT NULL,
    imdb_id TEXT,
    original_title TEXT NOT NULL,
    original_language TEXT NOT NULL DEFAULT 'en',
    name JSONB NOT NULL DEFAULT '{}'::jsonb,
    overview JSONB NOT NULL DEFAULT '{}'::jsonb,
    tagline JSONB NOT NULL DEFAULT '{}'::jsonb,
    genres JSONB NOT NULL DEFAULT '[]'::jsonb,
    year INTEGER,
    runtime_minutes INTEGER,
    poster JSONB NOT NULL DEFAULT '{}'::jsonb,
    backdrop TEXT,
    logo JSONB NOT NULL DEFAULT '{}'::jsonb,
    status TEXT,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    added_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (kind, tmdb_id)
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS titles_imdb_id_idx ON titles (imdb_id) WHERE imdb_id IS NOT NULL;
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS titles_added_at_idx ON titles (added_at DESC, id DESC);
COMMENT ON COLUMN titles.kind IS 'quay:type=TitleKind';
COMMENT ON COLUMN titles.name IS 'quay:type=LocalizedText';
COMMENT ON COLUMN titles.overview IS 'quay:type=LocalizedText';
COMMENT ON COLUMN titles.tagline IS 'quay:type=LocalizedText';
COMMENT ON COLUMN titles.genres IS 'quay:type=LocalizedTextList';
COMMENT ON COLUMN titles.poster IS 'quay:type=LocalizedText';
COMMENT ON COLUMN titles.logo IS 'quay:type=LocalizedText';

CREATE TABLE IF NOT EXISTS seasons (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    title_id UUID NOT NULL REFERENCES titles (id) ON DELETE CASCADE,
    number INTEGER NOT NULL CHECK (number >= 0),
    name JSONB NOT NULL DEFAULT '{}'::jsonb,
    overview JSONB NOT NULL DEFAULT '{}'::jsonb,
    poster TEXT,
    air_date DATE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (title_id, number),
    UNIQUE (id, title_id)
);

COMMENT ON COLUMN seasons.name IS 'quay:type=LocalizedText';
COMMENT ON COLUMN seasons.overview IS 'quay:type=LocalizedText';

CREATE TABLE IF NOT EXISTS episodes (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    season_id UUID NOT NULL,
    title_id UUID NOT NULL REFERENCES titles (id) ON DELETE CASCADE,
    number INTEGER NOT NULL CHECK (number >= 0),
    name JSONB NOT NULL DEFAULT '{}'::jsonb,
    overview JSONB NOT NULL DEFAULT '{}'::jsonb,
    still TEXT,
    air_date DATE,
    runtime_minutes INTEGER,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (season_id, number),
    UNIQUE (id, title_id),
    FOREIGN KEY (season_id, title_id) REFERENCES seasons (id, title_id) ON DELETE CASCADE
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS episodes_title_id_idx ON episodes (title_id);
COMMENT ON COLUMN episodes.name IS 'quay:type=LocalizedText';
COMMENT ON COLUMN episodes.overview IS 'quay:type=LocalizedText';

-- Videos (uploads + packaged HLS slots)
CREATE TABLE IF NOT EXISTS videos (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    title_id UUID NOT NULL REFERENCES titles (id) ON DELETE RESTRICT,
    episode_id UUID,
    state TEXT NOT NULL CHECK (state IN ('uploading', 'queued', 'packaging', 'ready', 'failed')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    lease_until TIMESTAMPTZ,
    s3_upload_id TEXT,
    file_name TEXT NOT NULL DEFAULT '',
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    received_bytes BIGINT NOT NULL DEFAULT 0 CHECK (received_bytes >= 0),
    duration_seconds DOUBLE PRECISION,
    video JSONB,
    audio JSONB NOT NULL DEFAULT '[]'::jsonb,
    subtitles JSONB NOT NULL DEFAULT '[]'::jsonb,
    error TEXT,
    uploaded_by UUID REFERENCES profiles (id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (episode_id, title_id) REFERENCES episodes (id, title_id) ON DELETE RESTRICT
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS videos_title_id_idx ON videos (title_id);
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS videos_episode_id_idx ON videos (episode_id) WHERE episode_id IS NOT NULL;
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS videos_queue_idx ON videos (state, lease_until) WHERE state IN ('queued', 'packaging');
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX IF NOT EXISTS videos_ready_film_uidx ON videos (title_id) WHERE episode_id IS NULL AND state = 'ready';
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX IF NOT EXISTS videos_ready_episode_uidx ON videos (episode_id) WHERE episode_id IS NOT NULL AND state = 'ready';
COMMENT ON COLUMN videos.state IS 'quay:type=VideoState';
COMMENT ON COLUMN videos.video IS 'quay:type=VideoInfo';
COMMENT ON COLUMN videos.audio IS 'quay:type=TrackList';
COMMENT ON COLUMN videos.subtitles IS 'quay:type=TrackList';

-- Skip markers (per video) and SkipDB staging table
CREATE TABLE IF NOT EXISTS markers (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    video_id UUID NOT NULL REFERENCES videos (id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('intro', 'recap', 'outro', 'preview')),
    start_seconds DOUBLE PRECISION NOT NULL CHECK (start_seconds >= 0),
    end_seconds DOUBLE PRECISION NOT NULL CHECK (end_seconds > start_seconds),
    source TEXT NOT NULL CHECK (source IN ('skipdb', 'manual')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (video_id, kind)
);

COMMENT ON COLUMN markers.kind IS 'quay:type=MarkerKind';
COMMENT ON COLUMN markers.source IS 'quay:type=MarkerSource';

CREATE TABLE IF NOT EXISTS skip_segments (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    imdb_id TEXT NOT NULL,
    season INTEGER,
    episode INTEGER,
    segment_type TEXT NOT NULL CHECK (segment_type IN ('intro', 'recap', 'outro', 'preview')),
    start_ms INTEGER NOT NULL CHECK (start_ms >= 0),
    end_ms INTEGER NOT NULL CHECK (end_ms > start_ms),
    duration_ms INTEGER,
    score DOUBLE PRECISION NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS skip_segments_lookup_idx ON skip_segments (imdb_id, season, episode);

-- People & credits (TMDB cast and crew)
CREATE TABLE IF NOT EXISTS people (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    tmdb_id INTEGER NOT NULL UNIQUE,
    name TEXT NOT NULL,
    profile_image TEXT,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS credits (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    person_id UUID NOT NULL REFERENCES people (id) ON DELETE CASCADE,
    title_id UUID NOT NULL REFERENCES titles (id) ON DELETE CASCADE,
    episode_id UUID,
    character TEXT,
    kind TEXT NOT NULL CHECK (kind IN ('cast', 'guest', 'director', 'writer')),
    billing_order INTEGER NOT NULL DEFAULT 0,
    episode_count INTEGER,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE NULLS NOT DISTINCT (person_id, title_id, episode_id, kind),
    FOREIGN KEY (episode_id, title_id) REFERENCES episodes (id, title_id) ON DELETE CASCADE
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS credits_title_id_idx ON credits (title_id);
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS credits_episode_id_idx ON credits (episode_id) WHERE episode_id IS NOT NULL;
COMMENT ON COLUMN credits.kind IS 'quay:type=CreditKind';

-- Watch progress (belongs to the slot, survives video replacement/deletion)
CREATE TABLE IF NOT EXISTS progress (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    profile_id UUID NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
    title_id UUID NOT NULL REFERENCES titles (id) ON DELETE CASCADE,
    episode_id UUID,
    position_seconds DOUBLE PRECISION NOT NULL DEFAULT 0 CHECK (position_seconds >= 0),
    duration_seconds DOUBLE PRECISION CHECK (duration_seconds IS NULL OR duration_seconds >= 0),
    -- LWW timestamp for duration_seconds (synced to PowerSync/SQLite so offline writes
    -- carrying a cached local duration preserve its original timestamp rather than stamping
    -- it with the newer watch-state updated_at).
    duration_updated_at TIMESTAMPTZ,
    watched BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE NULLS NOT DISTINCT (profile_id, title_id, episode_id),
    FOREIGN KEY (episode_id, title_id) REFERENCES episodes (id, title_id) ON DELETE CASCADE
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS progress_profile_updated_idx ON progress (profile_id, updated_at DESC, id DESC);
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS progress_title_id_idx ON progress (title_id);

-- Idempotency log for PowerSync upload operations (server-only, never synced)
CREATE TABLE IF NOT EXISTS sync_applied_ops (
    profile_id UUID NOT NULL REFERENCES profiles (id) ON DELETE CASCADE,
    op_id UUID NOT NULL,
    applied_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (profile_id, op_id)
);

-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS sync_applied_ops_applied_at_idx ON sync_applied_ops (applied_at);

-- +goose StatementEnd

-- +goose Down
-- +goose StatementBegin
DROP TABLE IF EXISTS sync_applied_ops;
DROP TABLE IF EXISTS progress;
DROP TABLE IF EXISTS credits;
DROP TABLE IF EXISTS people;
DROP TABLE IF EXISTS skip_segments;
DROP TABLE IF EXISTS markers;
DROP TABLE IF EXISTS videos;
DROP TABLE IF EXISTS episodes;
DROP TABLE IF EXISTS seasons;
DROP TABLE IF EXISTS titles;
DROP TABLE IF EXISTS pairings;
DROP TABLE IF EXISTS oidc_states;
DROP TABLE IF EXISTS tokens;
DROP TABLE IF EXISTS profiles;
-- +goose StatementEnd
