-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Shows imported by their TMDB ID were stored without their IMDb ID, which
-- downloads, skip markers and the watch history are matched by. The next
-- refresh, right after the start, fetches these shows again and stores it.
UPDATE titles SET fetched_at = now() - interval '31 days'
WHERE kind = 'show' AND imdb_id IS NULL;

-- +goose Down
SELECT 1;
