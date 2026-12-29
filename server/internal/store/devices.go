package store

import (
	"context"
	"crypto/subtle"
	"database/sql"
	"errors"
	"fmt"
	"strings"
)

// UpsertDevice creates or updates a paired device record using only the SHA-256
// hex digest of rawToken. Re-pairing an existing device_id replaces token_hash,
// refreshes device_name and last_seen_at, clears revoked_at, and preserves
// created_at.
func (s *Store) UpsertDevice(ctx context.Context, deviceID, deviceName, rawToken string) (Device, error) {
	if strings.TrimSpace(deviceID) == "" {
		return Device{}, errors.New("store: device_id must not be empty")
	}
	if strings.TrimSpace(deviceName) == "" {
		return Device{}, errors.New("store: device_name must not be empty")
	}
	if rawToken == "" {
		return Device{}, errors.New("store: token must not be empty")
	}

	nowStr := formatTime(s.nowUTC())
	tokenHash := hashToken(rawToken)

	_, err := s.db.ExecContext(ctx, `
		INSERT INTO devices (
			device_id, device_name, token_hash, created_at, last_seen_at, revoked_at
		) VALUES (?, ?, ?, ?, ?, NULL)
		ON CONFLICT(device_id) DO UPDATE SET
			device_name  = excluded.device_name,
			token_hash   = excluded.token_hash,
			last_seen_at = excluded.last_seen_at,
			revoked_at   = NULL
	`, deviceID, deviceName, tokenHash, nowStr, nowStr)
	if err != nil {
		return Device{}, fmt.Errorf("store: upsert device: %w", err)
	}

	return s.getDeviceByID(ctx, deviceID)
}

func (s *Store) getDeviceByID(ctx context.Context, deviceID string) (Device, error) {
	row := s.db.QueryRowContext(ctx, `
		SELECT device_id, device_name, token_hash, created_at, last_seen_at, revoked_at
		FROM devices
		WHERE device_id = ?
	`, deviceID)
	d, err := scanDevice(row)
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrNotFound
	}
	if err != nil {
		return Device{}, fmt.Errorf("store: get device: %w", err)
	}
	return d, nil
}

// AuthenticateToken validates rawToken against stored SHA-256 token hashes
// using constant-time comparison, rejects revoked devices with ErrUnauthorized,
// and updates last_seen_at atomically for valid active devices.
func (s *Store) AuthenticateToken(ctx context.Context, rawToken string) (Device, error) {
	if rawToken == "" {
		return Device{}, ErrUnauthorized
	}

	tokenHash := hashToken(rawToken)
	now := s.nowUTC()
	nowStr := formatTime(now)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, fmt.Errorf("store: begin auth tx: %w", err)
	}
	defer func() { _ = tx.Rollback() }()

	row := tx.QueryRowContext(ctx, `
		SELECT device_id, device_name, token_hash, created_at, last_seen_at, revoked_at
		FROM devices
		WHERE token_hash = ?
	`, tokenHash)
	d, err := scanDevice(row)
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrUnauthorized
	}
	if err != nil {
		return Device{}, fmt.Errorf("store: query device token: %w", err)
	}
	if subtle.ConstantTimeCompare([]byte(d.TokenHash), []byte(tokenHash)) != 1 {
		return Device{}, ErrUnauthorized
	}
	if d.RevokedAt != nil {
		return Device{}, ErrUnauthorized
	}

	res, err := tx.ExecContext(ctx, `
		UPDATE devices
		SET last_seen_at = ?
		WHERE device_id = ? AND token_hash = ? AND revoked_at IS NULL
	`, nowStr, d.DeviceID, tokenHash)
	if err != nil {
		return Device{}, fmt.Errorf("store: update last_seen_at: %w", err)
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return Device{}, fmt.Errorf("store: auth rows affected: %w", err)
	}
	if affected == 0 {
		return Device{}, ErrUnauthorized
	}

	if err := tx.Commit(); err != nil {
		return Device{}, fmt.Errorf("store: commit auth tx: %w", err)
	}
	d.LastSeenAt = now
	return d, nil
}

// ListDevices returns all devices ordered by creation time. The returned slice
// is always non-nil.
func (s *Store) ListDevices(ctx context.Context) ([]Device, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT device_id, device_name, token_hash, created_at, last_seen_at, revoked_at
		FROM devices
		ORDER BY created_at ASC, device_id ASC
	`)
	if err != nil {
		return nil, fmt.Errorf("store: list devices: %w", err)
	}
	defer func() { _ = rows.Close() }()

	devices := []Device{}
	for rows.Next() {
		d, scanErr := scanDevice(rows)
		if scanErr != nil {
			return nil, fmt.Errorf("store: scan device: %w", scanErr)
		}
		devices = append(devices, d)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("store: iterate devices: %w", err)
	}
	return devices, nil
}

// RevokeDevice marks the specified device as revoked without affecting any
// other devices. Calling it on an already-revoked device is idempotent and
// preserves the original revoked_at timestamp.
func (s *Store) RevokeDevice(ctx context.Context, deviceID string) error {
	nowStr := formatTime(s.nowUTC())
	res, err := s.db.ExecContext(ctx, `
		UPDATE devices
		SET revoked_at = COALESCE(revoked_at, ?)
		WHERE device_id = ?
	`, nowStr, deviceID)
	if err != nil {
		return fmt.Errorf("store: revoke device: %w", err)
	}
	affected, err := res.RowsAffected()
	if err != nil {
		return fmt.Errorf("store: revoke rows affected: %w", err)
	}
	if affected == 0 {
		return ErrNotFound
	}
	return nil
}

type rowScanner interface {
	Scan(dest ...any) error
}

func scanDevice(r rowScanner) (Device, error) {
	var (
		d           Device
		createdRaw  string
		lastSeenRaw string
		revokedRaw  sql.NullString
	)
	if err := r.Scan(
		&d.DeviceID,
		&d.DeviceName,
		&d.TokenHash,
		&createdRaw,
		&lastSeenRaw,
		&revokedRaw,
	); err != nil {
		return Device{}, err
	}

	var err error
	if d.CreatedAt, err = parseTime(createdRaw); err != nil {
		return Device{}, err
	}
	if d.LastSeenAt, err = parseTime(lastSeenRaw); err != nil {
		return Device{}, err
	}
	if revokedRaw.Valid && revokedRaw.String != "" {
		revokedAt, rErr := parseTime(revokedRaw.String)
		if rErr != nil {
			return Device{}, rErr
		}
		d.RevokedAt = &revokedAt
	}
	return d, nil
}
