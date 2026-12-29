package protocol

const (
	// ProtocolVersion is the wire protocol version reported by health checks.
	ProtocolVersion = "0.1"
	// PairingPayloadVersion is the required schema version for pairing QR codes.
	PairingPayloadVersion = 1

	// MaxFingerprintBatchSize is the maximum number of items accepted by
	// fingerprint check and baseline endpoints in a single request.
	MaxFingerprintBatchSize = 1000
	// MaxUploadIDLength is the maximum length of an upload identifier.
	MaxUploadIDLength = 128
	// SHA256HexLength is the exact length of a lowercase hex SHA-256 digest.
	SHA256HexLength = 64

	// MinPort and MaxPort define valid TCP port bounds.
	MinPort = 1
	MaxPort = 65535

	// Content types used by the HTTP/1.1 wire protocol.
	ContentTypeJSON        = "application/json; charset=utf-8"
	ContentTypeOctetStream = "application/octet-stream"
)

// MediaType identifies the kind of media carried by a baseline item or commit.
type MediaType string

const (
	MediaTypePhoto         MediaType = "photo"
	MediaTypeVideo         MediaType = "video"
	MediaTypeMotionPhoto   MediaType = "motion_photo"
	MediaTypeLivePhotoPair MediaType = "live_photo_pair"
)

// Valid reports whether m is a defined v0.1 media type.
func (m MediaType) Valid() bool {
	switch m {
	case MediaTypePhoto, MediaTypeVideo, MediaTypeMotionPhoto, MediaTypeLivePhotoPair:
		return true
	default:
		return false
	}
}

// UploadPart identifies which part of an upload receives a chunk.
type UploadPart string

const (
	UploadPartPrimary   UploadPart = "primary"
	UploadPartCompanion UploadPart = "companion"
)

// Valid reports whether p is a defined upload part.
func (p UploadPart) Valid() bool {
	switch p {
	case UploadPartPrimary, UploadPartCompanion:
		return true
	default:
		return false
	}
}

// CommitStatus reports the outcome of committing an uploaded media item.
type CommitStatus string

const (
	CommitStatusImported  CommitStatus = "imported"
	CommitStatusDuplicate CommitStatus = "duplicate"
)

// Valid reports whether s is a defined commit status.
func (s CommitStatus) Valid() bool {
	switch s {
	case CommitStatusImported, CommitStatusDuplicate:
		return true
	default:
		return false
	}
}

// DestinationKind identifies the receiver destination sink that ingested media.
type DestinationKind string

const (
	DestinationApplePhotos DestinationKind = "apple_photos"
	DestinationLocalFolder DestinationKind = "local_folder"
)

// Valid reports whether d is a defined destination sink.
func (d DestinationKind) Valid() bool {
	switch d {
	case DestinationApplePhotos, DestinationLocalFolder:
		return true
	default:
		return false
	}
}

// ErrorCode is the standardized wire error code enum.
type ErrorCode string

const (
	ErrorCodeUnauthorized     ErrorCode = "unauthorized"
	ErrorCodeInvalidRequest   ErrorCode = "invalid_request"
	ErrorCodeOffsetMismatch   ErrorCode = "offset_mismatch"
	ErrorCodeChecksumMismatch ErrorCode = "checksum_mismatch"
	ErrorCodeQuotaExceeded    ErrorCode = "quota_exceeded"
	ErrorCodeNotFound         ErrorCode = "not_found"
	ErrorCodeDestinationError ErrorCode = "destination_error"
	ErrorCodeInternalError    ErrorCode = "internal_error"
)

// Valid reports whether c is a defined protocol error code.
func (c ErrorCode) Valid() bool {
	switch c {
	case ErrorCodeUnauthorized,
		ErrorCodeInvalidRequest,
		ErrorCodeOffsetMismatch,
		ErrorCodeChecksumMismatch,
		ErrorCodeQuotaExceeded,
		ErrorCodeNotFound,
		ErrorCodeDestinationError,
		ErrorCodeInternalError:
		return true
	default:
		return false
	}
}

// ErrorDetail carries structured error information in API error responses.
type ErrorDetail struct {
	Code          ErrorCode `json:"code"`
	Message       string    `json:"message"`
	ReceivedBytes *int64    `json:"received_bytes,omitempty"`
}

// ErrorResponse is the standard JSON error envelope returned by all endpoints.
type ErrorResponse struct {
	Error ErrorDetail `json:"error"`
}

// NewErrorResponse constructs a standard error response without received_bytes.
func NewErrorResponse(code ErrorCode, message string) ErrorResponse {
	return ErrorResponse{
		Error: ErrorDetail{
			Code:    code,
			Message: message,
		},
	}
}

// NewOffsetMismatchErrorResponse constructs an offset_mismatch error response
// that includes the receiver's current byte offset for resumable upload recovery.
func NewOffsetMismatchErrorResponse(message string, receivedBytes int64) ErrorResponse {
	offset := receivedBytes
	return ErrorResponse{
		Error: ErrorDetail{
			Code:          ErrorCodeOffsetMismatch,
			Message:       message,
			ReceivedBytes: &offset,
		},
	}
}

// PairingPayload is the JSON payload encoded in the receiver pairing QR code.
type PairingPayload struct {
	V             int    `json:"v"`
	Name          string `json:"name"`
	LANHost       string `json:"lan_host"`
	TailscaleHost string `json:"tailscale_host"`
	Port          int    `json:"port"`
	PairingToken  string `json:"pairing_token"`
}

// HealthResponse is returned by GET /api/v1/health.
type HealthResponse struct {
	Status       string `json:"status"`
	Version      string `json:"version"`
	ReceiverName string `json:"receiver_name"`
}

// PairRequest is accepted by POST /api/v1/pair.
type PairRequest struct {
	PairingToken string `json:"pairing_token"`
	DeviceID     string `json:"device_id"`
	DeviceName   string `json:"device_name"`
}

// PairResponse is returned by POST /api/v1/pair.
type PairResponse struct {
	DeviceID     string `json:"device_id"`
	DeviceToken  string `json:"device_token"`
	ReceiverName string `json:"receiver_name"`
}

// FingerprintCheckRequest is accepted by POST /api/v1/fingerprints/check.
type FingerprintCheckRequest struct {
	Hashes []string `json:"hashes"`
}

// FingerprintCheckResponse is returned by POST /api/v1/fingerprints/check.
// Existing and Missing must be initialized as non-nil slices so they serialize
// as JSON arrays rather than null.
type FingerprintCheckResponse struct {
	Existing []string `json:"existing"`
	Missing  []string `json:"missing"`
}

// BaselineItem describes one existing camera asset registered without upload.
type BaselineItem struct {
	OriginalSHA256          string    `json:"original_sha256"`
	CompanionOriginalSHA256 string    `json:"companion_original_sha256,omitempty"`
	MediaType               MediaType `json:"media_type"`
	TakenAt                 string    `json:"taken_at"`
	Filename                string    `json:"filename"`
}

// BaselineRequest is accepted by POST /api/v1/fingerprints/baseline.
type BaselineRequest struct {
	Items []BaselineItem `json:"items"`
}

// BaselineResponse is returned by POST /api/v1/fingerprints/baseline.
type BaselineResponse struct {
	Recorded       int `json:"recorded"`
	AlreadyExisted int `json:"already_existed"`
}

// UploadStatusResponse is returned by GET /api/v1/uploads/{upload_id}.
type UploadStatusResponse struct {
	UploadID               string `json:"upload_id"`
	PrimaryReceivedBytes   int64  `json:"primary_received_bytes"`
	CompanionReceivedBytes int64  `json:"companion_received_bytes"`
}

// ChunkUploadResponse is returned by PUT /api/v1/uploads/{upload_id}/chunks.
type ChunkUploadResponse struct {
	UploadID      string     `json:"upload_id"`
	Part          UploadPart `json:"part"`
	ReceivedBytes int64      `json:"received_bytes"`
}

// GPS holds optional capture coordinates with explicit WGS-84 bounds.
type GPS struct {
	Latitude  float64  `json:"latitude"`
	Longitude float64  `json:"longitude"`
	Altitude  *float64 `json:"altitude,omitempty"`
}

// CommitRequest is accepted by POST /api/v1/uploads/{upload_id}/commit.
// OriginalSHA256 always identifies the unstripped source file in the
// anti-resurrection ledger. When StrippedStatic is true, PayloadSHA256 holds
// the SHA-256 of the stripped static image bytes and legitimately differs from
// OriginalSHA256.
type CommitRequest struct {
	MediaType               MediaType `json:"media_type"`
	Filename                string    `json:"filename"`
	OriginalSHA256          string    `json:"original_sha256"`
	PayloadSHA256           string    `json:"payload_sha256"`
	CompanionFilename       string    `json:"companion_filename,omitempty"`
	CompanionOriginalSHA256 string    `json:"companion_original_sha256,omitempty"`
	CompanionPayloadSHA256  string    `json:"companion_payload_sha256,omitempty"`
	TakenAt                 string    `json:"taken_at"`
	GPS                     *GPS      `json:"gps,omitempty"`
	DeviceName              string    `json:"device_name"`
	StrippedStatic          bool      `json:"stripped_static"`
}

// CommitResponse is returned by POST /api/v1/uploads/{upload_id}/commit.
// Duplicate responses leave Destination and DegradedStatic unset; imported
// responses populate both (using a non-nil pointer for DegradedStatic so false
// is emitted explicitly).
type CommitResponse struct {
	Status         CommitStatus    `json:"status"`
	OriginalSHA256 string          `json:"original_sha256"`
	Destination    DestinationKind `json:"destination,omitempty"`
	DegradedStatic *bool           `json:"degraded_static,omitempty"`
}
