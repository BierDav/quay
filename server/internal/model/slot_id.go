package model

import "github.com/google/uuid"

// ProgressSlotNamespace is the fixed RFC 4122 namespace UUID used to derive
// deterministic UUIDv5 row IDs for watch-progress slots across both the Go
// server and Kotlin clients.
var ProgressSlotNamespace = uuid.MustParse("8b9a5c7e-2e31-4f4c-9f2a-1d7a6c4e0001")

// ProgressSlotID returns the canonical deterministic UUIDv5 row ID for a
// (profile, title, optional episode) watch-progress slot.
//
// Deriving the same row ID on every offline client and on PUT /v1/progress
// guarantees that concurrent offline creations and whole-slot PUT updates for
// the same slot converge on one canonical primary key without orphaned rows.
func ProgressSlotID(profileID, titleID uuid.UUID, episodeID *uuid.UUID) uuid.UUID {
	episodePart := ""
	if episodeID != nil {
		episodePart = episodeID.String()
	}
	name := profileID.String() + ":" + titleID.String() + ":" + episodePart
	return uuid.NewSHA1(ProgressSlotNamespace, []byte(name))
}
