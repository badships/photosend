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
// companion fingerprint for live_photo_pair) into the ledger, inserts an
// imported sync_records row, and deletes any matching failed rows in a single
// SQLite transaction. It returns stale upload_ids from cleaned failed rows
// that differ from uploadID so callers can remove orphaned staging data.
func (s *Store) RecordImported(
	ctx context.Context,
	deviceID, uploadID string,
	req protocol.CommitRequest,
	dest protocol.DestinationKind,
	degradedStatic bool,
	degradeReason string,
) (SyncRecord, []string, error) {
	takenAt, err := protocol.ParseTakenAt(req.TakenAt)
	if err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: record imported: %w", err)
	}
	reqJSON, err := json.Marshal(req)
	if err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: marshal commit request: %w", err)
	}
	id, err := newRecordID()
	if err != nil {
		return SyncRecord{}, nil, err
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
		return SyncRecord{}, nil, fmt.Errorf("store: begin imported tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	if err := insertCommitLedgerTx(ctx, tx, deviceID, req, takenAtStr, nowStr); err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: record imported ledger: %w", err)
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
		return SyncRecord{}, nil, fmt.Errorf("store: insert imported record: %w", err)
	}

	deletedUploadIDs, err := deleteFailedMatchingTx(ctx, tx, deviceID, req.OriginalSHA256, req.Filename, "")
	if err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: close out failed rows on import: %w", err)
	}

	if err := tx.Commit(); err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: commit imported tx: %w", err)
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
	}, collectStaleUploadIDs(deletedUploadIDs, uploadID), nil
}

// RecordFailed inserts or merges in place a failed sync_records entry for the
// same file without touching the anti-resurrection ledger. When existing failed
// rows match the same file, the newest row is updated in place, older duplicate
// failed rows are deleted, and any overwritten or deleted upload_ids differing
// from uploadID are returned for staging cleanup.
func (s *Store) RecordFailed(
	ctx context.Context,
	uploadID, deviceID string,
	req protocol.CommitRequest,
	dest protocol.DestinationKind,
	errMsg string,
) (SyncRecord, []string, error) {
	reqJSON, err := json.Marshal(req)
	if err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: marshal failed commit request: %w", err)
	}

	now := s.nowUTC()
	nowStr := formatTime(now)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: begin failed tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	type failedMatch struct {
		id        string
		uploadID  string
		createdAt time.Time
	}

	var matches []failedMatch
	if clause, predArgs, ok := buildSameFilePredicate(deviceID, req.OriginalSHA256, req.Filename); ok {
		query := fmt.Sprintf(`
			SELECT id, upload_id, created_at
			FROM sync_records
			WHERE status = ? AND %s
			ORDER BY updated_at DESC, rowid DESC
		`, clause)
		args := make([]any, 0, len(predArgs)+1)
		args = append(args, string(RecordStatusFailed))
		args = append(args, predArgs...)

		rows, err := tx.QueryContext(ctx, query, args...)
		if err != nil {
			return SyncRecord{}, nil, fmt.Errorf("store: query matching failed records: %w", err)
		}
		for rows.Next() {
			var (
				m          failedMatch
				createdRaw string
			)
			if err := rows.Scan(&m.id, &m.uploadID, &createdRaw); err != nil {
				_ = rows.Close()
				return SyncRecord{}, nil, fmt.Errorf("store: scan matching failed record: %w", err)
			}
			parsedCreated, err := parseTime(createdRaw)
			if err != nil {
				_ = rows.Close()
				return SyncRecord{}, nil, err
			}
			m.createdAt = parsedCreated
			matches = append(matches, m)
		}
		if err := rows.Err(); err != nil {
			_ = rows.Close()
			return SyncRecord{}, nil, fmt.Errorf("store: iterate matching failed records: %w", err)
		}
		_ = rows.Close()
	}

	var (
		recID      string
		createdAt  time.Time
		rawUploads []string
	)
	if len(matches) == 0 {
		id, err := newRecordID()
		if err != nil {
			return SyncRecord{}, nil, err
		}
		_, err = tx.ExecContext(ctx, `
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
			return SyncRecord{}, nil, fmt.Errorf("store: insert failed record: %w", err)
		}
		recID = id
		createdAt = now
	} else {
		keeper := matches[0]
		recID = keeper.id
		createdAt = keeper.createdAt
		rawUploads = make([]string, 0, len(matches))
		for _, m := range matches {
			rawUploads = append(rawUploads, m.uploadID)
		}

		_, err = tx.ExecContext(ctx, `
			UPDATE sync_records
			SET upload_id           = ?,
			    device_id           = ?,
			    device_name         = ?,
			    filename            = ?,
			    media_type          = ?,
			    original_sha256     = ?,
			    destination         = ?,
			    degraded_static     = 0,
			    error_message       = ?,
			    commit_request_json = ?,
			    updated_at          = ?
			WHERE id = ? AND status = ?
		`,
			uploadID,
			deviceID,
			req.DeviceName,
			req.Filename,
			string(req.MediaType),
			req.OriginalSHA256,
			string(dest),
			errMsg,
			string(reqJSON),
			nowStr,
			keeper.id,
			string(RecordStatusFailed),
		)
		if err != nil {
			return SyncRecord{}, nil, fmt.Errorf("store: update failed record in place: %w", err)
		}

		if len(matches) > 1 {
			clause, predArgs, ok := buildSameFilePredicate(deviceID, req.OriginalSHA256, req.Filename)
			if ok {
				delQuery := fmt.Sprintf(`
					DELETE FROM sync_records
					WHERE status = ? AND id != ? AND %s
				`, clause)
				delArgs := make([]any, 0, len(predArgs)+2)
				delArgs = append(delArgs, string(RecordStatusFailed), keeper.id)
				delArgs = append(delArgs, predArgs...)
				if _, err := tx.ExecContext(ctx, delQuery, delArgs...); err != nil {
					return SyncRecord{}, nil, fmt.Errorf("store: delete duplicate failed records: %w", err)
				}
			}
		}
	}

	if err := tx.Commit(); err != nil {
		return SyncRecord{}, nil, fmt.Errorf("store: commit failed tx: %w", err)
	}

	return SyncRecord{
		ID:                recID,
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
		CreatedAt:         createdAt,
		UpdatedAt:         now,
	}, collectStaleUploadIDs(rawUploads, uploadID), nil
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

	if _, err := deleteFailedMatchingTx(ctx, tx, ledgerDeviceID, req.OriginalSHA256, req.Filename, recordID); err != nil {
		return SyncRecord{}, fmt.Errorf("store: close out residual failed rows on retry: %w", err)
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

// DeleteFailedMatching deletes all failed sync_records matching the given file
// within a single transaction without touching ledger or imported rows. It
// returns the deduplicated list of non-empty upload_ids from deleted rows.
func (s *Store) DeleteFailedMatching(ctx context.Context, deviceID, originalSHA256, filename string) ([]string, error) {
	if _, _, ok := buildSameFilePredicate(deviceID, originalSHA256, filename); !ok {
		return []string{}, nil
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, fmt.Errorf("store: begin delete matching failed tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	deletedIDs, err := deleteFailedMatchingTx(ctx, tx, deviceID, originalSHA256, filename, "")
	if err != nil {
		return nil, fmt.Errorf("store: delete matching failed records: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return nil, fmt.Errorf("store: commit delete matching failed tx: %w", err)
	}
	return collectStaleUploadIDs(deletedIDs, ""), nil
}

// DeleteFailedRecord validates that recordID exists with status='failed'
// (returning ErrNotFound otherwise), deletes it along with any other residual
// failed rows matching the same file, and leaves ledger and imported records
// untouched.
func (s *Store) DeleteFailedRecord(ctx context.Context, recordID string) (SyncRecord, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: begin delete failed record tx: %w", err)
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
		return SyncRecord{}, fmt.Errorf("store: load record for delete: %w", err)
	}
	if rec.Status != RecordStatusFailed {
		return SyncRecord{}, ErrNotFound
	}

	res, err := tx.ExecContext(ctx, `
		DELETE FROM sync_records
		WHERE id = ? AND status = ?
	`, recordID, string(RecordStatusFailed))
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: delete failed record: %w", err)
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return SyncRecord{}, fmt.Errorf("store: delete failed record rows affected: %w", err)
	}
	if affected == 0 {
		return SyncRecord{}, ErrNotFound
	}

	if _, err := deleteFailedMatchingTx(ctx, tx, rec.DeviceID, rec.OriginalSHA256, rec.Filename, ""); err != nil {
		return SyncRecord{}, fmt.Errorf("store: delete residual failed rows: %w", err)
	}

	if err := tx.Commit(); err != nil {
		return SyncRecord{}, fmt.Errorf("store: commit delete failed record tx: %w", err)
	}
	return rec, nil
}

func buildSameFilePredicate(deviceID, originalSHA256, filename string) (string, []any, bool) {
	hasHash := originalSHA256 != ""
	hasDeviceFile := deviceID != "" && filename != ""
	switch {
	case hasHash && hasDeviceFile:
		return "(original_sha256 = ? OR (device_id = ? AND filename = ?))", []any{originalSHA256, deviceID, filename}, true
	case hasHash:
		return "original_sha256 = ?", []any{originalSHA256}, true
	case hasDeviceFile:
		return "(device_id = ? AND filename = ?)", []any{deviceID, filename}, true
	default:
		return "", nil, false
	}
}

func deleteFailedMatchingTx(ctx context.Context, tx *sql.Tx, deviceID, originalSHA256, filename, excludeID string) ([]string, error) {
	clause, predArgs, ok := buildSameFilePredicate(deviceID, originalSHA256, filename)
	if !ok {
		return []string{}, nil
	}

	whereClause := "status = ? AND " + clause
	args := make([]any, 0, len(predArgs)+2)
	args = append(args, string(RecordStatusFailed))
	args = append(args, predArgs...)
	if excludeID != "" {
		whereClause += " AND id != ?"
		args = append(args, excludeID)
	}

	rows, err := tx.QueryContext(ctx, "SELECT upload_id FROM sync_records WHERE "+whereClause, args...)
	if err != nil {
		return nil, err
	}
	var uploadIDs []string
	for rows.Next() {
		var uid string
		if err := rows.Scan(&uid); err != nil {
			_ = rows.Close()
			return nil, err
		}
		uploadIDs = append(uploadIDs, uid)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return nil, err
	}
	_ = rows.Close()

	if len(uploadIDs) == 0 {
		return []string{}, nil
	}

	if _, err := tx.ExecContext(ctx, "DELETE FROM sync_records WHERE "+whereClause, args...); err != nil {
		return nil, err
	}
	return collectStaleUploadIDs(uploadIDs, ""), nil
}

func collectStaleUploadIDs(uploadIDs []string, exclude string) []string {
	if len(uploadIDs) == 0 {
		return []string{}
	}
	seen := make(map[string]struct{}, len(uploadIDs))
	out := make([]string, 0, len(uploadIDs))
	for _, id := range uploadIDs {
		if id == "" || id == exclude {
			continue
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}
		out = append(out, id)
	}
	return out
}

// reconcileFailedRecordsTx performs idempotent startup cleanup of stale and
// duplicate failed rows in sync_records without modifying ledger or imported rows.
func reconcileFailedRecordsTx(ctx context.Context, tx *sql.Tx) error {
	stmts := []struct {
		name string
		sql  string
	}{
		{
			name: "delete failed already in ledger",
			sql: `
				DELETE FROM sync_records
				WHERE status = 'failed'
				  AND original_sha256 != ''
				  AND EXISTS (
				      SELECT 1
				      FROM ledger
				      WHERE ledger.original_sha256 = sync_records.original_sha256
				  )
			`,
		},
		{
			name: "delete failed superseded by imported",
			sql: `
				DELETE FROM sync_records
				WHERE status = 'failed'
				  AND rowid IN (
				      SELECT f.rowid
				      FROM sync_records AS f
				      WHERE f.status = 'failed'
				        AND (
				            (f.original_sha256 != '' AND EXISTS (
				                SELECT 1
				                FROM sync_records AS i
				                WHERE i.status = 'imported'
				                  AND i.original_sha256 = f.original_sha256
				            ))
				            OR
				            (f.device_id != '' AND f.filename != '' AND EXISTS (
				                SELECT 1
				                FROM sync_records AS i
				                WHERE i.status = 'imported'
				                  AND i.device_id = f.device_id
				                  AND i.filename = f.filename
				                  AND i.updated_at >= f.updated_at
				            ))
				        )
				  )
			`,
		},
		{
			name: "deduplicate failed by original_sha256",
			sql: `
				DELETE FROM sync_records
				WHERE status = 'failed'
				  AND rowid IN (
				      SELECT f.rowid
				      FROM sync_records AS f
				      WHERE f.status = 'failed'
				        AND f.original_sha256 != ''
				        AND EXISTS (
				            SELECT 1
				            FROM sync_records AS newer
				            WHERE newer.status = 'failed'
				              AND newer.original_sha256 = f.original_sha256
				              AND (
				                  newer.updated_at > f.updated_at
				                  OR (newer.updated_at = f.updated_at AND newer.rowid > f.rowid)
				              )
				        )
				  )
			`,
		},
		{
			name: "deduplicate failed by device_id and filename",
			sql: `
				DELETE FROM sync_records
				WHERE status = 'failed'
				  AND rowid IN (
				      SELECT f.rowid
				      FROM sync_records AS f
				      WHERE f.status = 'failed'
				        AND f.device_id != ''
				        AND f.filename != ''
				        AND EXISTS (
				            SELECT 1
				            FROM sync_records AS newer
				            WHERE newer.status = 'failed'
				              AND newer.device_id = f.device_id
				              AND newer.filename = f.filename
				              AND (
				                  newer.updated_at > f.updated_at
				                  OR (newer.updated_at = f.updated_at AND newer.rowid > f.rowid)
				              )
				        )
				  )
			`,
		},
	}

	for _, stmt := range stmts {
		if _, err := tx.ExecContext(ctx, stmt.sql); err != nil {
			return fmt.Errorf("store: reconcile (%s): %w", stmt.name, err)
		}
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
