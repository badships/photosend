package sink

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/native/applephotos"
	"github.com/egoist/mygo/native"
)

type fakeApplePhotosImporter struct {
	calls           []applephotos.IngestRequest
	resp            applephotos.IngestResponse
	err             error
	authStatus      applephotos.AuthorizationStatus
	authErr         error
	authCalls       int
	requestStatus   applephotos.AuthorizationStatus
	requestAuthErr  error
	requestAuthCall int
}

func (f *fakeApplePhotosImporter) AuthorizationStatus(_ context.Context) (applephotos.AuthorizationStatus, error) {
	f.authCalls++
	if f.authErr != nil {
		return "", f.authErr
	}
	return f.authStatus, nil
}

func (f *fakeApplePhotosImporter) RequestAuthorization(_ context.Context) (applephotos.AuthorizationStatus, error) {
	f.requestAuthCall++
	if f.requestAuthErr != nil {
		return "", f.requestAuthErr
	}
	return f.requestStatus, nil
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

	// Unstripped motion photo reporting degraded static from native layer
	// must forward trimmed DegradeReason.
	degradedFake := &fakeApplePhotosImporter{
		resp: applephotos.IngestResponse{
			DegradedStatic: true,
			DegradeReason:  "  [assemble_live_photo] MakerApple[17] readback mismatch \n",
		},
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
	const wantReason = "[assemble_live_photo] MakerApple[17] readback mismatch"
	if res.DegradeReason != wantReason {
		t.Fatalf("DegradeReason = %q, want %q", res.DegradeReason, wantReason)
	}

	// Sender-stripped motion photo must always report DegradedStatic=false and empty DegradeReason.
	strippedFake := &fakeApplePhotosImporter{
		resp: applephotos.IngestResponse{
			DegradedStatic: true,
			DegradeReason:  "[motion_photo_parse] missing_xmp",
		},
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
	if res.DegradeReason != "" {
		t.Fatalf("expected empty DegradeReason for sender-stripped static motion photo, got %q", res.DegradeReason)
	}
	if !strippedFake.calls[0].StrippedStatic {
		t.Fatal("expected StrippedStatic=true forwarded to importer")
	}

	// Non-degraded response must clear any stray DegradeReason.
	cleanFake := &fakeApplePhotosImporter{
		resp: applephotos.IngestResponse{
			DegradedStatic: false,
			DegradeReason:  "stray reason",
		},
	}
	cleanSink, err := newApplePhotosSinkWithImporter(cleanFake)
	if err != nil {
		t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
	}
	res, err = cleanSink.Ingest(context.Background(), IngestInput{
		MediaType:       protocol.MediaTypeMotionPhoto,
		Filename:        "MVIMG_3.jpg",
		PrimaryTempPath: primaryPath,
		TakenAt:         takenAt,
		StrippedStatic:  false,
	})
	if err != nil {
		t.Fatalf("Ingest clean: %v", err)
	}
	if res.DegradedStatic || res.DegradeReason != "" {
		t.Fatalf("expected clean non-degraded result with empty DegradeReason, got (%v, %q)", res.DegradedStatic, res.DegradeReason)
	}
}

func TestApplePhotosSinkErrorPropagationAndSourcePreservation(t *testing.T) {
	srcDir := t.TempDir()
	primaryData := []byte("still-bytes")
	primaryPath := writeSourceFile(t, srcDir, "IMG.jpg", primaryData)
	takenAt := time.Date(2026, 2, 3, 12, 0, 0, 0, time.UTC)

	input := IngestInput{
		MediaType:       protocol.MediaTypePhoto,
		Filename:        "IMG.jpg",
		PrimaryTempPath: primaryPath,
		TakenAt:         takenAt,
	}

	t.Run("native_error_wrapped_with_import_failed_preserves_details", func(t *testing.T) {
		nativeErr := &native.Error{
			Domain:  "Applephotos.PhotoKitImportError",
			Number:  0,
			Message: "[perform_changes] domain=PHPhotosErrorDomain code=3302 description=Resource creation failed; [fallback_static_photo] domain=PHPhotosErrorDomain code=3303 description=Fallback failed",
		}
		fake := &fakeApplePhotosImporter{err: nativeErr}
		s, err := newApplePhotosSinkWithImporter(fake)
		if err != nil {
			t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
		}

		_, err = s.Ingest(context.Background(), input)
		if err == nil {
			t.Fatal("expected error")
		}
		if !errors.Is(err, applephotos.ErrImportFailed) {
			t.Fatalf("got err=%v, want errors.Is(ErrImportFailed)", err)
		}
		if !errors.Is(err, nativeErr) {
			t.Fatalf("got err=%v, want errors.Is(nativeErr)", err)
		}
		if errors.Is(err, applephotos.ErrPermissionDenied) || errors.Is(err, applephotos.ErrInvalidInput) {
			t.Fatalf("unexpected sentinel match for err=%v", err)
		}
		msg := err.Error()
		for _, want := range []string{
			"perform_changes",
			"fallback_static_photo",
			"PHPhotosErrorDomain",
			"code=3302",
			"Resource creation failed",
			"code=3303",
			"Fallback failed",
		} {
			if !strings.Contains(msg, want) {
				t.Fatalf("err=%q missing %q", msg, want)
			}
		}
	})

	passthroughCases := []struct {
		name string
		err  error
	}{
		{name: "permission_denied", err: applephotos.ErrPermissionDenied},
		{name: "invalid_input", err: applephotos.ErrInvalidInput},
		{name: "context_canceled", err: context.Canceled},
		{name: "context_deadline_exceeded", err: context.DeadlineExceeded},
		{name: "already_wrapped_import_failed", err: fmt.Errorf("%w: [prepare_input] unsupported media", applephotos.ErrImportFailed)},
		{name: "wrapped_permission_denied", err: fmt.Errorf("native bridge: %w", applephotos.ErrPermissionDenied)},
	}
	for _, tc := range passthroughCases {
		t.Run("passthrough_"+tc.name, func(t *testing.T) {
			fake := &fakeApplePhotosImporter{err: tc.err}
			s, err := newApplePhotosSinkWithImporter(fake)
			if err != nil {
				t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
			}

			_, err = s.Ingest(context.Background(), input)
			if err != tc.err {
				t.Fatalf("got err=%v, want exact passthrough %v", err, tc.err)
			}
		})
	}

	if b, readErr := os.ReadFile(primaryPath); readErr != nil || !bytes.Equal(b, primaryData) {
		t.Fatalf("source file must be preserved on error: err=%v", readErr)
	}
}

func TestApplePhotosAuthorization(t *testing.T) {
	statuses := []applephotos.AuthorizationStatus{
		applephotos.AuthorizationStatusNotDetermined,
		applephotos.AuthorizationStatusAuthorized,
		applephotos.AuthorizationStatusLimited,
		applephotos.AuthorizationStatusDenied,
		applephotos.AuthorizationStatusRestricted,
	}

	origFactory := newApplePhotosImporter
	t.Cleanup(func() { newApplePhotosImporter = origFactory })

	t.Run("sink_methods_forward_all_statuses_and_errors", func(t *testing.T) {
		for _, want := range statuses {
			fake := &fakeApplePhotosImporter{authStatus: want, requestStatus: want}
			s, err := newApplePhotosSinkWithImporter(fake)
			if err != nil {
				t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
			}

			got, err := s.AuthorizationStatus(context.Background())
			if err != nil || got != want {
				t.Fatalf("AuthorizationStatus() = (%q, %v), want (%q, nil)", got, err, want)
			}
			got, err = s.RequestAuthorization(context.Background())
			if err != nil || got != want {
				t.Fatalf("RequestAuthorization() = (%q, %v), want (%q, nil)", got, err, want)
			}
			if fake.authCalls != 1 || fake.requestAuthCall != 1 {
				t.Fatalf("expected 1 call each, got auth=%d request=%d", fake.authCalls, fake.requestAuthCall)
			}
		}

		boom := errors.New("auth query failed")
		fake := &fakeApplePhotosImporter{authErr: boom, requestAuthErr: boom}
		s, err := newApplePhotosSinkWithImporter(fake)
		if err != nil {
			t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
		}
		if _, err := s.AuthorizationStatus(context.Background()); !errors.Is(err, boom) {
			t.Fatalf("AuthorizationStatus err=%v, want %v", err, boom)
		}
		if _, err := s.RequestAuthorization(context.Background()); !errors.Is(err, boom) {
			t.Fatalf("RequestAuthorization err=%v, want %v", err, boom)
		}
	})

	t.Run("sink_methods_validate_context", func(t *testing.T) {
		fake := &fakeApplePhotosImporter{authStatus: applephotos.AuthorizationStatusAuthorized, requestStatus: applephotos.AuthorizationStatusAuthorized}
		s, err := newApplePhotosSinkWithImporter(fake)
		if err != nil {
			t.Fatalf("newApplePhotosSinkWithImporter: %v", err)
		}

		if _, err := s.AuthorizationStatus(nil); err == nil { //nolint:staticcheck
			t.Fatal("expected error for nil context")
		}
		if _, err := s.RequestAuthorization(nil); err == nil { //nolint:staticcheck
			t.Fatal("expected error for nil context")
		}

		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		if _, err := s.AuthorizationStatus(ctx); !errors.Is(err, context.Canceled) {
			t.Fatalf("AuthorizationStatus err=%v, want context.Canceled", err)
		}
		if _, err := s.RequestAuthorization(ctx); !errors.Is(err, context.Canceled) {
			t.Fatalf("RequestAuthorization err=%v, want context.Canceled", err)
		}
		if fake.authCalls != 0 || fake.requestAuthCall != 0 {
			t.Fatalf("importer must not be called on invalid context: auth=%d request=%d", fake.authCalls, fake.requestAuthCall)
		}
	})

	t.Run("convenience_functions_forward_all_statuses", func(t *testing.T) {
		for _, want := range statuses {
			fake := &fakeApplePhotosImporter{authStatus: want, requestStatus: want}
			newApplePhotosImporter = func() (applePhotosImporter, error) { return fake, nil }

			got, err := CheckApplePhotosAuthorization(context.Background())
			if err != nil || got != want {
				t.Fatalf("CheckApplePhotosAuthorization() = (%q, %v), want (%q, nil)", got, err, want)
			}
			got, err = RequestApplePhotosAuthorization(context.Background())
			if err != nil || got != want {
				t.Fatalf("RequestApplePhotosAuthorization() = (%q, %v), want (%q, nil)", got, err, want)
			}
		}
	})

	t.Run("convenience_functions_return_unsupported", func(t *testing.T) {
		newApplePhotosImporter = func() (applePhotosImporter, error) { return nil, errors.ErrUnsupported }

		if _, err := CheckApplePhotosAuthorization(context.Background()); !errors.Is(err, errors.ErrUnsupported) {
			t.Fatalf("CheckApplePhotosAuthorization err=%v, want errors.ErrUnsupported", err)
		}
		if _, err := RequestApplePhotosAuthorization(context.Background()); !errors.Is(err, errors.ErrUnsupported) {
			t.Fatalf("RequestApplePhotosAuthorization err=%v, want errors.ErrUnsupported", err)
		}
	})

	t.Run("convenience_functions_validate_context", func(t *testing.T) {
		factoryCalls := 0
		newApplePhotosImporter = func() (applePhotosImporter, error) {
			factoryCalls++
			return &fakeApplePhotosImporter{}, nil
		}

		if _, err := CheckApplePhotosAuthorization(nil); err == nil { //nolint:staticcheck
			t.Fatal("expected error for nil context")
		}
		if _, err := RequestApplePhotosAuthorization(nil); err == nil { //nolint:staticcheck
			t.Fatal("expected error for nil context")
		}

		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		if _, err := CheckApplePhotosAuthorization(ctx); !errors.Is(err, context.Canceled) {
			t.Fatalf("CheckApplePhotosAuthorization err=%v, want context.Canceled", err)
		}
		if _, err := RequestApplePhotosAuthorization(ctx); !errors.Is(err, context.Canceled) {
			t.Fatalf("RequestApplePhotosAuthorization err=%v, want context.Canceled", err)
		}
		if factoryCalls != 0 {
			t.Fatalf("factory must not be called on invalid context, got %d calls", factoryCalls)
		}
	})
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
