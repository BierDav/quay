-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TABLE IF NOT EXISTS sto_accounts (
    id uuid PRIMARY KEY,
    profile_id uuid NOT NULL UNIQUE REFERENCES profiles(id) ON DELETE CASCADE,
    credentials bytea NOT NULL,
    last_attempt_at timestamptz,
    finished_at timestamptz,
    succeeded boolean
);

CREATE TABLE IF NOT EXISTS sto_series (
    slug text PRIMARY KEY,
    imdb_id text,
    checked_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS sto_history (
    account_id uuid NOT NULL REFERENCES sto_accounts(id) ON DELETE CASCADE,
    slug text NOT NULL,
    season integer NOT NULL,
    episode integer NOT NULL,
    watched boolean NOT NULL DEFAULT true,
    applied boolean NOT NULL DEFAULT false,
    checked_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, slug, season, episode)
);

CREATE TABLE IF NOT EXISTS sto_scan (
    account_id uuid PRIMARY KEY REFERENCES sto_accounts(id) ON DELETE CASCADE,
    next_page text,
    completed_at timestamptz
);

CREATE TABLE IF NOT EXISTS sto_title_lookup (
    title_id uuid PRIMARY KEY REFERENCES titles(id) ON DELETE CASCADE,
    checked_at timestamptz NOT NULL DEFAULT now()
);

-- +goose Down
DROP TABLE IF EXISTS sto_title_lookup;
DROP TABLE IF EXISTS sto_scan;
DROP TABLE IF EXISTS sto_history;
DROP TABLE IF EXISTS sto_series;
DROP TABLE IF EXISTS sto_accounts;
