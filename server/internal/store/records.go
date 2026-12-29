package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

// RecordImported atomically writes the primary fingerprint (and optional
// companion fingerprint for live_photo_pair) into the ledger and inserts an
// imported sync_records row in a single SQLite transaction.
func (s *Store) RecordImported(
	ctx context.Context,
	deviceID, uploadID string,
	req protocol.CommitRequest,
	dest protocol.DestinationKind,
	degradedStatic bool,
	degradeReason string,
) (SyncRecord, error) {
	takenAt, err := protocol.ParseTakenAt(req.TakenAt)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: record imported: %w", err)
	}
	reqJSON, err := json.Marshal(req)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: marshal commit request: %w", err)
	}
	id, err := newRecordID()
	if err != nil {
		return SyncRecord{}, err
	}

	errMsg := ""
	if degradedStatic {
		errMsg = strings.TrimSpace(degradeReason)
	}

	now := s.nowUTC()
	nowStr := formatTime(now)
	takenAtStr := formatTime(takenAt)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: begin imported tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	if err := insertCommitLedgerTx(ctx, tx, deviceID, req, takenAtStr, nowStr); err != nil {
		return SyncRecord{}, fmt.Errorf("store: record imported ledger: %w", err)
	}

	_, err = tx.ExecContext(ctx, `
		INSERT INTO sync_records (
			id, upload_id, device_id, device_name, filename, media_type,
			original_sha256, status, destination, degraded_static,
			error_message, commit_request_json, created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`,
		id,
		uploadID,
		deviceID,
		req.DeviceName,
		req.Filename,
		string(req.MediaType),
		req.OriginalSHA256,
		string(RecordStatusImported),
		string(dest),
		boolToInt(degradedStatic),
		errMsg,
		string(reqJSON),
		nowStr,
		nowStr,
	)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: insert imported record: %w", err)
	}

	if err := tx.Commit(); err != nil {
		return SyncRecord{}, fmt.Errorf("store: commit imported tx: %w", err)
	}

	return SyncRecord{
		ID:                id,
		UploadID:          uploadID,
		DeviceID:          deviceID,
		DeviceName:        req.DeviceName,
		Filename:          req.Filename,
		MediaType:         req.MediaType,
		OriginalSHA256:    req.OriginalSHA256,
		Status:            RecordStatusImported,
		Destination:       dest,
		DegradedStatic:    degradedStatic,
		ErrorMessage:      errMsg,
		CommitRequestJSON: string(reqJSON),
		CreatedAt:         now,
		UpdatedAt:         now,
	}, nil
}

// RecordFailed inserts a failed sync_records entry for later retry without
// touching the anti-resurrection ledger.
func (s *Store) RecordFailed(
	ctx context.Context,
	uploadID, deviceID string,
	req protocol.CommitRequest,
	dest protocol.DestinationKind,
	errMsg string,
) (SyncRecord, error) {
	reqJSON, err := json.Marshal(req)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: marshal failed commit request: %w", err)
	}
	id, err := newRecordID()
	if err != nil {
		return SyncRecord{}, err
	}

	now := s.nowUTC()
	nowStr := formatTime(now)

	_, err = s.db.ExecContext(ctx, `
		INSERT INTO sync_records (
			id, upload_id, device_id, device_name, filename, media_type,
			original_sha256, status, destination, degraded_static,
			error_message, commit_request_json, created_at, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)
	`,
		id,
		uploadID,
		deviceID,
		req.DeviceName,
		req.Filename,
		string(req.MediaType),
		req.OriginalSHA256,
		string(RecordStatusFailed),
		string(dest),
		errMsg,
		string(reqJSON),
		nowStr,
		nowStr,
	)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: insert failed record: %w", err)
	}

	return SyncRecord{
		ID:                id,
		UploadID:          uploadID,
		DeviceID:          deviceID,
		DeviceName:        req.DeviceName,
		Filename:          req.Filename,
		MediaType:         req.MediaType,
		OriginalSHA256:    req.OriginalSHA256,
		Status:            RecordStatusFailed,
		Destination:       dest,
		DegradedStatic:    false,
		ErrorMessage:      errMsg,
		CommitRequestJSON: string(reqJSON),
		CreatedAt:         now,
		UpdatedAt:         now,
	}, nil
}

// TodayImportedCount counts records whose status is 'imported' and whose
// import timestamp (updated_at) falls within now's calendar day in now.Location().
func (s *Store) TodayImportedCount(ctx context.Context, now time.Time) (int, error) {
	loc := now.Location()
	if loc == nil {
		loc = time.UTC
	}
	localNow := now.In(loc)
	dayStart := time.Date(localNow.Year(), localNow.Month(), localNow.Day(), 0, 0, 0, 0, loc)
	dayEnd := dayStart.AddDate(0, 0, 1)

	var count int
	err := s.db.QueryRowContext(ctx, `
		SELECT COUNT(*)
		FROM sync_records
		WHERE status = ? AND updated_at >= ? AND updated_at < ?
	`, string(RecordStatusImported), formatTime(dayStart), formatTime(dayEnd)).Scan(&count)
	if err != nil {
		return 0, fmt.Errorf("store: count today imported: %w", err)
	}
	return count, nil
}

// RecentRecords returns up to limit most recently updated sync records. The
// returned slice is always non-nil.
func (s *Store) RecentRecords(ctx context.Context, limit int) ([]SyncRecord, error) {
	if limit <= 0 {
		return []SyncRecord{}, nil
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT id, upload_id, device_id, device_name, filename, media_type,
		       original_sha256, status, destination, degraded_static,
		       error_message, commit_request_json, created_at, updated_at
		FROM sync_records
		ORDER BY updated_at DESC, rowid DESC
		LIMIT ?
	`, limit)
	if err != nil {
		return nil, fmt.Errorf("store: list recent records: %w", err)
	}
	defer func() { _ = rows.Close() }()
	return scanSyncRecords(rows)
}

// FailedRecords returns all sync records currently in failed status ordered
// newest first. The returned slice is always non-nil.
func (s *Store) FailedRecords(ctx context.Context) ([]SyncRecord, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT id, upload_id, device_id, device_name, filename, media_type,
		       original_sha256, status, destination, degraded_static,
		       error_message, commit_request_json, created_at, updated_at
		FROM sync_records
		WHERE status = ?
		ORDER BY created_at DESC, rowid DESC
	`, string(RecordStatusFailed))
	if err != nil {
		return nil, fmt.Errorf("store: list failed records: %w", err)
	}
	defer func() { _ = rows.Close() }()
	return scanSyncRecords(rows)
}

// GetRecord loads a single sync record by ID, returning ErrNotFound when absent.
func (s *Store) GetRecord(ctx context.Context, id string) (SyncRecord, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT id, upload_id, device_id, device_name, filename, media_type,
		       original_sha256, status, destination, degraded_static,
		       error_message, commit_request_json, created_at, updated_at
		FROM sync_records
		WHERE id = ?
	`, id)
	rec, err := scanSyncRecord(row)
	if errors.Is(err, sql.ErrNoRows) {
		return SyncRecord{}, ErrNotFound
	}
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: get record: %w", err)
	}
	return rec, nil
}

// MarkRetrySucceeded atomically records the primary (and optional companion)
// fingerprint in the ledger and transitions recordID to imported in a single
// SQLite transaction.
func (s *Store) MarkRetrySucceeded(
	ctx context.Context,
	recordID, deviceID string,
	req protocol.CommitRequest,
	dest protocol.DestinationKind,
	degradedStatic bool,
	degradeReason string,
) (SyncRecord, error) {
	takenAt, err := protocol.ParseTakenAt(req.TakenAt)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: mark retry succeeded: %w", err)
	}
	reqJSON, err := json.Marshal(req)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: marshal retry commit request: %w", err)
	}

	errMsg := ""
	if degradedStatic {
		errMsg = strings.TrimSpace(degradeReason)
	}

	now := s.nowUTC()
	nowStr := formatTime(now)
	takenAtStr := formatTime(takenAt)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: begin retry success tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	row := tx.QueryRowContext(ctx, `
		SELECT id, upload_id, device_id, device_name, filename, media_type,
		       original_sha256, status, destination, degraded_static,
		       error_message, commit_request_json, created_at, updated_at
		FROM sync_records
		WHERE id = ?
	`, recordID)
	rec, err := scanSyncRecord(row)
	if errors.Is(err, sql.ErrNoRows) {
		return SyncRecord{}, ErrNotFound
	}
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: load record for retry: %w", err)
	}

	ledgerDeviceID := deviceID
	if ledgerDeviceID == "" {
		ledgerDeviceID = rec.DeviceID
	}
	if err := insertCommitLedgerTx(ctx, tx, ledgerDeviceID, req, takenAtStr, nowStr); err != nil {
		return SyncRecord{}, fmt.Errorf("store: record retry ledger: %w", err)
	}

	_, err = tx.ExecContext(ctx, `
		UPDATE sync_records
		SET device_id           = ?,
		    device_name         = ?,
		    filename            = ?,
		    media_type          = ?,
		    original_sha256     = ?,
		    status              = ?,
		    destination         = ?,
		    degraded_static     = ?,
		    error_message       = ?,
		    commit_request_json = ?,
		    updated_at          = ?
		WHERE id = ?
	`,
		ledgerDeviceID,
		req.DeviceName,
		req.Filename,
		string(req.MediaType),
		req.OriginalSHA256,
		string(RecordStatusImported),
		string(dest),
		boolToInt(degradedStatic),
		errMsg,
		string(reqJSON),
		nowStr,
		recordID,
	)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: update record retry succeeded: %w", err)
	}

	if err := tx.Commit(); err != nil {
		return SyncRecord{}, fmt.Errorf("store: commit retry success tx: %w", err)
	}

	rec.DeviceID = ledgerDeviceID
	rec.DeviceName = req.DeviceName
	rec.Filename = req.Filename
	rec.MediaType = req.MediaType
	rec.OriginalSHA256 = req.OriginalSHA256
	rec.Status = RecordStatusImported
	rec.Destination = dest
	rec.DegradedStatic = degradedStatic
	rec.ErrorMessage = errMsg
	rec.CommitRequestJSON = string(reqJSON)
	rec.UpdatedAt = now
	return rec, nil
}

// UpdateFailedError refreshes error_message and updated_at on an existing
// failed sync record without modifying the ledger.
func (s *Store) UpdateFailedError(ctx context.Context, recordID, errMsg string) error {
	nowStr := formatTime(s.nowUTC())
	res, err := s.db.ExecContext(ctx, `
		UPDATE sync_records
		SET error_message = ?, updated_at = ?
		WHERE id = ? AND status = ?
	`, errMsg, nowStr, recordID, string(RecordStatusFailed))
	if err != nil {
		return fmt.Errorf("store: update failed error: %w", err)
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return fmt.Errorf("store: update failed rows affected: %w", err)
	}
	if affected == 0 {
		return ErrNotFound
	}
	return nil
}

func insertCommitLedgerTx(
	ctx context.Context,
	tx *sql.Tx,
	deviceID string,
	req protocol.CommitRequest,
	takenAtStr, createdAtStr string,
) error {
	if _, err := insertLedgerEntryTx(ctx, tx, ledgerEntry{
		originalSHA256: req.OriginalSHA256,
		mediaType:      req.MediaType,
		filename:       req.Filename,
		takenAt:        takenAtStr,
		deviceID:       deviceID,
		source:         LedgerSourceImported,
		createdAt:      createdAtStr,
	}); err != nil {
		return err
	}
	if req.MediaType == protocol.MediaTypeLivePhotoPair && req.CompanionOriginalSHA256 != "" {
		if _, err := insertLedgerEntryTx(ctx, tx, ledgerEntry{
			originalSHA256: req.CompanionOriginalSHA256,
			mediaType:      req.MediaType,
			filename:       req.CompanionFilename,
			takenAt:        takenAtStr,
			deviceID:       deviceID,
			source:         LedgerSourceCompanion,
			createdAt:      createdAtStr,
		}); err != nil {
			return err
		}
	}
	return nil
}

func scanSyncRecords(rows *sql.Rows) ([]SyncRecord, error) {
	records := []SyncRecord{}
	for rows.Next() {
		rec, err := scanSyncRecord(rows)
		if err != nil {
			return nil, fmt.Errorf("store: scan sync record: %w", err)
		}
		records = append(records, rec)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("store: iterate sync records: %w", err)
	}
	return records, nil
}

func scanSyncRecord(r rowScanner) (SyncRecord, error) {
	var (
		rec         SyncRecord
		mediaType   string
		status      string
		destination string
		degraded    int
		createdRaw  string
		updatedRaw  string
	)
	if err := r.Scan(
		&rec.ID,
		&rec.UploadID,
		&rec.DeviceID,
		&rec.DeviceName,
		&rec.Filename,
		&mediaType,
		&rec.OriginalSHA256,
		&status,
		&destination,
		&degraded,
		&rec.ErrorMessage,
		&rec.CommitRequestJSON,
		&createdRaw,
		&updatedRaw,
	); err != nil {
		return SyncRecord{}, err
	}
	rec.MediaType = protocol.MediaType(mediaType)
	rec.Status = RecordStatus(status)
	rec.Destination = protocol.DestinationKind(destination)
	rec.DegradedStatic = degraded != 0

	var err error
	if rec.CreatedAt, err = parseTime(createdRaw); err != nil {
		return SyncRecord{}, err
	}
	if rec.UpdatedAt, err = parseTime(updatedRaw); err != nil {
		return SyncRecord{}, err
	}
	return rec, nil
}

func boolToInt(b bool) int {
	if b {
		return 1
	}
	return 0
}
