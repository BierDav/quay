package media

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/store/sqlcgen"
)

func TestPackagingErrorSaysWhyFFmpegFailed(t *testing.T) {
	bin := t.TempDir()
	script := `#!/bin/sh
echo "[https @ 0x1] a warning" >&2
echo "http://s3:8333/quay-media/a.mkv?X-Amz-Credential=KEY&X-Amz-Signature=SECRET: Invalid data found when processing input" >&2
exit 1
`
	//nolint:gosec // Only the owner can execute this stand-in in a private temporary directory.
	if err := os.WriteFile(filepath.Join(bin, "ffmpeg"), []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", bin+string(os.PathListSeparator)+os.Getenv("PATH"))
	probe := probeResult{Streams: []probeStream{{Type: "video", Codec: "h264", Width: 160, Height: 90}}}
	err := remux(t.Context(), t.TempDir(), []string{"-i", "a.mkv"}, probe, &sqlcgen.FinishPackagedVideoParams{}, nil, nil, nil)
	if err == nil || !strings.Contains(err.Error(), "http://s3:8333/quay-media/a.mkv Invalid data found when processing input") ||
		!strings.Contains(err.Error(), "exit status 1") {
		t.Fatalf("packaging error = %v", err)
	}
	if strings.Contains(err.Error(), "SECRET") || strings.Contains(err.Error(), "KEY") {
		t.Fatalf("packaging error has the URL's signature: %v", err)
	}
}

func TestOutputEndKeepsOnlyTheEnd(t *testing.T) {
	var end outputEnd
	_, _ = end.Write([]byte("http://s3/a.mkv?X-Amz-Signature=" + strings.Repeat("S", 2*outputEndSize)))
	_, _ = end.Write([]byte("\nConversion failed!\n"))
	if got := end.String(); got != "Conversion failed!" {
		t.Fatalf("end of a long output = %q", got)
	}
}
