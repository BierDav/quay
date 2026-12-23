SHELL := /usr/bin/env bash
.DEFAULT_GOAL := check

.PHONY: help generate check-generated lint lint-server lint-migrations lint-client \
        test test-server test-client check build-server build-client build-web tizen test-tizen format

help: ## Show available targets
	@awk 'BEGIN {FS = ":.*##"} /^[a-zA-Z0-9_-]+:.*##/ {printf "  %-18s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

# What schemagen and Room write into the client, checked in with the rest.
CLIENT_GENERATED := 'client/core/data/src/commonMain/kotlin/quay/data/db/Generated*.kt' client/core/data/schemas

generate: ## Regenerate sqlc queries, OpenAPI spec, PowerSync/Room schemas, and KMP API SDK
	cd server && sqlc generate
	cd server && go run ./cmd/quay openapi -o ../api/openapi.yaml
	cd server && go run ./cmd/schemagen
	cd client && ./gradlew :core:api:openApiGenerate :core:data:kspKotlinJvm :core:data:copyRoomSchemas

check-generated: ## Verify all generated artifacts are up to date (zero drift)
	cd server && sqlc generate
	cd server && go run ./cmd/quay openapi -o ../api/openapi.yaml
	cd server && go run ./cmd/schemagen --check
	cd client && ./gradlew :core:data:kspKotlinJvm :core:data:copyRoomSchemas
	git diff --exit-code -- server/internal/store/sqlcgen api/openapi.yaml $(CLIENT_GENERATED)
	test -z "$$(git status --porcelain -- server/internal/store/sqlcgen api/openapi.yaml $(CLIENT_GENERATED))"

lint-migrations: ## Lint PostgreSQL up migrations with squawk
	@set -euo pipefail; \
	for f in server/internal/store/migrations/*.sql; do \
		awk '/^-- \+goose Down/{exit} {print}' "$$f" | squawk --config .squawk.toml; \
	done

lint-server: lint-migrations ## Run golangci-lint and migration linter
	cd server && golangci-lint run

lint-client: ## Run Spotless (ktlint) and Detekt across all client modules
	cd client && ./gradlew spotlessCheck detekt

lint: lint-server lint-client ## Run all server and client linters

format: ## Auto-format Kotlin and Go code
	cd server && golangci-lint fmt
	cd client && ./gradlew spotlessApply

test-server: ## Run Go unit and ephemeral PostgreSQL 18 integration tests
	cd server && go test -race ./...

test-client: ## Run Kotlin Multiplatform & Android unit tests, lint, Spotless, and Detekt
	cd client && ./gradlew check

test: test-server test-client ## Run all server and client tests

build-server: ## Build the quay server binary
	cd server && go build -o ../bin/quay ./cmd/quay

build-client: ## Compile Android debug APK, macOS desktop client and browser app
	cd client && ./gradlew :app:android:assembleDebug :app:desktop:compileKotlin :app:web:wasmJsBrowserDistribution

build-web: ## Build the browser app the server image serves (client/app/web/build/dist/wasmJs/productionExecutable)
	cd client && ./gradlew :app:web:wasmJsBrowserDistribution

tizen: ## Package the Samsung TV launcher as tizen/build/Quay.wgt (QUAY_TV_URL, TIZEN_SECURITY_PROFILE; see docs/samsung-tv.md)
	tizen/build.sh

test-tizen: ## Test the Samsung TV launcher's bridge rules with Node
	node --test tizen/test/*.test.js

check: check-generated lint-server test build-client ## Run full CI-equivalent verification
