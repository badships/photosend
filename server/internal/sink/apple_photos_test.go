package sink

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/native/applephotos"
)

type fakeApplePhotosImporter struct {
	calls []applephotos.IngestRequest
	resp  applephotos.IngestResponse
	err   error
}

func (f *fakeApplePhotosImporter) Ingest(_ context.Context, req applephotos.IngestRequest) (applephotos.IngestResponse, error) {
	f.calls = append(f.calls, req)
	if f.err != nil {
		return applephotos.IngestResponse{}, f.err
	}
	return f.resp, nil
}

func TestNewApplePhotosSinkWithNilImporter(t *testing.T) {
	if _, err := newApplePhotosSinkWithImporter(nil); err == nil {
		t.Fatal("expected error for nil importer")
	}
}

func TestApplePhotosSinkKindAndForwarding(t *testing.T) {
	srcDir := t.TempDir()
	primaryData := []byte("primary-image-bytes")
	companionData := []byte("companion-video-bytes")
	primaryPath := writeSourceFile(t, srcDir, "primary.heic", primaryData)
	companionPath := writeSourceFile(t, srcDir, "companion.mp4", companionData)

	alt := 42.5
	takenAt := time.Date(2026, 2, 3, 12, 34, 56, 0, time.FixedZone("UTC+8", 8*3600))
	fake := &fakeApplePhotosImporter{
		resp: applephotos.IngestResponse{
			DegradedStatic:       false,
			AssetLocalIdentifier: "local-id-1",
		},
	}

	s, err := newApplePhotosSinkWithImporter(fake)
	if err != nil {
		t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
	}
	var _ Destination = s
	if s.Kind() != protocol.DestinationApplePhotos {
		t.Fatalf("Kind() = %q, want %q", s.Kind(), protocol.DestinationApplePhotos)
	}

	res, err := s.Ingest(context.Background(), IngestInput{
		UploadID:          "up-pair-1",
		MediaType:         protocol.MediaTypeLivePhotoPair,
		Filename:          "IMG_001.heic",
		PrimaryTempPath:   primaryPath,
		CompanionFilename: "IMG_001.mp4",
		CompanionTempPath: companionPath,
		TakenAt:           takenAt,
		GPS: &protocol.GPS{
			Latitude:  35.6812,
			Longitude: 139.7671,
			Altitude:  &alt,
		},
		DeviceName: "Pixel 9",
	})
	if err != nil {
		t.Fatalf("Ingest: %v", err)
	}
	if res.Destination != protocol.DestinationApplePhotos {
		t.Fatalf("Destination = %q, want %q", res.Destination, protocol.DestinationApplePhotos)
	}
	if res.DegradedStatic {
		t.Fatal("expected DegradedStatic=false")
	}
	if len(fake.calls) != 1 {
		t.Fatalf("calls = %d, want 1", len(fake.calls))
	}

	got := fake.calls[0]
	if got.MediaType != applephotos.MediaTypeLivePhotoPair {
		t.Fatalf("MediaType = %q, want %q", got.MediaType, applephotos.MediaTypeLivePhotoPair)
	}
	if got.Filename != "IMG_001.heic" || got.PrimaryTempPath != primaryPath {
		t.Fatalf("unexpected primary fields: %+v", got)
	}
	if got.CompanionFilename != "IMG_001.mp4" || got.CompanionTempPath != companionPath {
		t.Fatalf("unexpected companion fields: %+v", got)
	}
	if !got.TakenAt.Equal(takenAt) {
		t.Fatalf("TakenAt = %v, want %v", got.TakenAt, takenAt)
	}
	if got.GPS == nil || got.GPS.Latitude != 35.6812 || got.GPS.Longitude != 139.7671 || got.GPS.Altitude == nil || *got.GPS.Altitude != 42.5 {
		t.Fatalf("unexpected GPS: %+v", got.GPS)
	}
	// Mutating original altitude pointer must not affect copied request.
	alt = 999.0
	if *got.GPS.Altitude != 42.5 {
		t.Fatalf("GPS altitude was not defensively copied: got %v", *got.GPS.Altitude)
	}

	// Read-only staging files must remain untouched.
	if b, err := os.ReadFile(primaryPath); err != nil || !bytes.Equal(b, primaryData) {
		t.Fatalf("primary temp file modified or removed: err=%v", err)
	}
	if b, err := os.ReadFile(companionPath); err != nil || !bytes.Equal(b, companionData) {
		t.Fatalf("companion temp file modified or removed: err=%v", err)
	}
}

func TestApplePhotosSinkStrippedStaticAndDegradedStatic(t *testing.T) {
	srcDir := t.TempDir()
	primaryPath := writeSourceFile(t, srcDir, "motion.jpg", []byte("jpeg"))
	takenAt := time.Date(2026, 2, 3, 12, 0, 0, 0, time.UTC)

	// Unstripped motion photo reporting degraded static from native layer.
	degradedFake := &fakeApplePhotosImporter{
		resp: applephotos.IngestResponse{DegradedStatic: true},
	}
	degradedSink, err := newApplePhotosSinkWithImporter(degradedFake)
	if err != nil {
		t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
	}
	res, err := degradedSink.Ingest(context.Background(), IngestInput{
		MediaType:       protocol.MediaTypeMotionPhoto,
		Filename:        "MVIMG_1.jpg",
		PrimaryTempPath: primaryPath,
		TakenAt:         takenAt,
		StrippedStatic:  false,
	})
	if err != nil {
		t.Fatalf("Ingest degraded: %v", err)
	}
	if !res.DegradedStatic {
		t.Fatal("expected DegradedStatic=true when native layer falls back")
	}

	// Sender-stripped motion photo must always report DegradedStatic=false.
	strippedFake := &fakeApplePhotosImporter{
		resp: applephotos.IngestResponse{DegradedStatic: true},
	}
	strippedSink, err := newApplePhotosSinkWithImporter(strippedFake)
	if err != nil {
		t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
	}
	res, err = strippedSink.Ingest(context.Background(), IngestInput{
		MediaType:       protocol.MediaTypeMotionPhoto,
		Filename:        "MVIMG_2.jpg",
		PrimaryTempPath: primaryPath,
		TakenAt:         takenAt,
		StrippedStatic:  true,
	})
	if err != nil {
		t.Fatalf("Ingest stripped: %v", err)
	}
	if res.DegradedStatic {
		t.Fatal("expected DegradedStatic=false for sender-stripped static motion photo")
	}
	if !strippedFake.calls[0].StrippedStatic {
		t.Fatal("expected StrippedStatic=true forwarded to importer")
	}
}

func TestApplePhotosSinkErrorPropagationAndSourcePreservation(t *testing.T) {
	srcDir := t.TempDir()
	primaryData := []byte("still-bytes")
	primaryPath := writeSourceFile(t, srcDir, "IMG.jpg", primaryData)
	takenAt := time.Date(2026, 2, 3, 12, 0, 0, 0, time.UTC)

	fake := &fakeApplePhotosImporter{err: applephotos.ErrPermissionDenied}
	s, err := newApplePhotosSinkWithImporter(fake)
	if err != nil {
		t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
	}

	_, err = s.Ingest(context.Background(), IngestInput{
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "IMG.jpg",
		PrimaryTempPath: primaryPath,
		TakenAt:         takenAt,
	})
	if !errors.Is(err, applephotos.ErrPermissionDenied) {
		t.Fatalf("got err=%v, want errors.Is(ErrPermissionDenied)", err)
	}

	if b, readErr := os.ReadFile(primaryPath); readErr != nil || !bytes.Equal(b, primaryData) {
		t.Fatalf("source file must be preserved on error: err=%v", readErr)
	}
}

func TestApplePhotosSinkValidation(t *testing.T) {
	srcDir := t.TempDir()
	primaryPath := writeSourceFile(t, srcDir, "IMG.jpg", []byte("img"))
	subDir := filepath.Join(srcDir, "subdir")
	if err := os.Mkdir(subDir, 0o755); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	takenAt := time.Date(2026, 2, 3, 12, 0, 0, 0, time.UTC)

	fake := &fakeApplePhotosImporter{}
	s, err := newApplePhotosSinkWithImporter(fake)
	if err != nil {
		t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
	}

	// Nil context
	if _, err := s.Ingest(nil, IngestInput{}); err == nil { //nolint:staticcheck
		t.Fatal("expected error for nil context")
	}

	// Canceled context
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := s.Ingest(ctx, IngestInput{
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "IMG.jpg",
		PrimaryTempPath: primaryPath,
		TakenAt:         takenAt,
	}); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}

	cases := []struct {
		name string
		in   IngestInput
	}{
		{
			name: "invalid_media_type",
			in: IngestInput{
				MediaType:       protocol.MediaType("raw"),
				Filename:        "IMG.dng",
				PrimaryTempPath: primaryPath,
				TakenAt:         takenAt,
			},
		},
		{
			name: "empty_primary_path",
			in: IngestInput{
				MediaType: protocol.MediaTypePhoto,
				Filename:  "IMG.jpg",
				TakenAt:   takenAt,
			},
		},
		{
			name: "directory_as_primary_path",
			in: IngestInput{
				MediaType:       protocol.MediaTypePhoto,
				Filename:        "IMG.jpg",
				PrimaryTempPath: subDir,
				TakenAt:         takenAt,
			},
		},
		{
			name: "zero_taken_at",
			in: IngestInput{
				MediaType:       protocol.MediaTypePhoto,
				Filename:        "IMG.jpg",
				PrimaryTempPath: primaryPath,
			},
		},
		{
			name: "pair_missing_companion",
			in: IngestInput{
				MediaType:       protocol.MediaTypeLivePhotoPair,
				Filename:        "IMG.heic",
				PrimaryTempPath: primaryPath,
				TakenAt:         takenAt,
			},
		},
		{
			name: "single_with_companion",
			in: IngestInput{
				MediaType:         protocol.MediaTypePhoto,
				Filename:          "IMG.jpg",
				PrimaryTempPath:   primaryPath,
				CompanionFilename: "IMG.mp4",
				CompanionTempPath: primaryPath,
				TakenAt:           takenAt,
			},
		},
		{
			name: "pair_with_missing_companion_file",
			in: IngestInput{
				MediaType:         protocol.MediaTypeLivePhotoPair,
				Filename:          "IMG.heic",
				PrimaryTempPath:   primaryPath,
				CompanionFilename: "IMG.mp4",
				CompanionTempPath: filepath.Join(srcDir, "does-not-exist.mp4"),
				TakenAt:           takenAt,
			},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := s.Ingest(context.Background(), tc.in); err == nil {
				t.Fatalf("expected error for %s", tc.name)
			}
		})
	}

	if len(fake.calls) != 0 {
		t.Fatalf("importer must not be called on validation failures; got %d calls", len(fake.calls))
	}
}
