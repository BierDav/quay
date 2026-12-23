// Command schemagen introspects the migrated PostgreSQL 18 schema alongside
// sync/sync-config.yaml and generates both the PowerSync Kotlin runtime schema
// and the SQLDelight compile-time schema so all three stay strictly in sync.
package main

import (
	"bytes"
	"context"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5/pgxpool"
	"gopkg.in/yaml.v3"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

type syncConfig struct {
	Config struct {
		Edition int `yaml:"edition"`
	} `yaml:"config"`
	Streams map[string]struct {
		AutoSubscribe bool     `yaml:"auto_subscribe"`
		Queries       []string `yaml:"queries"`
	} `yaml:"streams"`
}

type tableSpec struct {
	Stream      string
	Name        string
	Columns     []string
	WhereClause string
}

type pgColumn struct {
	Name     string
	TypeName string
	NotNull  bool
	Comment  string
}

type pgIndexColumn struct {
	Name       string
	Descending bool
}

type pgIndex struct {
	Name    string
	Columns []pgIndexColumn
}

type mappedColumn struct {
	Name          string
	PowerSyncType string // "text", "integer", "real"
	SQLiteType    string // "TEXT", "INTEGER", "REAL"
	KotlinType    string // optional SQLDelight `AS <Type>`
	NotNull       bool
}

type resolvedTable struct {
	Name    string
	Columns []mappedColumn
	Indexes []pgIndex
}

// deniedSyncColumns guarantees secret/credential columns can never be synced
// to client devices even if misconfigured in sync-config.yaml.
var deniedSyncColumns = map[string]bool{
	"tokens.hash":           true,
	"profiles.oidc_subject": true,
}

var deniedSyncTables = map[string]bool{
	"oidc_states":            true,
	"pairings":               true,
	"pairing_misses":         true,
	"skip_segments":          true,
	"sync_applied_ops":       true,
	"media_cleanup":          true,
	"video_archives":         true,
	"video_archive_entries":  true,
	"video_fallbacks":        true,
	"video_fallback_entries": true,
	"archive_cleanup":        true,
	"sto_accounts":           true,
	"sto_series":             true,
	"sto_history":            true,
	"sto_scan":               true,
	"sto_title_lookup":       true,
}

// knownQuayTypes maps `COMMENT ON COLUMN ... IS 'quay:type=<Name>'` values
// to qualified Kotlin types supported by client/core/data Adapters.kt.
//
//nolint:gosec // Type name mapping, not credentials.
var knownQuayTypes = map[string]string{
	"TitleKind":         "quay.data.model.TitleKind",
	"VideoState":        "quay.data.model.VideoState",
	"MarkerKind":        "quay.data.model.MarkerKind",
	"MarkerSource":      "quay.data.model.MarkerSource",
	"CreditKind":        "quay.data.model.CreditKind",
	"TokenKind":         "quay.data.model.TokenKind",
	"LocalizedText":     "quay.data.model.LocalizedText",
	"LocalizedTextList": "kotlin.collections.List<quay.data.model.LocalizedText>",
	"VideoInfo":         "quay.data.model.VideoInfo",
	"VideoStorage":      "quay.data.model.VideoStorage",
	"TrackList":         "kotlin.collections.List<quay.data.model.Track>",
}

var (
	selectQueryRe   = regexp.MustCompile(`(?is)^\s*SELECT\s+(.*?)\s+FROM\s+([a-z_][a-z0-9_]*)(?:\s+WHERE\s+(.*))?\s*$`)
	columnIdentRe   = regexp.MustCompile(`^[a-z_][a-z0-9_]*$`)
	profileUserIDRe = regexp.MustCompile(`(?i)\b(id|profile_id)\s*=\s*auth\.user_id\(\)`)
)

func main() {
	var (
		syncConfigPath  = flag.String("sync-config", "../sync/sync-config.yaml", "path to PowerSync sync-config.yaml")
		powersyncOut    = flag.String("powersync-out", "../client/core/data/src/commonMain/kotlin/quay/data/db/GeneratedPowerSyncSchema.kt", "output path for PowerSync Kotlin schema")
		sqldelightOut   = flag.String("sqldelight-out", "../client/core/data/src/commonMain/sqldelight/quay/data/db/00_GeneratedSchema.sq", "output path for SQLDelight schema")
		databaseURLFlag = flag.String("database-url", "", "optional existing PostgreSQL URL; boots ephemeral Postgres 18 when empty")
		checkOnly       = flag.Bool("check", false, "fail if generated files differ from disk instead of writing")
	)
	flag.Parse()

	if err := run(context.Background(), *syncConfigPath, *powersyncOut, *sqldelightOut, *databaseURLFlag, *checkOnly); err != nil {
		fmt.Fprintf(os.Stderr, "schemagen: %v\n", err)
		os.Exit(1)
	}
}

func run(ctx context.Context, syncConfigPath, powersyncOut, sqldelightOut, databaseURL string, checkOnly bool) error {
	specs, err := loadSyncSpecs(syncConfigPath)
	if err != nil {
		return err
	}

	if databaseURL == "" {
		var cluster *storetest.Cluster
		cluster, err = storetest.Start(ctx)
		if err != nil {
			return fmt.Errorf("start ephemeral postgres: %w", err)
		}
		defer func() {
			_ = cluster.Close(ctx)
		}()
		databaseURL = cluster.DatabaseURL
	}

	s, err := store.Open(ctx, databaseURL)
	if err != nil {
		return fmt.Errorf("open postgres: %w", err)
	}
	defer s.Close()

	if err := store.Migrate(ctx, s.Pool()); err != nil {
		return fmt.Errorf("migrate postgres: %w", err)
	}

	resolved := make([]resolvedTable, 0, len(specs))
	for _, spec := range specs {
		if deniedSyncTables[spec.Name] {
			return fmt.Errorf("table %q is on the client sync deny-list", spec.Name)
		}
		pgCols, err := introspectColumns(ctx, s.Pool(), spec.Name)
		if err != nil {
			return err
		}
		if len(pgCols) == 0 {
			return fmt.Errorf("synced table %q does not exist in PostgreSQL migrations", spec.Name)
		}

		selected, err := selectAndValidateColumns(spec, pgCols)
		if err != nil {
			return err
		}
		colSet := make(map[string]bool, len(selected))
		for _, c := range selected {
			colSet[c.Name] = true
		}
		indexes, err := introspectIndexes(ctx, s.Pool(), spec.Name, colSet)
		if err != nil {
			return err
		}

		resolved = append(resolved, resolvedTable{
			Name:    spec.Name,
			Columns: selected,
			Indexes: indexes,
		})
	}

	var psBuf bytes.Buffer
	writePowerSyncKotlin(&psBuf, resolved)

	var sqBuf bytes.Buffer
	writeSQLDelight(&sqBuf, resolved)

	if err := writeOrCheck(powersyncOut, psBuf.Bytes(), checkOnly); err != nil {
		return err
	}
	return writeOrCheck(sqldelightOut, sqBuf.Bytes(), checkOnly)
}

func loadSyncSpecs(path string) ([]tableSpec, error) {
	raw, err := os.ReadFile(filepath.Clean(path))
	if err != nil {
		return nil, fmt.Errorf("read sync config %s: %w", path, err)
	}
	return parseSyncConfigYAML(raw)
}

func parseSyncConfigYAML(raw []byte) ([]tableSpec, error) {
	var cfg syncConfig
	if err := yaml.Unmarshal(raw, &cfg); err != nil {
		return nil, fmt.Errorf("parse sync config: %w", err)
	}
	if cfg.Config.Edition != 3 {
		return nil, fmt.Errorf("expected sync-config edition 3, got %d", cfg.Config.Edition)
	}

	streamNames := make([]string, 0, len(cfg.Streams))
	for name := range cfg.Streams {
		streamNames = append(streamNames, name)
	}
	slices.Sort(streamNames)

	seen := make(map[string]bool)
	var specs []tableSpec
	for _, streamName := range streamNames {
		stream := cfg.Streams[streamName]
		for _, q := range stream.Queries {
			spec, err := parseSyncQuery(streamName, q)
			if err != nil {
				return nil, err
			}
			if seen[spec.Name] {
				return nil, fmt.Errorf("duplicate table %q across sync streams", spec.Name)
			}
			seen[spec.Name] = true
			specs = append(specs, spec)
		}
	}

	slices.SortFunc(specs, func(a, b tableSpec) int {
		return strings.Compare(a.Name, b.Name)
	})
	return specs, nil
}

func parseSyncQuery(streamName, q string) (tableSpec, error) {
	m := selectQueryRe.FindStringSubmatch(strings.TrimSpace(q))
	if m == nil {
		return tableSpec{}, fmt.Errorf("unsupported sync query in stream %q: %q", streamName, q)
	}
	colExpr := strings.TrimSpace(m[1])
	tableName := strings.TrimSpace(m[2])
	whereClause := strings.TrimSpace(m[3])

	if strings.Contains(colExpr, "*") {
		return tableSpec{}, fmt.Errorf("sync query for %s.%s must list columns explicitly (SELECT * is forbidden)", streamName, tableName)
	}

	var cols []string
	seenCols := make(map[string]bool)
	for part := range strings.SplitSeq(colExpr, ",") {
		col := strings.TrimSpace(part)
		if col == "" {
			continue
		}
		if !columnIdentRe.MatchString(col) {
			return tableSpec{}, fmt.Errorf("unsupported column expression %q in %s.%s", col, streamName, tableName)
		}
		if seenCols[col] {
			return tableSpec{}, fmt.Errorf("duplicate column %q in sync query for %s.%s", col, streamName, tableName)
		}
		seenCols[col] = true
		cols = append(cols, col)
	}
	if len(cols) == 0 {
		return tableSpec{}, fmt.Errorf("sync query for %s.%s must select at least one column", streamName, tableName)
	}

	if streamName == "profile" && !profileUserIDRe.MatchString(whereClause) {
		return tableSpec{}, fmt.Errorf("profile stream query for %q must filter by auth.user_id()", tableName)
	}

	return tableSpec{
		Stream:      streamName,
		Name:        tableName,
		Columns:     cols,
		WhereClause: whereClause,
	}, nil
}

func introspectColumns(ctx context.Context, pool *pgxpool.Pool, table string) ([]pgColumn, error) {
	const query = `
		SELECT
			a.attname,
			t.typname,
			a.attnotnull,
			COALESCE(d.description, '')
		FROM pg_attribute a
		JOIN pg_class c ON c.oid = a.attrelid
		JOIN pg_namespace n ON n.oid = c.relnamespace
		JOIN pg_type t ON t.oid = a.atttypid
		LEFT JOIN pg_description d ON d.objoid = a.attrelid AND d.objsubid = a.attnum
		WHERE n.nspname = 'public'
		  AND c.relname = $1
		  AND a.attnum > 0
		  AND NOT a.attisdropped
		ORDER BY a.attnum`

	rows, err := pool.Query(ctx, query, table)
	if err != nil {
		return nil, fmt.Errorf("introspect columns for %s: %w", table, err)
	}
	defer rows.Close()

	var cols []pgColumn
	for rows.Next() {
		var c pgColumn
		if err := rows.Scan(&c.Name, &c.TypeName, &c.NotNull, &c.Comment); err != nil {
			return nil, fmt.Errorf("scan column for %s: %w", table, err)
		}
		cols = append(cols, c)
	}
	return cols, rows.Err()
}

func introspectIndexes(ctx context.Context, pool *pgxpool.Pool, table string, syncedCols map[string]bool) ([]pgIndex, error) {
	// Include plain indexes plus non-unique IS NOT NULL partial lookup indexes
	// (such as videos_episode_id_idx and credits_episode_id_idx). Exclude primary
	// keys, expression indexes, INCLUDE non-key columns, and partial state-filter
	// or partial unique indexes that do not translate directly to PowerSync.
	const query = `
		SELECT
			ic.relname AS index_name,
			ARRAY_AGG(a.attname ORDER BY ord.n) AS columns,
			ARRAY_AGG(((ix.indoption[ord.n - 1] & 1) <> 0) ORDER BY ord.n) AS descending_flags
		FROM pg_index ix
		JOIN pg_class tc ON tc.oid = ix.indrelid
		JOIN pg_namespace tn ON tn.oid = tc.relnamespace
		JOIN pg_class ic ON ic.oid = ix.indexrelid
		CROSS JOIN LATERAL unnest(ix.indkey) WITH ORDINALITY AS ord(attnum, n)
		JOIN pg_attribute a ON a.attrelid = tc.oid AND a.attnum = ord.attnum
		WHERE tn.nspname = 'public'
		  AND tc.relname = $1
		  AND NOT ix.indisprimary
		  AND ix.indexprs IS NULL
		  AND ord.n <= ix.indnkeyatts
		  AND (
		      ix.indpred IS NULL
		      OR (NOT ix.indisunique AND pg_get_expr(ix.indpred, ix.indrelid) ~ '^\([a-z_][a-z0-9_]* IS NOT NULL\)$')
		  )
		GROUP BY ic.relname
		ORDER BY ic.relname`

	rows, err := pool.Query(ctx, query, table)
	if err != nil {
		return nil, fmt.Errorf("introspect indexes for %s: %w", table, err)
	}
	defer rows.Close()

	var indexes []pgIndex
	for rows.Next() {
		var (
			name  string
			cols  []string
			descs []bool
		)
		if err := rows.Scan(&name, &cols, &descs); err != nil {
			return nil, fmt.Errorf("scan index for %s: %w", table, err)
		}
		if len(cols) == 0 || len(cols) != len(descs) {
			continue
		}
		if idxCols := projectIndexColumns(cols, descs, syncedCols); len(idxCols) > 0 {
			indexes = append(indexes, pgIndex{Name: name, Columns: idxCols})
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return pruneRedundantIndexes(indexes), nil
}

// projectIndexColumns converts a PostgreSQL index column list into a PowerSync
// client SQLite index definition. PowerSync implicitly owns the primary-key `id`
// column and forbids referencing `id` in Table.indexes, so we retain the synced
// leftmost prefix up to any `id` tie-breaker (e.g. `(profile_id, updated_at DESC, id DESC)`
// becomes `(profile_id, updated_at DESC)`, while `(id, title_id)` is skipped).
// Any index referencing an unsynced column before `id` is dropped.
func projectIndexColumns(cols []string, descs []bool, syncedCols map[string]bool) []pgIndexColumn {
	idxCols := make([]pgIndexColumn, 0, len(cols))
	for i, col := range cols {
		if col == "id" {
			break
		}
		if !syncedCols[col] {
			return nil
		}
		idxCols = append(idxCols, pgIndexColumn{
			Name:       col,
			Descending: descs[i],
		})
	}
	return idxCols
}

// pruneRedundantIndexes drops any index whose ordered column list (including
// sort direction) is a leftmost prefix of another index on the same table.
func pruneRedundantIndexes(indexes []pgIndex) []pgIndex {
	out := make([]pgIndex, 0, len(indexes))
	for i, candidate := range indexes {
		redundant := false
		for j, other := range indexes {
			if i == j {
				continue
			}
			if len(other.Columns) > len(candidate.Columns) && hasColumnPrefix(other.Columns, candidate.Columns) {
				redundant = true
				break
			}
			// Exact duplicate column list: keep the lexicographically earlier name.
			if len(other.Columns) == len(candidate.Columns) &&
				hasColumnPrefix(other.Columns, candidate.Columns) &&
				other.Name < candidate.Name {
				redundant = true
				break
			}
		}
		if !redundant {
			out = append(out, candidate)
		}
	}
	return out
}

func hasColumnPrefix(full, prefix []pgIndexColumn) bool {
	if len(prefix) > len(full) {
		return false
	}
	for i := range prefix {
		if full[i] != prefix[i] {
			return false
		}
	}
	return true
}

func selectAndValidateColumns(spec tableSpec, pgCols []pgColumn) ([]mappedColumn, error) {
	byName := make(map[string]pgColumn, len(pgCols))
	for _, c := range pgCols {
		byName[c.Name] = c
	}

	chosen := make([]pgColumn, 0, len(spec.Columns))
	for _, name := range spec.Columns {
		c, ok := byName[name]
		if !ok {
			return nil, fmt.Errorf("sync-config selects unknown column %s.%s", spec.Name, name)
		}
		chosen = append(chosen, c)
	}

	hasID := false
	mapped := make([]mappedColumn, 0, len(chosen))
	for _, c := range chosen {
		fqCol := spec.Name + "." + c.Name
		if deniedSyncColumns[fqCol] {
			return nil, fmt.Errorf("column %s is on the client sync deny-list", fqCol)
		}
		if c.Name == "id" {
			hasID = true
		}
		mc, err := mapColumn(spec.Name, c)
		if err != nil {
			return nil, err
		}
		mapped = append(mapped, mc)
	}
	if !hasID {
		return nil, fmt.Errorf("synced table %q must select an 'id' column for PowerSync", spec.Name)
	}
	return mapped, nil
}

func mapColumn(table string, c pgColumn) (mappedColumn, error) {
	mc := mappedColumn{
		Name:    c.Name,
		NotNull: c.NotNull,
	}

	switch c.TypeName {
	case "uuid":
		mc.PowerSyncType = "text"
		mc.SQLiteType = "TEXT"
	case "text", "varchar", "bpchar", "date":
		mc.PowerSyncType = "text"
		mc.SQLiteType = "TEXT"
	case "timestamptz", "timestamp":
		mc.PowerSyncType = "text"
		mc.SQLiteType = "TEXT"
		mc.KotlinType = "kotlin.time.Instant"
	case "jsonb", "json":
		mc.PowerSyncType = "text"
		mc.SQLiteType = "TEXT"
	case "int2", "int4", "int8":
		mc.PowerSyncType = "integer"
		mc.SQLiteType = "INTEGER"
	case "bool":
		mc.PowerSyncType = "integer"
		mc.SQLiteType = "INTEGER"
		mc.KotlinType = "kotlin.Boolean"
	case "float4", "float8", "numeric":
		mc.PowerSyncType = "real"
		mc.SQLiteType = "REAL"
	default:
		return mappedColumn{}, fmt.Errorf("unsupported PostgreSQL type %q on %s.%s", c.TypeName, table, c.Name)
	}

	if c.Comment != "" {
		for token := range strings.FieldsSeq(c.Comment) {
			if typeName, ok := strings.CutPrefix(token, "quay:type="); ok {
				kt, exists := knownQuayTypes[typeName]
				if !exists {
					return mappedColumn{}, fmt.Errorf("unknown quay:type=%q on %s.%s", typeName, table, c.Name)
				}
				mc.KotlinType = kt
			}
		}
	}

	return mc, nil
}

func writePowerSyncKotlin(buf *bytes.Buffer, tables []resolvedTable) {
	buf.WriteString("// Generated by server/cmd/schemagen from PostgreSQL migrations and sync/sync-config.yaml.\n")
	buf.WriteString("// DO NOT EDIT MANUALLY — run `make generate` from the repository root.\n\n")
	buf.WriteString("package quay.data.db\n\n")
	buf.WriteString("import com.powersync.db.schema.Column\n")
	buf.WriteString("import com.powersync.db.schema.Index\n")
	buf.WriteString("import com.powersync.db.schema.IndexedColumn\n")
	buf.WriteString("import com.powersync.db.schema.Schema\n")
	buf.WriteString("import com.powersync.db.schema.Table\n\n")
	buf.WriteString("public val QuayPowerSyncSchema: Schema = Schema(\n")

	for _, tbl := range tables {
		fmt.Fprintf(buf, "    Table(\n")
		fmt.Fprintf(buf, "        name = %q,\n", tbl.Name)
		buf.WriteString("        columns = listOf(\n")
		for _, col := range tbl.Columns {
			// PowerSync automatically manages the implicit `id TEXT` column and
			// rejects an explicit `id` entry in Table.columns.
			if col.Name == "id" {
				continue
			}
			fmt.Fprintf(buf, "            Column.%s(%q),\n", col.PowerSyncType, col.Name)
		}
		buf.WriteString("        ),\n")
		if len(tbl.Indexes) > 0 {
			buf.WriteString("        indexes = listOf(\n")
			for _, idx := range tbl.Indexes {
				fmt.Fprintf(buf, "            Index(\n")
				fmt.Fprintf(buf, "                name = %q,\n", idx.Name)
				buf.WriteString("                columns = listOf(\n")
				for _, col := range idx.Columns {
					if col.Descending {
						fmt.Fprintf(buf, "                    IndexedColumn.descending(%q),\n", col.Name)
					} else {
						fmt.Fprintf(buf, "                    IndexedColumn.ascending(%q),\n", col.Name)
					}
				}
				buf.WriteString("                ),\n")
				buf.WriteString("            ),\n")
			}
			buf.WriteString("        ),\n")
		}
		buf.WriteString("    ),\n")
	}

	buf.WriteString(")\n")
}

func writeSQLDelight(buf *bytes.Buffer, tables []resolvedTable) {
	buf.WriteString("-- Generated by server/cmd/schemagen from PostgreSQL migrations and sync/sync-config.yaml.\n")
	buf.WriteString("-- DO NOT EDIT MANUALLY — run `make generate` from the repository root.\n")
	buf.WriteString("--\n")
	buf.WriteString("-- Compile-time table definitions matching PowerSync's runtime views.\n")
	buf.WriteString("-- At runtime, PowerSync manages the schema; these statements exist so\n")
	buf.WriteString("-- SQLDelight validates all hand-written feature queries at build time.\n\n")

	for i, tbl := range tables {
		fmt.Fprintf(buf, "CREATE TABLE %s (\n", tbl.Name)
		for j, col := range tbl.Columns {
			var parts []string
			parts = append(parts, col.Name, col.SQLiteType)
			if col.KotlinType != "" {
				parts = append(parts, "AS", col.KotlinType)
			}
			if col.Name == "id" {
				parts = append(parts, "NOT NULL PRIMARY KEY")
			} else if col.NotNull {
				parts = append(parts, "NOT NULL")
			}
			comma := ","
			if j == len(tbl.Columns)-1 {
				comma = ""
			}
			fmt.Fprintf(buf, "    %s%s\n", strings.Join(parts, " "), comma)
		}
		buf.WriteString(");\n")
		if i < len(tables)-1 {
			buf.WriteString("\n")
		}
	}
}

func writeOrCheck(path string, content []byte, checkOnly bool) error {
	cleanPath := filepath.Clean(path)
	if checkOnly {
		existing, err := os.ReadFile(cleanPath)
		if err != nil {
			return fmt.Errorf("missing generated file %s: %w", cleanPath, err)
		}
		if !bytes.Equal(existing, content) {
			return fmt.Errorf("generated file %s is out of date; run `make generate`", cleanPath)
		}
		return nil
	}

	if err := os.MkdirAll(filepath.Dir(cleanPath), 0o750); err != nil {
		return fmt.Errorf("mkdir for %s: %w", cleanPath, err)
	}
	existing, err := os.ReadFile(cleanPath)
	if err == nil && bytes.Equal(existing, content) {
		return nil
	}
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("read %s: %w", cleanPath, err)
	}
	//nolint:gosec // Committed generated Kotlin/SQL source files should be world-readable.
	if err := os.WriteFile(cleanPath, content, 0o644); err != nil {
		return fmt.Errorf("write %s: %w", cleanPath, err)
	}
	return nil
}
