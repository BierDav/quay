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

func TestOfflinePlaybackClaimsAfterActivePlayerCloses(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	tv := mustConnect(t, h, profile, "tv", KindTV)
	phone := mustConnect(t, h, profile, "phone", KindPhone)
	laptop := mustConnect(t, h, profile, "laptop", KindDesktop)
	if err := h.Claim(profile, tv.DeviceID(), &Playback{Media: media(), Paused: true}); err != nil {
		t.Fatal(err)
	}
	if err := h.Claim(profile, phone.DeviceID(), &Playback{Media: media()}); !errors.Is(err, ErrPlaybackOwned) {
		t.Fatalf("claim while paused = %v, want ErrPlaybackOwned", err)
	}
	noCommand(t, tv)
	if err := h.Report(profile, tv.DeviceID(), nil); err != nil {
		t.Fatal(err)
	}
	results := make(chan error, 2)
	start := make(chan struct{})
	for _, device := range []*Session{phone, laptop} {
		go func() {
			<-start
			results <- h.Claim(profile, device.DeviceID(), &Playback{Media: media()})
		}()
	}
	close(start)
	first, second := <-results, <-results
	if (first != nil || !errors.Is(second, ErrPlaybackOwned)) &&
		(second != nil || !errors.Is(first, ErrPlaybackOwned)) {
		t.Fatalf("claims = %v and %v, want one success and one conflict", first, second)
	}
	if active := activeID(h.Devices(profile)); active != phone.DeviceID() && active != laptop.DeviceID() {
		t.Fatalf("active = %q, want phone or laptop", active)
	}
	noCommand(t, phone)
	noCommand(t, laptop)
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

func TestReceiversShowOnTheirDeviceAndLastOnlyAsLongAsItsSession(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mac := mustConnect(t, h, profile, "mac", KindDesktop)
	phone := mustConnect(t, h, profile, "phone", KindPhone)
	<-phone.Changed()

	tv := CastReceiver{ID: "airplay", Name: "  Living room TV ", Kind: ReceiverAirPlay}
	if err := h.Receivers(profile, "mac", []CastReceiver{tv}, "airplay", nil); err != nil {
		t.Fatal(err)
	}
	select {
	case <-phone.Changed():
	default:
		t.Fatal("the phone did not hear of the mac's receivers")
	}
	byID := map[string]Device{}
	for _, d := range h.Devices(profile) {
		byID[d.ID] = d
	}
	got := byID["mac"]
	if len(got.Receivers) != 1 || got.Receivers[0].Name != "Living room TV" || got.Casting != "airplay" {
		t.Fatalf("mac shows %+v casting %q", got.Receivers, got.Casting)
	}
	if len(byID["phone"].Receivers) != 0 {
		t.Fatalf("the phone shows %+v", byID["phone"].Receivers)
	}

	// The same list again changes nothing, so nobody hears of it.
	if err := h.Receivers(profile, "mac", []CastReceiver{tv}, "airplay", nil); err != nil {
		t.Fatal(err)
	}
	select {
	case <-phone.Changed():
		t.Fatal("an unchanged list was announced")
	default:
	}

	// A device that connects again starts with none: they were its old session's.
	mac.Close()
	mustConnect(t, h, profile, "mac", KindDesktop)
	for _, d := range h.Devices(profile) {
		if d.ID == "mac" && (len(d.Receivers) != 0 || d.Casting != "") {
			t.Fatalf("the new session kept %+v casting %q", d.Receivers, d.Casting)
		}
	}
}

func TestReceiversAreChecked(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mustConnect(t, h, profile, "mac", KindDesktop)
	tv := CastReceiver{ID: "tv", Name: "TV", Kind: ReceiverChromecast}
	many := make([]CastReceiver, maxReceivers+1)
	for i := range many {
		many[i] = CastReceiver{ID: uuid.NewString(), Name: "TV", Kind: ReceiverChromecast}
	}
	cases := map[string]struct {
		receivers []CastReceiver
		casting   string
	}{
		"no id":             {[]CastReceiver{{Name: "TV", Kind: ReceiverChromecast}}, ""},
		"blank name":        {[]CastReceiver{{ID: "tv", Name: "  ", Kind: ReceiverChromecast}}, ""},
		"unknown kind":      {[]CastReceiver{{ID: "tv", Name: "TV", Kind: "miracast"}}, ""},
		"the same id":       {[]CastReceiver{tv, tv}, ""},
		"casting elsewhere": {[]CastReceiver{tv}, "other"},
		"too many":          {many, ""},
	}
	for name, c := range cases {
		if err := h.Receivers(profile, "mac", c.receivers, c.casting, nil); !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: %v, want ErrInvalid", name, err)
		}
	}
	if err := h.Receivers(profile, "gone", []CastReceiver{tv}, "", nil); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("offline device: %v", err)
	}
	if err := h.Receivers(profile, "mac", []CastReceiver{tv}, "", &Pairing{ReceiverID: "other"}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("pairing a receiver it does not reach: %v", err)
	}
}

func TestPairingShowsOnTheDeviceAndItsCodeGoesBack(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mac := mustConnect(t, h, profile, "mac", KindDesktop)
	phone := mustConnect(t, h, profile, "phone", KindPhone)
	<-phone.Changed()
	tv := []CastReceiver{{ID: "02:00:00:10:86:56", Name: "bedroom-tv", Kind: ReceiverAirPlay}}

	// The phone picked the TV through the mac, which now waits for the code the TV shows.
	pairing := &Pairing{ReceiverID: tv[0].ID, For: "phone"}
	if err := h.Receivers(profile, "mac", tv, "", pairing); err != nil {
		t.Fatal(err)
	}
	<-phone.Changed()
	pairing.Failed = true // The hub keeps its own copy.
	var got *Pairing
	for _, d := range h.Devices(profile) {
		if d.ID == "mac" {
			got = d.Pairing
		}
	}
	if got == nil || *got != (Pairing{ReceiverID: tv[0].ID, For: "phone"}) {
		t.Fatalf("mac shows pairing %+v", got)
	}

	// A wrong code is news too.
	if err := h.Receivers(profile, "mac", tv, "", &Pairing{ReceiverID: tv[0].ID, For: "phone", Failed: true}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-phone.Changed():
	default:
		t.Fatal("the phone did not hear that the code was wrong")
	}

	if _, err := h.Send(profile, "mac", Command{From: "phone", Action: ActionPair, ReceiverID: tv[0].ID, Code: "4711"}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, mac); cmd.Action != ActionPair || cmd.ReceiverID != tv[0].ID || cmd.Code != "4711" {
		t.Fatalf("mac got %+v", cmd)
	}
	// Giving up sends no code.
	if _, err := h.Send(profile, "mac", Command{From: "phone", Action: ActionPair, ReceiverID: tv[0].ID}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, mac); cmd.Action != ActionPair || cmd.Code != "" {
		t.Fatalf("mac got %+v", cmd)
	}

	// Paired: the mac reports no pairing any more.
	if err := h.Receivers(profile, "mac", tv, "", nil); err != nil {
		t.Fatal(err)
	}
	for _, d := range h.Devices(profile) {
		if d.Pairing != nil {
			t.Fatalf("%s still pairs %+v", d.ID, d.Pairing)
		}
	}
}

func TestPairingAndCommandsStayWithinTheirProfile(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile, other := uuid.New(), uuid.New()
	mustConnect(t, h, profile, "mac", KindDesktop)
	mustConnect(t, h, other, "phone", KindPhone)
	tv := []CastReceiver{{ID: "02:00:00:10:86:56", Name: "bedroom-tv", Kind: ReceiverAirPlay}}

	// The phone is online, but for another profile: the mac may not ask it, nor anyone offline.
	for _, asker := range []string{"phone", "gone"} {
		if err := h.Receivers(profile, "mac", tv, "", &Pairing{ReceiverID: tv[0].ID, For: asker}); !errors.Is(err, ErrUnknownDevice) {
			t.Fatalf("pairing for %q: got %v, want ErrUnknownDevice", asker, err)
		}
	}
	for _, d := range h.Devices(profile) {
		if d.Pairing != nil || len(d.Receivers) != 0 {
			t.Fatalf("a refused report changed %s: %+v", d.ID, d)
		}
	}
	// Nor can a command claim to come from a device outside the profile.
	if _, err := h.Send(profile, "mac", Command{From: "phone", Action: ActionPause}); !errors.Is(err, ErrUnknownDevice) {
		t.Fatalf("command from another profile's device: got %v, want ErrUnknownDevice", err)
	}
	// The mac asking itself, or another of the profile's devices, is fine.
	mustConnect(t, h, profile, "laptop", KindDesktop)
	for _, asker := range []string{"", "mac", "laptop"} {
		if err := h.Receivers(profile, "mac", tv, "", &Pairing{ReceiverID: tv[0].ID, For: asker}); err != nil {
			t.Fatalf("pairing for %q: %v", asker, err)
		}
	}
	if _, err := h.Send(profile, "mac", Command{From: "laptop", Action: ActionPause}); err != nil {
		t.Fatal(err)
	}
}

func TestPairCommandsAreChecked(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mustConnect(t, h, profile, "mac", KindDesktop)
	if err := h.Receivers(profile, "mac", []CastReceiver{{ID: "tv", Name: "TV", Kind: ReceiverAirPlay}}, "", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := h.Send(profile, "mac", Command{Action: ActionPair, ReceiverID: "other", Code: "1234"}); !errors.Is(err, ErrUnknownCast) {
		t.Fatalf("pair with a receiver it does not reach: %v", err)
	}
	position := 3.0
	for name, cmd := range map[string]Command{
		"no receiver":     {Action: ActionPair, Code: "1234"},
		"a long code":     {Action: ActionPair, ReceiverID: "tv", Code: "123456789"},
		"a short code":    {Action: ActionPair, ReceiverID: "tv", Code: "123"},
		"letters":         {Action: ActionPair, ReceiverID: "tv", Code: "12ab"},
		"with a position": {Action: ActionPair, ReceiverID: "tv", Code: "1234", PositionSeconds: &position},
		"code on a pause": {Action: ActionPause, Code: "1234"},
	} {
		if _, err := h.Send(profile, "mac", cmd); !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: %v, want ErrInvalid", name, err)
		}
	}
}

func TestVolumeCommandsCarryALevel(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	tv := mustConnect(t, h, profile, "tv", KindTV)
	level := 0.4
	if _, err := h.Send(profile, "tv", Command{Action: ActionVolume, Volume: &level}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, tv); cmd.Action != ActionVolume || cmd.Volume == nil || *cmd.Volume != level {
		t.Fatalf("tv got %+v", cmd)
	}
	loud, negative := 1.5, -0.1
	for name, cmd := range map[string]Command{
		"no level":         {Action: ActionVolume},
		"above one":        {Action: ActionVolume, Volume: &loud},
		"below zero":       {Action: ActionVolume, Volume: &negative},
		"level on a pause": {Action: ActionPause, Volume: &level},
	} {
		if _, err := h.Send(profile, "tv", cmd); !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: %v, want ErrInvalid", name, err)
		}
	}
}

func TestCastGoesToTheDeviceThatReachesTheReceiver(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mac := mustConnect(t, h, profile, "mac", KindDesktop)
	tv := mustConnect(t, h, profile, "tv", KindTV)
	mustConnect(t, h, profile, "phone", KindPhone)
	if err := h.Receivers(profile, "mac", []CastReceiver{{ID: "airplay", Name: "Apple TV", Kind: ReceiverAirPlay}}, "", nil); err != nil {
		t.Fatal(err)
	}

	// Nothing to play yet: the mac only connects to the receiver, and nothing becomes active.
	if _, err := h.Send(profile, "mac", Command{From: "phone", Action: ActionCast, ReceiverID: "airplay"}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, mac); cmd.Action != ActionCast || cmd.ReceiverID != "airplay" || cmd.Media != nil {
		t.Fatalf("mac got %+v", cmd)
	}
	if active := activeID(h.Devices(profile)); active != "" {
		t.Fatalf("%q became active", active)
	}

	// The TV plays; casting it moves playback to the mac, and the TV stops at once.
	m := media()
	if err := h.Report(profile, "tv", &Playback{Media: m, PositionSeconds: 60}); err != nil {
		t.Fatal(err)
	}
	position := 60.0
	if _, err := h.Send(profile, "mac", Command{
		From: "phone", Action: ActionCast, ReceiverID: "airplay", Media: &m, PositionSeconds: &position,
	}); err != nil {
		t.Fatal(err)
	}
	if cmd := nextCommand(t, mac); cmd.Action != ActionCast || cmd.Media == nil || cmd.Media.VideoID != m.VideoID {
		t.Fatalf("mac got %+v", cmd)
	}
	if cmd := nextCommand(t, tv); cmd.Action != ActionStop || cmd.From != "mac" {
		t.Fatalf("tv got %+v", cmd)
	}
	if active := activeID(h.Devices(profile)); active != "mac" {
		t.Fatalf("active is %q, want mac", active)
	}
	// What the TV still reports was on its way before the stop.
	if err := h.Report(profile, "tv", &Playback{Media: m, PositionSeconds: 61}); err != nil {
		t.Fatal(err)
	}
	if active := activeID(h.Devices(profile)); active != "mac" {
		t.Fatalf("a late report took playback back to %q", active)
	}
}

func TestCastIsRefusedWhereItCannotGo(t *testing.T) {
	t.Parallel()
	h, _ := newTestHub()
	profile := uuid.New()
	mac := mustConnect(t, h, profile, "mac", KindDesktop)
	remote, err := h.Connect(profile, Info{ID: "remote", Name: "Remote", Kind: KindPhone, CanPlay: false})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(remote.Close)
	airplay := []CastReceiver{{ID: "airplay", Name: "Apple TV", Kind: ReceiverAirPlay}}
	if err := h.Receivers(profile, "mac", airplay, "", nil); err != nil {
		t.Fatal(err)
	}
	if err := h.Receivers(profile, "remote", airplay, "", nil); err != nil {
		t.Fatal(err)
	}
	m := media()
	if _, err := h.Send(profile, "mac", Command{Action: ActionCast, ReceiverID: "other"}); !errors.Is(err, ErrUnknownCast) {
		t.Fatalf("unknown receiver: %v", err)
	}
	if _, err := h.Send(profile, "mac", Command{Action: ActionCast}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("no receiver: %v", err)
	}
	if _, err := h.Send(profile, "mac", Command{Action: ActionPause, ReceiverID: "airplay"}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("a receiver on a pause: %v", err)
	}
	if _, err := h.Send(profile, "mac", Command{
		Action: ActionCast, ReceiverID: "airplay", Media: &Media{Title: "x"},
	}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("bad media: %v", err)
	}
	if _, err := h.Send(profile, "remote", Command{
		Action: ActionCast, ReceiverID: "airplay", Media: &m,
	}); !errors.Is(err, ErrCannotPlay) {
		t.Fatalf("a device that cannot play: %v", err)
	}
	// Without media there is nothing for it to play: it may still connect.
	if _, err := h.Send(profile, "remote", Command{Action: ActionCast, ReceiverID: "airplay"}); err != nil {
		t.Fatalf("connect only: %v", err)
	}
	noCommand(t, mac)
}
