-- +goose Up
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

-- Black bars burned into the source (letterbox or pillarbox) are cut out when
-- a video is packaged: crop is the picture that was kept, in source pixels,
-- and NULL when there were no bars. crop_checked_at is when the bars were
-- looked for; NULL for packages from before, which `quay trim-bars` picks up.
ALTER TABLE videos ADD COLUMN IF NOT EXISTS crop jsonb;
ALTER TABLE videos ADD COLUMN IF NOT EXISTS crop_checked_at timestamptz;

-- +goose Down
ALTER TABLE videos DROP COLUMN IF EXISTS crop_checked_at;
ALTER TABLE videos DROP COLUMN IF EXISTS crop;
