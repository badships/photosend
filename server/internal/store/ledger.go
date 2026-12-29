package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"

	"github.com/badships/photosend/server/internal/protocol"
)

type ledgerEntry struct {
	originalSHA256 string
	mediaType      protocol.MediaType
	filename       string
	takenAt        string
	deviceID       string
	source         LedgerSource
	createdAt      string
}

// CheckFingerprints deduplicates hashes, queries the ledger in bounded chunks
// to avoid SQLite bind-parameter limits, and partitions the unique hashes into
// existing and missing slices. Both returned slices are always non-nil.
func (s *Store) CheckFingerprints(ctx context.Context, hashes []string) (existing, missing []string, err error) {
	existing = []string{}
	missing = []string{}
	if len(hashes) == 0 {
		return existing, missing, nil
	}

	seen := make(map[string]struct{}, len(hashes))
	unique := make([]string, 0, len(hashes))
	for _, h := range hashes {
		if _, dup := seen[h]; dup {
			continue
		}
		seen[h] = struct{}{}
		unique = append(unique, h)
	}

	found := make(map[string]struct{}, len(unique))
	for start := 0; start < len(unique); start += queryChunkSize {
		end := start + queryChunkSize
		if end > len(unique) {
			end = len(unique)
		}
		chunk := unique[start:end]

		placeholders := strings.TrimSuffix(strings.Repeat("?,", len(chunk)), ",")
		query := "SELECT original_sha256 FROM ledger WHERE original_sha256 IN (" + placeholders + ")"
		args := make([]any, len(chunk))
		for i, h := range chunk {
			args[i] = h
		}

		rows, qErr := s.db.QueryContext(ctx, query, args...)
		if qErr != nil {
			return nil, nil, fmt.Errorf("store: check fingerprints: %w", qErr)
		}
		for rows.Next() {
			var h string
			if scanErr := rows.Scan(&h); scanErr != nil {
				_ = rows.Close()
				return nil, nil, fmt.Errorf("store: scan fingerprint: %w", scanErr)
			}
			found[h] = struct{}{}
		}
		if rErr := rows.Err(); rErr != nil {
			_ = rows.Close()
			return nil, nil, fmt.Errorf("store: iterate fingerprints: %w", rErr)
		}
		if cErr := rows.Close(); cErr != nil {
			return nil, nil, fmt.Errorf("store: close fingerprint rows: %w", cErr)
		}
	}

	for _, h := range unique {
		if _, ok := found[h]; ok {
			existing = append(existing, h)
		} else {
			missing = append(missing, h)
		}
	}
	return existing, missing, nil
}

// HasFingerprint reports whether originalSHA256 is present in the ledger.
func (s *Store) HasFingerprint(ctx context.Context, hash string) (bool, error) {
	if hash == "" {
		return false, nil
	}
	var one int
	err := s.db.QueryRowContext(ctx,
		"SELECT 1 FROM ledger WHERE original_sha256 = ? LIMIT 1",
		hash,
	).Scan(&one)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("store: has fingerprint: %w", err)
	}
	return true, nil
}

// RecordBaseline idempotently records baseline items in a single transaction.
// For live_photo_pair items containing CompanionOriginalSHA256, the companion
// hash is written in the same transaction with source='companion'. Returned
// recorded and alreadyExisted counts are tallied per input item.
func (s *Store) RecordBaseline(ctx context.Context, deviceID string, items []protocol.BaselineItem) (recorded, alreadyExisted int, err error) {
	if len(items) == 0 {
		return 0, 0, nil
	}

	nowStr := formatTime(s.nowUTC())
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, 0, fmt.Errorf("store: begin baseline tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	for i, item := range items {
		takenAt, tErr := protocol.ParseTakenAt(item.TakenAt)
		if tErr != nil {
			return 0, 0, fmt.Errorf("store: baseline item %d: %w", i, tErr)
		}
		takenAtStr := formatTime(takenAt)

		inserted, insErr := insertLedgerEntryTx(ctx, tx, ledgerEntry{
			originalSHA256: item.OriginalSHA256,
			mediaType:      item.MediaType,
			filename:       item.Filename,
			takenAt:        takenAtStr,
			deviceID:       deviceID,
			source:         LedgerSourceBaseline,
			createdAt:      nowStr,
		})
		if insErr != nil {
			return 0, 0, fmt.Errorf("store: insert baseline item %d: %w", i, insErr)
		}
		if inserted {
			recorded++
		} else {
			alreadyExisted++
		}

		if item.MediaType == protocol.MediaTypeLivePhotoPair && item.CompanionOriginalSHA256 != "" {
			if _, cErr := insertLedgerEntryTx(ctx, tx, ledgerEntry{
				originalSHA256: item.CompanionOriginalSHA256,
				mediaType:      item.MediaType,
				filename:       item.Filename,
				takenAt:        takenAtStr,
				deviceID:       deviceID,
				source:         LedgerSourceCompanion,
				createdAt:      nowStr,
			}); cErr != nil {
				return 0, 0, fmt.Errorf("store: insert baseline companion %d: %w", i, cErr)
			}
		}
	}

	if err := tx.Commit(); err != nil {
		return 0, 0, fmt.Errorf("store: commit baseline tx: %w", err)
	}
	return recorded, alreadyExisted, nil
}

func insertLedgerEntryTx(ctx context.Context, tx *sql.Tx, entry ledgerEntry) (bool, error) {
	res, err := tx.ExecContext(ctx, `
		INSERT OR IGNORE INTO ledger (
			original_sha256, media_type, filename, taken_at, device_id, source, created_at
		) VALUES (?, ?, ?, ?, ?, ?, ?)
	`,
		entry.originalSHA256,
		string(entry.mediaType),
		entry.filename,
		entry.takenAt,
		entry.deviceID,
		string(entry.source),
		entry.createdAt,
	)
	if err != nil {
		return false, err
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return false, err
	}
	return affected > 0, nil
}
