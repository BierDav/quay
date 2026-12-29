package api

import (
	"context"
	"net/http"

	"github.com/danielgtaylor/huma/v2"
)

// ClientTelemetry is where the apps report bugs, metrics and session replays.
type ClientTelemetry struct {
	Environment string `json:"environment" example:"production" doc:"The Sentry environment to report as."`
	AndroidDSN  string `json:"androidDsn,omitempty" doc:"Sentry DSN of the Android phone and TV app."`
	MacosDSN    string `json:"macosDsn,omitempty" doc:"Sentry DSN of the macOS app."`
	WebDSN      string `json:"webDsn,omitempty" doc:"Sentry DSN of the browser app."`
	TizenDSN    string `json:"tizenDsn,omitempty" doc:"Sentry DSN of the app for Samsung TVs."`
	// Negative, so that a server from before it has the replays on.
	TizenNoReplays bool `json:"tizenNoReplays,omitempty" doc:"Whether the app for Samsung TVs is to send no session replays."`
	Usage          bool `json:"usage,omitempty" doc:"Whether the apps also report what profiles watch, search for and use, unless a profile turned that off."`
}

type clientConfigOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         struct {
		Version   string           `json:"version" doc:"The server's version, which is the browser app's too."`
		Telemetry *ClientTelemetry `json:"telemetry,omitempty" doc:"Where the apps report; absent when they should not."`
		// Optional, so apps newer than their server still read the rest.
		SkipContributions bool `json:"skipContributions,omitempty" doc:"Whether skips can be contributed to SkipDB from here."`
	}
}

// registerClientConfigRoutes serves what an app needs to know of its server
// before anyone signs in. It is public: signing in can fail, too.
func registerClientConfigRoutes(api huma.API, version string, telemetry *ClientTelemetry, skipContributions bool) {
	huma.Register(api, huma.Operation{
		OperationID: "getClientConfig",
		Method:      http.MethodGet,
		Path:        "/v1/client-config",
		Summary:     "What the apps need to know of this server (public)",
		Tags:        []string{"system"},
	}, func(_ context.Context, _ *struct{}) (*clientConfigOutput, error) {
		out := &clientConfigOutput{CacheControl: "no-cache"}
		out.Body.Version = version
		out.Body.Telemetry = telemetry
		out.Body.SkipContributions = skipContributions
		return out, nil
	})
}
