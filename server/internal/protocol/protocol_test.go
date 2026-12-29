package protocol

import (
	"encoding/json"
	"math"
	"reflect"
	"sort"
	"strings"
	"testing"
)

const (
	validHashA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	validHashB = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
	validHashC = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	validHashD = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
)

func assertJSONKeys(t *testing.T, v any, want ...string) {
	t.Helper()
	raw, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("json.Marshal failed: %v", err)
	}
	var m map[string]any
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatalf("json.Unmarshal failed: %v", err)
	}
	got := make([]string, 0, len(m))
	for k := range m {
		got = append(got, k)
	}
	sort.Strings(got)
	sort.Strings(want)
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("JSON keys mismatch: got %v, want %v (raw=%s)", got, want, raw)
	}
}

func TestExactJSONWireKeys(t *testing.T) {
	t.Run("pairing payload", func(t *testing.T) {
		p := PairingPayload{
			V:             PairingPayloadVersion,
			Name:          "Studio Receiver",
			LANHost:       "192.168.1.20",
			TailscaleHost: "",
			Port:          8787,
			PairingToken:  "pair-token-example-01",
		}
		assertJSONKeys(t, p, "v", "name", "lan_host", "tailscale_host", "port", "pairing_token")
	})

	t.Run("health response", func(t *testing.T) {
		assertJSONKeys(t, HealthResponse{
			Status:       "ok",
			Version:      ProtocolVersion,
			ReceiverName: "Studio Receiver",
		}, "status", "version", "receiver_name")
	})

	t.Run("pair request and response", func(t *testing.T) {
		assertJSONKeys(t, PairRequest{
			PairingToken: "pair-token-example-01",
			DeviceID:     "550e8400-e29b-41d4-a716-446655440000",
			DeviceName:   "Sample Phone",
		}, "pairing_token", "device_id", "device_name")

		assertJSONKeys(t, PairResponse{
			DeviceID:     "550e8400-e29b-41d4-a716-446655440000",
			DeviceToken:  "device-token-example-01",
			ReceiverName: "Studio Receiver",
		}, "device_id", "device_token", "receiver_name")
	})

	t.Run("fingerprint check", func(t *testing.T) {
		assertJSONKeys(t, FingerprintCheckRequest{Hashes: []string{validHashA}}, "hashes")

		resp := FingerprintCheckResponse{
			Existing: []string{},
			Missing:  []string{validHashA},
		}
		raw, err := json.Marshal(resp)
		if err != nil {
			t.Fatalf("marshal failed: %v", err)
		}
		assertJSONKeys(t, resp, "existing", "missing")
		if !strings.Contains(string(raw), `"existing":[]`) {
			t.Fatalf("expected non-null empty array for existing, got %s", raw)
		}
	})

	t.Run("baseline request and response", func(t *testing.T) {
		assertJSONKeys(t, BaselineRequest{
			Items: []BaselineItem{{
				OriginalSHA256: validHashA,
				MediaType:      MediaTypePhoto,
				TakenAt:        "2026-01-02T15:04:05+08:00",
				Filename:       "IMG_001.jpg",
			}},
		}, "items")

		itemSingle := BaselineItem{
			OriginalSHA256: validHashA,
			MediaType:      MediaTypePhoto,
			TakenAt:        "2026-01-02T15:04:05+08:00",
			Filename:       "IMG_001.jpg",
		}
		assertJSONKeys(t, itemSingle, "original_sha256", "media_type", "taken_at", "filename")

		itemPair := BaselineItem{
			OriginalSHA256:          validHashA,
			CompanionOriginalSHA256: validHashB,
			MediaType:               MediaTypeLivePhotoPair,
			TakenAt:                 "2026-01-02T15:04:05Z",
			Filename:                "IMG_001.heic",
		}
		assertJSONKeys(t, itemPair, "original_sha256", "companion_original_sha256", "media_type", "taken_at", "filename")

		assertJSONKeys(t, BaselineResponse{Recorded: 2, AlreadyExisted: 1}, "recorded", "already_existed")
	})

	t.Run("upload status and chunk response", func(t *testing.T) {
		assertJSONKeys(t, UploadStatusResponse{
			UploadID:               "upload_01",
			PrimaryReceivedBytes:   1024,
			CompanionReceivedBytes: 0,
		}, "upload_id", "primary_received_bytes", "companion_received_bytes")

		assertJSONKeys(t, ChunkUploadResponse{
			UploadID:      "upload_01",
			Part:          UploadPartPrimary,
			ReceivedBytes: 2048,
		}, "upload_id", "part", "received_bytes")
	})

	t.Run("commit request and responses", func(t *testing.T) {
		alt := 12.5
		req := CommitRequest{
			MediaType:               MediaTypeLivePhotoPair,
			Filename:                "IMG_001.heic",
			OriginalSHA256:          validHashA,
			PayloadSHA256:           validHashA,
			CompanionFilename:       "IMG_001.mov",
			CompanionOriginalSHA256: validHashB,
			CompanionPayloadSHA256:  validHashB,
			TakenAt:                 "2026-01-02T15:04:05+08:00",
			GPS:                     &GPS{Latitude: 37.7749, Longitude: -122.4194, Altitude: &alt},
			DeviceName:              "Sample Phone",
			StrippedStatic:          false,
		}
		assertJSONKeys(t, req,
			"media_type",
			"filename",
			"original_sha256",
			"payload_sha256",
			"companion_filename",
			"companion_original_sha256",
			"companion_payload_sha256",
			"taken_at",
			"gps",
			"device_name",
			"stripped_static",
		)
		assertJSONKeys(t, req.GPS, "latitude", "longitude", "altitude")

		assertJSONKeys(t, CommitResponse{
			Status:         CommitStatusDuplicate,
			OriginalSHA256: validHashA,
		}, "status", "original_sha256")

		degraded := false
		imported := CommitResponse{
			Status:         CommitStatusImported,
			OriginalSHA256: validHashA,
			Destination:    DestinationApplePhotos,
			DegradedStatic: &degraded,
		}
		assertJSONKeys(t, imported, "status", "original_sha256", "destination", "degraded_static")
		raw, err := json.Marshal(imported)
		if err != nil {
			t.Fatalf("marshal imported failed: %v", err)
		}
		if !strings.Contains(string(raw), `"degraded_static":false`) {
			t.Fatalf("expected explicit degraded_static:false, got %s", raw)
		}
	})
}

func TestErrorResponseSerialization(t *testing.T) {
	codes := []ErrorCode{
		ErrorCodeUnauthorized,
		ErrorCodeInvalidRequest,
		ErrorCodeOffsetMismatch,
		ErrorCodeChecksumMismatch,
		ErrorCodeQuotaExceeded,
		ErrorCodeNotFound,
		ErrorCodeDestinationError,
		ErrorCodeInternalError,
	}
	for _, code := range codes {
		if !code.Valid() {
			t.Fatalf("expected error code %q to be valid", code)
		}
	}
	if ErrorCode("unknown").Valid() {
		t.Fatalf("expected unknown error code to be invalid")
	}

	unauth := NewErrorResponse(ErrorCodeUnauthorized, "missing bearer token")
	raw, err := json.Marshal(unauth)
	if err != nil {
		t.Fatalf("marshal unauthorized failed: %v", err)
	}
	if strings.Contains(string(raw), "received_bytes") {
		t.Fatalf("did not expect received_bytes in unauthorized response: %s", raw)
	}
	assertJSONKeys(t, unauth, "error")
	assertJSONKeys(t, unauth.Error, "code", "message")

	mismatch := NewOffsetMismatchErrorResponse("offset mismatch", 0)
	raw, err = json.Marshal(mismatch)
	if err != nil {
		t.Fatalf("marshal offset mismatch failed: %v", err)
	}
	if !strings.Contains(string(raw), `"received_bytes":0`) {
		t.Fatalf("expected zero received_bytes to be preserved, got %s", raw)
	}
	assertJSONKeys(t, mismatch.Error, "code", "message", "received_bytes")
}

func TestValidateSHA256Hex(t *testing.T) {
	if err := ValidateSHA256Hex(validHashA); err != nil {
		t.Fatalf("expected valid hash, got %v", err)
	}
	cases := []struct {
		name string
		hash string
	}{
		{"empty", ""},
		{"short", validHashA[:63]},
		{"long", validHashA + "0"},
		{"uppercase", strings.ToUpper(validHashA)},
		{"non-hex", validHashA[:63] + "g"},
		{"whitespace", validHashA[:63] + " "},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if err := ValidateSHA256Hex(tc.hash); err == nil {
				t.Fatalf("expected error for %s", tc.name)
			}
		})
	}
}

func TestParseTakenAt(t *testing.T) {
	valid := []string{
		"2026-01-02T15:04:05+08:00",
		"2026-01-02T15:04:05-05:00",
		"2026-01-02T15:04:05Z",
		"2026-01-02T15:04:05.123456+00:00",
	}
	for _, s := range valid {
		if _, err := ParseTakenAt(s); err != nil {
			t.Fatalf("expected %q to parse, got %v", s, err)
		}
	}

	invalid := []string{
		"",
		"2026-01-02T15:04:05",
		"2026-01-02 15:04:05Z",
		"2026-13-02T15:04:05Z",
		"not-a-timestamp",
	}
	for _, s := range invalid {
		if _, err := ParseTakenAt(s); err == nil {
			t.Fatalf("expected %q to fail", s)
		}
	}
}

func TestValidateFilenameAndUploadID(t *testing.T) {
	validFiles := []string{"IMG_001.jpg", "IMG..001.jpg", "照片_01.heic", ".hidden.jpg"}
	for _, f := range validFiles {
		if err := ValidateFilename(f); err != nil {
			t.Fatalf("expected filename %q to be valid, got %v", f, err)
		}
	}

	invalidFiles := []string{
		"",
		"   ",
		".",
		"..",
		"../secret.jpg",
		"..\\secret.jpg",
		"sub/IMG_001.jpg",
		"sub\\IMG_001.jpg",
		"/etc/passwd",
		"IMG\x00.jpg",
		"IMG\n.jpg",
		"IMG\x7f.jpg",
		string([]byte{0xff, 0xfe}),
	}
	for _, f := range invalidFiles {
		if err := ValidateFilename(f); err == nil {
			t.Fatalf("expected filename %q to fail", f)
		}
	}

	validIDs := []string{"a", "upload_01-ABC", strings.Repeat("a", MaxUploadIDLength)}
	for _, id := range validIDs {
		if err := ValidateUploadID(id); err != nil {
			t.Fatalf("expected upload_id %q to be valid, got %v", id, err)
		}
	}

	invalidIDs := []string{"", "has space", "a/b", "a.b", "../up", strings.Repeat("a", MaxUploadIDLength+1)}
	for _, id := range invalidIDs {
		if err := ValidateUploadID(id); err == nil {
			t.Fatalf("expected upload_id %q to fail", id)
		}
	}
}

func TestParseUploadPartAndEnums(t *testing.T) {
	part, err := ParseUploadPart("")
	if err != nil || part != UploadPartPrimary {
		t.Fatalf("expected empty part to default to primary, got %q, %v", part, err)
	}
	if part, err = ParseUploadPart("companion"); err != nil || part != UploadPartCompanion {
		t.Fatalf("expected companion part, got %q, %v", part, err)
	}
	if _, err = ParseUploadPart("other"); err == nil {
		t.Fatalf("expected invalid upload part error")
	}

	if !DestinationApplePhotos.Valid() || !DestinationLocalFolder.Valid() || DestinationKind("cloud").Valid() {
		t.Fatalf("unexpected DestinationKind.Valid results")
	}
	if !CommitStatusImported.Valid() || !CommitStatusDuplicate.Valid() || CommitStatus("pending").Valid() {
		t.Fatalf("unexpected CommitStatus.Valid results")
	}
}

func TestValidateGPS(t *testing.T) {
	alt := 100.25
	valid := []*GPS{
		{Latitude: -90, Longitude: -180},
		{Latitude: 90, Longitude: 180, Altitude: &alt},
		{Latitude: 0, Longitude: 0},
	}
	for i, g := range valid {
		if err := g.Validate(); err != nil {
			t.Fatalf("valid gps[%d] failed: %v", i, err)
		}
	}

	nan := math.NaN()
	inf := math.Inf(1)
	invalid := []*GPS{
		nil,
		{Latitude: -90.001, Longitude: 0},
		{Latitude: 90.001, Longitude: 0},
		{Latitude: 0, Longitude: -180.001},
		{Latitude: 0, Longitude: 180.001},
		{Latitude: math.NaN(), Longitude: 0},
		{Latitude: 0, Longitude: math.Inf(-1)},
		{Latitude: 0, Longitude: 0, Altitude: &nan},
		{Latitude: 0, Longitude: 0, Altitude: &inf},
	}
	for i, g := range invalid {
		if err := g.Validate(); err == nil {
			t.Fatalf("expected invalid gps[%d] to fail", i)
		}
	}
}

func TestAllowedPlaintextHost(t *testing.T) {
	allowed := []string{
		"10.0.0.1",
		"10.255.255.254",
		"172.16.0.1",
		"172.31.255.254",
		"192.168.1.20",
		"127.0.0.1",
		"127.255.255.254",
		"100.64.0.10",
		"100.127.255.254",
		"receiver.example.ts.net",
		"STUDIO-01.EXAMPLE.TS.NET",
		"node.tailnet.ts.net.",
	}
	for _, host := range allowed {
		if !IsAllowedPlaintextHost(host) {
			t.Fatalf("expected host %q to be allowed", host)
		}
	}

	blocked := []string{
		"",
		"198.51.100.1",
		"203.0.113.10",
		"172.15.255.255",
		"172.32.0.1",
		"100.63.255.255",
		"100.128.0.0",
		"169.254.1.1",
		"0.0.0.0",
		"::1",
		"::ffff:192.168.1.20",
		"example.com",
		"ts.net",
		".ts.net",
		"bad-ts.net",
		"node.ts.net.example.com",
		"-bad.ts.net",
		"bad..ts.net",
		"http://192.168.1.20",
		"192.168.1.20:8080",
		"192.168.1.20/path",
		"user@receiver.example.ts.net",
	}
	for _, host := range blocked {
		if IsAllowedPlaintextHost(host) {
			t.Fatalf("expected host %q to be blocked", host)
		}
	}
}

func TestPairingPayloadEncodeDecodeAndValidation(t *testing.T) {
	valid := PairingPayload{
		V:             PairingPayloadVersion,
		Name:          "Studio Receiver",
		LANHost:       "192.168.1.20",
		TailscaleHost: "100.64.0.10",
		Port:          8787,
		PairingToken:  "pair-token-example-01",
	}
	data, err := EncodePairingPayload(valid)
	if err != nil {
		t.Fatalf("encode failed: %v", err)
	}
	decoded, err := DecodePairingPayload(data)
	if err != nil {
		t.Fatalf("decode failed: %v", err)
	}
	if decoded != valid {
		t.Fatalf("round-trip mismatch: got %+v, want %+v", decoded, valid)
	}

	validNoTS := valid
	validNoTS.TailscaleHost = ""
	if err := validNoTS.Validate(); err != nil {
		t.Fatalf("expected empty tailscale_host to be valid, got %v", err)
	}

	invalid := []struct {
		name string
		mod  func(*PairingPayload)
	}{
		{"wrong version", func(p *PairingPayload) { p.V = 2 }},
		{"empty name", func(p *PairingPayload) { p.Name = " " }},
		{"public lan host", func(p *PairingPayload) { p.LANHost = "198.51.100.1" }},
		{"public tailscale host", func(p *PairingPayload) { p.TailscaleHost = "example.com" }},
		{"port zero", func(p *PairingPayload) { p.Port = 0 }},
		{"port overflow", func(p *PairingPayload) { p.Port = 65536 }},
		{"empty token", func(p *PairingPayload) { p.PairingToken = "" }},
		{"token with space", func(p *PairingPayload) { p.PairingToken = "tok en" }},
	}
	for _, tc := range invalid {
		t.Run(tc.name, func(t *testing.T) {
			p := valid
			tc.mod(&p)
			if err := p.Validate(); err == nil {
				t.Fatalf("expected error for %s", tc.name)
			}
		})
	}
	if _, err := DecodePairingPayload([]byte("{invalid")); err == nil {
		t.Fatalf("expected JSON decode error")
	}
}

func TestRequestValidations(t *testing.T) {
	t.Run("PairRequest", func(t *testing.T) {
		ok := PairRequest{
			PairingToken: "pair-token-example-01",
			DeviceID:     "550e8400-e29b-41d4-a716-446655440000",
			DeviceName:   "Sample Phone",
		}
		if err := ok.Validate(); err != nil {
			t.Fatalf("expected valid PairRequest, got %v", err)
		}
		bad := ok
		bad.DeviceID = ""
		if err := bad.Validate(); err == nil {
			t.Fatalf("expected empty device_id error")
		}
		bad = ok
		bad.DeviceName = "  "
		if err := bad.Validate(); err == nil {
			t.Fatalf("expected empty device_name error")
		}
	})

	t.Run("FingerprintCheckRequest", func(t *testing.T) {
		if err := (FingerprintCheckRequest{Hashes: []string{validHashA}}).Validate(); err != nil {
			t.Fatalf("expected valid request, got %v", err)
		}
		if err := (FingerprintCheckRequest{}).Validate(); err == nil {
			t.Fatalf("expected empty batch error")
		}
		tooMany := make([]string, MaxFingerprintBatchSize+1)
		for i := range tooMany {
			tooMany[i] = validHashA
		}
		if err := (FingerprintCheckRequest{Hashes: tooMany}).Validate(); err == nil {
			t.Fatalf("expected oversize batch error")
		}
		if err := (FingerprintCheckRequest{Hashes: []string{"BAD"}}).Validate(); err == nil {
			t.Fatalf("expected bad hash error")
		}
	})

	t.Run("BaselineRequest", func(t *testing.T) {
		ok := BaselineRequest{
			Items: []BaselineItem{
				{
					OriginalSHA256: validHashA,
					MediaType:      MediaTypePhoto,
					TakenAt:        "2026-01-02T15:04:05+08:00",
					Filename:       "IMG_001.jpg",
				},
				{
					OriginalSHA256:          validHashB,
					CompanionOriginalSHA256: validHashC,
					MediaType:               MediaTypeLivePhotoPair,
					TakenAt:                 "2026-01-02T15:04:05Z",
					Filename:                "IMG_002.heic",
				},
			},
		}
		if err := ok.Validate(); err != nil {
			t.Fatalf("expected valid BaselineRequest, got %v", err)
		}

		// Non-pair with companion hash must fail.
		badNonPair := BaselineRequest{Items: []BaselineItem{{
			OriginalSHA256:          validHashA,
			CompanionOriginalSHA256: validHashB,
			MediaType:               MediaTypeMotionPhoto,
			TakenAt:                 "2026-01-02T15:04:05Z",
			Filename:                "IMG_001.jpg",
		}}}
		if err := badNonPair.Validate(); err == nil {
			t.Fatalf("expected error for companion hash on non-pair item")
		}

		// Pair without companion hash is permitted (optional in baseline),
		// but a non-empty invalid companion hash must fail.
		pairNoCompanion := BaselineRequest{Items: []BaselineItem{{
			OriginalSHA256: validHashA,
			MediaType:      MediaTypeLivePhotoPair,
			TakenAt:        "2026-01-02T15:04:05Z",
			Filename:       "IMG_001.heic",
		}}}
		if err := pairNoCompanion.Validate(); err != nil {
			t.Fatalf("expected live_photo_pair baseline without companion hash to be valid, got %v", err)
		}
		badPairHash := BaselineRequest{Items: []BaselineItem{{
			OriginalSHA256:          validHashA,
			CompanionOriginalSHA256: "INVALID",
			MediaType:               MediaTypeLivePhotoPair,
			TakenAt:                 "2026-01-02T15:04:05Z",
			Filename:                "IMG_001.heic",
		}}}
		if err := badPairHash.Validate(); err == nil {
			t.Fatalf("expected error for invalid companion hash on live_photo_pair")
		}

		// Empty and oversize batches must fail.
		if err := (BaselineRequest{}).Validate(); err == nil {
			t.Fatalf("expected empty items error")
		}
		oversize := make([]BaselineItem, MaxFingerprintBatchSize+1)
		for i := range oversize {
			oversize[i] = ok.Items[0]
		}
		if err := (BaselineRequest{Items: oversize}).Validate(); err == nil {
			t.Fatalf("expected oversize items error")
		}
	})

	t.Run("CommitRequest", func(t *testing.T) {
		stripped := CommitRequest{
			MediaType:      MediaTypeMotionPhoto,
			Filename:       "MVIMG_001.jpg",
			OriginalSHA256: validHashA,
			PayloadSHA256:  validHashB,
			TakenAt:        "2026-01-02T15:04:05+08:00",
			DeviceName:     "Sample Phone",
			StrippedStatic: true,
		}
		if err := stripped.Validate(); err != nil {
			t.Fatalf("expected stripped_static=true with distinct hashes to be valid, got %v", err)
		}

		pair := CommitRequest{
			MediaType:               MediaTypeLivePhotoPair,
			Filename:                "IMG_002.heic",
			OriginalSHA256:          validHashA,
			PayloadSHA256:           validHashA,
			CompanionFilename:       "IMG_002.mov",
			CompanionOriginalSHA256: validHashC,
			CompanionPayloadSHA256:  validHashD,
			TakenAt:                 "2026-01-02T15:04:05Z",
			GPS:                     &GPS{Latitude: 35.6762, Longitude: 139.6503},
			DeviceName:              "Sample Phone",
		}
		if err := pair.Validate(); err != nil {
			t.Fatalf("expected valid live_photo_pair CommitRequest, got %v", err)
		}

		cases := []struct {
			name string
			req  CommitRequest
		}{
			{"invalid media type", func() CommitRequest { r := stripped; r.MediaType = "raw"; return r }()},
			{"path traversal filename", func() CommitRequest { r := stripped; r.Filename = "../a.jpg"; return r }()},
			{"missing tz taken_at", func() CommitRequest { r := stripped; r.TakenAt = "2026-01-02T15:04:05"; return r }()},
			{"bad gps", func() CommitRequest { r := stripped; r.GPS = &GPS{Latitude: 95, Longitude: 0}; return r }()},
			{"empty device_name", func() CommitRequest { r := stripped; r.DeviceName = ""; return r }()},
			{"non-pair with companion filename", func() CommitRequest { r := stripped; r.CompanionFilename = "a.mov"; return r }()},
			{"non-pair with companion orig hash", func() CommitRequest { r := stripped; r.CompanionOriginalSHA256 = validHashC; return r }()},
			{"non-pair with companion payload hash", func() CommitRequest { r := stripped; r.CompanionPayloadSHA256 = validHashD; return r }()},
			{"pair missing companion filename", func() CommitRequest { r := pair; r.CompanionFilename = ""; return r }()},
			{"pair traversal companion filename", func() CommitRequest { r := pair; r.CompanionFilename = "sub/a.mov"; return r }()},
			{"pair missing companion orig hash", func() CommitRequest { r := pair; r.CompanionOriginalSHA256 = ""; return r }()},
			{"pair missing companion payload hash", func() CommitRequest { r := pair; r.CompanionPayloadSHA256 = ""; return r }()},
		}
		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				if err := tc.req.Validate(); err == nil {
					t.Fatalf("expected error for %s", tc.name)
				}
			})
		}
	})
}
