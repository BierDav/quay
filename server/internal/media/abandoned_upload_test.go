package media

import (
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/store"
	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestAbandonedFerryReservations(t *testing.T) {
	key := "ferry-" + strings.Repeat("a", 64)
	for _, tc := range []struct {
		name, clientKey                              string
		hours                                        int
		received                                     int64
		fragment, checkpoint, leased, locked, expire bool
	}{
		{name: "empty ordinary", clientKey: key, hours: 2, expire: true},
		{name: "empty fragmented", clientKey: key, hours: 2, fragment: true, expire: true},
		{name: "initialization only", clientKey: key, hours: 2, fragment: true, received: 4, expire: true},
		{name: "retry initialization", clientKey: key + "-retry", hours: 2, fragment: true, received: 4, expire: true},
		{name: "fresh reservation", clientKey: key, fragment: true, received: 4},
		{name: "other client", clientKey: "another-client", hours: 2, fragment: true, received: 4},
		{name: "ordinary partial", clientKey: key, hours: 2, received: 4},
		{name: "fragment media", clientKey: key, hours: 2, fragment: true, received: 8},
		{name: "checkpoint", clientKey: key, hours: 2, fragment: true, received: 4, checkpoint: true},
		{name: "active lease", clientKey: key, hours: 25, leased: true},
		{name: "active append", clientKey: key, hours: 2, locked: true},
		{name: "normal expiry", clientKey: "other-client", hours: 25, received: 4, expire: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newUploadFixture(t)
			q := f.db.Queries()
			in := UploadRequest{TitleID: f.title, ProfileID: f.profile, FileName: "episode.mkv", Size: 1000, Key: &tc.clientKey, Fragmented: tc.fragment}
			old, err := f.service.Create(f.ctx, in)
			if err != nil {
				t.Fatal(err)
			}
			if tc.fragment && tc.received > 0 {
				if err = q.SaveFragmentInitialization(f.ctx, sqlcgen.SaveFragmentInitializationParams{VideoID: old.ID, Initialization: []byte("init")}); err != nil {
					t.Fatal(err)
				}
			}
			if tc.checkpoint {
				if err = q.SaveFragmentCheckpoint(f.ctx, sqlcgen.SaveFragmentCheckpointParams{VideoID: old.ID, Checkpoint: []byte("{}")}); err != nil {
					t.Fatal(err)
				}
			}
			if _, err = f.db.Pool().Exec(f.ctx, "UPDATE videos SET updated_at=now()-make_interval(hours => $2::int), received_bytes=$3, lease_until=CASE WHEN $4 THEN now()+interval '1 hour' END WHERE id=$1", old.ID, tc.hours, tc.received, tc.leased); err != nil {
				t.Fatal(err)
			}
			clean := func() { f.service.cleanMedia(f.ctx, f.logger) }
			if tc.locked {
				err = f.db.InTx(f.ctx, func(ctx context.Context, tx *sqlcgen.Queries) error {
					if lockErr := tx.LockUpload(ctx, old.ID); lockErr != nil {
						return lockErr
					}
					clean()
					return nil
				})
				if err != nil {
					t.Fatal(err)
				}
			} else {
				clean()
			}
			_, err = q.GetVideo(f.ctx, old.ID)
			if tc.expire {
				if !store.IsNotFound(err) {
					t.Fatalf("expired reservation still present: %v", err)
				}
			} else if err != nil {
				t.Fatalf("protected reservation lost: %v", err)
			}
			nextKey := "ferry-" + strings.Repeat("b", 64)
			in.Key = &nextKey
			next, err := f.service.Create(f.ctx, in)
			if tc.expire {
				if err != nil || next.ID == old.ID {
					t.Fatalf("replacement reservation: %v, %v", next.ID, err)
				}
			} else if !errors.Is(err, ErrSlotBusy) || !errors.Is(err, ErrUploadConflict) {
				t.Fatalf("expected busy reservation, got %v", err)
			}
		})
	}
}
