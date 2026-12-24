# Data Layer Architecture & Standards

This document specifies how entities are declared, stored, synced, transferred over HTTP, queried, mutated, and tested across Quay's Go server and Kotlin Multiplatform clients. Every rule here is enforced by code generation, linters, or CI drift checks so the codebase stays consistent as features grow.

## 1. Two Single Sources of Truth

Quay eliminates manual schema and DTO drift through two unidirectional code-generation pipelines:

```
Database schema (Postgres-first)
────────────────────────────────
server/internal/store/migrations/*.sql  (goose SQL, linted with squawk)
        │
        ├──► sqlc generate ──────────► server/internal/store/sqlcgen/   (Go queries & row types)
        │
        └──► + sync/sync-config.yaml    (what is synced)
             + sync/local-tables.yaml   (what of it the apps read)
                 │
                 ▼
         cmd/schemagen (introspects real Postgres 18 catalog)
                 ├──► client/core/data/.../GeneratedPowerSyncSchema.kt  (PowerSync runtime schema)
                 ├──► client/core/data/.../GeneratedEntities.kt         (Room entities and indices)
                 └──► client/core/data/.../GeneratedLocalTables.kt      (SQL that fills Room's tables and keeps them current)
                          │
                          ▼
                 Room's compiler (KSP) checks every query against them
                          └──► client/core/data/schemas/**/<version>.json (exported schema, checked in)


HTTP contract (Go code-first)
─────────────────────────────
server/internal/api/*.go  (Huma v2 typed operations & JSON Schema tags)
        │
        ├──► runtime: GET /openapi.yaml, GET /openapi.json, GET /docs   (live docs, never stale)
        └──► quay openapi ──► api/openapi.yaml                          (committed OpenAPI 3.1 spec)
                                    │
                                    ▼
                        OpenAPI Generator (Gradle plugin in client/core/api)
                                    │
                                    ▼
                        client/core/api/build/generated/openapi/        (KMP Ktor SDK + DTOs)
```

**CI Drift Gate:** Every pull request runs `make check-generated`, which regenerates `sqlcgen/`, `api/openapi.yaml`, the client's `Generated*.kt` and Room's exported schema and fails if `git diff` is non-empty. No hand-edited generated files are ever allowed. An exported schema that is already on main must never change; see [Room's tables](#rooms-tables).

---

## 2. How Entities Are Declared (PostgreSQL Migrations)

All persistent entities are declared in `server/internal/store/migrations/` as forward-only SQL migrations managed by `goose` and checked by `squawk`.

### Mandatory table conventions

1. **Primary key:** Every table MUST have a single surrogate primary key:
   ```sql
   id UUID PRIMARY KEY DEFAULT uuidv7()
   ```
   This includes join and child tables (`credits`, `markers`, `skip_segments`) because PowerSync requires every synced table to have a single `id` column. Natural uniqueness is enforced with separate `UNIQUE` constraints.
2. **Timestamps:** Every synced entity table includes `created_at TIMESTAMPTZ NOT NULL DEFAULT now()` and `updated_at TIMESTAMPTZ NOT NULL DEFAULT now()` (or `added_at` / `fetched_at` where domain-specific).
3. **Explicit referential integrity:** Every `REFERENCES` clause MUST specify `ON DELETE CASCADE`, `ON DELETE RESTRICT`, or `ON DELETE SET NULL` explicitly (never rely on implicit `NO ACTION`). Composite slot relationships (`episodes(season_id, title_id)`, `videos/credits/progress(episode_id, title_id)`) use composite foreign keys so a child row can never reference an episode belonging to a different title.
4. **Nullable composite uniqueness:** Use PostgreSQL `UNIQUE NULLS NOT DISTINCT` (e.g. `progress(profile_id, title_id, episode_id)` where `episode_id` is `NULL` for films).
5. **Slot invariants:** Enforced in Postgres via partial unique indexes:
   - At most one `ready` film video per `title_id` (`WHERE episode_id IS NULL AND state = 'ready'`).
   - At most one `ready` episode video per `episode_id` (`WHERE episode_id IS NOT NULL AND state = 'ready'`).
6. **Structured JSONB & enum annotations (`quay:type=`):**
   PostgreSQL `jsonb` columns are synced to SQLite as `TEXT` JSON strings. To preserve strong Kotlin typing in Room without hand-maintaining the entities, migrations annotate `jsonb` and enum columns with a standard SQL comment:
   ```sql
   COMMENT ON COLUMN titles.name IS 'quay:type=LocalizedText';
   COMMENT ON COLUMN titles.kind IS 'quay:type=TitleKind';
   COMMENT ON COLUMN videos.audio IS 'quay:type=TrackList';
   ```
   `cmd/schemagen` reads `pg_catalog.pg_description` and gives the entity's property that type in `GeneratedEntities.kt`; `Converters.kt` reads it from the JSON. Any unknown `quay:type=` annotation fails `schemagen` at generation time.
7. **Secret and server-only tables/columns are never synced:** Columns holding credentials, secrets, or internal identity claims (e.g. `tokens.hash`, `profiles.oidc_subject`) and server-only operational tables (`oidc_states`, `pairings`, `skip_segments`, `sync_applied_ops`) are excluded in `sync/sync-config.yaml` and verified against a deny-list in `cmd/schemagen`.
8. **Backwards-compatible schema evolution:** Add new synced columns as nullable (or with safe server defaults) before clients require them, and keep Kotlin enum converters non-throwing via an `UNKNOWN` fallback so older apps tolerate new wire enum values. PostgreSQL's `TIMESTAMPTZ` strings (`YYYY-MM-DD HH:MM:SS+00`) reach Room as milliseconds since 1970, which sort and index as they are; the generated SQL converts them, expanding short `±HH` offsets.

---

## 3. Server Data Layer (Go)

### Layering

```
internal/api/        Huma v2 handlers (HTTP decode/validate, auth principal, map domain ↔ HTTP DTOs)
      │
      ▼
internal/<domain>/   Domain services (catalog, auth, sync, media, skipdb) — business rules & orchestration
      │
      ▼
internal/store/      pgxpool.Pool, InTx transaction boundary, advisory locks, LISTEN/NOTIFY
  ├── migrations/    goose SQL migrations (embedded via //go:embed)
  ├── queries/       hand-written SQL per aggregate (titles.sql, progress.sql, profiles.sql, ...)
  └── sqlcgen/       generated Go structs & query methods (via sqlc)
```

### Server rules

- **No ORM, no ad-hoc SQL strings in Go code.** Every query lives in `internal/store/queries/<aggregate>.sql` and is compiled by `sqlc` against the real migration SQL.
- **Explicit JSONB domain types:** `server/internal/model/` defines Go value types (`LocalizedText`, `TitleKind`, `VideoInfo`, `Track`, etc.) wired via `sqlc.yaml` column overrides so both `sqlcgen` and Huma handlers share strong types without `map[string]any`.
- **Transactions:** Multi-statement mutations run inside `store.InTx(ctx, func(q *sqlcgen.Queries) error { ... })`. Read-only handlers call `store.Queries()` directly.
- **Stateless HA:** Never store request, auth, upload, or job state in Go process memory. Ephemeral auth flows (`oidc_states`, `pairings`) live in Postgres tables with `expires_at`; background jobs use `FOR UPDATE SKIP LOCKED` + lease timestamps; periodic leaders use PostgreSQL advisory locks (`pg_try_advisory_lock`).
- **OpenAPI as build output:** Every endpoint is registered through Huma v2 (`internal/api/api.go`). Streaming/binary routes (`PATCH /v1/uploads/{videoId}`, `GET /stream/{streamToken}/{file}`) are registered alongside their Huma `Operation` metadata so the generated `api/openapi.yaml` and live `/docs` page always cover 100% of the HTTP surface.

---

## 4. Sync Layer (PowerSync Edition 3)

`sync/sync-config.yaml` defines two auto-subscribed streams backed by the PostgreSQL logical replication publication `powersync` (provisioned in deployment over the synced tables with `wal_level=logical`):

| Stream | Scope | Tables |
| --- | --- | --- |
| `library` | Shared global bucket | `titles`, `seasons`, `episodes`, `videos` (`WHERE state = 'ready'`, excluding `uploaded_by`), `markers`, `people`, `credits`, `image_placeholders` (completed library artwork) |
| `profile` | Per-user bucket (`auth.user_id()`) | `profiles` (`id = auth.user_id()`, excluding `oidc_subject`), `progress` (`profile_id = auth.user_id()`), `tokens` (safe metadata columns only, excluding `hash`), `profile_image_placeholders` (completed discovery and avatar previews for this profile) |

Quay Connect carries device presence and in-progress uploads over a separate
WebSocket. The client keeps these snapshots in memory and clears them when
it disconnects. PostgreSQL retains upload lifecycle and the first playable
publication. Workers use PostgreSQL notifications to relay the changing
packaging measurements to API instances without updating progress rows.

### Write Routing Contract

Not all mutations belong in PowerSync's offline write queue. Quay enforces a strict split:

| Category | Examples | Path | Offline behavior |
| --- | --- | --- | --- |
| **Synced offline-capable writes** | Watch progress (`progress`) | `LocalDatabase.saveProgress` writes PowerSync's `progress` view → PowerSync `ps_crud` queue → `QuayUploadConnector` → `POST /v1/sync/upload` | Succeeds immediately in UI; queued and replayed in order when online |
| **Online-only RPCs** | TMDB search, add/delete title, delete video, set/remove/contribute manual skip markers (`PUT /v1/videos/{id}/markers/{kind}`), start playback, create/revoke API token, profile settings (`PUT /v1/me/settings`), sign-in/pairing, chunked upload | Generated `core:api` Ktor SDK directly to Quay HTTP API | Returns `DataResult.Failure(QuayError.Offline)` cleanly; UI indicates offline state |

On the server, `POST /v1/sync/upload` maintains an explicit **allow-list** of `(table, op)` pairs (currently `progress`: whole-slot `PUT` snapshots only — `LocalDatabase.saveProgress` writes via `INSERT OR REPLACE` on PowerSync's view, reading the fields it keeps in the same statement, so PowerSync emits full-slot `PUT`s containing `watched`, `position_seconds`, `duration_seconds`, `duration_updated_at`, `created_at`, and `updated_at`, preserving a cached local `duration_seconds` for offline display without advancing its `duration_updated_at` on `durationSeconds = null` resets; lossy column-diff `PATCH`es and untimestamped `DELETE`s are rejected with `422 Unprocessable Entity`), forces `profile_id` from the authenticated session (ignoring any client-supplied `profile_id`), strictly enforces that every `progress` `PUT` uses the canonical deterministic row ID (`ProgressSlotID(profile_id, title_id, episode_id)`) and carries valid client `updated_at` / optional `duration_updated_at` timestamps within the `+5m` clock-skew admission window (rejecting missing, inconsistent, or far-future timestamps with `422 Unprocessable Entity` instead of substituting server arrival time so upload order can never choose a winner), deduplicates every operation by its required stable `opId` in `sync_applied_ops` inside the same PostgreSQL transaction, serializes slot writers via transaction-scoped PostgreSQL advisory locks (`LockProgressSlot`) in deterministic order alongside `ON CONFLICT (id) DO UPDATE` so concurrent first writes never collide with `23505`, merges concurrent offline `PUT`s as a strictly commutative, associative, and idempotent Cartesian-product join-semilattice over watch state `(updated_at, watched, position_seconds)`, duration `(duration_updated_at, duration_seconds)`, and `LEAST(created_at)`, enforces strictly monotonic `updated_at` / `duration_updated_at` on online `PUT /v1/progress` writes as single atomic SQL statements, exposes keyset cursor pagination (`cursor` / `nextCursor`) on list endpoints (`GET /v1/progress`, `GET /v1/titles`), validates slot invariants inside a single PostgreSQL transaction, and returns RFC 9457 `422 Unprocessable Entity` if any operation in the batch is disallowed or invalid (leaving unexpected DB unique-constraint failures retryable as `500` rather than terminally dropping the batch).

Both Quay clients (`progressSlotId` in `core:data`) and `PUT /v1/progress` (`model.ProgressSlotID` in Go) derive deterministic **RFC 4122 UUIDv5** row IDs from `(profile_id, title_id, episode_id)` under a shared namespace UUID, so two offline devices creating and editing progress for the same slot converge on the exact same row ID. On the client, `ProfileSyncStore` composes the generated `QuayPowerSyncSchema` with a local-only `quay_local_meta` table (`QuayClientSchema`) to persist a durable, unique per-database `queueId`, wires `PowerSyncDatabase` (`connect` / `disconnect`), Room's `QuayDatabase` over the same file, `LocalDatabase`, `ProfileSession`, and `QuayUploadConnector`, and requires a non-blank `queueId` when deriving each queued entry's deterministic UUIDv5 `opId`. `ActiveProfileHost` serializes all profile lifecycle transitions (`openOrConnect` / `connectSession` / `signOut` / `close`) under `switchMutex` across Android phone, Android TV, and macOS entry points (creating a real platform-transport `QuayApiClient` and connecting PowerSync when an authenticated `QuaySessionConfig` is active, clearing persisted `QuaySessionStore` credentials synchronously on sign-out, and falling back to an offline-first local SQLite store when signed out). `QuayUploadConnector` drains pending `ps_crud` transactions in strict FIFO order as single atomic HTTP requests (rejecting transactions over the 1,000-operation cap or containing disallowed `PATCH`/`DELETE` operations upfront before sending so partial commits cannot occur), dropping terminal `4xx` rejections via an audit callback while retrying transient `401`/`408`/`429`/`5xx` responses so a permanently invalid operation can never wedge the offline queue.

---

## 5. Client Data Layer (Kotlin Multiplatform)

### Layering

```
ui/shared & ui/tv    Compose screens + ViewModels (depend ONLY on repository interfaces & domain models)
        │
        ▼
core/data
  ├── model/         Immutable Kotlin domain models & value IDs (TitleId, LocalizedText, DataResult)
  ├── repository/    Repository interfaces + PowerSync/Room + API implementations
  ├── sync/          QuayUploadConnector, QuaySyncBackend, per-profile database manager
  └── db/
        ├── GeneratedPowerSyncSchema.kt   (generated by schemagen)
        ├── GeneratedEntities.kt          (generated by schemagen: Room's tables)
        ├── GeneratedLocalTables.kt       (generated by schemagen: how they follow PowerSync's rows)
        ├── *Dao.kt                       (hand-written compile-time checked queries per feature)
        ├── Converters.kt                 (Room type converters for IDs, Instant, JSONB types)
        └── LocalDatabase.kt              (reads, watched reads, pages, and the one local write)
        │
        ▼
core/api
  ├── build/generated/openapi/            (generated by OpenAPI Generator from api/openapi.yaml)
  └── QuayApiClient.kt                    (Ktor engine config, bearer auth, ProblemDetails mapping)
```

### Client rules

1. **Local-first reactive reads:** Every read method on a repository returns `Flow<T>` from a Room DAO, through `LocalDatabase.watch`. UI never triggers manual "pull-to-refresh" HTTP GETs for catalog or progress state; PowerSync pushes updates into SQLite and Room's Flows re-emit when a table they read has changed, once per sync.
2. **Lists that can grow are paged:** a list whose length depends on the library is a `Flow<PagingData<T>>` from `LocalDatabase` (`library`, `watchlist`). It has its full length from the start, with places for what isn't loaded, so jumps and restored positions work; screens key rows by ID and give places the size of a card. After a sync it loads around the title that was on screen, wherever that is now (`FollowingPagingSource`). Each list on screen gets a flow of its own: a page under another one stays in use, and two lists on one flow throw away what the other shows, without end. Lists with a fixed limit (a Home row) stay plain `Flow<List<T>>`.
3. **DAOs only read:** they are `suspend` functions, or return `Flow` or `PagingSource`, and select only the columns a screen shows. A write to Room's tables would reach neither the server nor PowerSync's rows; a test holds DAOs to it. Entities, DAOs, queries and the database class stay in `commonMain` without reflection, so every target compiles them, and the database is built in platform code.
4. **Domain isolation:** Queries return models from `quay.data.model`, never Room's row of a table a screen only needs part of. Generated OpenAPI DTOs are `internal` to `core:api` or mapped at the repository boundary.
5. **Typed errors (`DataResult`):** Online RPCs never throw raw Ktor exceptions across the repository boundary. They return `DataResult<T>`:
   - `DataResult.Success(value: T)`
   - `DataResult.Failure(error: QuayError)` where `QuayError` is a sealed interface: `Offline`, `Unauthorized`, `NotFound`, `Conflict`, `Problem(status, title, detail)`, `Unexpected(cause)`.
6. **Typed IDs & localization:**
   - Strongly typed `@JvmInline value class` wrappers (`TitleId`, `EpisodeId`, `VideoId`, `ProfileId`, `PersonId`, `TokenId`) prevent accidentally passing an `EpisodeId` where a `TitleId` is expected.
   - `LocalizedText` provides `resolve(preferredLanguage: String, fallback: String = "")` in one place so every screen applies the exact same DE/EN/original fallback rule.
7. **Multi-profile isolation:** Each signed-in profile opens its own PowerSync SQLite file (`quay_<profileId>.db`). Switching profiles switches the active Koin profile scope cleanly; signing out a profile revokes its session token, closes and deletes its SQLite database, and purges its offline Media3 downloads. A request of an assistant for a profile that isn't open opens that profile's file beside the open one's, in an `ActiveProfileHost` of its own, and closes it when the request ends. `ProfileLoans` sees to it that no file is open twice.

### Room's tables

PowerSync keeps every synced row as JSON in `ps_data__<table>` and offers it through a view with the table's plain name. Room reads real tables, `quay_<table>`, in the same file. Triggers on `ps_data__<table>` copy each change over within the transaction that makes it, whoever makes it: a sync, a local write, a rejected upload or a sign-out.

A trigger costs several times what writing the row itself does, which adds up in a first sync. So while a sync fills an empty table, the triggers copy nothing; a trigger on `ps_sync_state`, the last thing PowerSync writes when it applies a sync, then copies the whole table at once, in the same transaction. This relies on PowerSync writing `ps_sync_state` last and with `INSERT OR REPLACE`; `LocalTablesTest` fails if an update of PowerSync changes that. A PowerSync migration that creates `ps_sync_state` anew takes the trigger with the old table, and `follow` (below) then fills everything again.

Nothing lives only in Room's tables. That is what makes them safe to throw away:

- **Update from a version without Room, or to new Room tables:** Room creates its tables, and `follow` fills them from the rows already on the device, without the network. The triggers are created in the transaction that fills a table, so a table with its triggers in place is complete, and an app killed halfway starts over from the same place. The queued writes (`ps_crud`), the queue's ID and the synced rows are never moved.
- **Going back to an older version:** it finds PowerSync's rows and queue as it knows them. Its writes still reach Room's tables through the triggers.
- **Room's version:** `QUAY_DATABASE_VERSION` only says which tables to create. A different one, up or down, creates them anew and fills them. There are no Room migrations to write. `dropAllTables` must stay `false`: it would take PowerSync's rows and the queue with it.
- **A synced table that is gone:** a version whose sync schema lacks a table drops its `ps_data__<table>` when it opens the database. The table's trigger on `ps_sync_state` stays behind, and every sync would fail on it (`no such table`). `follow` removes the triggers of all tables it doesn't know before syncing starts, so a version with Room copes with a table that was removed, and with one that only a later version had. v0.1.337 and older have no `follow`. They sync every table listed under `tables` today; once a new one is added there, going back to them still loses nothing, but they can't sync until the app is updated again.

Tables that no query reads are listed under `unread` in `sync/local-tables.yaml` and exist only as PowerSync's JSON.

**To read one more synced column:**

1. Add the nullable (or safely defaulted) column in a migration, and to `sync/sync-config.yaml` if its stream names its columns.
2. Add it to its table in `sync/local-tables.yaml`, and run `make generate`.
3. Raise `QUAY_DATABASE_VERSION`, and check in the new exported schema.

Rows get the column's value as soon as they have it in PowerSync's JSON: at once for a column that was synced but not read so far, otherwise with the next sync. Until then a `NOT NULL` column reads as its default in PostgreSQL, or as an empty value.

An app opens a database only if its tables are exactly those of the exported schema with the same version. So once a version is on main, its file under `client/core/data/schemas` must not change; CI compares it with main.

---

## 6. Testing & Quality Standards

| Layer | Tooling | What it proves |
| --- | --- | --- |
| **Postgres migrations** | `squawk` + ephemeral Postgres 18 (`initdb`/`pg_ctl`) | Safe migrations, zero lock hazards, clean up/down application |
| **Go store & queries** | `go test` + `storetest` (ephemeral real Postgres 18) | Real SQL constraints, partial unique indexes, `NULLS NOT DISTINCT`, `sqlc` queries |
| **Go HTTP & OpenAPI** | `humatest` + `quay openapi` diff check | Request validation, RFC 9457 errors, auth enforcement, zero OpenAPI drift |
| **Go static analysis** | `golangci-lint` v2 (`gofumpt`, `errcheck`, `staticcheck`, `revive`, `gosec`, `noctx`, `bodyclose`) | Zero unchecked errors, consistent formatting, security hygiene |
| **Schema parity** | `cmd/schemagen` against migrated Postgres 18 + `sync/sync-config.yaml` | 100% column/type parity across Postgres, PowerSync, and Room |
| **Client API SDK** | `kotlin.test` + Ktor `MockEngine` | Generated SDK serialization, auth header injection, RFC 9457 error mapping |
| **Client data layer** | `kotlin.test` + real PowerSync and Room over one SQLite file + `Turbine` | Real DAO queries, type converters, reactive `Flow` emissions, Room's tables following PowerSync's rows, carrying over a database from before Room, `ProfileSyncStore` durable `queueId`, and end-to-end `ps_crud` → `QuayUploadConnector` upload round trips |
| **Client ViewModels** | `kotlin.test` + `kotlinx-coroutines-test` + `Turbine` + fakes | Reactive state transitions, offline handling, navigation events |
| **Kotlin static analysis** | `detekt` 2 + `compose-rules` + Spotless (`ktlint` 1.8) + Android Lint | Compose best practices, code smells, uniform Kotlin formatting, Android/TV manifest hygiene |

## Android phone smoke test

Build a debug APK with `cd client && ./gradlew :app:android:assembleDebug`.
Install it on an Android phone, enter the HTTPS address of a deployed Quay
server, and sign in through its configured OIDC provider. In Account, the
settings button opens a page that shows the active profile and whether the
initial library sync has completed.
Restart the app to verify that the session and offline library survive, then
sign out to revoke the session and clear the local profile database.

The server needs `QUAY_PUBLIC_URL`, its OIDC client settings, and
`QUAY_SYNC_ENDPOINT` with an HTTPS PowerSync origin. Set `QUAY_JWT_KEY` to an
unpadded base64url Ed25519 seed. Register the server's `/auth/callback` with the
identity provider. PowerSync verifies the service's tokens using
`/.well-known/jwks.json` and the audience `quay-sync`.
