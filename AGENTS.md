# Quay

The Go server owns the media API. Edit its Huma handlers and the schema
sources. Regenerate the OpenAPI contract, sqlc, sync types and Kotlin SDK
with `make generate`. Verify with `make check-generated`.

- Before changing storage, sync or offline writes, read the
  [data layer guide](docs/data-layer.md).
- For playback and packaging follow the [design](docs/design.md). Check
  which shared client surfaces and TV players consume the change.
- Run `make test-server` or `make test-client` for focused feedback and
  `make check` for full verification. See the [README](README.md) for
  client updates and platform-specific checks.
