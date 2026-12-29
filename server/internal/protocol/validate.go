package protocol

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/netip"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

var allowedPlaintextPrefixes = []netip.Prefix{
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("127.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
}

// ValidateSHA256Hex verifies that hash is exactly 64 lowercase hexadecimal characters.
func ValidateSHA256Hex(hash string) error {
	if len(hash) != SHA256HexLength {
		return fmt.Errorf("sha256 hex must be %d characters, got %d", SHA256HexLength, len(hash))
	}
	for i := 0; i < len(hash); i++ {
		c := hash[i]
		isDigit := c >= '0' && c <= '9'
		isLowerHex := c >= 'a' && c <= 'f'
		if !isDigit && !isLowerHex {
			return fmt.Errorf("sha256 hex contains invalid character at index %d", i)
		}
	}
	return nil
}

// ParseTakenAt parses an RFC3339 timestamp with an explicit timezone offset or Z.
func ParseTakenAt(raw string) (time.Time, error) {
	if raw == "" {
		return time.Time{}, errors.New("taken_at must not be empty")
	}
	t, err := time.Parse(time.RFC3339Nano, raw)
	if err != nil {
		return time.Time{}, fmt.Errorf("invalid taken_at RFC3339 timestamp: %w", err)
	}
	return t, nil
}

// ValidateFilename ensures name is a safe single path component with no path
// separators, traversal names, or control characters.
func ValidateFilename(name string) error {
	if name == "" {
		return errors.New("filename must not be empty")
	}
	if !utf8.ValidString(name) {
		return errors.New("filename must be valid UTF-8")
	}
	if strings.TrimSpace(name) == "" {
		return errors.New("filename must not be whitespace only")
	}
	if name == "." || name == ".." {
		return fmt.Errorf("filename %q is not allowed", name)
	}
	for _, r := range name {
		if r == '/' || r == '\\' {
			return fmt.Errorf("filename must not contain path separator %q", r)
		}
		if unicode.IsControl(r) {
			return errors.New("filename must not contain control characters")
		}
	}
	return nil
}

// ValidateUploadID ensures id matches [A-Za-z0-9_-]{1,128}.
func ValidateUploadID(id string) error {
	if len(id) == 0 || len(id) > MaxUploadIDLength {
		return fmt.Errorf("upload_id length must be between 1 and %d, got %d", MaxUploadIDLength, len(id))
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		valid := (c >= 'A' && c <= 'Z') ||
			(c >= 'a' && c <= 'z') ||
			(c >= '0' && c <= '9') ||
			c == '_' || c == '-'
		if !valid {
			return fmt.Errorf("upload_id contains invalid character at index %d", i)
		}
	}
	return nil
}

// ParseUploadPart parses an optional upload part query value, defaulting empty
// strings to UploadPartPrimary.
func ParseUploadPart(raw string) (UploadPart, error) {
	if raw == "" {
		return UploadPartPrimary, nil
	}
	part := UploadPart(raw)
	if !part.Valid() {
		return "", fmt.Errorf("invalid upload part %q", raw)
	}
	return part, nil
}

// Validate checks that GPS coordinates are finite and within WGS-84 bounds.
func (g *GPS) Validate() error {
	if g == nil {
		return errors.New("gps must not be nil")
	}
	if math.IsNaN(g.Latitude) || math.IsInf(g.Latitude, 0) || g.Latitude < -90 || g.Latitude > 90 {
		return fmt.Errorf("gps latitude must be finite and within [-90, 90]")
	}
	if math.IsNaN(g.Longitude) || math.IsInf(g.Longitude, 0) || g.Longitude < -180 || g.Longitude > 180 {
		return fmt.Errorf("gps longitude must be finite and within [-180, 180]")
	}
	if g.Altitude != nil && (math.IsNaN(*g.Altitude) || math.IsInf(*g.Altitude, 0)) {
		return errors.New("gps altitude must be finite")
	}
	return nil
}

// IsAllowedPlaintextHost reports whether host is permitted for cleartext HTTP
// under the v0.1 policy: RFC1918 private IPv4 ranges, 127.0.0.0/8 loopback,
// 100.64.0.0/10 Tailscale CGNAT space, or a valid *.ts.net domain name.
func IsAllowedPlaintextHost(host string) bool {
	return ValidateAllowedPlaintextHost(host) == nil
}

// ValidateAllowedPlaintextHost validates host against the cleartext HTTP
// allowlist (RFC1918, 127.0.0.0/8, 100.64.0.0/10, and *.ts.net).
func ValidateAllowedPlaintextHost(host string) error {
	if host == "" {
		return errors.New("host must not be empty")
	}
	if strings.ContainsAny(host, " \t\r\n/:@?#[]") {
		return fmt.Errorf("host %q must be a bare IP address or hostname", host)
	}

	if addr, err := netip.ParseAddr(host); err == nil {
		if addr.Zone() != "" || !addr.Is4() {
			return fmt.Errorf("host %q is not an allowed IPv4 address", host)
		}
		for _, prefix := range allowedPlaintextPrefixes {
			if prefix.Contains(addr) {
				return nil
			}
		}
		return fmt.Errorf("ip %q is outside private LAN and Tailscale ranges", host)
	}

	if isAllowedTailscaleDomain(host) {
		return nil
	}
	return fmt.Errorf("host %q is not allowed for plaintext HTTP", host)
}

func isAllowedTailscaleDomain(host string) bool {
	normalized := strings.ToLower(host)
	normalized = strings.TrimSuffix(normalized, ".")
	if len(normalized) == 0 || len(normalized) > 253 {
		return false
	}
	if !strings.HasSuffix(normalized, ".ts.net") {
		return false
	}
	labels := strings.Split(normalized, ".")
	// Require at least "<node>.ts.net".
	if len(labels) < 3 {
		return false
	}
	for _, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return false
		}
		if label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			valid := (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-'
			if !valid {
				return false
			}
		}
	}
	return true
}

func validateNonEmptyField(field, value string) error {
	if strings.TrimSpace(value) == "" {
		return fmt.Errorf("%s must not be empty", field)
	}
	for _, r := range value {
		if unicode.IsControl(r) {
			return fmt.Errorf("%s must not contain control characters", field)
		}
	}
	return nil
}

func validateTokenField(field, value string) error {
	if value == "" {
		return fmt.Errorf("%s must not be empty", field)
	}
	for _, r := range value {
		if unicode.IsSpace(r) || unicode.IsControl(r) {
			return fmt.Errorf("%s must not contain whitespace or control characters", field)
		}
	}
	return nil
}

// Validate checks all pairing QR payload fields against v0.1 rules.
func (p PairingPayload) Validate() error {
	if p.V != PairingPayloadVersion {
		return fmt.Errorf("pairing payload version must be %d, got %d", PairingPayloadVersion, p.V)
	}
	if err := validateNonEmptyField("name", p.Name); err != nil {
		return err
	}
	if err := ValidateAllowedPlaintextHost(p.LANHost); err != nil {
		return fmt.Errorf("invalid lan_host: %w", err)
	}
	if p.TailscaleHost != "" {
		if err := ValidateAllowedPlaintextHost(p.TailscaleHost); err != nil {
			return fmt.Errorf("invalid tailscale_host: %w", err)
		}
	}
	if p.Port < MinPort || p.Port > MaxPort {
		return fmt.Errorf("port must be between %d and %d, got %d", MinPort, MaxPort, p.Port)
	}
	if err := validateTokenField("pairing_token", p.PairingToken); err != nil {
		return err
	}
	return nil
}

// EncodePairingPayload validates and JSON-encodes a pairing QR code payload.
func EncodePairingPayload(p PairingPayload) ([]byte, error) {
	if err := p.Validate(); err != nil {
		return nil, err
	}
	return json.Marshal(p)
}

// DecodePairingPayload JSON-decodes and validates a pairing QR code payload.
func DecodePairingPayload(data []byte) (PairingPayload, error) {
	var p PairingPayload
	if err := json.Unmarshal(data, &p); err != nil {
		return PairingPayload{}, fmt.Errorf("decode pairing payload: %w", err)
	}
	if err := p.Validate(); err != nil {
		return PairingPayload{}, err
	}
	return p, nil
}

// Validate checks all fields of PairRequest.
func (r PairRequest) Validate() error {
	if err := validateTokenField("pairing_token", r.PairingToken); err != nil {
		return err
	}
	if err := validateTokenField("device_id", r.DeviceID); err != nil {
		return err
	}
	if err := validateNonEmptyField("device_name", r.DeviceName); err != nil {
		return err
	}
	return nil
}

// Validate checks batch size bounds and SHA-256 format for FingerprintCheckRequest.
func (r FingerprintCheckRequest) Validate() error {
	if len(r.Hashes) == 0 || len(r.Hashes) > MaxFingerprintBatchSize {
		return fmt.Errorf("hashes count must be between 1 and %d, got %d", MaxFingerprintBatchSize, len(r.Hashes))
	}
	for i, h := range r.Hashes {
		if err := ValidateSHA256Hex(h); err != nil {
			return fmt.Errorf("hashes[%d]: %w", i, err)
		}
	}
	return nil
}

// Validate checks a single baseline item, including companion hash mutual exclusion.
func (item BaselineItem) Validate() error {
	if err := ValidateSHA256Hex(item.OriginalSHA256); err != nil {
		return fmt.Errorf("original_sha256: %w", err)
	}
	if !item.MediaType.Valid() {
		return fmt.Errorf("invalid media_type %q", item.MediaType)
	}
	if _, err := ParseTakenAt(item.TakenAt); err != nil {
		return err
	}
	if err := ValidateFilename(item.Filename); err != nil {
		return err
	}
	if item.MediaType == MediaTypeLivePhotoPair {
		if item.CompanionOriginalSHA256 != "" {
			if err := ValidateSHA256Hex(item.CompanionOriginalSHA256); err != nil {
				return fmt.Errorf("companion_original_sha256: %w", err)
			}
		}
	} else if item.CompanionOriginalSHA256 != "" {
		return fmt.Errorf("companion_original_sha256 is not allowed for media_type %q", item.MediaType)
	}
	return nil
}

// Validate checks batch size bounds and every item in BaselineRequest.
func (r BaselineRequest) Validate() error {
	if len(r.Items) == 0 || len(r.Items) > MaxFingerprintBatchSize {
		return fmt.Errorf("items count must be between 1 and %d, got %d", MaxFingerprintBatchSize, len(r.Items))
	}
	for i, item := range r.Items {
		if err := item.Validate(); err != nil {
			return fmt.Errorf("items[%d]: %w", i, err)
		}
	}
	return nil
}

// Validate checks all fields of CommitRequest, enforcing companion triplet
// completeness for live_photo_pair and forbidding companion fields on other
// media types. StrippedStatic=true legitimately permits PayloadSHA256 to differ
// from OriginalSHA256.
func (r CommitRequest) Validate() error {
	if !r.MediaType.Valid() {
		return fmt.Errorf("invalid media_type %q", r.MediaType)
	}
	if err := ValidateFilename(r.Filename); err != nil {
		return err
	}
	if err := ValidateSHA256Hex(r.OriginalSHA256); err != nil {
		return fmt.Errorf("original_sha256: %w", err)
	}
	if err := ValidateSHA256Hex(r.PayloadSHA256); err != nil {
		return fmt.Errorf("payload_sha256: %w", err)
	}
	if _, err := ParseTakenAt(r.TakenAt); err != nil {
		return err
	}
	if r.GPS != nil {
		if err := r.GPS.Validate(); err != nil {
			return err
		}
	}
	if err := validateNonEmptyField("device_name", r.DeviceName); err != nil {
		return err
	}

	if r.MediaType == MediaTypeLivePhotoPair {
		if err := ValidateFilename(r.CompanionFilename); err != nil {
			return fmt.Errorf("companion_filename: %w", err)
		}
		if err := ValidateSHA256Hex(r.CompanionOriginalSHA256); err != nil {
			return fmt.Errorf("companion_original_sha256: %w", err)
		}
		if err := ValidateSHA256Hex(r.CompanionPayloadSHA256); err != nil {
			return fmt.Errorf("companion_payload_sha256: %w", err)
		}
		return nil
	}

	if r.CompanionFilename != "" || r.CompanionOriginalSHA256 != "" || r.CompanionPayloadSHA256 != "" {
		return fmt.Errorf("companion fields are not allowed for media_type %q", r.MediaType)
	}
	return nil
}
