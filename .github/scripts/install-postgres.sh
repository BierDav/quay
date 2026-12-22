#!/usr/bin/env bash
# Installs the PostgreSQL 18 binaries the ephemeral store tests and schemagen start, plus any extra Ubuntu packages
# given as arguments (the media tests need ffmpeg), on a GitHub-hosted Ubuntu runner. The runner image already has
# curl, gnupg and ca-certificates, so one apt-get update covers both the PGDG and the Ubuntu archives.
set -euo pipefail

sudo install -d /usr/share/postgresql-common/pgdg
sudo curl -fsSL -o /usr/share/postgresql-common/pgdg/apt.postgresql.org.asc \
  https://www.postgresql.org/media/keys/ACCC4CF8.asc
echo "deb [signed-by=/usr/share/postgresql-common/pgdg/apt.postgresql.org.asc] https://apt.postgresql.org/pub/repos/apt $(. /etc/os-release && echo "$VERSION_CODENAME")-pgdg main" \
  | sudo tee /etc/apt/sources.list.d/pgdg.list
sudo apt-get update
sudo apt-get install -y --no-install-recommends postgresql-18 "$@"
echo "/usr/lib/postgresql/18/bin" >> "$GITHUB_PATH"
