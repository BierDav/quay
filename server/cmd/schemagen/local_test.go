package main

import (
	"bytes"
	"path/filepath"
	"strings"
	"testing"
)

func syncedTitles() []resolvedTable {
	return []resolvedTable{
		{Name: "titles", Columns: []mappedColumn{
			{Name: "id", SQLiteType: "TEXT", NotNull: true},
			{Name: "name", SQLiteType: "TEXT", KotlinType: "quay.data.model.LocalizedText", NotNull: true, Default: "'{}'::jsonb"},
			{Name: "original_title", SQLiteType: "TEXT", NotNull: true},
			{Name: "status", SQLiteType: "TEXT", NotNull: true, Default: "'released'::text"},
			{Name: "genres", SQLiteType: "TEXT", KotlinType: "kotlin.collections.List<kotlin.String>", NotNull: true},
			{Name: "year", SQLiteType: "INTEGER", KotlinType: "Int"},
			{Name: "adult", SQLiteType: "INTEGER", KotlinType: "Boolean", NotNull: true, Default: "false"},
			{Name: "added_at", SQLiteType: "TEXT", KotlinType: instantType, NotNull: true, Default: "now()"},
		}},
		{Name: "people", Columns: []mappedColumn{{Name: "id", SQLiteType: "TEXT", NotNull: true}}},
	}
}

func titlesConfig(change func(*localTableConfig)) localConfig {
	table := localTableConfig{
		Entity:     "TitleEntity",
		Columns:    []string{"name", "original_title", "status", "genres", "year", "adult", "added_at"},
		SearchText: []string{"name", "original_title"},
		Indexes:    [][]string{{"added_at desc", "id desc"}},
	}
	if change != nil {
		change(&table)
	}
	return localConfig{Tables: map[string]localTableConfig{"titles": table}, Unread: []string{"people"}}
}

func TestResolveLocalTablesRejectsWhatIsNotSynced(t *testing.T) {
	t.Parallel()

	withoutPeople := titlesConfig(nil)
	withoutPeople.Unread = nil
	readAndUnread := titlesConfig(nil)
	readAndUnread.Unread = []string{"people", "titles"}
	unknownTable := titlesConfig(nil)
	unknownTable.Tables["ratings"] = localTableConfig{Entity: "RatingEntity"}
	unknownUnread := titlesConfig(nil)
	unknownUnread.Unread = []string{"people", "ratings"}

	for name, test := range map[string]struct {
		cfg  localConfig
		want string
	}{
		"a synced table in neither list": {withoutPeople, `"people" must be under either`},
		"a synced table in both lists":   {readAndUnread, `"titles" must be under either`},
		"a table that is not synced":     {unknownTable, `"ratings", which is not synced`},
		"an unread table not synced":     {unknownUnread, `"ratings" as unread, but it is not synced`},
		"no entity name":                 {titlesConfig(func(c *localTableConfig) { c.Entity = "" }), "needs an entity name"},
		"a column that is not synced":    {titlesConfig(func(c *localTableConfig) { c.Columns = []string{"budget"} }), `"budget", which is not synced`},
		"a column listed twice":          {titlesConfig(func(c *localTableConfig) { c.Columns = append(c.Columns, "name") }), `"name" twice`},
		"a missing value not read":       {titlesConfig(func(c *localTableConfig) { c.Missing = map[string]string{"plot": "0"} }), `missing value for "plot"`},
		"a search in an unknown column":  {titlesConfig(func(c *localTableConfig) { c.SearchText = []string{"plot"} }), `searches "plot"`},
		"an index on a column not read":  {titlesConfig(func(c *localTableConfig) { c.Indexes = [][]string{{"tagline"}} }), `index on "tagline"`},
		"an index in an unknown order":   {titlesConfig(func(c *localTableConfig) { c.Indexes = [][]string{{"year down"}} }), `index on "year down"`},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			_, err := resolveLocalTables(test.cfg, syncedTitles())
			if err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("got error %v, want one with %q", err, test.want)
			}
		})
	}
}

func TestLocalColumnsReadPowerSyncRows(t *testing.T) {
	t.Parallel()

	tables, err := resolveLocalTables(titlesConfig(nil), syncedTitles())
	if err != nil {
		t.Fatalf("resolve: %v", err)
	}
	if len(tables) != 1 || tables[0].Name != "quay_titles" {
		t.Fatalf("got tables %+v, want only quay_titles", tables)
	}
	got := map[string]string{}
	for _, column := range tables[0].Columns {
		got[column.Name] = column.expression("new.")
	}
	for name, want := range map[string]string{
		"id":             "new.id",
		"name":           "coalesce(CAST(new.data ->> 'name' AS TEXT), '{}')",
		"original_title": "coalesce(CAST(new.data ->> 'original_title' AS TEXT), '')",
		"status":         "coalesce(CAST(new.data ->> 'status' AS TEXT), 'released')",
		"genres":         "coalesce(CAST(new.data ->> 'genres' AS TEXT), '[]')",
		"year":           "CAST(new.data ->> 'year' AS INTEGER)",
		"adult":          "coalesce(CAST(new.data ->> 'adult' AS INTEGER), 0)",
		"search_text": "coalesce(concat_ws(' ', (SELECT group_concat(value, ' ') FROM json_each(new.data ->> 'name')), " +
			"new.data ->> 'original_title'), '')",
	} {
		if got[name] != want {
			t.Errorf("%s reads\n  %s\nwant\n  %s", name, got[name], want)
		}
	}
	if !strings.HasPrefix(got["added_at"], "coalesce((SELECT CAST(round(unixepoch(") || !strings.HasSuffix(got["added_at"], ", 0)") {
		t.Errorf("added_at reads %s, want milliseconds since 1970", got["added_at"])
	}
}

func TestWriteLocalKotlin(t *testing.T) {
	t.Parallel()

	tables, err := resolveLocalTables(titlesConfig(nil), syncedTitles())
	if err != nil {
		t.Fatalf("resolve: %v", err)
	}
	var entities, follow bytes.Buffer
	writeLocalEntities(&entities, tables)
	writeLocalTables(&follow, tables)

	for _, want := range []string{
		"import quay.data.model.TitleId\n",
		"import kotlin.time.Instant\n",
		"tableName = \"quay_titles\"",
		"value = [\"added_at\", \"id\"],\n            orders = [Index.Order.DESC, Index.Order.DESC]",
		"public data class TitleEntity(\n    @PrimaryKey\n    val id: TitleId,\n    val name: LocalizedText,\n",
		"    @ColumnInfo(name = \"original_title\")\n    val originalTitle: String,\n",
		"    val genres: List<String>,\n    val year: Int?,\n    val adult: Boolean,\n",
		"    @ColumnInfo(name = \"added_at\")\n    val addedAt: Instant,\n",
	} {
		if !strings.Contains(entities.String(), want) {
			t.Errorf("entities lack %q in:\n%s", want, entities.String())
		}
	}
	for _, want := range []string{
		"name = \"quay_titles\",\n        source = \"ps_data__titles\",\n",
		"\"${row}id\",\n",
		"\"CAST(${row}data ->> 'year' AS INTEGER)\",\n",
	} {
		if !strings.Contains(follow.String(), want) {
			t.Errorf("tables lack %q in:\n%s", want, follow.String())
		}
	}
}

func TestLocalTablesConfigCoversTheSyncConfig(t *testing.T) {
	t.Parallel()

	root := filepath.Join("..", "..", "..", "sync")
	specs, err := loadSyncSpecs(filepath.Join(root, "sync-config.yaml"))
	if err != nil {
		t.Fatalf("load sync config: %v", err)
	}
	cfg, err := loadLocalConfig(filepath.Join(root, "local-tables.yaml"))
	if err != nil {
		t.Fatalf("load local tables: %v", err)
	}
	synced := make([]resolvedTable, 0, len(specs))
	for _, spec := range specs {
		table := resolvedTable{Name: spec.Name}
		for _, column := range spec.Columns {
			table.Columns = append(table.Columns, mappedColumn{Name: column, SQLiteType: "TEXT"})
		}
		synced = append(synced, table)
	}
	if _, err := resolveLocalTables(cfg, synced); err != nil {
		t.Fatal(err)
	}
}
