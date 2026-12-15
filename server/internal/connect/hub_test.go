package connect

import (
	"errors"
	"testing"
	"time"

	"github.com/google/uuid"
)

type clock struct{ t time.Time }

func (c *clock) now() time.Time { return c.t }

func newTestHub() (*Hub, *clock) {
	c := &clock{t: time.Date(2026, 12, 15, 20, 0, 0, 0, time.UTC)}
	h := NewHub()
	h.now = c.now
	return h, c
}

func mustConnect(t *testing.T, h *Hub, profile uuid.UUID, id string, kind Kind) *Session {
	t.Helper()
	s, err := h.Connect(profile, Info{ID: id, Name: "Device " + id, Kind: kind, CanPlay: true})
	if err != nil {
		t.Fatalf("connect %s: %v", id, err)
	}
	t.Cleanup(s.Close)
	return s
}

func media() Media {
	sub := "S1 E2 · Pilot"
	episode := uuid.New()
	return Media{TitleID: uuid.New(), EpisodeID: &episode, VideoID: uuid.New(), Title: "Severance", Subtitle: &sub}
}

func nextCommand(t *testing.T, s *Session) Command {
	t.Helper()
	select {
	case cmd := <-s.Commands():
		return cmd
	case <-time.After(time.Second):
		t.Fatalf("device %s got no command", s.DeviceID())
		return Command{}
	}
}

func noCommand(t *testing.T, s *Session) {
	t.Helper()
	select {
	case cmd := <-s.Commands():
		t.Fatalf("device %s got an unexpected %s", s.DeviceID(), cmd.Action)
	default:
	}
}

func activeID(devices []Device) string {
	for _, d := range devices {
		if d.Active {
			return d.ID
		}
	}
	return ""
}

func TestDevicesAreScopedToTheirProfile(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	alice, bob := uuid.New(), uuid.New()
	aliceTV := mustConnect(t, h, alice, "tv", KindTV)
	mustConnect(t, h, alice, "phone", KindPhone)
	bobTV := mustConnect(t, h, bob, "tv", KindTV)

	if got := h.Devices(alice); len(got) != 2 {
		t.Fatalf("alice sees %d devices, want 2", len(got))
	}
	if got := h.Devices(bob); len(got) != 1 || got[0].ID != "tv" {
		t.Fatalf("bob sees %+v, want only his tv", got)
	}
	if got := h.Devices(uuid.New()); len(got) != 0 {
		t.Fatalf("a stranger sees %+v", got)
	}

	// Both have a device called "tv"; a command from alice reaches only hers.
	if _, err := h.Send(alice, "tv", Command{Action: ActionPause}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, aliceTV); cmd.Action != ActionPause {
		t.Fatalf("alice's tv got %s", cmd.Action)
	}
	noCommand(t, bobTV)

	// Bob cannot reach alice's phone, report for it, or move her playback.
	if _, err := h.Send(bob, "phone", Command{Action: ActionPause}); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("bob sending to alice's phone: %v, want ErrUnknownDevice", err)
	}
	if err := h.Report(bob, "phone", nil); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("bob reporting for alice's phone: %v", err)
	}
	if _, err := h.Transfer(bob, "tv", "phone"); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("bob transferring to alice's phone: %v", err)
	}
	if _, err := h.Activate(bob, "phone"); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("bob activating alice's phone: %v", err)
	}
}

func TestChangesSignalEveryDeviceOfTheProfileOnly(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	alice, bob := uuid.New(), uuid.New()
	tv := mustConnect(t, h, alice, "tv", KindTV)
	bobTV := mustConnect(t, h, bob, "tv", KindTV)
	<-tv.Changed()
	<-bobTV.Changed()

	phone := mustConnect(t, h, alice, "phone", KindPhone)
	select {
	case <-tv.Changed():
	default:
		t.Fatal("the tv was not told the phone came online")
	}
	select {
	case <-bobTV.Changed():
		t.Fatal("bob's tv was told about alice's phone")
	default:
	}

	phone.Close()
	select {
	case <-tv.Changed():
	default:
		t.Fatal("the tv was not told the phone went offline")
	}
	if got := h.Devices(alice); len(got) != 1 {
		t.Fatalf("after the phone left alice sees %d devices", len(got))
	}
}

func TestOnlyOneDevicePlaysAtATime(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	laptop := mustConnect(t, h, profile, "laptop", KindDesktop)
	phone := mustConnect(t, h, profile, "phone", KindPhone)

	if err := h.Report(profile, "laptop", &Playback{Media: media(), PositionSeconds: 10, DurationSeconds: 3000}); err != nil {
		t.Fatal(err)
	}
	if got := activeID(h.Devices(profile)); got != "laptop" {
		t.Fatalf("active is %q, want laptop", got)
	}
	noCommand(t, phone)

	// The phone starts something itself: it becomes active and the laptop stops.
	if err := h.Report(profile, "phone", &Playback{Media: media(), Paused: true}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, laptop); cmd.Action != ActionStop || cmd.From != "phone" {
		t.Fatalf("laptop got %+v, want stop from phone", cmd)
	}
	if got := activeID(h.Devices(profile)); got != "phone" {
		t.Fatalf("active is %q, want phone", got)
	}

	// The phone closes its player: nothing is active any more.
	if err := h.Report(profile, "phone", nil); err != nil {
		t.Fatal(err)
	}
	if got := activeID(h.Devices(profile)); got != "" {
		t.Fatalf("active is %q after the phone stopped", got)
	}
}

func TestPlaySentToADeviceMakesItActive(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mustConnect(t, h, profile, "phone", KindPhone)
	laptop := mustConnect(t, h, profile, "laptop", KindDesktop)

	m := media()
	cmd, err := h.Send(profile, "laptop", Command{From: "phone", Action: ActionPlay, Media: &m})
	if err != nil {
		t.Fatal(err)
	}
	got := nextCommand(t, laptop)
	if got.ID != cmd.ID || got.Action != ActionPlay || got.Media.VideoID != m.VideoID || got.From != "phone" {
		t.Fatalf("laptop got %+v, want %+v", got, cmd)
	}
	if active := activeID(h.Devices(profile)); active != "laptop" {
		t.Fatalf("active is %q, want laptop", active)
	}
}

func TestTransferContinuesWherePlaybackStands(t *testing.T) {
	t.Parallel()
	h, c := newTestHub()
	profile := uuid.New()
	tv := mustConnect(t, h, profile, "tv", KindTV)
	phone := mustConnect(t, h, profile, "phone", KindPhone)

	m := media()
	if err := h.Report(profile, "phone", &Playback{Media: m, PositionSeconds: 100, DurationSeconds: 3000}); err != nil {
		t.Fatal(err)
	}
	c.t = c.t.Add(5 * time.Second)

	if _, err := h.Transfer(profile, "phone", "tv"); err != nil {
		t.Fatal(err)
	}
	play := nextCommand(t, tv)
	if play.Action != ActionPlay || play.Media == nil || play.Media.VideoID != m.VideoID || play.Media.Title != m.Title {
		t.Fatalf("tv got %+v", play)
	}
	if play.PositionSeconds == nil || *play.PositionSeconds != 105 {
		t.Fatalf("tv starts at %v, want 105 (100 plus the 5 s it played since)", play.PositionSeconds)
	}
	if stop := nextCommand(t, phone); stop.Action != ActionStop {
		t.Fatalf("phone got %s, want stop", stop.Action)
	}
	if active := activeID(h.Devices(profile)); active != "tv" {
		t.Fatalf("active is %q, want tv", active)
	}

	// Paused playback moves without advancing.
	if err := h.Report(profile, "tv", &Playback{Media: m, PositionSeconds: 200, DurationSeconds: 3000, Paused: true}); err != nil {
		t.Fatal(err)
	}
	c.t = c.t.Add(time.Minute)
	if _, err := h.Transfer(profile, "tv", "phone"); err != nil {
		t.Fatal(err)
	}
	if play := nextCommand(t, phone); *play.PositionSeconds != 200 {
		t.Fatalf("paused transfer starts at %v, want 200", *play.PositionSeconds)
	}
}

// A report the source sent before it took its stop must not take playback back from the device it moved to.
func TestReportsInFlightFromAStoppedSourceAreIgnored(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	tv := mustConnect(t, h, profile, "tv", KindTV)
	phone := mustConnect(t, h, profile, "phone", KindPhone)

	m := media()
	if err := h.Report(profile, "phone", &Playback{Media: m, PositionSeconds: 100, DurationSeconds: 3000}); err != nil {
		t.Fatal(err)
	}
	if _, err := h.Transfer(profile, "phone", "tv"); err != nil {
		t.Fatal(err)
	}
	if play := nextCommand(t, tv); play.Action != ActionPlay {
		t.Fatalf("tv got %s, want play", play.Action)
	}
	if stop := nextCommand(t, phone); stop.Action != ActionStop {
		t.Fatalf("phone got %s, want stop", stop.Action)
	}

	// The TV starts and reports; then the phone's report from before its stop arrives.
	if err := h.Report(profile, "tv", &Playback{Media: m, PositionSeconds: 101, DurationSeconds: 3000}); err != nil {
		t.Fatal(err)
	}
	if err := h.Report(profile, "phone", &Playback{Media: m, PositionSeconds: 102, DurationSeconds: 3000}); err != nil {
		t.Fatal(err)
	}
	noCommand(t, tv)
	devices := h.Devices(profile)
	if active := activeID(devices); active != "tv" {
		t.Fatalf("active is %q, want tv", active)
	}
	for _, d := range devices {
		if d.ID == "phone" && d.Playback != nil {
			t.Fatalf("the stopped phone still shows %+v", d.Playback)
		}
	}

	// Once the phone has stopped, what it plays next counts again.
	if err := h.Report(profile, "phone", nil); err != nil {
		t.Fatal(err)
	}
	if err := h.Report(profile, "phone", &Playback{Media: media(), DurationSeconds: 3000}); err != nil {
		t.Fatal(err)
	}
	if active := activeID(h.Devices(profile)); active != "phone" {
		t.Fatalf("active is %q, want phone after it played something new", active)
	}
	if stop := nextCommand(t, tv); stop.Action != ActionStop {
		t.Fatalf("tv got %s, want stop", stop.Action)
	}
}

func TestTransferRefusals(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mustConnect(t, h, profile, "tv", KindTV)
	mustConnect(t, h, profile, "phone", KindPhone)
	if _, err := h.Connect(profile, Info{ID: "remote", Name: "Remote", Kind: KindWeb, CanPlay: false}); err != nil {
		t.Fatal(err)
	}

	if _, err := h.Transfer(profile, "phone", "tv"); !errors.Is(err, ErrNothingPlays) {
		t.Fatalf("transfer of nothing: %v", err)
	}
	if err := h.Report(profile, "phone", &Playback{Media: media()}); err != nil {
		t.Fatal(err)
	}
	if _, err := h.Transfer(profile, "phone", "remote"); !errors.Is(err, ErrCannotPlay) {
		t.Fatalf("transfer to a remote: %v", err)
	}
	if _, err := h.Transfer(profile, "phone", "phone"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("transfer to itself: %v", err)
	}
	if _, err := h.Transfer(profile, "phone", "gone"); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("transfer to an offline device: %v", err)
	}
}

func TestActivatePicksTheDeviceAndMovesPlayback(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	tv := mustConnect(t, h, profile, "tv", KindTV)
	laptop := mustConnect(t, h, profile, "laptop", KindDesktop)

	// Nothing plays: the tv just becomes where playback starts.
	moved, err := h.Activate(profile, "tv")
	if err != nil || moved != nil {
		t.Fatalf("activate idle: %v, %v", moved, err)
	}
	if active := activeID(h.Devices(profile)); active != "tv" {
		t.Fatalf("active is %q, want tv", active)
	}
	noCommand(t, tv)

	// The tv plays; picking the laptop moves it there.
	if err = h.Report(profile, "tv", &Playback{Media: media(), PositionSeconds: 42}); err != nil {
		t.Fatal(err)
	}
	moved, err = h.Activate(profile, "laptop")
	if err != nil || moved == nil || moved.Action != ActionPlay {
		t.Fatalf("activate while the tv plays: %+v, %v", moved, err)
	}
	if play := nextCommand(t, laptop); *play.PositionSeconds != 42 {
		t.Fatalf("laptop starts at %v", *play.PositionSeconds)
	}
	if stop := nextCommand(t, tv); stop.Action != ActionStop {
		t.Fatalf("tv got %s", stop.Action)
	}
}

func TestReconnectReplacesTheOldConnection(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	first := mustConnect(t, h, profile, "tv", KindTV)
	if err := h.Report(profile, "tv", &Playback{Media: media()}); err != nil {
		t.Fatal(err)
	}
	second := mustConnect(t, h, profile, "tv", KindTV)
	select {
	case <-first.Done():
	default:
		t.Fatal("the old connection did not end")
	}
	// The old one closing must not take the new one offline.
	first.Close()
	devices := h.Devices(profile)
	if len(devices) != 1 || devices[0].Playback != nil || devices[0].Active {
		t.Fatalf("after reconnecting: %+v", devices)
	}
	second.Close()
	if got := h.Devices(profile); len(got) != 0 {
		t.Fatalf("after closing: %+v", got)
	}
}

func TestDisconnectClearsTheActiveDevice(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mustConnect(t, h, profile, "phone", KindPhone)
	tv := mustConnect(t, h, profile, "tv", KindTV)
	if _, err := h.Activate(profile, "tv"); err != nil {
		t.Fatal(err)
	}
	tv.Close()
	if active := activeID(h.Devices(profile)); active != "" {
		t.Fatalf("active is %q after the tv went offline", active)
	}
}

func TestValidation(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	for _, info := range []Info{
		{ID: "", Name: "x", Kind: KindTV},
		{ID: "has space", Name: "x", Kind: KindTV},
		{ID: "ok", Name: " ", Kind: KindTV},
		{ID: "ok", Name: "x", Kind: "toaster"},
	} {
		if _, err := h.Connect(profile, info); !errors.Is(err, ErrInvalid) {
			t.Errorf("connect %+v: %v, want ErrInvalid", info, err)
		}
	}
	mustConnect(t, h, profile, "tv", KindTV)
	negative := -1.0
	for _, cmd := range []Command{
		{Action: "rewind"},
		{Action: ActionPlay},
		{Action: ActionSeek},
		{Action: ActionSeek, PositionSeconds: &negative},
	} {
		if _, err := h.Send(profile, "tv", cmd); !errors.Is(err, ErrInvalid) {
			t.Errorf("send %+v: %v, want ErrInvalid", cmd, err)
		}
	}
	loud := 1.5
	if err := h.Report(profile, "tv", &Playback{Media: media(), Volume: &loud}); !errors.Is(err, ErrInvalid) {
		t.Errorf("volume 1.5: %v", err)
	}
}

func TestCloseEndsEverySession(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	s := mustConnect(t, h, uuid.New(), "tv", KindTV)
	h.Close()
	select {
	case <-s.Done():
	default:
		t.Fatal("session still open after Close")
	}
	if _, err := h.Connect(uuid.New(), Info{ID: "x", Name: "x", Kind: KindTV}); !errors.Is(err, ErrClosed) {
		t.Fatalf("connect after close: %v", err)
	}
}
