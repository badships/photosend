package sink

import (
	"context"
	"errors"
	"fmt"
	"strings"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/native/applephotos"
)

// applePhotosImporter isolates the MyGo Swift native PhotoKit module behind a
// narrow interface so ApplePhotosSink can be unit-tested without macOS Photos
// permissions or a real .dylib.
type applePhotosImporter interface {
	AuthorizationStatus(ctx context.Context) (applephotos.AuthorizationStatus, error)
	RequestAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error)
	Ingest(ctx context.Context, req applephotos.IngestRequest) (applephotos.IngestResponse, error)
}

var newApplePhotosImporter = func() (applePhotosImporter, error) {
	return applephotos.NewImporter()
}

// ApplePhotosSink persists uploaded media silently into Apple Photos on macOS
// via the MyGo Swift native module. On unsupported platforms (such as Linux),
// NewApplePhotosSink returns errors.ErrUnsupported.
type ApplePhotosSink struct {
	importer applePhotosImporter
}

// NewApplePhotosSink initializes an ApplePhotosSink backed by the platform's
// native PhotoKit importer.
func NewApplePhotosSink() (*ApplePhotosSink, error) {
	imp, err := newApplePhotosImporter()
	if err != nil {
		return nil, err
	}
	return newApplePhotosSinkWithImporter(imp)
}

// newApplePhotosSinkWithImporter constructs an ApplePhotosSink with an
// injected importer for unit tests.
func newApplePhotosSinkWithImporter(imp applePhotosImporter) (*ApplePhotosSink, error) {
	if imp == nil {
		return nil, errors.New("apple photos importer must not be nil")
	}
	return &ApplePhotosSink{importer: imp}, nil
}

// CheckApplePhotosAuthorization returns the current Photos library
// authorization status without prompting the user. On unsupported platforms
// (such as Linux), it returns errors.ErrUnsupported.
func CheckApplePhotosAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error) {
	if ctx == nil {
		return "", errors.New("context must not be nil")
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	s, err := NewApplePhotosSink()
	if err != nil {
		return "", err
	}
	return s.AuthorizationStatus(ctx)
}

// RequestApplePhotosAuthorization prompts the user for read-write Photos
// library access if undecided and returns the resulting authorization status.
// On unsupported platforms (such as Linux), it returns errors.ErrUnsupported.
func RequestApplePhotosAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error) {
	if ctx == nil {
		return "", errors.New("context must not be nil")
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	s, err := NewApplePhotosSink()
	if err != nil {
		return "", err
	}
	return s.RequestAuthorization(ctx)
}

// AuthorizationStatus returns the current Photos library authorization status
// without prompting the user.
func (s *ApplePhotosSink) AuthorizationStatus(ctx context.Context) (applephotos.AuthorizationStatus, error) {
	if ctx == nil {
		return "", errors.New("context must not be nil")
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	return s.importer.AuthorizationStatus(ctx)
}

// RequestAuthorization prompts the user for read-write Photos library access
// if undecided and returns the resulting authorization status.
func (s *ApplePhotosSink) RequestAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error) {
	if ctx == nil {
		return "", errors.New("context must not be nil")
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	return s.importer.RequestAuthorization(ctx)
}

// Kind implements Destination.
func (s *ApplePhotosSink) Kind() protocol.DestinationKind {
	return protocol.DestinationApplePhotos
}

// Ingest implements Destination by validating read-only staged inputs and
// delegating silent import to the native PhotoKit module without modifying or
// deleting staged source files.
func (s *ApplePhotosSink) Ingest(ctx context.Context, in IngestInput) (IngestResult, error) {
	if ctx == nil {
		return IngestResult{}, errors.New("context must not be nil")
	}
	if err := ctx.Err(); err != nil {
		return IngestResult{}, err
	}
	if err := validateInput(in); err != nil {
		return IngestResult{}, err
	}
	if err := verifyRegularSource(in.PrimaryTempPath); err != nil {
		return IngestResult{}, err
	}
	if in.MediaType == protocol.MediaTypeLivePhotoPair {
		if err := verifyRegularSource(in.CompanionTempPath); err != nil {
			return IngestResult{}, err
		}
	}

	req := applephotos.IngestRequest{
		MediaType:         toNativeMediaType(in.MediaType),
		Filename:          in.Filename,
		PrimaryTempPath:   in.PrimaryTempPath,
		CompanionFilename: in.CompanionFilename,
		CompanionTempPath: in.CompanionTempPath,
		TakenAt:           in.TakenAt,
		GPS:               toNativeGPS(in.GPS),
		StrippedStatic:    in.StrippedStatic,
	}

	resp, err := s.importer.Ingest(ctx, req)
	if err != nil {
		if errors.Is(err, applephotos.ErrPermissionDenied) ||
			errors.Is(err, applephotos.ErrInvalidInput) ||
			errors.Is(err, context.Canceled) ||
			errors.Is(err, context.DeadlineExceeded) ||
			errors.Is(err, applephotos.ErrImportFailed) {
			return IngestResult{}, err
		}
		return IngestResult{}, fmt.Errorf("%w: %w", applephotos.ErrImportFailed, err)
	}

	// Sender-stripped motion photos are intentional static imports, never
	// unknown-variant degradations.
	degraded := resp.DegradedStatic && !(in.MediaType == protocol.MediaTypeMotionPhoto && in.StrippedStatic)
	degradeReason := ""
	if degraded {
		degradeReason = strings.TrimSpace(resp.DegradeReason)
	}
	return IngestResult{
		Destination:    protocol.DestinationApplePhotos,
		DegradedStatic: degraded,
		DegradeReason:  degradeReason,
	}, nil
}

func toNativeMediaType(mt protocol.MediaType) applephotos.MediaType {
	switch mt {
	case protocol.MediaTypePhoto:
		return applephotos.MediaTypePhoto
	case protocol.MediaTypeVideo:
		return applephotos.MediaTypeVideo
	case protocol.MediaTypeMotionPhoto:
		return applephotos.MediaTypeMotionPhoto
	case protocol.MediaTypeLivePhotoPair:
		return applephotos.MediaTypeLivePhotoPair
	default:
		return applephotos.MediaType(mt)
	}
}

func toNativeGPS(gps *protocol.GPS) *applephotos.GPS {
	if gps == nil {
		return nil
	}
	out := &applephotos.GPS{
		Latitude:  gps.Latitude,
		Longitude: gps.Longitude,
	}
	if gps.Altitude != nil {
		alt := *gps.Altitude
		out.Altitude = &alt
	}
	return out
}
