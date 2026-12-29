package sink

import (
	"context"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

// IngestInput carries the staged media files and metadata passed from the
// receiver core to a Destination sink.
//
// Implementations must treat PrimaryTempPath and CompanionTempPath as
// read-only sources and must not delete them; the receiver core removes staged
// files only after ledger persistence succeeds.
type IngestInput struct {
	UploadID                string
	MediaType               protocol.MediaType
	Filename                string
	PrimaryTempPath         string
	CompanionFilename       string
	CompanionTempPath       string
	OriginalSHA256          string
	PayloadSHA256           string
	CompanionOriginalSHA256 string
	CompanionPayloadSHA256  string
	TakenAt                 time.Time
	GPS                     *protocol.GPS
	DeviceName              string
	StrippedStatic          bool
}

// IngestResult reports the outcome of persisting media into a Destination.
type IngestResult struct {
	Destination        protocol.DestinationKind
	DegradedStatic     bool
	DegradeReason      string
	FinalPath          string
	CompanionFinalPath string
}

// Destination persists validated uploads into a target library or folder.
type Destination interface {
	Kind() protocol.DestinationKind
	Ingest(ctx context.Context, in IngestInput) (IngestResult, error)
}
