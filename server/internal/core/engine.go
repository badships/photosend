package core

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
	"unicode"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/sink"
	"github.com/badships/photosend/server/internal/staging"
	"github.com/badships/photosend/server/internal/store"
)

const (
	// DefaultListenAddr is the default plain HTTP/1.1 bind address covering
	// both local Wi-Fi LAN and Tailscale interfaces.
	DefaultListenAddr = "0.0.0.0:47831"

	tokenByteLength = 32
)

// EventType identifies a state transition emitted by the receiver engine.
type EventType string

const (
	EventRecordImported     EventType = "record_imported"
	EventRecordFailed       EventType = "record_failed"
	EventRecordDismissed    EventType = "record_dismissed"
	EventDevicePaired       EventType = "device_paired"
	EventDeviceRevoked      EventType = "device_revoked"
	EventDestinationChanged EventType = "destination_changed"
)

// Event describes a state change broadcast to Engine subscribers.
type Event struct {
	Type        EventType                `json:"type"`
	Timestamp   time.Time                `json:"timestamp"`
	Record      *store.SyncRecord        `json:"record,omitempty"`
	Device      *store.Device            `json:"device,omitempty"`
	DeviceID    string                   `json:"device_id,omitempty"`
	Destination protocol.DestinationKind `json:"destination,omitempty"`
	Err         string                   `json:"err,omitempty"`
}

// Config configures a receiver core Engine instance.
type Config struct {
	ReceiverName string
	Store        *store.Store
	Staging      *staging.Manager
	Destination  sink.Destination
	// PairingToken seeds the initial pairing secret. When empty, a random
	// 32-byte hex token is generated automatically.
	PairingToken string
	// Now overrides the clock source when non-nil (defaults to time.Now).
	Now func() time.Time
}

type refMutex struct {
	mu   sync.Mutex
	refs int
}

// Engine coordinates PhotoSend's Wire Protocol v0.1 HTTP service, pairing and
// device auth, chunked upload staging, anti-resurrection ledger, destination
// ingestion, retries, and event notifications.
type Engine struct {
	receiverName string
	store        *store.Store
	staging      *staging.Manager
	now          func() time.Time

	destMu sync.RWMutex
	dest   sink.Destination

	tokenMu      sync.RWMutex
	pairingToken string

	hashMu    sync.Mutex
	hashLocks map[string]*refMutex

	subMu     sync.Mutex
	nextSubID uint64
	subs      map[uint64]func(Event)

	serverMu        sync.Mutex
	srv             *http.Server
	serverStarted   bool
	shutdownPending bool
}

// NewEngine validates cfg and constructs a ready-to-serve Engine.
func NewEngine(cfg Config) (*Engine, error) {
	name := strings.TrimSpace(cfg.ReceiverName)
	if name == "" {
		return nil, errors.New("core: receiver name must not be empty")
	}
	if cfg.Store == nil {
		return nil, errors.New("core: store must not be nil")
	}
	if cfg.Staging == nil {
		return nil, errors.New("core: staging manager must not be nil")
	}
	if cfg.Destination == nil {
		return nil, errors.New("core: destination must not be nil")
	}
	if !cfg.Destination.Kind().Valid() {
		return nil, fmt.Errorf("core: invalid destination kind %q", cfg.Destination.Kind())
	}

	pairingToken := cfg.PairingToken
	if pairingToken == "" {
		generated, err := generateTokenHex()
		if err != nil {
			return nil, err
		}
		pairingToken = generated
	} else {
		for _, r := range pairingToken {
			if unicode.IsSpace(r) || unicode.IsControl(r) {
				return nil, errors.New("core: pairing token must not contain whitespace or control characters")
			}
		}
	}

	nowFn := cfg.Now
	if nowFn == nil {
		nowFn = time.Now
	}

	return &Engine{
		receiverName: name,
		store:        cfg.Store,
		staging:      cfg.Staging,
		now:          nowFn,
		dest:         cfg.Destination,
		pairingToken: pairingToken,
		hashLocks:    make(map[string]*refMutex),
		subs:         make(map[uint64]func(Event)),
	}, nil
}

// Handler returns the HTTP/1.1 handler implementing Wire Protocol v0.1.
func (e *Engine) Handler() http.Handler {
	return http.HandlerFunc(e.serveHTTP)
}

// Serve serves the protocol HTTP handler on the caller-provided listener.
func (e *Engine) Serve(l net.Listener) error {
	if l == nil {
		return errors.New("core: listener must not be nil")
	}

	srv := &http.Server{
		Handler:           e.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    1 << 20,
	}

	e.serverMu.Lock()
	if e.srv != nil {
		e.serverMu.Unlock()
		return errors.New("core: server is already running")
	}
	if e.shutdownPending {
		e.shutdownPending = false
		e.serverMu.Unlock()
		_ = l.Close()
		return http.ErrServerClosed
	}
	e.serverStarted = true
	e.srv = srv
	e.serverMu.Unlock()

	defer func() {
		e.serverMu.Lock()
		if e.srv == srv {
			e.srv = nil
		}
		e.serverMu.Unlock()
	}()

	return srv.Serve(l)
}

// ListenAndServe binds addr (defaulting to DefaultListenAddr when empty) and
// serves the protocol HTTP handler.
func (e *Engine) ListenAndServe(addr string) error {
	if strings.TrimSpace(addr) == "" {
		addr = DefaultListenAddr
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("core: listen on %q: %w", addr, err)
	}
	return e.Serve(ln)
}

// Shutdown gracefully stops the active HTTP server. If Shutdown is called
// before a concurrently launched Serve/ListenAndServe has registered the
// server, the pending Serve call closes its listener and returns http.ErrServerClosed.
func (e *Engine) Shutdown(ctx context.Context) error {
	e.serverMu.Lock()
	srv := e.srv
	if srv == nil {
		if !e.serverStarted {
			e.shutdownPending = true
		}
		e.serverMu.Unlock()
		return nil
	}
	e.serverMu.Unlock()
	if ctx == nil {
		ctx = context.Background()
	}
	return srv.Shutdown(ctx)
}

// SetDestination atomically switches the active destination sink used by
// subsequent commits and retries.
func (e *Engine) SetDestination(d sink.Destination) error {
	if d == nil {
		return errors.New("core: destination must not be nil")
	}
	kind := d.Kind()
	if !kind.Valid() {
		return fmt.Errorf("core: invalid destination kind %q", kind)
	}

	e.destMu.Lock()
	e.dest = d
	e.destMu.Unlock()

	e.emit(Event{
		Type:        EventDestinationChanged,
		Timestamp:   e.nowUTC(),
		Destination: kind,
	})
	return nil
}

// DestinationKind returns the kind of the currently active destination sink.
func (e *Engine) DestinationKind() protocol.DestinationKind {
	e.destMu.RLock()
	defer e.destMu.RUnlock()
	return e.dest.Kind()
}

func (e *Engine) currentDestination() sink.Destination {
	e.destMu.RLock()
	defer e.destMu.RUnlock()
	return e.dest
}

// PairingToken returns the current pairing token.
func (e *Engine) PairingToken() string {
	e.tokenMu.RLock()
	defer e.tokenMu.RUnlock()
	return e.pairingToken
}

// RotatePairingToken generates and activates a fresh 32-byte random hex token.
func (e *Engine) RotatePairingToken() (string, error) {
	next, err := generateTokenHex()
	if err != nil {
		return "", err
	}
	e.tokenMu.Lock()
	e.pairingToken = next
	e.tokenMu.Unlock()
	return next, nil
}

func (e *Engine) verifyPairingToken(candidate string) bool {
	expected := e.PairingToken()
	return subtle.ConstantTimeCompare([]byte(candidate), []byte(expected)) == 1
}

// PairingPayload builds and validates the v:1 pairing QR code JSON payload.
func (e *Engine) PairingPayload(lanHost, tailscaleHost string, port int) (protocol.PairingPayload, error) {
	payload := protocol.PairingPayload{
		V:             protocol.PairingPayloadVersion,
		Name:          e.receiverName,
		LANHost:       lanHost,
		TailscaleHost: tailscaleHost,
		Port:          port,
		PairingToken:  e.PairingToken(),
	}
	if err := payload.Validate(); err != nil {
		return protocol.PairingPayload{}, fmt.Errorf("core: invalid pairing payload: %w", err)
	}
	return payload, nil
}

// ListDevices returns all paired devices ordered by creation time.
func (e *Engine) ListDevices(ctx context.Context) ([]store.Device, error) {
	return e.store.ListDevices(ctx)
}

// RevokeDevice revokes a single device so its bearer token is rejected immediately.
func (e *Engine) RevokeDevice(ctx context.Context, deviceID string) error {
	if err := e.store.RevokeDevice(ctx, deviceID); err != nil {
		return err
	}
	e.emit(Event{
		Type:      EventDeviceRevoked,
		Timestamp: e.nowUTC(),
		DeviceID:  deviceID,
	})
	return nil
}

// TodaySyncCount returns the count of records imported during the current local day.
func (e *Engine) TodaySyncCount(ctx context.Context) (int, error) {
	return e.store.TodayImportedCount(ctx, e.now())
}

// RecentRecords returns up to limit most recently updated sync records.
func (e *Engine) RecentRecords(ctx context.Context, limit int) ([]store.SyncRecord, error) {
	return e.store.RecentRecords(ctx, limit)
}

// FailedRecords returns all sync records currently awaiting retry.
func (e *Engine) FailedRecords(ctx context.Context) ([]store.SyncRecord, error) {
	return e.store.FailedRecords(ctx)
}

// Subscribe registers fn to receive engine events and returns an idempotent
// unsubscribe function. Callbacks are always invoked outside engine locks.
func (e *Engine) Subscribe(fn func(Event)) (unsubscribe func()) {
	if fn == nil {
		return func() {}
	}

	e.subMu.Lock()
	id := e.nextSubID
	e.nextSubID++
	e.subs[id] = fn
	e.subMu.Unlock()

	var once sync.Once
	return func() {
		once.Do(func() {
			e.subMu.Lock()
			delete(e.subs, id)
			e.subMu.Unlock()
		})
	}
}

func (e *Engine) emit(ev Event) {
	if ev.Timestamp.IsZero() {
		ev.Timestamp = e.nowUTC()
	}

	e.subMu.Lock()
	if len(e.subs) == 0 {
		e.subMu.Unlock()
		return
	}
	callbacks := make([]func(Event), 0, len(e.subs))
	for _, fn := range e.subs {
		callbacks = append(callbacks, fn)
	}
	e.subMu.Unlock()

	for _, fn := range callbacks {
		fn(cloneEvent(ev))
	}
}

func cloneEvent(ev Event) Event {
	if ev.Record != nil {
		rec := *ev.Record
		ev.Record = &rec
	}
	if ev.Device != nil {
		dev := *ev.Device
		if dev.RevokedAt != nil {
			revoked := *dev.RevokedAt
			dev.RevokedAt = &revoked
		}
		ev.Device = &dev
	}
	return ev
}

// RetryFailed retries ingestion of a previously failed sync record using its
// retained staging files and commit metadata against the active destination.
func (e *Engine) RetryFailed(ctx context.Context, recordID string) (store.SyncRecord, error) {
	if ctx == nil {
		ctx = context.Background()
	}

	rec, err := e.store.GetRecord(ctx, recordID)
	if err != nil {
		return store.SyncRecord{}, err
	}
	if rec.Status != store.RecordStatusFailed {
		return store.SyncRecord{}, fmt.Errorf("core: record %q is not in failed status (status=%s)", recordID, rec.Status)
	}

	var req protocol.CommitRequest
	if err := json.Unmarshal([]byte(rec.CommitRequestJSON), &req); err != nil {
		return store.SyncRecord{}, fmt.Errorf("core: decode stored commit request: %w", err)
	}
	if err := req.Validate(); err != nil {
		return store.SyncRecord{}, fmt.Errorf("core: invalid stored commit request: %w", err)
	}
	takenAt, err := protocol.ParseTakenAt(req.TakenAt)
	if err != nil {
		return store.SyncRecord{}, fmt.Errorf("core: invalid stored taken_at: %w", err)
	}

	var pendingEvent *Event
	defer func() {
		if pendingEvent != nil {
			e.emit(*pendingEvent)
		}
	}()

	unlock := e.lockHash(req.OriginalSHA256)
	defer unlock()

	// Re-check current record state after acquiring the hash lock.
	current, err := e.store.GetRecord(ctx, recordID)
	if err != nil {
		return store.SyncRecord{}, err
	}
	if current.Status == store.RecordStatusImported {
		return current, nil
	}

	exists, err := e.store.HasFingerprint(ctx, req.OriginalSHA256)
	if err != nil {
		return store.SyncRecord{}, err
	}
	if exists {
		staleUploadIDs, err := e.store.DeleteFailedMatching(ctx, current.DeviceID, req.OriginalSHA256, req.Filename)
		if err != nil {
			return store.SyncRecord{}, err
		}
		if current.UploadID != "" {
			_ = e.staging.Delete(current.UploadID)
		}
		for _, staleID := range staleUploadIDs {
			if staleID != current.UploadID {
				_ = e.staging.Delete(staleID)
			}
		}
		currentCopy := current
		pendingEvent = &Event{
			Type:        EventRecordDismissed,
			Timestamp:   e.nowUTC(),
			Record:      &currentCopy,
			DeviceID:    current.DeviceID,
			Destination: current.Destination,
		}
		return current, nil
	}

	status, err := e.staging.Status(current.UploadID)
	if err != nil {
		_ = e.store.UpdateFailedError(ctx, recordID, err.Error())
		failedCopy := current
		failedCopy.ErrorMessage = err.Error()
		failedCopy.UpdatedAt = e.nowUTC()
		pendingEvent = &Event{
			Type:        EventRecordFailed,
			Timestamp:   e.nowUTC(),
			Record:      &failedCopy,
			Destination: current.Destination,
			Err:         err.Error(),
		}
		return store.SyncRecord{}, fmt.Errorf("core: load staging for retry: %w", err)
	}

	if err := e.verifyStagedPayloads(status, req); err != nil {
		_ = e.store.UpdateFailedError(ctx, recordID, err.Error())
		failedCopy := current
		failedCopy.ErrorMessage = err.Error()
		failedCopy.UpdatedAt = e.nowUTC()
		pendingEvent = &Event{
			Type:        EventRecordFailed,
			Timestamp:   e.nowUTC(),
			Record:      &failedCopy,
			Destination: current.Destination,
			Err:         err.Error(),
		}
		return store.SyncRecord{}, err
	}

	dest := e.currentDestination()
	destKind := dest.Kind()
	res, err := dest.Ingest(ctx, buildIngestInput(current.UploadID, status, req, takenAt))
	if err != nil {
		_ = e.store.UpdateFailedError(ctx, recordID, err.Error())
		failedCopy := current
		failedCopy.Destination = destKind
		failedCopy.ErrorMessage = err.Error()
		failedCopy.UpdatedAt = e.nowUTC()
		pendingEvent = &Event{
			Type:        EventRecordFailed,
			Timestamp:   e.nowUTC(),
			Record:      &failedCopy,
			Destination: destKind,
			Err:         err.Error(),
		}
		return store.SyncRecord{}, fmt.Errorf("core: retry destination ingest: %w", err)
	}

	resultDest := res.Destination
	if !resultDest.Valid() {
		resultDest = destKind
	}

	updated, err := e.store.MarkRetrySucceeded(ctx, recordID, current.DeviceID, req, resultDest, res.DegradedStatic, res.DegradeReason)
	if err != nil {
		return store.SyncRecord{}, err
	}
	_ = e.staging.Delete(current.UploadID)

	updatedCopy := updated
	pendingEvent = &Event{
		Type:        EventRecordImported,
		Timestamp:   e.nowUTC(),
		Record:      &updatedCopy,
		Destination: resultDest,
	}
	return updated, nil
}

// DismissFailed removes a failed sync record and its staging data without
// modifying the anti-resurrection ledger. Non-failed or missing records return
// store.ErrNotFound. EventRecordDismissed is emitted after releasing lockHash.
func (e *Engine) DismissFailed(ctx context.Context, recordID string) error {
	if ctx == nil {
		ctx = context.Background()
	}

	rec, err := e.store.GetRecord(ctx, recordID)
	if err != nil {
		return err
	}
	if rec.Status != store.RecordStatusFailed {
		return store.ErrNotFound
	}

	var pendingEvent *Event
	defer func() {
		if pendingEvent != nil {
			e.emit(*pendingEvent)
		}
	}()

	if rec.OriginalSHA256 != "" {
		unlock := e.lockHash(rec.OriginalSHA256)
		defer unlock()
	}

	deleted, err := e.store.DeleteFailedRecord(ctx, recordID)
	if err != nil {
		return err
	}
	if deleted.UploadID != "" {
		_ = e.staging.Delete(deleted.UploadID)
	}

	deletedCopy := deleted
	pendingEvent = &Event{
		Type:        EventRecordDismissed,
		Timestamp:   e.nowUTC(),
		Record:      &deletedCopy,
		DeviceID:    deleted.DeviceID,
		Destination: deleted.Destination,
	}
	return nil
}

func (e *Engine) lockHash(hash string) func() {
	e.hashMu.Lock()
	entry, ok := e.hashLocks[hash]
	if !ok {
		entry = &refMutex{}
		e.hashLocks[hash] = entry
	}
	entry.refs++
	e.hashMu.Unlock()

	entry.mu.Lock()
	return func() {
		entry.mu.Unlock()
		e.hashMu.Lock()
		entry.refs--
		if entry.refs == 0 {
			delete(e.hashLocks, hash)
		}
		e.hashMu.Unlock()
	}
}

func (e *Engine) nowUTC() time.Time {
	return e.now().UTC()
}

func generateTokenHex() (string, error) {
	var raw [tokenByteLength]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", fmt.Errorf("core: generate random token: %w", err)
	}
	return hex.EncodeToString(raw[:]), nil
}
