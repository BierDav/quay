-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TABLE IF NOT EXISTS title_preferences (
    id uuid PRIMARY KEY,
    profile_id uuid NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
    title_id uuid NOT NULL REFERENCES titles(id) ON DELETE CASCADE,
    watchlisted boolean NOT NULL DEFAULT false,
    watched boolean NOT NULL DEFAULT false,
    rating bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT title_preferences_profile_title_unique UNIQUE (profile_id, title_id)
);

-- +goose Down
DROP TABLE IF EXISTS title_preferences;
