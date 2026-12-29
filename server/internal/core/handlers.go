package core

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/sink"
	"github.com/badships/photosend/server/internal/staging"
	"github.com/badships/photosend/server/internal/store"
)

const (
	maxPairBodyBytes     int64 = 64 << 10
	maxCheckBodyBytes    int64 = 2 << 20
	maxBaselineBodyBytes int64 = 4 << 20
	maxCommitBodyBytes   int64 = 1 << 20

	uploadsPathPrefix = "/api/v1/uploads/"
)

var (
	errMissingPrimaryFile   = errors.New("core: staged primary file is missing")
	errMissingCompanionFile = errors.New("core: staged companion file is missing")
)

func (e *Engine) serveHTTP(w http.ResponseWriter, r *http.Request) {
	path := r.URL.Path

	switch path {
	case "/api/v1/health":
		if r.Method != http.MethodGet {
			writeMethodNotAllowed(w, http.MethodGet)
			return
		}
		e.handleHealth(w, r)
		return

	case "/api/v1/pair":
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		e.handlePair(w, r)
		return

	case "/api/v1/fingerprints/check":
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		dev, ok := e.authenticateRequest(w, r)
		if !ok {
			return
		}
		e.handleFingerprintCheck(w, r, dev)
		return

	case "/api/v1/fingerprints/baseline":
		if r.Method != http.MethodPost {
			writeMethodNotAllowed(w, http.MethodPost)
			return
		}
		dev, ok := e.authenticateRequest(w, r)
		if !ok {
			return
		}
		e.handleFingerprintBaseline(w, r, dev)
		return
	}

	if strings.HasPrefix(path, uploadsPathPrefix) {
		rest := strings.TrimPrefix(path, uploadsPathPrefix)
		if rest == "" {
			writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Endpoint not found")
			return
		}
		parts := strings.Split(rest, "/")
		switch len(parts) {
		case 1:
			if r.Method != http.MethodGet {
				writeMethodNotAllowed(w, http.MethodGet)
				return
			}
			dev, ok := e.authenticateRequest(w, r)
			if !ok {
				return
			}
			e.handleUploadStatus(w, r, dev, parts[0])
			return

		case 2:
			switch parts[1] {
			case "chunks":
				if r.Method != http.MethodPut {
					writeMethodNotAllowed(w, http.MethodPut)
					return
				}
				dev, ok := e.authenticateRequest(w, r)
				if !ok {
					return
				}
				e.handleUploadChunk(w, r, dev, parts[0])
				return

			case "commit":
				if r.Method != http.MethodPost {
					writeMethodNotAllowed(w, http.MethodPost)
					return
				}
				dev, ok := e.authenticateRequest(w, r)
				if !ok {
					return
				}
				e.handleUploadCommit(w, r, dev, parts[0])
				return
			}
		}
	}

	writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Endpoint not found")
}

func (e *Engine) authenticateRequest(w http.ResponseWriter, r *http.Request) (store.Device, bool) {
	token, ok := extractBearerToken(r.Header.Get("Authorization"))
	if !ok {
		writeError(w, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized, "Missing or invalid device token")
		return store.Device{}, false
	}

	dev, err := e.store.AuthenticateToken(r.Context(), token)
	if err != nil {
		if errors.Is(err, store.ErrUnauthorized) {
			writeError(w, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized, "Missing or invalid device token")
			return store.Device{}, false
		}
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to authenticate device")
		return store.Device{}, false
	}
	return dev, true
}

func (e *Engine) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, protocol.HealthResponse{
		Status:       "ok",
		Version:      protocol.ProtocolVersion,
		ReceiverName: e.receiverName,
	})
}

func (e *Engine) handlePair(w http.ResponseWriter, r *http.Request) {
	var req protocol.PairRequest
	if err := decodeStrictJSON(w, r, maxPairBodyBytes, &req); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}
	if err := req.Validate(); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}
	if !e.verifyPairingToken(req.PairingToken) {
		writeError(w, http.StatusUnauthorized, protocol.ErrorCodeUnauthorized, "Invalid or expired pairing token")
		return
	}

	deviceToken, err := generateTokenHex()
	if err != nil {
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to issue device token")
		return
	}

	dev, err := e.store.UpsertDevice(r.Context(), req.DeviceID, req.DeviceName, deviceToken)
	if err != nil {
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to persist paired device")
		return
	}

	devCopy := dev
	e.emit(Event{
		Type:      EventDevicePaired,
		Timestamp: e.nowUTC(),
		Device:    &devCopy,
		DeviceID:  dev.DeviceID,
	})

	writeJSON(w, http.StatusOK, protocol.PairResponse{
		DeviceID:     dev.DeviceID,
		DeviceToken:  deviceToken,
		ReceiverName: e.receiverName,
	})
}

func (e *Engine) handleFingerprintCheck(w http.ResponseWriter, r *http.Request, _ store.Device) {
	var req protocol.FingerprintCheckRequest
	if err := decodeStrictJSON(w, r, maxCheckBodyBytes, &req); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}
	if err := req.Validate(); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	existing, missing, err := e.store.CheckFingerprints(r.Context(), req.Hashes)
	if err != nil {
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to check fingerprints")
		return
	}
	if existing == nil {
		existing = []string{}
	}
	if missing == nil {
		missing = []string{}
	}

	writeJSON(w, http.StatusOK, protocol.FingerprintCheckResponse{
		Existing: existing,
		Missing:  missing,
	})
}

func (e *Engine) handleFingerprintBaseline(w http.ResponseWriter, r *http.Request, dev store.Device) {
	var req protocol.BaselineRequest
	if err := decodeStrictJSON(w, r, maxBaselineBodyBytes, &req); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}
	if err := req.Validate(); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	recorded, alreadyExisted, err := e.store.RecordBaseline(r.Context(), dev.DeviceID, req.Items)
	if err != nil {
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to record baseline fingerprints")
		return
	}

	writeJSON(w, http.StatusOK, protocol.BaselineResponse{
		Recorded:       recorded,
		AlreadyExisted: alreadyExisted,
	})
}

func (e *Engine) handleUploadStatus(w http.ResponseWriter, _ *http.Request, _ store.Device, uploadID string) {
	if err := protocol.ValidateUploadID(uploadID); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	status, err := e.staging.Status(uploadID)
	if err != nil {
		if errors.Is(err, staging.ErrNotFound) {
			writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Upload session not found")
			return
		}
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to query upload status")
		return
	}

	writeJSON(w, http.StatusOK, protocol.UploadStatusResponse{
		UploadID:               status.UploadID,
		PrimaryReceivedBytes:   status.PrimaryReceivedBytes,
		CompanionReceivedBytes: status.CompanionReceivedBytes,
	})
}

func (e *Engine) handleUploadChunk(w http.ResponseWriter, r *http.Request, _ store.Device, uploadID string) {
	if err := protocol.ValidateUploadID(uploadID); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	q := r.URL.Query()
	part, err := protocol.ParseUploadPart(q.Get("part"))
	if err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	offsetRaw := q.Get("offset")
	if offsetRaw == "" {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, "offset query parameter is required")
		return
	}
	offset, err := strconv.ParseInt(offsetRaw, 10, 64)
	if err != nil || offset < 0 {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, "offset must be a non-negative integer")
		return
	}

	receivedBytes, err := e.staging.WriteChunk(uploadID, part, offset, r.Body)
	if err != nil {
		var mismatchErr *staging.OffsetMismatchError
		if errors.As(err, &mismatchErr) {
			writeOffsetMismatch(w, mismatchErr.ReceivedBytes)
			return
		}
		if errors.Is(err, staging.ErrQuotaExceeded) {
			writeError(w, http.StatusInsufficientStorage, protocol.ErrorCodeQuotaExceeded, "Staging disk quota exceeded")
			return
		}
		if errors.Is(err, staging.ErrInvalidOffset) {
			writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
			return
		}
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to stage upload chunk")
		return
	}

	writeJSON(w, http.StatusOK, protocol.ChunkUploadResponse{
		UploadID:      uploadID,
		Part:          part,
		ReceivedBytes: receivedBytes,
	})
}

func (e *Engine) handleUploadCommit(w http.ResponseWriter, r *http.Request, dev store.Device, uploadID string) {
	if err := protocol.ValidateUploadID(uploadID); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	// Step 1: Decode and validate commit request.
	var req protocol.CommitRequest
	if err := decodeStrictJSON(w, r, maxCommitBodyBytes, &req); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}
	if err := req.Validate(); err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}
	takenAt, err := protocol.ParseTakenAt(req.TakenAt)
	if err != nil {
		writeError(w, http.StatusBadRequest, protocol.ErrorCodeInvalidRequest, err.Error())
		return
	}

	// Emit events only after releasing the per-hash lock to avoid deadlocks if
	// a subscriber triggers RetryFailed or inspects engine state.
	var pendingEvent *Event
	defer func() {
		if pendingEvent != nil {
			e.emit(*pendingEvent)
		}
	}()

	unlock := e.lockHash(req.OriginalSHA256)
	defer unlock()

	// Step 2: Anti-resurrection check on original_sha256.
	exists, err := e.store.HasFingerprint(r.Context(), req.OriginalSHA256)
	if err != nil {
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to check fingerprint ledger")
		return
	}
	if exists {
		_ = e.staging.Delete(uploadID)
		staleUploadIDs, delErr := e.store.DeleteFailedMatching(r.Context(), dev.DeviceID, req.OriginalSHA256, req.Filename)
		if delErr == nil && len(staleUploadIDs) > 0 {
			for _, staleID := range staleUploadIDs {
				if staleID != uploadID {
					_ = e.staging.Delete(staleID)
				}
			}
			pendingEvent = &Event{
				Type:      EventRecordDismissed,
				Timestamp: e.nowUTC(),
				DeviceID:  dev.DeviceID,
			}
		}
		writeJSON(w, http.StatusOK, protocol.CommitResponse{
			Status:         protocol.CommitStatusDuplicate,
			OriginalSHA256: req.OriginalSHA256,
		})
		return
	}

	// Step 3: Verify staging existence and streaming payload checksums.
	status, err := e.staging.Status(uploadID)
	if err != nil {
		if errors.Is(err, staging.ErrNotFound) {
			writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Upload session not found")
			return
		}
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to inspect staged upload")
		return
	}
	if err := e.verifyStagedPayloads(status, req); err != nil {
		switch {
		case errors.Is(err, errMissingPrimaryFile):
			writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Staged primary file not found")
		case errors.Is(err, errMissingCompanionFile):
			writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Staged companion file not found")
		case errors.Is(err, os.ErrNotExist):
			writeError(w, http.StatusNotFound, protocol.ErrorCodeNotFound, "Staged upload file not found")
		default:
			writeError(w, http.StatusUnprocessableEntity, protocol.ErrorCodeChecksumMismatch, err.Error())
		}
		return
	}

	// Step 4: Ingest into the currently active destination sink.
	dest := e.currentDestination()
	destKind := dest.Kind()
	res, err := dest.Ingest(r.Context(), buildIngestInput(uploadID, status, req, takenAt))
	if err != nil {
		rec, staleUploadIDs, recErr := e.store.RecordFailed(r.Context(), uploadID, dev.DeviceID, req, destKind, err.Error())
		if recErr == nil {
			for _, staleID := range staleUploadIDs {
				if staleID != uploadID {
					_ = e.staging.Delete(staleID)
				}
			}
			recCopy := rec
			pendingEvent = &Event{
				Type:        EventRecordFailed,
				Timestamp:   e.nowUTC(),
				Record:      &recCopy,
				Destination: destKind,
				Err:         err.Error(),
			}
		} else {
			pendingEvent = &Event{
				Type:        EventRecordFailed,
				Timestamp:   e.nowUTC(),
				Destination: destKind,
				Err:         err.Error(),
			}
		}
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeDestinationError, fmt.Sprintf("Destination ingest failed: %v", err))
		return
	}

	resultDest := res.Destination
	if !resultDest.Valid() {
		resultDest = destKind
	}

	// Step 5: Atomically record ledger + sync_records, clean staging, emit event.
	rec, staleUploadIDs, err := e.store.RecordImported(r.Context(), dev.DeviceID, uploadID, req, resultDest, res.DegradedStatic, res.DegradeReason)
	if err != nil {
		writeError(w, http.StatusInternalServerError, protocol.ErrorCodeInternalError, "Failed to persist import ledger record")
		return
	}
	_ = e.staging.Delete(uploadID)
	for _, staleID := range staleUploadIDs {
		if staleID != uploadID {
			_ = e.staging.Delete(staleID)
		}
	}

	recCopy := rec
	pendingEvent = &Event{
		Type:        EventRecordImported,
		Timestamp:   e.nowUTC(),
		Record:      &recCopy,
		Destination: resultDest,
	}

	degraded := res.DegradedStatic
	writeJSON(w, http.StatusOK, protocol.CommitResponse{
		Status:         protocol.CommitStatusImported,
		OriginalSHA256: req.OriginalSHA256,
		Destination:    resultDest,
		DegradedStatic: &degraded,
	})
}

func (e *Engine) verifyStagedPayloads(status staging.SessionStatus, req protocol.CommitRequest) error {
	if status.PrimaryPath == "" {
		return errMissingPrimaryFile
	}
	if req.MediaType == protocol.MediaTypeLivePhotoPair && status.CompanionPath == "" {
		return errMissingCompanionFile
	}
	if err := e.staging.VerifySHA256(status.PrimaryPath, req.PayloadSHA256); err != nil {
		return fmt.Errorf("primary payload checksum mismatch: %w", err)
	}
	if req.MediaType == protocol.MediaTypeLivePhotoPair {
		if err := e.staging.VerifySHA256(status.CompanionPath, req.CompanionPayloadSHA256); err != nil {
			return fmt.Errorf("companion payload checksum mismatch: %w", err)
		}
	}
	return nil
}

func buildIngestInput(uploadID string, status staging.SessionStatus, req protocol.CommitRequest, takenAt time.Time) sink.IngestInput {
	in := sink.IngestInput{
		UploadID:        uploadID,
		MediaType:       req.MediaType,
		Filename:        req.Filename,
		PrimaryTempPath: status.PrimaryPath,
		OriginalSHA256:  req.OriginalSHA256,
		PayloadSHA256:   req.PayloadSHA256,
		TakenAt:         takenAt,
		GPS:             req.GPS,
		DeviceName:      req.DeviceName,
		StrippedStatic:  req.StrippedStatic,
	}
	if req.MediaType == protocol.MediaTypeLivePhotoPair {
		in.CompanionFilename = req.CompanionFilename
		in.CompanionTempPath = status.CompanionPath
		in.CompanionOriginalSHA256 = req.CompanionOriginalSHA256
		in.CompanionPayloadSHA256 = req.CompanionPayloadSHA256
	}
	return in
}

func extractBearerToken(header string) (string, bool) {
	if header == "" {
		return "", false
	}
	parts := strings.SplitN(header, " ", 2)
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") {
		return "", false
	}
	token := parts[1]
	if token == "" || strings.ContainsAny(token, " \t\r\n") {
		return "", false
	}
	return token, true
}

func decodeStrictJSON(w http.ResponseWriter, r *http.Request, maxBytes int64, dst any) error {
	if r.Body == nil {
		return errors.New("request body must not be empty")
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBytes)
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		if errors.Is(err, io.EOF) {
			return errors.New("request body must not be empty")
		}
		return fmt.Errorf("invalid JSON body: %w", err)
	}
	var trailing any
	if err := dec.Decode(&trailing); err != io.EOF {
		if err == nil {
			return errors.New("request body must contain a single JSON value")
		}
		return fmt.Errorf("invalid trailing data in JSON body: %w", err)
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	data, err := json.Marshal(payload)
	if err != nil {
		fallback := `{"error":{"code":"internal_error","message":"failed to encode response"}}`
		w.Header().Set("Content-Type", protocol.ContentTypeJSON)
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(fallback))
		return
	}
	w.Header().Set("Content-Type", protocol.ContentTypeJSON)
	w.WriteHeader(status)
	_, _ = w.Write(data)
}

func writeError(w http.ResponseWriter, status int, code protocol.ErrorCode, message string) {
	writeJSON(w, status, protocol.NewErrorResponse(code, message))
}

func writeOffsetMismatch(w http.ResponseWriter, receivedBytes int64) {
	writeJSON(w, http.StatusConflict, protocol.NewOffsetMismatchErrorResponse(
		"Chunk offset does not match received byte count",
		receivedBytes,
	))
}

func writeMethodNotAllowed(w http.ResponseWriter, allowed string) {
	w.Header().Set("Allow", allowed)
	writeError(w, http.StatusMethodNotAllowed, protocol.ErrorCodeInvalidRequest, fmt.Sprintf("Method not allowed; expected %s", allowed))
}
