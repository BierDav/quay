package artwork

import (
	"bytes"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"os"
	"sync/atomic"
	"testing"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
	"github.com/BierDav/quay/server/internal/store/storetest"
)

func TestMain(m *testing.M) {
	os.Exit(storetest.RunWithSharedCluster(m))
}

func gradient(t *testing.T, width, height int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, width, height))
	for y := range height {
		for x := range width {
			img.SetRGBA(x, y, color.RGBA{R: uint8(x * 7), G: uint8(y * 8), B: 128, A: 255})
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestEncode(t *testing.T) {
	// Computed independently with go-blurhash v1.1.0 on the original RGBA pixels.
	for _, tc := range []struct {
		width, height int
		want          string
	}{
		{32, 20, "LiE_8|2ZwxW=r2WWjtf7g0fQfQfQ"},
		{20, 32, "Tx9A4tOqo1hqagfQgJfjfQjJa|fQ"},
	} {
		got, err := encode(gradient(t, tc.width, tc.height))
		if err != nil || got != tc.want {
			t.Errorf("encode %dx%d = %q, %v, want %q", tc.width, tc.height, got, err, tc.want)
		}
	}
	if _, err := encode([]byte("invalid")); err == nil {
		t.Fatal("accepted invalid image")
	}
}

func TestLibraryArtwork(t *testing.T) {
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	exec := func(sql string) {
		t.Helper()
		if _, err := db.Pool().Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	exec("INSERT INTO titles (kind,tmdb_id,original_title,poster,backdrop,logo) VALUES ('show',1,'One','{\"en\":\"/en.jpg\",\"de\":\"/de.jpg\"}','/wide.jpg','{\"en\":\"/logo.png\"}')")
	exec("INSERT INTO seasons (title_id,number,poster) SELECT id,1,'/season.jpg' FROM titles")
	exec("INSERT INTO episodes (season_id,title_id,number,still) SELECT id,title_id,1,'/still.jpg' FROM seasons")
	exec("INSERT INTO people (tmdb_id,name,profile_image) VALUES (1,'Person','/face.jpg')")
	data := gradient(t, 32, 20)
	var requests atomic.Int32
	var failed atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.URL.Path == "/still.jpg" && !failed.Swap(true) {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		_, _ = w.Write(data)
	}))
	defer srv.Close()
	drain := func(wantRequests, wantFailures int) {
		t.Helper()
		if err := refresh(ctx, db); err != nil {
			t.Fatal(err)
		}
		failures := 0
		for {
			found, err := process(ctx, db.Queries(), srv.Client(), srv.URL)
			if !found {
				if err != nil {
					t.Fatal(err)
				}
				break
			}
			if err != nil {
				failures++
			}
			if requests.Load() > 10 {
				t.Fatal("queue did not drain")
			}
		}
		if int(requests.Load()) != wantRequests || failures != wantFailures {
			t.Fatalf("got %d total requests and %d failures, want %d and %d", requests.Load(), failures, wantRequests, wantFailures)
		}
	}
	check := func(want string) {
		t.Helper()
		var paths string
		err := db.Pool().QueryRow(ctx, "SELECT string_agg(path, ',' ORDER BY path) FROM image_placeholders WHERE blurhash IS NOT NULL").Scan(&paths)
		if err != nil || paths != want {
			t.Fatalf("completed paths = %q, %v, want %q", paths, err, want)
		}
	}
	drain(6, 1)
	check("/de.jpg,/en.jpg,/face.jpg,/season.jpg,/wide.jpg")
	drain(6, 0)
	exec("UPDATE image_placeholders SET retry_at = now() WHERE path = '/still.jpg'")
	drain(7, 0)
	check("/de.jpg,/en.jpg,/face.jpg,/season.jpg,/still.jpg,/wide.jpg")
	exec("INSERT INTO titles (kind,tmdb_id,original_title,poster,backdrop) VALUES ('movie',2,'Two','{\"en\":\"/en.jpg\"}','/new.jpg')")
	drain(8, 0)
	check("/de.jpg,/en.jpg,/face.jpg,/new.jpg,/season.jpg,/still.jpg,/wide.jpg")
	exec("DELETE FROM titles WHERE tmdb_id = 2")
	drain(8, 0)
	check("/de.jpg,/en.jpg,/face.jpg,/season.jpg,/still.jpg,/wide.jpg")
}

func TestPrivateCatalogPreviews(t *testing.T) {
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	remember := func(subject string, paths ...string) {
		t.Helper()
		profile, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: subject, Username: subject})
		if err != nil {
			t.Fatal(err)
		}
		if err := q.RememberCatalogImages(ctx, sqlcgen.RememberCatalogImagesParams{ProfileID: profile.ID, Paths: paths}); err != nil {
			t.Fatal(err)
		}
		if err := refresh(ctx, db); err != nil {
			t.Fatal(err)
		}
	}
	remember("first", "/search.jpg", "/search.jpg", "https://example.invalid/private.jpg")
	data := gradient(t, 32, 20)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/search.jpg" {
			t.Errorf("unexpected path %s", r.URL.Path)
		}
		_, _ = w.Write(data)
	}))
	defer srv.Close()
	if found, err := process(ctx, q, srv.Client(), srv.URL); !found || err != nil {
		t.Fatalf("catalog fetch: %v, %v", found, err)
	}
	check := func(want int) {
		t.Helper()
		var private, shared int
		err := db.Pool().QueryRow(ctx, "SELECT count(*), count(*) FILTER (WHERE i.in_library) FROM profile_image_placeholders p JOIN image_placeholders i USING (path) WHERE p.blurhash = i.blurhash").Scan(&private, &shared)
		if err != nil || private != want || shared != 0 {
			t.Fatalf("private=%d shared=%d err=%v, want %d private only", private, shared, err, want)
		}
	}
	check(1)
	// A second lookup within the first day must restart the full seven days.
	if _, err := db.Pool().Exec(ctx, "UPDATE profile_image_placeholders SET updated_at = now() - interval '23 hours'"); err != nil {
		t.Fatal(err)
	}
	remember("first", "/search.jpg")
	if _, err := db.Pool().Exec(ctx, "UPDATE profile_image_placeholders SET updated_at = updated_at - interval '6 days 12 hours'"); err != nil {
		t.Fatal(err)
	}
	if err := refresh(ctx, db); err != nil {
		t.Fatal(err)
	}
	check(1)
	remember("second", "/search.jpg")
	check(2)
	if found, err := process(ctx, q, srv.Client(), srv.URL); found || err != nil {
		t.Fatalf("duplicate fetch: %v, %v", found, err)
	}
	if _, err := db.Pool().Exec(ctx, "UPDATE profile_image_placeholders SET updated_at = now() - interval '8 days'"); err != nil {
		t.Fatal(err)
	}
	if err := refresh(ctx, db); err != nil {
		t.Fatal(err)
	}
	check(0)
}

func TestPrivateAvatarPreviews(t *testing.T) {
	ctx := t.Context()
	db := storetest.OpenTestStore(t)
	q := db.Queries()
	data := gradient(t, 32, 20)
	var requests atomic.Int32
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.URL.Path == "/redirect" {
			http.Redirect(w, r, "/other", http.StatusFound)
			return
		}
		_, _ = w.Write(data)
	}))
	defer srv.Close()
	client := avatarClient()
	client.Transport = srv.Client().Transport
	origin := srv.URL + "/"
	setPhoto := func(photo string) {
		t.Helper()
		if _, err := q.UpsertProfile(ctx, sqlcgen.UpsertProfileParams{OidcSubject: "owner", Username: "owner", AvatarUrl: &photo}); err != nil {
			t.Fatal(err)
		}
		if err := refreshAvatars(ctx, db, origin); err != nil {
			t.Fatal(err)
		}
	}
	setPhoto("https://other.example/photo.jpg")
	if found, err := processAvatar(ctx, q, client, origin); found || err != nil {
		t.Fatalf("unexpected external photo claim: %v, %v", found, err)
	}
	setPhoto(origin + "photo.jpg")
	if found, err := processAvatar(ctx, q, client, origin); !found || err != nil {
		t.Fatalf("avatar: %v, %v", found, err)
	}
	if err := refresh(ctx, db); err != nil {
		t.Fatal(err)
	}
	var private, shared int
	if err := db.Pool().QueryRow(ctx, "SELECT (SELECT count(*) FROM profile_image_placeholders WHERE blurhash IS NOT NULL), (SELECT count(*) FROM image_placeholders)").Scan(&private, &shared); err != nil || private != 1 || shared != 0 {
		t.Fatalf("private=%d shared=%d err=%v", private, shared, err)
	}
	setPhoto(origin + "redirect")
	if found, err := processAvatar(ctx, q, client, origin); !found || err == nil {
		t.Fatalf("redirect: %v, %v", found, err)
	}
	if requests.Load() != 2 {
		t.Fatalf("unexpected requests: %d", requests.Load())
	}
	if err := db.Pool().QueryRow(ctx, "SELECT count(*) FROM profile_image_placeholders WHERE blurhash IS NOT NULL").Scan(&private); err != nil || private != 0 {
		t.Fatalf("old avatar remains: %d, %v", private, err)
	}
}
