package api

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"

	"github.com/coder/websocket"
	"github.com/danielgtaylor/huma/v2"

	"github.com/BierDav/quay/server/internal/connect"
	"github.com/BierDav/quay/server/internal/media"
)

// connectEventsPath is the Server-Sent Events stream that keeps a device online. It is a plain handler
// rather than a Huma operation, since the generated clients have no use for an event stream.
const connectEventsPath = "/v1/connect/events"

const connectSocketPath = "/v1/connect/socket"

// connectHeartbeat is how often an idle event stream gets a comment, so proxies keep it open and a dead
// client is noticed.
const connectHeartbeat = 15 * time.Second

// defaultConnectRecheck is how often an open event stream checks its token again, so a signed-out device
// drops offline within this long.
const defaultConnectRecheck = 5 * time.Minute

// connectWriteTimeout is how long one event may take to reach a client before the stream counts as stalled.
const connectWriteTimeout = 10 * time.Second

type connectDevicesBody struct {
	Devices []connect.Device `json:"devices" nullable:"false"`
}

type listConnectDevicesOutput struct {
	CacheControl string `header:"Cache-Control"`
	Body         connectDevicesBody
}

type reportPlaybackInput struct {
	DeviceID string `path:"deviceId" minLength:"1" maxLength:"64" pattern:"^[A-Za-z0-9_-]+$"`
	Body     struct {
		Playback   *connect.Playback `json:"playback,omitempty" doc:"What the device plays now; absent when it plays nothing."`
		OnlyIfIdle bool              `json:"onlyIfIdle,omitempty" doc:"Claim playback only when no other device has playback loaded."`
	}
}

type sendConnectCommandInput struct {
	DeviceID string `path:"deviceId" minLength:"1" maxLength:"64" pattern:"^[A-Za-z0-9_-]+$"`
	Body     struct {
		From            string         `json:"from,omitempty" maxLength:"64" doc:"The sending device, one of the profile's online devices, so it can tell its own commands apart."`
		Action          connect.Action `json:"action" enum:"play,pause,resume,seek,stop,cast,pair,volume"`
		Media           *connect.Media `json:"media,omitempty" doc:"For play: what to play. For cast: what to play on the receiver, if anything yet."`
		PositionSeconds *float64       `json:"positionSeconds,omitempty" minimum:"0" doc:"For play and cast: where to start; for seek: where to go."`
		ReceiverID      string         `json:"receiverId,omitempty" maxLength:"256" doc:"For cast and pair: the receiver, one of the device's receivers."`
		Code            string         `json:"code,omitempty" pattern:"^[0-9]{4,8}$" doc:"For pair: the code the receiver shows, 4 to 8 digits; absent to give up pairing."`
		Volume          *float64       `json:"volume,omitempty" minimum:"0" maximum:"1" doc:"For volume: the player's new volume, 0 to 1."`
	}
}

type reportReceiversInput struct {
	DeviceID string `path:"deviceId" minLength:"1" maxLength:"64" pattern:"^[A-Za-z0-9_-]+$"`
	Body     struct {
		Receivers []connect.CastReceiver `json:"receivers" maxItems:"32" nullable:"false" doc:"Every cast receiver the device reaches now."`
		Casting   string                 `json:"casting,omitempty" maxLength:"256" doc:"The receiver it casts to now; absent while it casts to none."`
		Pairing   *connect.Pairing       `json:"pairing,omitempty" doc:"The receiver that waits for the code it shows; absent while none does."`
	}
}

type connectCommandOutput struct {
	Body connect.Command
}

type transferPlaybackInput struct {
	Body struct {
		From string `json:"from" minLength:"1" maxLength:"64" doc:"The device that plays now."`
		To   string `json:"to" minLength:"1" maxLength:"64" doc:"The device to continue on."`
	}
}

type activateDeviceInput struct {
	Body struct {
		DeviceID string `json:"deviceId" minLength:"1" maxLength:"64" doc:"The device to make active."`
	}
}

type activateDeviceOutput struct {
	Body struct {
		Transfer *connect.Command `json:"transfer,omitempty" doc:"The play sent to the device when playback moved there from another one."`
	}
}

func connectHub(hub *connect.Hub) (*connect.Hub, error) {
	if hub == nil {
		return nil, huma.Error503ServiceUnavailable("Quay Connect is unavailable")
	}
	return hub, nil
}

func connectError(err error) error {
	switch {
	case errors.Is(err, connect.ErrUnknownDevice):
		return huma.Error404NotFound("no such device is online")
	case errors.Is(err, connect.ErrUnknownCast):
		return huma.Error404NotFound("that device does not reach that receiver")
	case errors.Is(err, connect.ErrCannotPlay):
		return huma.Error422UnprocessableEntity("that device cannot play videos")
	case errors.Is(err, connect.ErrNothingPlays):
		return huma.Error409Conflict("that device plays nothing")
	case errors.Is(err, connect.ErrPlaybackOwned):
		return huma.Error409Conflict("another device already has playback loaded")
	case errors.Is(err, connect.ErrInvalid):
		return huma.Error400BadRequest("invalid Connect request")
	case errors.Is(err, connect.ErrBusy):
		return huma.Error503ServiceUnavailable("the device is not taking commands right now")
	default:
		return huma.Error503ServiceUnavailable("Quay Connect is unavailable", err)
	}
}

func registerConnectRoutes(api huma.API, hub *connect.Hub) {
	huma.Register(api, huma.Operation{
		OperationID: "listConnectDevices", Method: http.MethodGet, Path: "/v1/connect/devices",
		Summary: "List the signed-in profile's online devices and what each plays", Tags: []string{"connect"},
		Description: "Devices are online while their WebSocket at /v1/connect/socket or legacy event stream (`GET " + connectEventsPath + "`, Server-Sent Events) is open.",
		Security:    bearerSecurity, Errors: []int{401, 503},
	}, func(ctx context.Context, _ *struct{}) (*listConnectDevicesOutput, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		h, err := connectHub(hub)
		if err != nil {
			return nil, err
		}
		return &listConnectDevicesOutput{CacheControl: "no-store", Body: connectDevicesBody{Devices: h.Devices(p.ProfileID)}}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "reportConnectPlayback", Method: http.MethodPut, Path: "/v1/connect/devices/{deviceId}/playback",
		Summary: "Report what this device plays", Tags: []string{"connect"},
		Description:   "When the device plays, other devices with playback loaded are told to stop. With onlyIfIdle, the report returns a conflict if another device has playback loaded.",
		DefaultStatus: http.StatusNoContent, MaxBodyBytes: 8192,
		Security: bearerSecurity, Errors: []int{400, 401, 404, 409, 503},
	}, func(ctx context.Context, input *reportPlaybackInput) (*struct{}, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		h, err := connectHub(hub)
		if err != nil {
			return nil, err
		}
		report := h.Report
		if input.Body.OnlyIfIdle {
			report = h.Claim
		}
		if err := report(p.ProfileID, input.DeviceID, input.Body.Playback); err != nil {
			return nil, connectError(err)
		}
		return nil, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "reportConnectReceivers", Method: http.MethodPut, Path: "/v1/connect/devices/{deviceId}/receivers",
		Summary: "Report the cast receivers this device reaches", Tags: []string{"connect"},
		Description: "The profile's other devices list them, and cast to one by sending this device a `cast` command. " +
			"Like presence, they last only as long as the device's event stream.",
		DefaultStatus: http.StatusNoContent, MaxBodyBytes: 32768,
		Security: bearerSecurity, Errors: []int{400, 401, 404, 503},
	}, func(ctx context.Context, input *reportReceiversInput) (*struct{}, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		h, err := connectHub(hub)
		if err != nil {
			return nil, err
		}
		if err := h.Receivers(p.ProfileID, input.DeviceID, input.Body.Receivers, input.Body.Casting, input.Body.Pairing); err != nil {
			return nil, connectError(err)
		}
		return nil, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "sendConnectCommand", Method: http.MethodPost, Path: "/v1/connect/devices/{deviceId}/commands",
		Summary: "Send a playback command to one of the profile's devices", Tags: []string{"connect"},
		DefaultStatus: http.StatusAccepted, MaxBodyBytes: 8192,
		Security: bearerSecurity, Errors: []int{400, 401, 404, 422, 503},
	}, func(ctx context.Context, input *sendConnectCommandInput) (*connectCommandOutput, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		h, err := connectHub(hub)
		if err != nil {
			return nil, err
		}
		cmd, err := h.Send(p.ProfileID, input.DeviceID, connect.Command{
			From: input.Body.From, Action: input.Body.Action, Media: input.Body.Media, PositionSeconds: input.Body.PositionSeconds,
			ReceiverID: input.Body.ReceiverID, Code: input.Body.Code, Volume: input.Body.Volume,
		})
		if err != nil {
			return nil, connectError(err)
		}
		return &connectCommandOutput{Body: cmd}, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "activateConnectDevice", Method: http.MethodPut, Path: "/v1/connect/active",
		Summary: "Pick the device where playback plays", Tags: []string{"connect"},
		Description:  "Apps start playback on the active device from then on. If another device plays, playback moves to the new one at the same position.",
		MaxBodyBytes: 1024, Security: bearerSecurity, Errors: []int{400, 401, 404, 409, 422, 503},
	}, func(ctx context.Context, input *activateDeviceInput) (*activateDeviceOutput, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		h, err := connectHub(hub)
		if err != nil {
			return nil, err
		}
		cmd, err := h.Activate(p.ProfileID, input.Body.DeviceID)
		if err != nil {
			return nil, connectError(err)
		}
		out := &activateDeviceOutput{}
		out.Body.Transfer = cmd
		return out, nil
	})

	huma.Register(api, huma.Operation{
		OperationID: "transferConnectPlayback", Method: http.MethodPost, Path: "/v1/connect/transfer",
		Summary: "Move playback from one device to another", Tags: []string{"connect"},
		Description:   "The target starts what the source plays where it stands now; then the source stops.",
		DefaultStatus: http.StatusAccepted, MaxBodyBytes: 1024,
		Security: bearerSecurity, Errors: []int{400, 401, 404, 409, 422, 503},
	}, func(ctx context.Context, input *transferPlaybackInput) (*connectCommandOutput, error) {
		p, ok := PrincipalFromContext(ctx)
		if !ok {
			return nil, huma.Error401Unauthorized("authentication required")
		}
		h, err := connectHub(hub)
		if err != nil {
			return nil, err
		}
		cmd, err := h.Transfer(p.ProfileID, input.Body.From, input.Body.To)
		if err != nil {
			return nil, connectError(err)
		}
		return &connectCommandOutput{Body: cmd}, nil
	})
}

// connectEventsHandler keeps a device online for as long as the request lasts and streams it Server-Sent
// Events: `devices` with every online device of the profile whenever that list changes, and `command` for
// each command sent to it. The device introduces itself in the query: `id`, `name`, `kind` and, for a
// remote that cannot play, `canPlay=false`. Every recheck (0 for the default) the token is checked again,
// and the stream ends once it no longer authenticates the same profile.
func connectEventsHandler(auth Authenticator, hub *connect.Hub, recheck time.Duration) http.HandlerFunc {
	if recheck <= 0 {
		recheck = defaultConnectRecheck
	}
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := parseBearerToken(r.Header.Get("Authorization"))
		if !ok {
			w.Header().Set("WWW-Authenticate", "Bearer")
			writeProblem(w, http.StatusUnauthorized, "missing or invalid bearer token")
			return
		}
		if auth == nil || hub == nil {
			writeProblem(w, http.StatusServiceUnavailable, "Quay Connect is unavailable")
			return
		}
		principal, err := auth.Authenticate(r.Context(), token)
		if err != nil {
			if errors.Is(err, ErrInvalidToken) {
				w.Header().Set("WWW-Authenticate", "Bearer")
				writeProblem(w, http.StatusUnauthorized, "invalid or expired token")
				return
			}
			writeProblem(w, http.StatusServiceUnavailable, "authentication backend unavailable")
			return
		}
		query := r.URL.Query()
		session, err := hub.Connect(principal.ProfileID, connect.Info{
			ID: query.Get("id"), Name: query.Get("name"), Kind: connect.Kind(query.Get("kind")),
			CanPlay: query.Get("canPlay") != "false",
		})
		if errors.Is(err, connect.ErrInvalid) {
			writeProblem(w, http.StatusBadRequest, "id, name and kind (desktop, web, phone or tv) are required")
			return
		}
		if err != nil {
			writeProblem(w, http.StatusServiceUnavailable, "Quay Connect is unavailable")
			return
		}
		defer session.Close()
		valid := func(ctx context.Context) bool {
			again, err := auth.Authenticate(ctx, token)
			return err == nil && again.ProfileID == principal.ProfileID
		}
		streamConnectEvents(w, r, hub, session, recheck, valid)
	}
}

func streamConnectEvents(
	w http.ResponseWriter, r *http.Request, hub *connect.Hub, session *connect.Session,
	recheck time.Duration, valid func(context.Context) bool,
) {
	flusher := http.NewResponseController(w)
	// A client that stopped reading must not hold this goroutine in a write forever.
	write := func(text string) bool {
		err := flusher.SetWriteDeadline(time.Now().Add(connectWriteTimeout))
		if err != nil && !errors.Is(err, http.ErrNotSupported) {
			return false
		}
		if _, err = io.WriteString(w, text); err != nil {
			return false
		}
		if flusher.Flush() != nil {
			return false
		}
		// Disarm it again: an idle stream between heartbeats must not trip it.
		err = flusher.SetWriteDeadline(time.Time{})
		return err == nil || errors.Is(err, http.ErrNotSupported)
	}
	header := w.Header()
	header.Set("Content-Type", "text/event-stream")
	header.Set("Cache-Control", "no-store")
	header.Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	send := func(event string, data any) bool {
		payload, err := json.Marshal(data)
		if err != nil {
			return false
		}
		return write(fmt.Sprintf("event: %s\ndata: %s\n\n", event, payload))
	}
	sendEvent := func(event string, data any) bool {
		if event == "ping" {
			return write(": ping\n\n")
		}
		return send(event, data)
	}
	relayConnectEvents(r.Context(), hub, session, nil, recheck, valid, sendEvent)
}

// The browser WebSocket API cannot set Authorization. Authenticate the first
// frame before registering presence or sending any profile data.
func connectSocketHandler(auth Authenticator, hub *connect.Hub, processing *media.ProcessingFeed, recheck time.Duration) http.HandlerFunc {
	if recheck <= 0 {
		recheck = defaultConnectRecheck
	}
	return func(w http.ResponseWriter, r *http.Request) {
		if auth == nil || hub == nil {
			writeProblem(w, http.StatusServiceUnavailable, "Quay Connect is unavailable")
			return
		}
		socket, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer func() { _ = socket.CloseNow() }()
		socket.SetReadLimit(8192)
		authCtx, cancel := context.WithTimeout(r.Context(), connectWriteTimeout)
		kind, token, err := socket.Read(authCtx)
		if err != nil || kind != websocket.MessageText || len(token) == 0 {
			cancel()
			return
		}
		principal, err := auth.Authenticate(authCtx, string(token))
		cancel()
		if err != nil {
			_ = socket.Close(websocket.StatusPolicyViolation, "authentication failed")
			return
		}
		query := r.URL.Query()
		session, err := hub.Connect(principal.ProfileID, connect.Info{
			ID: query.Get("id"), Name: query.Get("name"), Kind: connect.Kind(query.Get("kind")),
			CanPlay: query.Get("canPlay") != "false",
		})
		if err != nil {
			_ = socket.Close(websocket.StatusPolicyViolation, "device registration failed")
			return
		}
		defer session.Close()
		ctx := socket.CloseRead(r.Context())
		valid := func(ctx context.Context) bool {
			again, err := auth.Authenticate(ctx, string(token))
			return err == nil && again.ProfileID == principal.ProfileID
		}
		send := func(event string, data any) bool {
			payload, err := json.Marshal(map[string]any{"event": event, "data": data})
			if err != nil {
				return false
			}
			writeCtx, cancel := context.WithTimeout(ctx, connectWriteTimeout)
			defer cancel()
			return socket.Write(writeCtx, websocket.MessageText, payload) == nil
		}
		relayConnectEvents(ctx, hub, session, processing, recheck, valid, send)
	}
}

func relayConnectEvents(
	ctx context.Context, hub *connect.Hub, session *connect.Session, processing *media.ProcessingFeed, recheck time.Duration,
	valid func(context.Context) bool, send func(string, any) bool,
) {
	heartbeat := time.NewTicker(connectHeartbeat)
	defer heartbeat.Stop()
	auth := time.NewTicker(recheck)
	defer auth.Stop()
	if !send("hello", map[string]string{"deviceId": session.DeviceID()}) {
		return
	}
	var processingChanged <-chan struct{}
	sendProcessing := func() bool {
		snapshot, changed := processing.Current()
		processingChanged = changed
		return send("processing", snapshot)
	}
	if processing != nil && !sendProcessing() {
		return
	}
	for {
		select {
		case <-processingChanged:
			if !sendProcessing() {
				return
			}
		case <-ctx.Done():
			return
		case <-session.Done():
			return
		case <-auth.C:
			if !valid(ctx) {
				return
			}
		case <-session.Changed():
			if !send("devices", connectDevicesBody{Devices: hub.Devices(session.ProfileID())}) {
				return
			}
		case cmd := <-session.Commands():
			if !send("command", cmd) {
				return
			}
		case <-heartbeat.C:
			if !send("ping", nil) {
				return
			}
		}
	}
}

func writeProblem(w http.ResponseWriter, status int, detail string) {
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{"title": http.StatusText(status), "status": status, "detail": detail})
}
