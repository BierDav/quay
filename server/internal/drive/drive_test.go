package drive_test

import (
	"bytes"
	"context"
	"errors"
	"io"
	"io/fs"
	"math/rand/v2"
	"testing"

	"github.com/BierDav/quay/server/internal/drive"
	"github.com/BierDav/quay/server/internal/drive/drivetest"
)

func fixture(size int) []byte {
	data := make([]byte, size)
	_, _ = rand.NewChaCha8([32]byte{1}).Read(data)
	return data
}

func TestUploadResumesAfterDroppedChunksAndReadsRanges(t *testing.T) {
	t.Parallel()
	fake := drivetest.New(t)
	client := drive.NewWithClient(fake.Client(), fake.URL, "folder")
	data := fixture(70<<20 + 12345) // three chunks, the last one short
	fake.FailChunks.Store(2)
	id, err := client.Upload(t.Context(), "video.pack", int64(len(data)), bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	if got := fake.Files()[id]; !bytes.Equal(got, data) {
		t.Fatalf("stored %d bytes that differ from the %d sent", len(got), len(data))
	}
	for _, r := range []struct{ offset, length int64 }{{0, 1}, {33 << 20, 4096}, {int64(len(data)) - 10, 10}, {0, int64(len(data))}} {
		body, err := client.Range(t.Context(), id, r.offset, r.length)
		if err != nil {
			t.Fatal(err)
		}
		got, err := io.ReadAll(body)
		_ = body.Close()
		if err != nil || !bytes.Equal(got, data[r.offset:r.offset+r.length]) {
			t.Fatalf("range %d+%d returned %d wrong bytes: %v", r.offset, r.length, len(got), err)
		}
	}
	if err := client.Delete(t.Context(), id); err != nil {
		t.Fatal(err)
	}
	if err := client.Delete(t.Context(), id); err != nil {
		t.Fatalf("deleting a missing file: %v", err)
	}
	if _, err := client.Range(t.Context(), id, 0, 1); !errors.Is(err, fs.ErrNotExist) {
		t.Fatalf("reading a deleted file returned %v", err)
	}
}

func TestUploadRejectsWhatDriveStoredDifferently(t *testing.T) {
	t.Parallel()
	fake := drivetest.New(t)
	client := drive.NewWithClient(fake.Client(), fake.URL, "folder")
	fake.CorruptUploads.Store(true)
	data := fixture(1 << 20)
	if _, err := client.Upload(t.Context(), "video.pack", int64(len(data)), bytes.NewReader(data)); err == nil {
		t.Fatal("a corrupted upload was accepted")
	}
	if files := fake.Files(); len(files) != 0 {
		t.Fatalf("the corrupted upload was left in Drive: %d files", len(files))
	}
}

func TestUploadFailsWhenTheSourceEndsEarly(t *testing.T) {
	t.Parallel()
	fake := drivetest.New(t)
	client := drive.NewWithClient(fake.Client(), fake.URL, "folder")
	data := fixture(1 << 20)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if _, err := client.Upload(ctx, "video.pack", int64(len(data))+1, bytes.NewReader(data)); err == nil {
		t.Fatal("a short source was accepted")
	}
}
