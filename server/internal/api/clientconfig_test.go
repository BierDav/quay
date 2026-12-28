package api_test

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/BierDav/quay/server/internal/api"
)

func TestClientConfigIsPublic(t *testing.T) {
	t.Parallel()

	for name, telemetry := range map[string]*api.ClientTelemetry{
		"with Sentry":    {Environment: "production", WebDSN: "https://key@sentry.example.test/6", TizenDSN: "https://key@sentry.example.test/7", TizenNoReplays: true, Usage: true},
		"without Sentry": nil,
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			handler, _ := api.New(api.Dependencies{Version: "abc123", ClientTelemetry: telemetry})
			response := httptest.NewRecorder()
			handler.ServeHTTP(response, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/v1/client-config", http.NoBody))
			if response.Code != http.StatusOK {
				t.Fatalf("status = %d, want 200 without signing in", response.Code)
			}
			var body struct {
				Version   string
				Telemetry *api.ClientTelemetry
			}
			if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
				t.Fatal(err)
			}
			if body.Version != "abc123" {
				t.Errorf("version = %q", body.Version)
			}
			if (body.Telemetry == nil) != (telemetry == nil) {
				t.Fatalf("telemetry = %+v, want %+v", body.Telemetry, telemetry)
			}
			if telemetry != nil && *body.Telemetry != *telemetry {
				t.Errorf("telemetry = %+v, want %+v", *body.Telemetry, *telemetry)
			}
		})
	}
}
