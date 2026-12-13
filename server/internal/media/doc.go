// Package media implements the worker packaging pipeline: ffprobe inspection,
// HLS v7 fMP4 remuxing (original + 720p H.264), dual audio rendition groups
// (stereo AAC + surround passthrough/E-AC-3), and WebVTT/Tesseract OCR subtitles.
package media
