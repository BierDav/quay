// Package connect relays Quay Connect between a profile's running apps: which devices are online, what each
// one plays, and commands from one device to another (play, pause, resume, seek, stop, transfer, cast).
//
// Each device also lists the cast receivers it reaches (a Chromecast, an Apple TV over AirPlay), so the profile's
// other devices can offer them too: picking one sends the device that reaches it a cast command, and it casts.
//
// Presence lives in memory, per profile: a device is online while its event stream is open, and nothing is
// written to PostgreSQL. Like Spotify Connect, each profile has at most one active device, the one that
// plays: a device that loads something becomes it, and every other device that still has something loaded
// is told to stop. Apps start new playback on the active device, wherever they are, until someone picks
// another one ([Hub.Activate]).
package connect

import (
	"errors"
	"math"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
)

// Kind is what sort of app a device is.
type Kind string

// The kinds of Quay apps.
const (
	KindDesktop Kind = "desktop"
	KindWeb     Kind = "web"
	KindPhone   Kind = "phone"
	KindTV      Kind = "tv"
)

// Valid reports whether k is one of the known kinds.
func (k Kind) Valid() bool {
	switch k {
	case KindDesktop, KindWeb, KindPhone, KindTV:
		return true
	}
	return false
}

// Action is what a command asks the target device to do.
type Action string

// The commands a device takes.
const (
	ActionPlay   Action = "play"
	ActionPause  Action = "pause"
	ActionResume Action = "resume"
	ActionSeek   Action = "seek"
	ActionStop   Action = "stop"
	ActionCast   Action = "cast"
	ActionPair   Action = "pair"
	ActionVolume Action = "volume"
)

// Valid reports whether a is one of the known actions.
func (a Action) Valid() bool {
	switch a {
	case ActionPlay, ActionPause, ActionResume, ActionSeek, ActionStop, ActionCast, ActionPair, ActionVolume:
		return true
	}
	return false
}

// ReceiverKind is the protocol a cast receiver speaks.
type ReceiverKind string

// The kinds of cast receivers.
const (
	ReceiverChromecast ReceiverKind = "chromecast"
	ReceiverAirPlay    ReceiverKind = "airplay"
)

// Valid reports whether k is one of the known receiver kinds.
func (k ReceiverKind) Valid() bool {
	return k == ReceiverChromecast || k == ReceiverAirPlay
}

// CastReceiver is a receiver outside Quay Connect that a device can cast to.
type CastReceiver struct {
	ID   string       `json:"id" minLength:"1" maxLength:"256" doc:"Stable for the device that reaches it, e.g. its route."`
	Name string       `json:"name" minLength:"1" maxLength:"80" doc:"What people call it, e.g. 'Living room TV'."`
	Kind ReceiverKind `json:"kind" enum:"chromecast,airplay"`
}

// Pairing is a receiver that shows a code on its screen and waits for it before the device can cast there, as an
// AirPlay TV does the first time. The device that picked the receiver asks its user for the code and sends it back
// with a pair command.
type Pairing struct {
	ReceiverID string `json:"receiverId" minLength:"1" maxLength:"256" doc:"The receiver that waits for its code, one of the device's receivers."`
	For        string `json:"for,omitempty" maxLength:"64" doc:"The device whose pick needs the code, which asks its user for it: one of the profile's online devices; absent when the device asks itself."`
	Failed     bool   `json:"failed,omitempty" doc:"Whether the last code sent was wrong; the receiver shows a new one."`
	Attempt    int    `json:"attempt,omitempty" minimum:"0" maximum:"1000" doc:"Counts the codes the receiver showed for this pairing, so each new one is told apart even when two wrong codes come in a row."`
}

// Media names a film or an episode and the video of it to play.
type Media struct {
	TitleID   uuid.UUID  `json:"titleId" format:"uuid" doc:"The film or show."`
	EpisodeID *uuid.UUID `json:"episodeId,omitempty" format:"uuid" doc:"The episode; absent for a film."`
	VideoID   uuid.UUID  `json:"videoId" format:"uuid" doc:"The video that plays."`
	Title     string     `json:"title" maxLength:"300" doc:"What the device shows as the title."`
	Subtitle  *string    `json:"subtitle,omitempty" maxLength:"300" doc:"The episode line, e.g. 'S1 E2 · Pilot'."`
}

// Playback is what a device plays right now.
type Playback struct {
	Media
	PositionSeconds float64  `json:"positionSeconds" minimum:"0" doc:"Where playback stood when the device reported it."`
	DurationSeconds float64  `json:"durationSeconds" minimum:"0" doc:"The video's length; 0 while unknown."`
	Paused          bool     `json:"paused" doc:"Whether playback is paused (or buffering before the first frame)."`
	Volume          *float64 `json:"volume,omitempty" minimum:"0" maximum:"1" doc:"The player's volume, where the device has one."`
}

// Info is how a device introduces itself when it connects.
type Info struct {
	ID      string
	Name    string
	Kind    Kind
	CanPlay bool
}

// Device is one of a profile's online apps as every other one sees it.
type Device struct {
	ID          string         `json:"id" doc:"The device's own stable identifier."`
	Name        string         `json:"name" doc:"A name people recognise, e.g. 'Living room TV' or 'Chrome on Mac'."`
	Kind        Kind           `json:"kind" enum:"desktop,web,phone,tv"`
	CanPlay     bool           `json:"canPlay" doc:"Whether the device can play videos itself."`
	Playback    *Playback      `json:"playback,omitempty" doc:"What it plays; absent while it plays nothing."`
	Active      bool           `json:"active" doc:"Whether this is the profile's active device, where playback starts."`
	Receivers   []CastReceiver `json:"receivers,omitempty" doc:"The cast receivers the device reaches, which other devices can cast to through it."`
	Casting     string         `json:"casting,omitempty" doc:"The receiver (one of receivers) the device casts to now."`
	Pairing     *Pairing       `json:"pairing,omitempty" doc:"A receiver (one of receivers) that waits for the code it shows."`
	ConnectedAt time.Time      `json:"connectedAt"`
	UpdatedAt   time.Time      `json:"updatedAt" doc:"When the playback was last reported; positions advance from here while not paused."`
}

// Command is a request for one device, relayed from another.
type Command struct {
	ID              string   `json:"id" doc:"Unique per command."`
	From            string   `json:"from,omitempty" doc:"The device that sent it, if it said."`
	Action          Action   `json:"action" enum:"play,pause,resume,seek,stop,cast,pair,volume"`
	Media           *Media   `json:"media,omitempty" doc:"For play: what to play. For cast: what to play on the receiver, if anything yet."`
	PositionSeconds *float64 `json:"positionSeconds,omitempty" minimum:"0" doc:"For play and cast: where to start; for seek: where to go."`
	ReceiverID      string   `json:"receiverId,omitempty" doc:"For cast and pair: the receiver, one of the device's receivers."`
	Code            string   `json:"code,omitempty" doc:"For pair: the code the receiver shows, 4 to 8 digits; absent to give up pairing."`
	Volume          *float64 `json:"volume,omitempty" minimum:"0" maximum:"1" doc:"For volume: the player's new volume, 0 to 1."`
}

// Errors the hub returns.
var (
	ErrUnknownDevice = errors.New("no such device is online")
	ErrUnknownCast   = errors.New("the device does not reach that receiver")
	ErrCannotPlay    = errors.New("the device cannot play videos")
	ErrNothingPlays  = errors.New("the device plays nothing")
	ErrInvalid       = errors.New("invalid command")
	ErrBusy          = errors.New("the device is not taking commands")
	ErrClosed        = errors.New("connect is shutting down")
)

// ErrPlaybackOwned means another device already has playback loaded.
var ErrPlaybackOwned = errors.New("another device already has playback loaded")

// commandBuffer is how many commands may wait for a device's stream before the hub refuses more.
const commandBuffer = 16

// Hub keeps every profile's online devices. The zero value is not usable; call NewHub.
type Hub struct {
	mu       sync.Mutex
	profiles map[uuid.UUID]*profileState
	closed   bool
	now      func() time.Time
}

// profileState is one profile's online devices and which of them is active ("" for none).
type profileState struct {
	devices map[string]*Session
	active  string
}

// NewHub returns an empty hub.
func NewHub() *Hub {
	return &Hub{profiles: map[uuid.UUID]*profileState{}, now: time.Now}
}

func (h *Hub) sessionLocked(profile uuid.UUID, id string) *Session {
	if state := h.profiles[profile]; state != nil {
		return state.devices[id]
	}
	return nil
}

// Session is one device's open connection: commands for it, and a signal whenever the device list changed.
type Session struct {
	hub      *Hub
	profile  uuid.UUID
	device   Device
	commands chan Command
	changed  chan struct{}
	done     chan struct{}
	once     sync.Once
	// stopping is set while the hub has told the device to stop and the device has not yet reported that
	// nothing plays. Reports of playback it sends meanwhile were on their way before the stop, so they must
	// not take playback back from the device it moved to.
	stopping bool
}

// Commands delivers the commands sent to this device.
func (s *Session) Commands() <-chan Command { return s.commands }

// Changed fires (coalesced) whenever the profile's device list changed; read it with [Hub.Devices].
func (s *Session) Changed() <-chan struct{} { return s.changed }

// Done closes when the session ended: the device connected again elsewhere, or the hub shut down.
func (s *Session) Done() <-chan struct{} { return s.done }

// DeviceID is the device's identifier.
func (s *Session) DeviceID() string { return s.device.ID }

// ProfileID is the profile that owns the connection.
func (s *Session) ProfileID() uuid.UUID { return s.profile }

// Close takes the device offline.
func (s *Session) Close() {
	s.hub.mu.Lock()
	defer s.hub.mu.Unlock()
	if state := s.hub.profiles[s.profile]; state != nil && state.devices[s.device.ID] == s {
		delete(state.devices, s.device.ID)
		if state.active == s.device.ID {
			state.active = ""
		}
		if len(state.devices) == 0 {
			delete(s.hub.profiles, s.profile)
		}
		s.hub.notifyLocked(s.profile)
	}
	s.end()
}

func (s *Session) end() { s.once.Do(func() { close(s.done) }) }

// Connect puts a device online for profile. A device that connects again under the same ID replaces its
// older connection, which ends.
func (h *Hub) Connect(profile uuid.UUID, info Info) (*Session, error) {
	if err := validateInfo(info); err != nil {
		return nil, err
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		return nil, ErrClosed
	}
	state := h.profiles[profile]
	if state == nil {
		state = &profileState{devices: map[string]*Session{}}
		h.profiles[profile] = state
	}
	if old := state.devices[info.ID]; old != nil {
		old.end()
		// It comes back without what the old connection played; that one stopped with it.
		if state.active == info.ID {
			state.active = ""
		}
	}
	now := h.now()
	s := &Session{
		hub:     h,
		profile: profile,
		device: Device{
			ID: info.ID, Name: strings.TrimSpace(info.Name), Kind: info.Kind, CanPlay: info.CanPlay,
			ConnectedAt: now, UpdatedAt: now,
		},
		commands: make(chan Command, commandBuffer),
		changed:  make(chan struct{}, 1),
		done:     make(chan struct{}),
	}
	state.devices[info.ID] = s
	h.notifyLocked(profile)
	return s, nil
}

// Devices lists profile's online devices, the active one first, then by name.
func (h *Hub) Devices(profile uuid.UUID) []Device {
	h.mu.Lock()
	defer h.mu.Unlock()
	state := h.profiles[profile]
	if state == nil {
		return []Device{}
	}
	out := make([]Device, 0, len(state.devices))
	for id, s := range state.devices {
		d := s.device
		if d.Playback != nil {
			p := *d.Playback
			d.Playback = &p
		}
		d.Receivers = slices.Clone(d.Receivers)
		d.Active = id == state.active
		out = append(out, d)
	}
	slices.SortFunc(out, func(a, b Device) int {
		if a.Active != b.Active {
			if a.Active {
				return -1
			}
			return 1
		}
		if c := strings.Compare(strings.ToLower(a.Name), strings.ToLower(b.Name)); c != 0 {
			return c
		}
		return strings.Compare(a.ID, b.ID)
	})
	return out
}

// Report records what device plays now; nil means nothing. A device that has something loaded becomes the
// active one, and every other device that still has something loaded is told to stop, so only one plays at
// a time. The active device that stops playing is active no more.
func (h *Hub) Report(profile uuid.UUID, deviceID string, playback *Playback) error {
	return h.report(profile, deviceID, playback, false)
}

// Claim advertises local playback only when no other device has playback loaded.
func (h *Hub) Claim(profile uuid.UUID, deviceID string, playback *Playback) error {
	return h.report(profile, deviceID, playback, true)
}

func (h *Hub) report(profile uuid.UUID, deviceID string, playback *Playback, onlyIfIdle bool) error {
	if playback != nil {
		if err := validatePlayback(playback); err != nil {
			return err
		}
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	s := h.sessionLocked(profile, deviceID)
	if s == nil {
		return ErrUnknownDevice
	}
	state := h.profiles[profile]
	if onlyIfIdle && playback != nil {
		for id, other := range state.devices {
			if id != deviceID && other.device.Playback != nil {
				return ErrPlaybackOwned
			}
		}
	}
	if s.stopping {
		if playback != nil {
			// Sent before the device took its stop: playback has moved on without it.
			return nil
		}
		s.stopping = false
	}
	had := s.device.Playback != nil
	if playback != nil {
		p := *playback
		playback = &p
	}
	s.device.Playback = playback
	s.device.UpdatedAt = h.now()
	switch {
	case playback != nil:
		state.active = deviceID
		h.stopOthersLocked(state, deviceID)
	case had && state.active == deviceID:
		state.active = ""
	}
	h.notifyLocked(profile)
	return nil
}

// stopOthersLocked tells every device but keep that has something loaded to stop.
func (h *Hub) stopOthersLocked(state *profileState, keep string) {
	for id, other := range state.devices {
		if id == keep || other.device.Playback == nil {
			continue
		}
		other.stopLocked(keep)
	}
}

// stopLocked tells s to stop and, trusting it to, forgets what it played; until s reports that nothing plays,
// its reports of playback are ignored ([Session.stopping]). Best effort: a device too far behind to take the
// command shows up again with what it plays when it next reports.
func (s *Session) stopLocked(from string) {
	s.stopping = s.sendLocked(Command{ID: uuid.NewString(), From: from, Action: ActionStop}) == nil
	s.device.Playback = nil
	s.device.UpdatedAt = s.hub.now()
}

// Send relays cmd to the device target of profile.
func (h *Hub) Send(profile uuid.UUID, target string, cmd Command) (Command, error) {
	if err := validateCommand(cmd); err != nil {
		return Command{}, err
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	s := h.sessionLocked(profile, target)
	if s == nil {
		return Command{}, ErrUnknownDevice
	}
	// A sender names one of the profile's own online devices, never one elsewhere.
	if cmd.From != "" && h.sessionLocked(profile, cmd.From) == nil {
		return Command{}, ErrUnknownDevice
	}
	if (cmd.Action == ActionCast || cmd.Action == ActionPair) && !s.reaches(cmd.ReceiverID) {
		return Command{}, ErrUnknownCast
	}
	// A play, or a cast with something to play, starts playback on the device.
	plays := cmd.Action == ActionPlay || (cmd.Action == ActionCast && cmd.Media != nil)
	if plays && !s.device.CanPlay {
		return Command{}, ErrCannotPlay
	}
	cmd.ID = uuid.NewString()
	if err := s.sendLocked(cmd); err != nil {
		return Command{}, err
	}
	if !plays {
		return cmd, nil
	}
	// What it reports after this play is the new playback.
	s.stopping = false
	state := h.profiles[profile]
	changed := state.active != target
	if cmd.Action == ActionCast {
		// Playback moves to the receiver: whatever plays elsewhere stops now, as it does on a transfer.
		for id, other := range state.devices {
			if id != target && other.device.Playback != nil {
				other.stopLocked(target)
				changed = true
			}
		}
	}
	if changed {
		state.active = target
		h.notifyLocked(profile)
	}
	return cmd, nil
}

// reaches reports whether the device lists the receiver id.
func (s *Session) reaches(id string) bool {
	return slices.ContainsFunc(s.device.Receivers, func(r CastReceiver) bool { return r.ID == id })
}

// maxReceivers is how many cast receivers one device may list.
const maxReceivers = 32

// Receivers records the cast receivers device reaches, the one it casts to now ("" for none) and the one that waits
// for its code (nil for none), for the profile's other devices to cast through it. Other devices hear of it only when
// something changed.
func (h *Hub) Receivers(profile uuid.UUID, deviceID string, receivers []CastReceiver, casting string, pairing *Pairing) error {
	receivers = slices.Clone(receivers)
	if err := validateReceivers(receivers, casting, pairing); err != nil {
		return err
	}
	if pairing != nil {
		p := *pairing
		pairing = &p
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	s := h.sessionLocked(profile, deviceID)
	if s == nil {
		return ErrUnknownDevice
	}
	// Only one of the profile's own online devices may be asked for a code, never one of another profile.
	if pairing != nil && pairing.For != "" && h.sessionLocked(profile, pairing.For) == nil {
		return ErrUnknownDevice
	}
	if casting == s.device.Casting && slices.Equal(receivers, s.device.Receivers) &&
		equalPairing(pairing, s.device.Pairing) {
		return nil
	}
	if len(receivers) == 0 {
		receivers = nil
	}
	s.device.Receivers = receivers
	s.device.Casting = casting
	s.device.Pairing = pairing
	h.notifyLocked(profile)
	return nil
}

func equalPairing(a, b *Pairing) bool {
	if a == nil || b == nil {
		return a == b
	}
	return *a == *b
}

// Activate makes device the profile's active one, where playback starts from now on. If another device
// plays, playback moves there ([Hub.Transfer]); the returned command is then the play it was sent.
func (h *Hub) Activate(profile uuid.UUID, device string) (*Command, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	s := h.sessionLocked(profile, device)
	if s == nil {
		return nil, ErrUnknownDevice
	}
	if !s.device.CanPlay {
		return nil, ErrCannotPlay
	}
	state := h.profiles[profile]
	if source := state.devices[state.active]; source != nil && source != s && source.device.Playback != nil {
		play, err := h.transferLocked(state, source, s)
		if err != nil {
			return nil, err
		}
		return &play, nil
	}
	state.active = device
	h.notifyLocked(profile)
	return nil, nil
}

// Transfer moves what from plays to to: to starts it where from stands now, then from stops.
func (h *Hub) Transfer(profile uuid.UUID, from, to string) (Command, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	source := h.sessionLocked(profile, from)
	target := h.sessionLocked(profile, to)
	if source == nil || target == nil {
		return Command{}, ErrUnknownDevice
	}
	if from == to {
		return Command{}, ErrInvalid
	}
	if !target.device.CanPlay {
		return Command{}, ErrCannotPlay
	}
	return h.transferLocked(h.profiles[profile], source, target)
}

func (h *Hub) transferLocked(state *profileState, source, target *Session) (Command, error) {
	from := source.device.ID
	playback := source.device.Playback
	if playback == nil {
		return Command{}, ErrNothingPlays
	}
	position := playback.PositionSeconds
	if !playback.Paused {
		position += h.now().Sub(source.device.UpdatedAt).Seconds()
	}
	if playback.DurationSeconds > 0 {
		position = math.Min(position, playback.DurationSeconds)
	}
	media := playback.Media
	play := Command{ID: uuid.NewString(), From: from, Action: ActionPlay, Media: &media, PositionSeconds: &position}
	if err := target.sendLocked(play); err != nil {
		return Command{}, err
	}
	target.stopping = false
	source.stopLocked(from)
	state.active = target.device.ID
	h.notifyLocked(source.profile)
	return play, nil
}

// Close ends every session; Connect refuses new ones afterwards.
func (h *Hub) Close() {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.closed = true
	for _, state := range h.profiles {
		for _, s := range state.devices {
			s.end()
		}
	}
	h.profiles = map[uuid.UUID]*profileState{}
}

func (s *Session) sendLocked(cmd Command) error {
	select {
	case s.commands <- cmd:
		return nil
	default:
		return ErrBusy
	}
}

func (h *Hub) notifyLocked(profile uuid.UUID) {
	state := h.profiles[profile]
	if state == nil {
		return
	}
	for _, s := range state.devices {
		select {
		case s.changed <- struct{}{}:
		default:
		}
	}
}

const (
	maxIDLength         = 64
	maxNameLength       = 80
	maxReceiverIDLength = 256
	minCodeLength       = 4
	maxCodeLength       = 8
)

func validateInfo(info Info) error {
	if info.ID == "" || len(info.ID) > maxIDLength {
		return ErrInvalid
	}
	for _, r := range info.ID {
		if (r < 'a' || r > 'z') && (r < 'A' || r > 'Z') && (r < '0' || r > '9') && r != '-' && r != '_' {
			return ErrInvalid
		}
	}
	name := strings.TrimSpace(info.Name)
	if name == "" || len([]rune(name)) > maxNameLength {
		return ErrInvalid
	}
	if !info.Kind.Valid() {
		return ErrInvalid
	}
	return nil
}

// validateReceivers checks a device's receivers, the one it casts to and the one that waits for its code, and trims
// the receivers' names in place.
func validateReceivers(receivers []CastReceiver, casting string, pairing *Pairing) error {
	if len(receivers) > maxReceivers {
		return ErrInvalid
	}
	seen := make(map[string]bool, len(receivers))
	for i, r := range receivers {
		name := strings.TrimSpace(r.Name)
		if r.ID == "" || len(r.ID) > maxReceiverIDLength || seen[r.ID] || !r.Kind.Valid() {
			return ErrInvalid
		}
		if name == "" || len([]rune(name)) > maxNameLength {
			return ErrInvalid
		}
		seen[r.ID] = true
		receivers[i].Name = name
	}
	if casting != "" && !seen[casting] {
		return ErrInvalid
	}
	if pairing != nil && (!seen[pairing.ReceiverID] || len(pairing.For) > maxIDLength) {
		return ErrInvalid
	}
	return nil
}

func finiteNonNegative(v float64) bool { return !math.IsNaN(v) && !math.IsInf(v, 0) && v >= 0 }

func validatePlayback(p *Playback) error {
	if p.TitleID == uuid.Nil || p.VideoID == uuid.Nil || strings.TrimSpace(p.Title) == "" {
		return ErrInvalid
	}
	if !finiteNonNegative(p.PositionSeconds) || !finiteNonNegative(p.DurationSeconds) {
		return ErrInvalid
	}
	if p.Volume != nil && (!finiteNonNegative(*p.Volume) || *p.Volume > 1) {
		return ErrInvalid
	}
	return nil
}

// pairingCode reports whether code is one a receiver shows: 4 to 8 digits, as the apps ask for, or none to give up.
func pairingCode(code string) bool {
	if code == "" {
		return true
	}
	if len(code) < minCodeLength || len(code) > maxCodeLength {
		return false
	}
	for _, c := range code {
		if c < '0' || c > '9' {
			return false
		}
	}
	return true
}

func validateCommand(cmd Command) error {
	if !cmd.Action.Valid() {
		return ErrInvalid
	}
	if cmd.PositionSeconds != nil && !finiteNonNegative(*cmd.PositionSeconds) {
		return ErrInvalid
	}
	switch cmd.Action {
	case ActionPlay:
		if cmd.Media == nil || cmd.Media.TitleID == uuid.Nil || cmd.Media.VideoID == uuid.Nil ||
			strings.TrimSpace(cmd.Media.Title) == "" {
			return ErrInvalid
		}
	case ActionCast:
		if cmd.ReceiverID == "" || len(cmd.ReceiverID) > maxReceiverIDLength {
			return ErrInvalid
		}
		if cmd.Media != nil && (cmd.Media.TitleID == uuid.Nil || cmd.Media.VideoID == uuid.Nil ||
			strings.TrimSpace(cmd.Media.Title) == "") {
			return ErrInvalid
		}
	case ActionPair:
		if cmd.ReceiverID == "" || len(cmd.ReceiverID) > maxReceiverIDLength || !pairingCode(cmd.Code) ||
			cmd.Media != nil || cmd.PositionSeconds != nil {
			return ErrInvalid
		}
	case ActionSeek:
		if cmd.PositionSeconds == nil {
			return ErrInvalid
		}
	case ActionVolume:
		if cmd.Volume == nil || !finiteNonNegative(*cmd.Volume) || *cmd.Volume > 1 {
			return ErrInvalid
		}
	case ActionPause, ActionResume, ActionStop:
	}
	if cmd.Action != ActionVolume && cmd.Volume != nil {
		return ErrInvalid
	}
	if cmd.Action != ActionCast && cmd.Action != ActionPair && cmd.ReceiverID != "" {
		return ErrInvalid
	}
	if cmd.Action != ActionPair && cmd.Code != "" {
		return ErrInvalid
	}
	return nil
}
