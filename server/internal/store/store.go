package store

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"

	"github.com/badships/photosend/server/internal/protocol"
)

const (
	// timeFormat is fixed-width UTC RFC3339Nano so SQLite lexical range
	// comparisons match chronological order across timezones.
	timeFormat = "2006-01-02T15:04:05.000000000Z"

	// queryChunkSize stays well below SQLite's bind-parameter limit when
	// checking large fingerprint batches (e.g., 1000 items).
	queryChunkSize = 500

	busyTimeoutMillis = 5000
)

var (
	// ErrNotFound is returned when a requested device or sync record does not exist.
	ErrNotFound = errors.New("store: not found")
	// ErrUnauthorized is returned when a device token is missing, invalid, or revoked.
	ErrUnauthorized = errors.New("store: unauthorized")
)

// RecordStatus identifies the outcome stored in sync_records.
type RecordStatus string

const (
	RecordStatusImported RecordStatus = "imported"
	RecordStatusFailed   RecordStatus = "failed"
)

// LedgerSource records how a fingerprint entered the anti-resurrection ledger.
type LedgerSource string

const (
	LedgerSourceImported  LedgerSource = "imported"
	LedgerSourceBaseline  LedgerSource = "baseline"
	LedgerSourceCompanion LedgerSource = "companion"
)

// Device represents a paired sender device. TokenHash holds only the SHA-256
// hex digest of the bearer token; raw tokens are never persisted.
type Device struct {
	DeviceID   string     `json:"device_id"`
	DeviceName string     `json:"device_name"`
	TokenHash  string     `json:"-"`
	CreatedAt  time.Time  `json:"created_at"`
	LastSeenAt time.Time  `json:"last_seen_at"`
	RevokedAt  *time.Time `json:"revoked_at,omitempty"`
}

// SyncRecord represents one imported or failed sync attempt in sync_records.
type SyncRecord struct {
	ID                string                   `json:"id"`
	UploadID          string                   `json:"upload_id"`
	DeviceID          string                   `json:"device_id"`
	DeviceName        string                   `json:"device_name"`
	Filename          string                   `json:"filename"`
	MediaType         protocol.MediaType       `json:"media_type"`
	OriginalSHA256    string                   `json:"original_sha256"`
	Status            RecordStatus             `json:"status"`
	Destination       protocol.DestinationKind `json:"destination"`
	DegradedStatic    bool                     `json:"degraded_static"`
	ErrorMessage      string                   `json:"error_message,omitempty"`
	CommitRequestJSON string                   `json:"commit_request_json"`
	CreatedAt         time.Time                `json:"created_at"`
	UpdatedAt         time.Time                `json:"updated_at"`
}

// Store provides pure-Go SQLite persistence for PhotoSend's anti-resurrection
// ledger, paired devices, and sync attempt records.
type Store struct {
	db  *sql.DB
	now func() time.Time
}

const schemaSQL = `
CREATE TABLE IF NOT EXISTS ledger (
	original_sha256 TEXT PRIMARY KEY,
	media_type      TEXT NOT NULL,
	filename        TEXT NOT NULL,
	taken_at        TEXT NOT NULL,
	device_id       TEXT NOT NULL,
	source          TEXT NOT NULL CHECK (source IN ('imported', 'baseline', 'companion')),
	created_at      TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS devices (
	device_id    TEXT PRIMARY KEY,
	device_name  TEXT NOT NULL,
	token_hash   TEXT NOT NULL UNIQUE,
	created_at   TEXT NOT NULL,
	last_seen_at TEXT NOT NULL,
	revoked_at   TEXT
);

CREATE TABLE IF NOT EXISTS sync_records (
	id                  TEXT PRIMARY KEY,
	upload_id           TEXT NOT NULL,
	device_id           TEXT NOT NULL,
	device_name         TEXT NOT NULL,
	filename            TEXT NOT NULL,
	media_type          TEXT NOT NULL,
	original_sha256     TEXT NOT NULL,
	status              TEXT NOT NULL CHECK (status IN ('imported', 'failed')),
	destination         TEXT NOT NULL,
	degraded_static     INTEGER NOT NULL DEFAULT 0,
	error_message       TEXT NOT NULL DEFAULT '',
	commit_request_json TEXT NOT NULL,
	created_at          TEXT NOT NULL,
	updated_at          TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sync_records_status_created
	ON sync_records (status, created_at);
CREATE INDEX IF NOT EXISTS idx_sync_records_updated
	ON sync_records (updated_at);
CREATE INDEX IF NOT EXISTS idx_sync_records_upload_id
	ON sync_records (upload_id);
`

// Open opens (or creates) the SQLite database at dbPath, configures WAL mode,
// busy timeout, foreign keys, and single-connection serialization, then ensures
// the schema exists.
func Open(dbPath string) (*Store, error) {
	trimmed := strings.TrimSpace(dbPath)
	if trimmed == "" {
		return nil, errors.New("store: database path must not be empty")
	}

	if trimmed != ":memory:" && !strings.HasPrefix(trimmed, "file:") {
		dir := filepath.Dir(trimmed)
		if dir != "" && dir != "." {
			if err := os.MkdirAll(dir, 0o700); err != nil {
				return nil, fmt.Errorf("store: create database directory: %w", err)
			}
		}
	}

	db, err := sql.Open("sqlite", trimmed)
	if err != nil {
		return nil, fmt.Errorf("store: open sqlite: %w", err)
	}

	// Keep a single pinned connection so per-connection PRAGMAs stay active
	// and concurrent callers serialize cleanly without write-lock races.
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)
	db.SetConnMaxLifetime(0)

	if err := configureAndMigrate(context.Background(), db); err != nil {
		_ = db.Close()
		return nil, err
	}

	return &Store{
		db:  db,
		now: time.Now,
	}, nil
}

func configureAndMigrate(ctx context.Context, db *sql.DB) error {
	pragmas := []string{
		fmt.Sprintf("PRAGMA busy_timeout = %d", busyTimeoutMillis),
		"PRAGMA foreign_keys = ON",
		"PRAGMA journal_mode = WAL",
	}
	for _, pragma := range pragmas {
		if _, err := db.ExecContext(ctx, pragma); err != nil {
			return fmt.Errorf("store: apply %q: %w", pragma, err)
		}
	}
	if _, err := db.ExecContext(ctx, schemaSQL); err != nil {
		return fmt.Errorf("store: migrate schema: %w", err)
	}
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return fmt.Errorf("store: begin reconcile tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()
	if err := reconcileFailedRecordsTx(ctx, tx); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("store: commit reconcile tx: %w", err)
	}
	return nil
}

// Close closes the underlying SQLite database handle.
func (s *Store) Close() error {
	if s == nil || s.db == nil {
		return nil
	}
	return s.db.Close()
}

func (s *Store) nowUTC() time.Time {
	return s.now().UTC()
}

func formatTime(t time.Time) string {
	return t.UTC().Format(timeFormat)
}

func parseTime(raw string) (time.Time, error) {
	if raw == "" {
		return time.Time{}, nil
	}
	if t, err := time.Parse(timeFormat, raw); err == nil {
		return t.UTC(), nil
	}
	t, err := time.Parse(time.RFC3339Nano, raw)
	if err != nil {
		return time.Time{}, fmt.Errorf("store: parse timestamp %q: %w", raw, err)
	}
	return t.UTC(), nil
}

func hashToken(rawToken string) string {
	sum := sha256.Sum256([]byte(rawToken))
	return hex.EncodeToString(sum[:])
}

func newRecordID() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", fmt.Errorf("store: generate record id: %w", err)
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16]), nil
}
