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
        └──► + sync/sync-config.yaml
                 │
                 ▼
         cmd/schemagen (introspects real Postgres 18 catalog)
                 ├──► client/core/data/.../GeneratedPowerSyncSchema.kt  (PowerSync runtime schema)
                 └──► client/core/data/.../00_GeneratedSchema.sq        (SQLDelight compile-time tables)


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

**CI Drift Gate:** Every pull request runs `make check-generated`, which regenerates `sqlcgen/`, `api/openapi.yaml`, `GeneratedPowerSyncSchema.kt`, and `00_GeneratedSchema.sq` and fails if `git diff` is non-empty. No hand-edited generated files are ever allowed.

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
   PostgreSQL `jsonb` columns are synced to SQLite as `TEXT` JSON strings. To preserve strong Kotlin typing in SQLDelight without hand-maintaining column adapters, migrations annotate `jsonb` and enum columns with a standard SQL comment:
   ```sql
   COMMENT ON COLUMN titles.name IS 'quay:type=LocalizedText';
   COMMENT ON COLUMN titles.kind IS 'quay:type=TitleKind';
   COMMENT ON COLUMN videos.audio IS 'quay:type=TrackList';
   ```
   `cmd/schemagen` reads `pg_catalog.pg_description` and emits the exact SQLDelight `AS <KotlinType>` column declarations in `00_GeneratedSchema.sq`. Any unknown `quay:type=` annotation fails `schemagen` at generation time.
7. **Secret and server-only tables/columns are never synced:** Columns holding credentials, secrets, or internal identity claims (e.g. `tokens.hash`, `profiles.oidc_subject`) and server-only operational tables (`oidc_states`, `pairings`, `skip_segments`, `sync_applied_ops`) are excluded in `sync/sync-config.yaml` and verified against a deny-list in `cmd/schemagen`.
8. **Backwards-compatible schema evolution:** Add new synced columns as nullable (or with safe server defaults) before clients require them, keep Kotlin enum adapters non-throwing via an `UNKNOWN` fallback so older apps tolerate new wire enum values, and normalize PostgreSQL `pgoutput` `TIMESTAMPTZ` strings (`YYYY-MM-DD HH:MM:SS+00`) in `InstantAdapter` while sorting with SQLite's `julianday(...)` (expanding short `±HH` offsets to `±HH:00`).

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
| **Synced offline-capable writes** | Watch progress (`progress`) | Local SQLDelight write → PowerSync `ps_crud` queue → `QuayUploadConnector` → `POST /v1/sync/upload` | Succeeds immediately in UI; queued and replayed in order when online |
| **Online-only RPCs** | TMDB search, add/delete title, delete video, set/remove/contribute manual skip markers (`PUT /v1/videos/{id}/markers/{kind}`), start playback, create/revoke API token, profile settings (`PUT /v1/me/settings`), sign-in/pairing, chunked upload | Generated `core:api` Ktor SDK directly to Quay HTTP API | Returns `DataResult.Failure(QuayError.Offline)` cleanly; UI indicates offline state |

On the server, `POST /v1/sync/upload` maintains an explicit **allow-list** of `(table, op)` pairs (currently `progress`: whole-slot `PUT` snapshots only — `OfflineFirstProgressRepository.saveProgress` writes via `INSERT OR REPLACE` so PowerSync emits full-slot `PUT`s containing `watched`, `position_seconds`, `duration_seconds`, `duration_updated_at`, `created_at`, and `updated_at`, preserving a cached local `duration_seconds` for offline display without advancing its `duration_updated_at` on `durationSeconds = null` resets; lossy column-diff `PATCH`es and untimestamped `DELETE`s are rejected with `422 Unprocessable Entity`), forces `profile_id` from the authenticated session (ignoring any client-supplied `profile_id`), strictly enforces that every `progress` `PUT` uses the canonical deterministic row ID (`ProgressSlotID(profile_id, title_id, episode_id)`) and carries valid client `updated_at` / optional `duration_updated_at` timestamps within the `+5m` clock-skew admission window (rejecting missing, inconsistent, or far-future timestamps with `422 Unprocessable Entity` instead of substituting server arrival time so upload order can never choose a winner), deduplicates every operation by its required stable `opId` in `sync_applied_ops` inside the same PostgreSQL transaction, serializes slot writers via transaction-scoped PostgreSQL advisory locks (`LockProgressSlot`) in deterministic order alongside `ON CONFLICT (id) DO UPDATE` so concurrent first writes never collide with `23505`, merges concurrent offline `PUT`s as a strictly commutative, associative, and idempotent Cartesian-product join-semilattice over watch state `(updated_at, watched, position_seconds)`, duration `(duration_updated_at, duration_seconds)`, and `LEAST(created_at)`, enforces strictly monotonic `updated_at` / `duration_updated_at` on online `PUT /v1/progress` writes as single atomic SQL statements, exposes keyset cursor pagination (`cursor` / `nextCursor`) on list endpoints (`GET /v1/progress`, `GET /v1/titles`), validates slot invariants inside a single PostgreSQL transaction, and returns RFC 9457 `422 Unprocessable Entity` if any operation in the batch is disallowed or invalid (leaving unexpected DB unique-constraint failures retryable as `500` rather than terminally dropping the batch).

Both Quay clients (`progressSlotId` in `core:data`) and `PUT /v1/progress` (`model.ProgressSlotID` in Go) derive deterministic **RFC 4122 UUIDv5** row IDs from `(profile_id, title_id, episode_id)` under a shared namespace UUID, so two offline devices creating and editing progress for the same slot converge on the exact same row ID. On the client, `ProfileSyncStore` composes the generated `QuayPowerSyncSchema` with a local-only `quay_local_meta` table (`QuayClientSchema`) to persist a durable, unique per-database `queueId`, wires `PowerSyncDatabase` (`connect` / `disconnect`), `PowerSyncDriver`, `QuayDatabase`, `ProfileSession`, and `QuayUploadConnector`, and requires a non-blank `queueId` when deriving each queued entry's deterministic UUIDv5 `opId`. `ActiveProfileHost` serializes all profile lifecycle transitions (`openOrConnect` / `connectSession` / `signOut` / `close`) under `switchMutex` across Android phone, Android TV, and macOS entry points (creating a real platform-transport `QuayApiClient` and connecting PowerSync when an authenticated `QuaySessionConfig` is active, clearing persisted `QuaySessionStore` credentials synchronously on sign-out, and falling back to an offline-first local SQLite store when signed out). `QuayUploadConnector` drains pending `ps_crud` transactions in strict FIFO order as single atomic HTTP requests (rejecting transactions over the 1,000-operation cap or containing disallowed `PATCH`/`DELETE` operations upfront before sending so partial commits cannot occur), dropping terminal `4xx` rejections via an audit callback while retrying transient `401`/`408`/`429`/`5xx` responses so a permanently invalid operation can never wedge the offline queue.

---

## 5. Client Data Layer (Kotlin Multiplatform)

### Layering

```
ui/shared & ui/tv    Compose screens + ViewModels (depend ONLY on repository interfaces & domain models)
        │
        ▼
core/data
  ├── model/         Immutable Kotlin domain models & value IDs (TitleId, LocalizedText, DataResult)
  ├── repository/    Repository interfaces + PowerSync/SQLDelight + API implementations
  ├── sync/          QuayUploadConnector, QuaySyncBackend, per-profile database manager
  └── db/
        ├── GeneratedPowerSyncSchema.kt   (generated by schemagen)
        ├── 00_GeneratedSchema.sq         (generated by schemagen)
        ├── *.sq                          (hand-written compile-time checked queries per feature)
        └── Adapters.kt                   (SQLDelight ColumnAdapters for Uuid, Instant, JSONB types)
        │
        ▼
core/api
  ├── build/generated/openapi/            (generated by OpenAPI Generator from api/openapi.yaml)
  └── QuayApiClient.kt                    (Ktor engine config, bearer auth, ProblemDetails mapping)
```

### Client rules

1. **Local-first reactive reads:** Every read method on a repository returns `Flow<T>` backed by SQLDelight `.asFlow().mapToList(dispatcher)` / `.mapToOneOrNull(dispatcher)` over `PowerSyncDriver`. UI never triggers manual "pull-to-refresh" HTTP GETs for catalog or progress state; PowerSync pushes updates into SQLite and SQLDelight Flows re-emit automatically.
2. **Async SQLDelight generation:** Because `PowerSyncDriver` executes asynchronously (`QueryResult.AsyncValue`), SQLDelight is configured with `generateAsync.set(true)`. All generated query executions are `suspend` functions, keeping main-thread safety enforced by the compiler.
3. **Domain isolation:** Generated SQLDelight row classes and generated OpenAPI DTOs are `internal` to `core:data` and `core:api` (or mapped at the repository boundary). `ui/shared` and `ui/tv` ONLY import `quay.data.model.*` and `quay.data.repository.*`.
4. **Typed errors (`DataResult`):** Online RPCs never throw raw Ktor exceptions across the repository boundary. They return `DataResult<T>`:
   - `DataResult.Success(value: T)`
   - `DataResult.Failure(error: QuayError)` where `QuayError` is a sealed interface: `Offline`, `Unauthorized`, `NotFound`, `Conflict`, `Problem(status, title, detail)`, `Unexpected(cause)`.
5. **Typed IDs & localization:**
   - Strongly typed `@JvmInline value class` wrappers (`TitleId`, `EpisodeId`, `VideoId`, `ProfileId`, `PersonId`, `TokenId`) prevent accidentally passing an `EpisodeId` where a `TitleId` is expected.
   - `LocalizedText` provides `resolve(preferredLanguage: String, fallback: String = "")` in one place so every screen applies the exact same DE/EN/original fallback rule.
6. **Multi-profile isolation:** Each signed-in profile opens its own PowerSync SQLite file (`quay_<profileId>.db`). Switching profiles switches the active Koin profile scope cleanly; signing out a profile revokes its session token, closes and deletes its SQLite database, and purges its offline Media3 downloads.

---

## 6. Testing & Quality Standards

| Layer | Tooling | What it proves |
| --- | --- | --- |
| **Postgres migrations** | `squawk` + ephemeral Postgres 18 (`initdb`/`pg_ctl`) | Safe migrations, zero lock hazards, clean up/down application |
| **Go store & queries** | `go test` + `storetest` (ephemeral real Postgres 18) | Real SQL constraints, partial unique indexes, `NULLS NOT DISTINCT`, `sqlc` queries |
| **Go HTTP & OpenAPI** | `humatest` + `quay openapi` diff check | Request validation, RFC 9457 errors, auth enforcement, zero OpenAPI drift |
| **Go static analysis** | `golangci-lint` v2 (`gofumpt`, `errcheck`, `staticcheck`, `revive`, `gosec`, `noctx`, `bodyclose`) | Zero unchecked errors, consistent formatting, security hygiene |
| **Schema parity** | `cmd/schemagen` against migrated Postgres 18 + `sync/sync-config.yaml` | 100% column/type parity across Postgres, PowerSync, and SQLDelight |
| **Client API SDK** | `kotlin.test` + Ktor `MockEngine` | Generated SDK serialization, auth header injection, RFC 9457 error mapping |
| **Client data layer** | `kotlin.test` + real PowerSync (`DatabaseDriverFactory` + `PowerSyncDriver`) + SQLDelight SQLite + `Turbine` | Real `.sq` queries, column adapters, reactive `Flow` emissions, `ProfileSyncStore` durable `queueId`, and end-to-end `ps_crud` → `QuayUploadConnector` upload round trips |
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
