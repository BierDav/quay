package main

import (
	"bytes"
	"os"
	"slices"
	"strings"
	"testing"
)

func TestParseSyncConfigRejectsWildcardAndUnscopedProfile(t *testing.T) {
	t.Parallel()

	t.Run("rejects SELECT *", func(t *testing.T) {
		t.Parallel()
		_, err := parseSyncConfigYAML([]byte(`
config:
  edition: 3
streams:
  library:
    auto_subscribe: true
    queries:
      - SELECT * FROM titles
`))
		if err == nil || !strings.Contains(err.Error(), "SELECT *") {
			t.Fatalf("expected SELECT * error, got %v", err)
		}
	})

	t.Run("rejects profile stream without auth.user_id()", func(t *testing.T) {
		t.Parallel()
		_, err := parseSyncConfigYAML([]byte(`
config:
  edition: 3
streams:
  profile:
    auto_subscribe: true
    queries:
      - SELECT id, title_id FROM progress
`))
		if err == nil || !strings.Contains(err.Error(), "auth.user_id()") {
			t.Fatalf("expected auth.user_id() error, got %v", err)
		}
	})

	t.Run("accepts explicit columns and scoped profile queries", func(t *testing.T) {
		t.Parallel()
		specs, err := parseSyncConfigYAML([]byte(`
config:
  edition: 3
streams:
  profile:
    auto_subscribe: true
    queries:
      - SELECT id, username FROM profiles WHERE id = auth.user_id()
      - SELECT id, profile_id FROM progress WHERE profile_id = auth.user_id()
`))
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		if len(specs) != 2 {
			t.Fatalf("got %d specs, want 2", len(specs))
		}
	})
}

func TestSelectAndValidateColumnsEnforcesDenyListAndKnownTypes(t *testing.T) {
	t.Parallel()

	pgCols := []pgColumn{
		{Name: "id", TypeName: "uuid", NotNull: true},
		{Name: "hash", TypeName: "bytea", NotNull: true},
		{Name: "kind", TypeName: "text", NotNull: true, Comment: "quay:type=BogusType"},
	}

	if _, err := selectAndValidateColumns(tableSpec{Name: "tokens", Columns: []string{"id", "hash"}}, pgCols); err == nil {
		t.Fatal("expected tokens.hash deny-list rejection")
	}

	if _, err := selectAndValidateColumns(tableSpec{Name: "tokens", Columns: []string{"id", "kind"}}, pgCols); err == nil {
		t.Fatal("expected unknown quay:type rejection")
	}
}

func TestPruneRedundantIndexesAndDescendingGeneration(t *testing.T) {
	t.Parallel()

	indexes := pruneRedundantIndexes([]pgIndex{
		{
			Name:    "credits_person_id_idx",
			Columns: []pgIndexColumn{{Name: "person_id"}},
		},
		{
			Name: "credits_person_id_title_id_episode_id_kind_key",
			Columns: []pgIndexColumn{
				{Name: "person_id"},
				{Name: "title_id"},
				{Name: "episode_id"},
				{Name: "kind"},
			},
		},
		{
			Name: "progress_profile_updated_idx",
			Columns: []pgIndexColumn{
				{Name: "profile_id"},
				{Name: "updated_at", Descending: true},
			},
		},
	})

	if len(indexes) != 2 {
		t.Fatalf("expected 2 non-redundant indexes, got %+v", indexes)
	}

	var buf bytes.Buffer
	writePowerSyncKotlin(&buf, []resolvedTable{
		{
			Name: "progress",
			Columns: []mappedColumn{
				{Name: "id", PowerSyncType: "text", SQLiteType: "TEXT", NotNull: true},
				{Name: "profile_id", PowerSyncType: "text", SQLiteType: "TEXT", NotNull: true},
				{Name: "updated_at", PowerSyncType: "text", SQLiteType: "TEXT", NotNull: true},
			},
			Indexes: []pgIndex{indexes[1]},
		},
	})
	out := buf.String()
	if !strings.Contains(out, `IndexedColumn.descending("updated_at")`) {
		t.Fatalf("expected descending index column in generated Kotlin:\n%s", out)
	}
}

func TestProjectIndexColumnsPreservesSyncedPrefixBeforeID(t *testing.T) {
	t.Parallel()

	synced := map[string]bool{
		"profile_id": true,
		"updated_at": true,
		"added_at":   true,
		"title_id":   true,
	}

	gotProgress := projectIndexColumns(
		[]string{"profile_id", "updated_at", "id"},
		[]bool{false, true, true},
		synced,
	)
	if len(gotProgress) != 2 ||
		gotProgress[0] != (pgIndexColumn{Name: "profile_id", Descending: false}) ||
		gotProgress[1] != (pgIndexColumn{Name: "updated_at", Descending: true}) {
		t.Fatalf("unexpected progress index projection: %+v", gotProgress)
	}

	gotTitles := projectIndexColumns(
		[]string{"added_at", "id"},
		[]bool{true, true},
		synced,
	)
	if len(gotTitles) != 1 || gotTitles[0] != (pgIndexColumn{Name: "added_at", Descending: true}) {
		t.Fatalf("unexpected titles index projection: %+v", gotTitles)
	}

	if gotLeadingID := projectIndexColumns([]string{"id", "title_id"}, []bool{false, false}, synced); len(gotLeadingID) != 0 {
		t.Fatalf("expected leading-id index to be skipped, got %+v", gotLeadingID)
	}

	if gotUnsynced := projectIndexColumns([]string{"title_id", "secret_col"}, []bool{false, false}, synced); len(gotUnsynced) != 0 {
		t.Fatalf("expected unsynced index to be skipped, got %+v", gotUnsynced)
	}
}

// TestSyncConfigExcludesLiveProcessing keeps transient state out of offline clients.
func TestSyncConfigExcludesLiveProcessing(t *testing.T) {
	specs, err := loadSyncSpecs("../../../sync/sync-config.yaml")
	if err != nil {
		t.Fatal(err)
	}
	byTable := make(map[string]tableSpec, len(specs))
	for _, spec := range specs {
		byTable[spec.Name] = spec
	}

	videos := byTable["videos"]
	if videos.WhereClause != "state = 'ready'" {
		t.Fatalf("videos sync %q, want only ready videos", videos.WhereClause)
	}
	if _, ok := byTable["video_processing"]; ok {
		t.Fatal("video_processing must be delivered over the live connection")
	}
	for _, column := range videos.Columns {
		if column == "uploaded_by" || column == "file_name" || column == "error" || strings.HasPrefix(column, "s3_") {
			t.Fatalf("videos sync the upload detail %s", column)
		}
	}
}

func TestLibraryImagePlaceholders(t *testing.T) {
	t.Parallel()
	raw, err := os.ReadFile("../../../sync/sync-config.yaml")
	if err != nil {
		t.Fatal(err)
	}
	specs, err := parseSyncConfigYAML(raw)
	if err != nil {
		t.Fatal(err)
	}
	expected := map[string]struct{ stream, filter string }{
		"image_placeholders":         {"library", "in_library = true AND blurhash IS NOT NULL"},
		"profile_image_placeholders": {"profile", "profile_id = auth.user_id() AND blurhash IS NOT NULL"},
	}
	for _, spec := range specs {
		want, ok := expected[spec.Name]
		if !ok {
			continue
		}
		if spec.Stream != want.stream || !slices.Equal(spec.Columns, []string{"id", "path", "blurhash"}) || spec.WhereClause != want.filter {
			t.Fatalf("unexpected artwork sync scope or columns: %+v", spec)
		}
		delete(expected, spec.Name)
	}
	if len(expected) != 0 {
		t.Fatalf("missing artwork stream queries: %v", expected)
	}
}
