package main

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"

	"gopkg.in/yaml.v3"
)

// localTablePrefix names Room's tables. PowerSync's views keep the plain names, and its Room integration ignores
// tables whose name starts with "ps_" or "room_".
const localTablePrefix = "quay_"

// searchColumn is the text the full-text search of a table indexes.
const searchColumn = "search_text"

// localConfig is sync/local-tables.yaml.
type localConfig struct {
	Tables map[string]localTableConfig `yaml:"tables"`
	Unread []string                    `yaml:"unread"`
}

type localTableConfig struct {
	Entity     string     `yaml:"entity"`
	Columns    []string   `yaml:"columns"`
	SearchText []string   `yaml:"search_text"`
	Indexes    [][]string `yaml:"indexes"`
	// Missing overrides what a column is in a row synced before the column existed, as SQL; else it is PostgreSQL's default.
	Missing map[string]string `yaml:"missing"`
}

// localColumn is one column of a Room table together with the SQL that reads it from PowerSync's row.
type localColumn struct {
	Name       string
	Property   string
	SQLiteType string
	KotlinType string
	NotNull    bool
	// Default stands in for a value the synced row lacks, as rows synced before the column existed do.
	Default string
	// value reads the column from the JSON in the given expression ("data" or "new.data").
	value func(data string) string
}

type localTable struct {
	Source  string
	Name    string
	Entity  string
	Columns []localColumn
	Indexes []pgIndex
}

// idTypes maps ID columns to the Kotlin value class that keeps them apart.
var idTypes = map[string]string{
	"titles.id":   "TitleId",
	"episodes.id": "EpisodeId",
	"videos.id":   "VideoId",
	"profiles.id": "ProfileId",
	"title_id":    "TitleId",
	"episode_id":  "EpisodeId",
	"video_id":    "VideoId",
	"profile_id":  "ProfileId",
}

var (
	stringDefaultRe = regexp.MustCompile(`^'((?:[^']|'')*)'::[a-z ]+$`)
	numberDefaultRe = regexp.MustCompile(`^-?[0-9]+(\.[0-9]+)?$`)
)

func loadLocalConfig(path string) (localConfig, error) {
	raw, err := os.ReadFile(filepath.Clean(path))
	if err != nil {
		return localConfig{}, fmt.Errorf("read local tables %s: %w", path, err)
	}
	var cfg localConfig
	decoder := yaml.NewDecoder(bytes.NewReader(raw))
	decoder.KnownFields(true)
	if err := decoder.Decode(&cfg); err != nil {
		return localConfig{}, fmt.Errorf("parse local tables: %w", err)
	}
	return cfg, nil
}

// resolveLocalTables checks the config against the synced tables and works out every Room table.
func resolveLocalTables(cfg localConfig, synced []resolvedTable) ([]localTable, error) {
	known := make(map[string]bool, len(synced))
	var tables []localTable
	for _, source := range synced {
		known[source.Name] = true
		tableCfg, read := cfg.Tables[source.Name]
		unread := slices.Contains(cfg.Unread, source.Name)
		if read == unread {
			return nil, fmt.Errorf("synced table %q must be under either `tables` or `unread` in local-tables.yaml", source.Name)
		}
		if unread {
			continue
		}
		table, err := resolveLocalTable(source, tableCfg)
		if err != nil {
			return nil, err
		}
		tables = append(tables, table)
	}
	for name := range cfg.Tables {
		if !known[name] {
			return nil, fmt.Errorf("local-tables.yaml reads %q, which is not synced", name)
		}
	}
	for _, name := range cfg.Unread {
		if !known[name] {
			return nil, fmt.Errorf("local-tables.yaml lists %q as unread, but it is not synced", name)
		}
	}
	return tables, nil
}

func resolveLocalTable(source resolvedTable, cfg localTableConfig) (localTable, error) {
	if cfg.Entity == "" {
		return localTable{}, fmt.Errorf("local table %q needs an entity name", source.Name)
	}
	byName := make(map[string]mappedColumn, len(source.Columns))
	for _, column := range source.Columns {
		byName[column.Name] = column
	}

	table := localTable{Source: source.Name, Name: localTablePrefix + source.Name, Entity: cfg.Entity}
	id := localColumn{Name: "id", Property: "id", SQLiteType: "TEXT", KotlinType: "String", NotNull: true}
	if idType, ok := idTypes[source.Name+".id"]; ok {
		id.KotlinType = "quay.data.model." + idType
	}
	table.Columns = append(table.Columns, id)
	seen := map[string]bool{"id": true}
	for _, name := range cfg.Columns {
		column, ok := byName[name]
		if !ok {
			return localTable{}, fmt.Errorf("local table %q reads %q, which is not synced", source.Name, name)
		}
		if seen[name] {
			return localTable{}, fmt.Errorf("local table %q lists %q twice", source.Name, name)
		}
		seen[name] = true
		local := newLocalColumn(column)
		if missing, ok := cfg.Missing[name]; ok {
			local.Default = missing
		}
		table.Columns = append(table.Columns, local)
	}
	for name := range cfg.Missing {
		if !seen[name] {
			return localTable{}, fmt.Errorf("local table %q has a missing value for %q, which it does not read", source.Name, name)
		}
	}
	if len(cfg.SearchText) > 0 {
		column, err := newSearchColumn(source.Name, cfg.SearchText, byName)
		if err != nil {
			return localTable{}, err
		}
		seen[searchColumn] = true
		table.Columns = append(table.Columns, column)
	}

	for _, definition := range cfg.Indexes {
		index := pgIndex{Name: "index_" + table.Name}
		for _, part := range definition {
			name, direction, _ := strings.Cut(part, " ")
			if !seen[name] || (direction != "" && direction != "desc") {
				return localTable{}, fmt.Errorf("local table %q has an index on %q", source.Name, part)
			}
			index.Name += "_" + name
			index.Columns = append(index.Columns, pgIndexColumn{Name: name, Descending: direction == "desc"})
		}
		table.Indexes = append(table.Indexes, index)
	}
	return table, nil
}

func newLocalColumn(source mappedColumn) localColumn {
	column := localColumn{
		Name:       source.Name,
		Property:   camelCase(source.Name),
		SQLiteType: source.SQLiteType,
		KotlinType: source.KotlinType,
		NotNull:    source.NotNull,
	}
	key := sqlString(source.Name)
	if source.KotlinType == instantType {
		// Milliseconds since 1970: they sort and index as they are, whatever text form the row arrived in.
		column.SQLiteType = "INTEGER"
		column.value = func(data string) string { return epochMillis(data + " ->> " + key) }
	} else {
		column.value = func(data string) string {
			return fmt.Sprintf("CAST(%s ->> %s AS %s)", data, key, source.SQLiteType)
		}
	}
	if idType, ok := idTypes[source.Name]; ok {
		column.KotlinType = "quay.data.model." + idType
	}
	if column.KotlinType == "" {
		column.KotlinType = map[string]string{"TEXT": "String", "INTEGER": "Long", "REAL": "Double"}[source.SQLiteType]
	}
	if source.NotNull {
		column.Default = localDefault(source, column.SQLiteType)
	}
	return column
}

// newSearchColumn joins the texts to search: every language of a localized column, and plain columns as they are.
func newSearchColumn(table string, sources []string, byName map[string]mappedColumn) (localColumn, error) {
	for _, name := range sources {
		if _, ok := byName[name]; !ok {
			return localColumn{}, fmt.Errorf("local table %q searches %q, which is not synced", table, name)
		}
	}
	return localColumn{
		Name:       searchColumn,
		Property:   camelCase(searchColumn),
		SQLiteType: "TEXT",
		KotlinType: "String",
		NotNull:    true,
		Default:    "''",
		value: func(data string) string {
			parts := make([]string, 0, len(sources))
			for _, name := range sources {
				value := data + " ->> " + sqlString(name)
				if strings.HasSuffix(byName[name].KotlinType, ".LocalizedText") {
					value = fmt.Sprintf("(SELECT group_concat(value, ' ') FROM json_each(%s))", value)
				}
				parts = append(parts, value)
			}
			return "concat_ws(' ', " + strings.Join(parts, ", ") + ")"
		},
	}, nil
}

// epochMillis reads PostgreSQL's and RFC 3339's timestamps. SQLite wants "+00:00" where PostgreSQL writes "+00".
func epochMillis(value string) string {
	return "(SELECT CAST(round(unixepoch(" +
		"CASE WHEN t GLOB '*[+-][0-9][0-9]' THEN t || ':00' " +
		"WHEN t GLOB '*[+-][0-9][0-9][0-9][0-9]' THEN substr(t, 1, length(t) - 2) || ':' || substr(t, -2) " +
		"ELSE t END, 'subsec') * 1000) AS INTEGER) FROM (SELECT " + value + " AS t))"
}

// localDefault is PostgreSQL's own default where that is a plain value, or an empty value of the column's type.
func localDefault(source mappedColumn, sqliteType string) string {
	switch {
	case source.Default == "true":
		return "1"
	case source.Default == "false":
		return "0"
	case numberDefaultRe.MatchString(source.Default):
		return source.Default
	}
	if match := stringDefaultRe.FindStringSubmatch(source.Default); match != nil && sqliteType == "TEXT" {
		return "'" + match[1] + "'"
	}
	switch {
	case strings.HasPrefix(source.KotlinType, "kotlin.collections.List<"):
		return "'[]'"
	case source.KotlinType == "quay.data.model.LocalizedText":
		return "'{}'"
	case sqliteType == "TEXT":
		return "''"
	default:
		return "0"
	}
}

func writeLocalEntities(buf *bytes.Buffer, tables []localTable) {
	writeKotlinHeader(buf)
	buf.WriteString("package quay.data.db\n\n")
	imports := []string{"androidx.room3.ColumnInfo", "androidx.room3.Entity", "androidx.room3.Index", "androidx.room3.PrimaryKey"}
	for _, table := range tables {
		for _, column := range table.Columns {
			for _, name := range qualifiedNames(column.KotlinType) {
				if !slices.Contains(imports, name) {
					imports = append(imports, name)
				}
			}
		}
	}
	slices.Sort(imports)
	for _, name := range imports {
		fmt.Fprintf(buf, "import %s\n", name)
	}
	for _, table := range tables {
		fmt.Fprintf(buf, "\n/** What the app reads of the synced table `%s`. Only [LocalTable]'s triggers write it. */\n", table.Source)
		buf.WriteString("@Entity(\n")
		fmt.Fprintf(buf, "    tableName = %q,\n", table.Name)
		if len(table.Indexes) > 0 {
			buf.WriteString("    indices = [\n")
			for _, index := range table.Indexes {
				columns := make([]string, len(index.Columns))
				orders := make([]string, len(index.Columns))
				descending := false
				for i, column := range index.Columns {
					columns[i] = strconv.Quote(column.Name)
					orders[i] = "Index.Order.ASC"
					if column.Descending {
						orders[i] = "Index.Order.DESC"
						descending = true
					}
				}
				fmt.Fprintf(buf, "        Index(\n            value = [%s],\n", strings.Join(columns, ", "))
				if descending {
					fmt.Fprintf(buf, "            orders = [%s],\n", strings.Join(orders, ", "))
				}
				buf.WriteString("        ),\n")
			}
			buf.WriteString("    ],\n")
		}
		fmt.Fprintf(buf, ")\npublic data class %s(\n", table.Entity)
		for _, column := range table.Columns {
			var annotations []string
			if column.Name == "id" {
				annotations = append(annotations, "@PrimaryKey")
			}
			if column.Name != column.Property {
				annotations = append(annotations, fmt.Sprintf("@ColumnInfo(name = %q)", column.Name))
			}
			optional := ""
			if !column.NotNull {
				optional = "?"
			}
			for _, annotation := range annotations {
				fmt.Fprintf(buf, "    %s\n", annotation)
			}
			fmt.Fprintf(buf, "    val %s: %s%s,\n", column.Property, shortName(column.KotlinType), optional)
		}
		buf.WriteString(")\n")
	}
}

func writeLocalTables(buf *bytes.Buffer, tables []localTable) {
	writeKotlinHeader(buf)
	buf.WriteString("package quay.data.db\n\n")
	buf.WriteString("/** How each Room table follows PowerSync's rows; see [LocalTable]. */\n")
	buf.WriteString("internal val QuayLocalTables: List<LocalTable> = listOf(\n")
	for _, table := range tables {
		names := make([]string, len(table.Columns))
		for i, column := range table.Columns {
			names[i] = column.Name
		}
		fmt.Fprintf(buf, "    LocalTable(\n        name = %q,\n        source = %q,\n", table.Name, "ps_data__"+table.Source)
		buf.WriteString("        columns = listOf(\n")
		for _, name := range names {
			fmt.Fprintf(buf, "            %q,\n", name)
		}
		buf.WriteString("        ),\n        values = { row ->\n            listOf(\n")
		for _, column := range table.Columns {
			fmt.Fprintf(buf, "                \"%s\",\n", strings.ReplaceAll(column.expression("${row}"), `"`, `\"`))
		}
		buf.WriteString("            )\n        },\n    ),\n")
	}
	buf.WriteString(")\n")
}

// expression reads the column from PowerSync's row, whose columns [row] prefixes.
func (c localColumn) expression(row string) string {
	if c.Name == "id" {
		return row + "id"
	}
	value := c.value(row + "data")
	if c.NotNull {
		return fmt.Sprintf("coalesce(%s, %s)", value, c.Default)
	}
	return value
}

func writeKotlinHeader(buf *bytes.Buffer) {
	buf.WriteString("// Generated by server/cmd/schemagen from PostgreSQL migrations, sync/sync-config.yaml and sync/local-tables.yaml.\n")
	buf.WriteString("// DO NOT EDIT MANUALLY — run `make generate` from the repository root.\n\n")
}

func camelCase(name string) string {
	words := strings.Split(name, "_")
	for i := 1; i < len(words); i++ {
		words[i] = strings.ToUpper(words[i][:1]) + words[i][1:]
	}
	return strings.Join(words, "")
}

func sqlString(value string) string {
	return "'" + strings.ReplaceAll(value, "'", "''") + "'"
}

// qualifiedNames lists the types to import for a Kotlin type; kotlin.* and kotlin.collections.* need none.
func qualifiedNames(kotlinType string) []string {
	var names []string
	for _, name := range strings.FieldsFunc(kotlinType, func(r rune) bool { return r == '<' || r == '>' }) {
		if strings.HasPrefix(name, "quay.") || name == instantType {
			names = append(names, name)
		}
	}
	return names
}

func shortName(kotlinType string) string {
	return regexp.MustCompile(`[a-z]+\.`).ReplaceAllString(kotlinType, "")
}
