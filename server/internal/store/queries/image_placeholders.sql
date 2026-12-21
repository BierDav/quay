-- name: RememberCatalogImages :exec
INSERT INTO profile_image_placeholders (profile_id, path)
SELECT DISTINCT sqlc.arg(profile_id)::uuid, candidate.path
FROM unnest(sqlc.arg(paths)::text[]) AS candidate(path)
WHERE candidate.path ~ '^/[A-Za-z0-9_-]+[.](jpg|jpeg|png)$'
ON CONFLICT (profile_id, path) DO UPDATE SET updated_at = now()
WHERE profile_image_placeholders.updated_at < now() - interval '1 day';

-- name: ExpireCatalogImages :exec
DELETE FROM profile_image_placeholders WHERE path LIKE '/%' AND updated_at < now() - interval '7 days';

-- name: QueueLibraryImages :exec
INSERT INTO image_placeholders (path, in_library)
SELECT path, true FROM library_image_paths
WHERE path ~ '^/[A-Za-z0-9_-]+[.](jpg|jpeg|png)$'
ON CONFLICT (path) DO UPDATE SET in_library = true WHERE NOT image_placeholders.in_library;

-- name: QueueCatalogImages :exec
INSERT INTO image_placeholders (path)
SELECT DISTINCT path FROM profile_image_placeholders WHERE blurhash IS NULL AND path LIKE '/%'
ON CONFLICT (path) DO NOTHING;

-- name: UnpublishRemovedImages :exec
UPDATE image_placeholders AS i SET in_library = false
WHERE i.in_library AND NOT EXISTS (SELECT 1 FROM library_image_paths AS p WHERE p.path = i.path);

-- name: RemoveUnusedImages :exec
DELETE FROM image_placeholders AS i
WHERE NOT i.in_library AND NOT EXISTS (SELECT 1 FROM profile_image_placeholders AS p WHERE p.path = i.path);

-- name: PublishCatalogImages :exec
UPDATE profile_image_placeholders AS p SET blurhash = i.blurhash
FROM image_placeholders AS i
WHERE p.path = i.path AND p.blurhash IS NULL AND i.blurhash IS NOT NULL;

-- name: ClaimLibraryImage :one
-- A failed fetch or an interrupted worker leaves the image eligible for a later attempt.
UPDATE image_placeholders AS i
SET retry_at = now() + interval '1 hour'
WHERE i.id = (
    SELECT pending.id FROM image_placeholders AS pending
    WHERE pending.blurhash IS NULL AND pending.retry_at <= now()
    ORDER BY pending.retry_at, pending.id
    LIMIT 1 FOR UPDATE SKIP LOCKED
)
RETURNING i.id, i.path;

-- name: SaveImagePlaceholder :exec
WITH saved AS (
    UPDATE image_placeholders AS i SET blurhash = sqlc.arg(hash)::text, updated_at = now()
    WHERE i.id = sqlc.arg(id) RETURNING i.path, i.blurhash
)
UPDATE profile_image_placeholders AS p SET blurhash = saved.blurhash
FROM saved WHERE p.path = saved.path AND p.blurhash IS NULL;

-- name: RemoveOldAvatars :exec
DELETE FROM profile_image_placeholders AS p
USING profiles AS owner
WHERE p.profile_id = owner.id AND p.path LIKE 'https://%'
    AND p.path IS DISTINCT FROM owner.avatar_url;

-- name: QueueAvatars :exec
INSERT INTO profile_image_placeholders (profile_id, path)
SELECT id, avatar_url FROM profiles WHERE avatar_url IS NOT NULL
    AND starts_with(avatar_url, sqlc.arg(origin)::text)
ON CONFLICT (profile_id, path) DO NOTHING;

-- name: ClaimAvatar :one
UPDATE profile_image_placeholders AS p
SET retry_at = now() + interval '1 hour'
WHERE p.id = (
    SELECT pending.id FROM profile_image_placeholders AS pending
    WHERE pending.blurhash IS NULL AND pending.retry_at <= now()
        AND starts_with(pending.path, sqlc.arg(origin)::text)
    ORDER BY pending.retry_at, pending.id LIMIT 1 FOR UPDATE SKIP LOCKED
)
RETURNING p.id, p.path;

-- name: SaveAvatar :exec
UPDATE profile_image_placeholders AS p SET blurhash = sqlc.arg(hash)::text, updated_at = now()
WHERE p.id = sqlc.arg(id) AND EXISTS (
    SELECT 1 FROM profiles AS owner WHERE owner.id = p.profile_id AND owner.avatar_url = p.path
);
