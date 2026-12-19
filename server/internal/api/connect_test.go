package api_test

import (
	"bufio"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/google/uuid"

	"github.com/BierDav/quay/server/internal/api"
	"github.com/BierDav/quay/server/internal/connect"
)

// tokenAuth maps bearer tokens to profiles, so one test server can hold several users.
type tokenAuth map[string]api.Principal

func (a tokenAuth) Authenticate(_ context.Context, token string) (api.Principal, error) {
	p, ok := a[token]
	if !ok {
		return api.Principal{}, api.ErrInvalidToken
	}
	return p, nil
}

type sseEvent struct {
	name string
	data string
}

func TestConnectSocketAuthenticatesBeforeAnnouncingPresence(t *testing.T) {
	t.Parallel()
	profile := uuid.New()
	hub := connect.NewHub()
	handler, _ := api.New(api.Dependencies{
		Auth: tokenAuth{"session-token": {ProfileID: profile}}, Connect: hub,
	})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	endpoint := "ws" + strings.TrimPrefix(server.URL, "http") + "/v1/connect/socket?id=phone&name=Pixel&kind=phone"
	socket, response, err := websocket.Dial(ctx, endpoint, nil)
	if response != nil && response.Body != nil {
		_ = response.Body.Close()
	}
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = socket.CloseNow() }()
	if devices := hub.Devices(profile); len(devices) != 0 {
		t.Fatalf("device registered before authentication: %+v", devices)
	}
	if err := socket.Write(ctx, websocket.MessageText, []byte("session-token")); err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"hello", "devices"} {
		_, data, readErr := socket.Read(ctx)
		if readErr != nil {
			t.Fatal(readErr)
		}
		var event struct {
			Name string `json:"event"`
		}
		if err := json.Unmarshal(data, &event); err != nil || event.Name != want {
			t.Fatalf("event = %s (%v), want %q", data, err, want)
		}
	}
	if devices := hub.Devices(profile); len(devices) != 1 || devices[0].ID != "phone" {
		t.Fatalf("authenticated devices: %+v", devices)
	}
}

// connectedDevice is one app's open event stream.
type connectedDevice struct {
	events chan sseEvent
	ended  chan struct{} // closed when the server ends the stream
}

func openDevice(t *testing.T, server *httptest.Server, token, id, kind string) *connectedDevice {
	t.Helper()
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	query := url.Values{"id": {id}, "name": {id}, "kind": {kind}}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, server.URL+"/v1/connect/events?"+query.Encode(), nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := server.Client().Do(req) //nolint:bodyclose // closed by the reader goroutine
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusOK {
		_ = resp.Body.Close()
		t.Fatalf("events for %s: HTTP %d", id, resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("events content type %q", ct)
	}
	d := &connectedDevice{events: make(chan sseEvent, 64), ended: make(chan struct{})}
	go func() {
		defer close(d.ended)
		defer func() { _ = resp.Body.Close() }()
		scanner := bufio.NewScanner(resp.Body)
		var ev sseEvent
		for scanner.Scan() {
			line := scanner.Text()
			switch {
			case strings.HasPrefix(line, "event: "):
				ev.name = strings.TrimPrefix(line, "event: ")
			case strings.HasPrefix(line, "data: "):
				ev.data = strings.TrimPrefix(line, "data: ")
			case line == "" && ev.name != "":
				d.events <- ev
				ev = sseEvent{}
			}
		}
	}()
	if hello := d.next(t, "hello"); !strings.Contains(hello, id) {
		t.Fatalf("hello %s", hello)
	}
	return d
}

// next waits for the next event called name, skipping others.
func (d *connectedDevice) next(t *testing.T, name string) string {
	t.Helper()
	timeout := time.After(3 * time.Second)
	for {
		select {
		case ev := <-d.events:
			if ev.name == name {
				return ev.data
			}
		case <-timeout:
			t.Fatalf("no %q event", name)
			return ""
		}
	}
}

// devicesUntil waits for a devices event that satisfies ok.
func (d *connectedDevice) devicesUntil(t *testing.T, ok func([]connect.Device) bool) []connect.Device {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		var body struct {
			Devices []connect.Device `json:"devices"`
		}
		if err := json.Unmarshal([]byte(d.next(t, "devices")), &body); err != nil {
			t.Fatal(err)
		}
		if ok(body.Devices) {
			return body.Devices
		}
	}
	t.Fatal("the device list never matched")
	return nil
}

func (d *connectedDevice) command(t *testing.T) connect.Command {
	t.Helper()
	var cmd connect.Command
	if err := json.Unmarshal([]byte(d.next(t, "command")), &cmd); err != nil {
		t.Fatal(err)
	}
	return cmd
}

func (d *connectedDevice) noCommand(t *testing.T) {
	t.Helper()
	timeout := time.After(200 * time.Millisecond)
	for {
		select {
		case ev := <-d.events:
			if ev.name == "command" {
				t.Fatalf("unexpected command %s", ev.data)
			}
		case <-timeout:
			return
		}
	}
}

func call(t *testing.T, server *httptest.Server, token, method, path, body string) (int, string) {
	t.Helper()
	req, err := http.NewRequestWithContext(t.Context(), method, server.URL+path, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	if body != "" {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := server.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = resp.Body.Close() }()
	var out strings.Builder
	scanner := bufio.NewScanner(resp.Body)
	for scanner.Scan() {
		out.WriteString(scanner.Text())
	}
	return resp.StatusCode, out.String()
}

func TestConnectRelaysCommandsBetweenOneProfilesDevices(t *testing.T) {
	t.Parallel()
	hub := connect.NewHub()
	t.Cleanup(hub.Close)
	handler, _ := api.New(api.Dependencies{
		Auth: tokenAuth{
			"alice": {ProfileID: uuid.New(), TokenID: uuid.New()},
			"bob":   {ProfileID: uuid.New(), TokenID: uuid.New()},
		},
		Connect: hub,
		Version: "test",
	})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)

	// Alice has a TV and a phone; Bob has a TV with the same device ID as hers.
	aliceTV := openDevice(t, server, "alice", "tv", "tv")
	alicePhone := openDevice(t, server, "alice", "phone", "phone")
	bobTV := openDevice(t, server, "bob", "tv", "tv")

	alicePhone.devicesUntil(t, func(d []connect.Device) bool { return len(d) == 2 })
	bobDevices := bobTV.devicesUntil(t, func(d []connect.Device) bool { return len(d) == 1 })
	if bobDevices[0].Kind != connect.KindTV {
		t.Fatalf("bob sees %+v", bobDevices)
	}
	if status, body := call(t, server, "bob", http.MethodGet, "/v1/connect/devices", ""); status != http.StatusOK ||
		strings.Contains(body, `"phone"`) {
		t.Fatalf("bob lists %d %s", status, body)
	}

	// The TV plays; the phone sees it.
	titleID, videoID := uuid.New(), uuid.New()
	report := `{"playback":{"titleId":"` + titleID.String() + `","videoId":"` + videoID.String() +
		`","title":"Arrival","positionSeconds":600,"durationSeconds":6960,"paused":false}}`
	if status, body := call(t, server, "alice", http.MethodPut, "/v1/connect/devices/tv/playback", report); status != http.StatusNoContent {
		t.Fatalf("report: %d %s", status, body)
	}
	alicePhone.devicesUntil(t, func(d []connect.Device) bool {
		return len(d) == 2 && d[0].ID == "tv" && d[0].Active && d[0].Playback != nil && d[0].Playback.Title == "Arrival"
	})

	// The phone pauses and seeks the TV; Bob's TV, with the same ID, gets neither.
	if status, body := call(t, server, "alice", http.MethodPost, "/v1/connect/devices/tv/commands",
		`{"from":"phone","action":"pause"}`); status != http.StatusAccepted {
		t.Fatalf("pause: %d %s", status, body)
	}
	if cmd := aliceTV.command(t); cmd.Action != connect.ActionPause || cmd.From != "phone" {
		t.Fatalf("tv got %+v", cmd)
	}
	if status, _ := call(t, server, "alice", http.MethodPost, "/v1/connect/devices/tv/commands",
		`{"action":"seek","positionSeconds":1200}`); status != http.StatusAccepted {
		t.Fatalf("seek: %d", status)
	}
	if cmd := aliceTV.command(t); cmd.Action != connect.ActionSeek || *cmd.PositionSeconds != 1200 {
		t.Fatalf("tv got %+v", cmd)
	}
	bobTV.noCommand(t)

	// Bob cannot reach Alice's phone.
	if status, _ := call(t, server, "bob", http.MethodPost, "/v1/connect/devices/phone/commands",
		`{"action":"stop"}`); status != http.StatusNotFound {
		t.Fatalf("bob commanding alice's phone: %d, want 404", status)
	}
	alicePhone.noCommand(t)

	// Moving playback to the phone: the phone plays Arrival, the TV stops.
	if status, body := call(t, server, "alice", http.MethodPost, "/v1/connect/transfer", `{"from":"tv","to":"phone"}`); status != http.StatusAccepted {
		t.Fatalf("transfer: %d %s", status, body)
	}
	play := alicePhone.command(t)
	if play.Action != connect.ActionPlay || play.Media == nil || play.Media.VideoID != videoID || *play.PositionSeconds < 600 {
		t.Fatalf("phone got %+v", play)
	}
	if stop := aliceTV.command(t); stop.Action != connect.ActionStop {
		t.Fatalf("tv got %+v", stop)
	}
	bobTV.noCommand(t)

	// Bob never heard of Alice's devices.
	if status, body := call(t, server, "bob", http.MethodGet, "/v1/connect/devices", ""); status != http.StatusOK ||
		strings.Contains(body, "Arrival") || strings.Contains(body, `"phone"`) {
		t.Fatalf("bob lists %d %s", status, body)
	}
}

func TestConnectEventsNeedAToken(t *testing.T) {
	t.Parallel()
	hub := connect.NewHub()
	t.Cleanup(hub.Close)
	handler, _ := api.New(api.Dependencies{Auth: tokenAuth{}, Connect: hub, Version: "test"})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	for _, token := range []string{"", "nope"} {
		status, _ := call(t, server, token, http.MethodGet, "/v1/connect/events?id=tv&name=TV&kind=tv", "")
		if status != http.StatusUnauthorized {
			t.Errorf("token %q: %d, want 401", token, status)
		}
	}
	if len(hub.Devices(uuid.Nil)) != 0 {
		t.Fatal("an unauthenticated device came online")
	}
}

func TestConnectEventsRejectABadDevice(t *testing.T) {
	t.Parallel()
	hub := connect.NewHub()
	t.Cleanup(hub.Close)
	handler, _ := api.New(api.Dependencies{
		Auth: tokenAuth{"alice": {ProfileID: uuid.New()}}, Connect: hub, Version: "test",
	})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	status, _ := call(t, server, "alice", http.MethodGet, "/v1/connect/events?id=tv&name=TV&kind=fridge", "")
	if status != http.StatusBadRequest {
		t.Fatalf("unknown kind: %d, want 400", status)
	}
}

// revocableAuth knows one token until it is revoked.
type revocableAuth struct {
	mu      sync.Mutex
	token   string
	profile uuid.UUID
}

func (a *revocableAuth) Authenticate(_ context.Context, token string) (api.Principal, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if token == "" || token != a.token {
		return api.Principal{}, api.ErrInvalidToken
	}
	return api.Principal{ProfileID: a.profile}, nil
}

func TestConnectEventsEndOnceTheTokenIsRevoked(t *testing.T) {
	t.Parallel()
	hub := connect.NewHub()
	t.Cleanup(hub.Close)
	auth := &revocableAuth{token: "alice", profile: uuid.New()}
	handler, _ := api.New(api.Dependencies{
		Auth: auth, Connect: hub, ConnectRecheck: 20 * time.Millisecond, Version: "test",
	})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	tv := openDevice(t, server, "alice", "tv", "tv")

	// A valid token keeps the stream open across rechecks.
	select {
	case <-tv.ended:
		t.Fatal("the stream ended while its token was valid")
	case <-time.After(100 * time.Millisecond):
	}

	auth.mu.Lock()
	auth.token = ""
	auth.mu.Unlock()
	select {
	case <-tv.ended:
	case <-time.After(3 * time.Second):
		t.Fatal("the stream outlived its revoked token")
	}
	if devices := hub.Devices(auth.profile); len(devices) != 0 {
		t.Fatalf("the signed-out device is still online: %+v", devices)
	}
}

func TestConnectCastsThroughTheDeviceThatReachesTheReceiver(t *testing.T) {
	t.Parallel()
	hub := connect.NewHub()
	t.Cleanup(hub.Close)
	handler, _ := api.New(api.Dependencies{
		Auth:    tokenAuth{"alice": {ProfileID: uuid.New(), TokenID: uuid.New()}},
		Connect: hub,
		Version: "test",
	})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	mac := openDevice(t, server, "alice", "mac", "desktop")
	phone := openDevice(t, server, "alice", "phone", "phone")

	// The mac reaches an Apple TV; the phone sees it on the mac.
	if status, body := call(t, server, "alice", http.MethodPut, "/v1/connect/devices/mac/receivers",
		`{"receivers":[{"id":"airplay","name":"Apple TV","kind":"airplay"}]}`); status != http.StatusNoContent {
		t.Fatalf("receivers: %d %s", status, body)
	}
	phone.devicesUntil(t, func(d []connect.Device) bool {
		for _, device := range d {
			if device.ID == "mac" && len(device.Receivers) == 1 && device.Receivers[0].Kind == connect.ReceiverAirPlay {
				return true
			}
		}
		return false
	})
	if status, _ := call(t, server, "alice", http.MethodPut, "/v1/connect/devices/mac/receivers",
		`{"receivers":[{"id":"airplay","name":"Apple TV","kind":"miracast"}]}`); status == http.StatusNoContent {
		t.Fatal("an unknown kind of receiver was taken")
	}

	// The phone casts to it: the mac gets the command, with what to play.
	titleID, videoID := uuid.New(), uuid.New()
	if status, body := call(t, server, "alice", http.MethodPost, "/v1/connect/devices/mac/commands",
		`{"from":"phone","action":"cast","receiverId":"airplay","positionSeconds":30,"media":{"titleId":"`+
			titleID.String()+`","videoId":"`+videoID.String()+`","title":"Arrival"}}`); status != http.StatusAccepted {
		t.Fatalf("cast: %d %s", status, body)
	}
	if cmd := mac.command(t); cmd.Action != connect.ActionCast || cmd.ReceiverID != "airplay" ||
		cmd.Media == nil || cmd.Media.VideoID != videoID {
		t.Fatalf("mac got %+v", cmd)
	}
	if status, _ := call(t, server, "alice", http.MethodPost, "/v1/connect/devices/mac/commands",
		`{"action":"cast","receiverId":"kitchen"}`); status != http.StatusNotFound {
		t.Fatalf("an unknown receiver: %d, want 404", status)
	}
	phone.noCommand(t)
}
