package main

import (
	"fmt"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/egoist/mygo/ui"
	qrcode "github.com/skip2/go-qrcode"
)

const defaultQRCodeSize = 256

// encodePairingQR encodes a validated PairingPayload as canonical JSON bytes
// and renders it into a crisp PNG QR code.
func encodePairingQR(payload protocol.PairingPayload, size int) ([]byte, []byte, error) {
	if size <= 0 {
		size = defaultQRCodeSize
	}
	encoded, err := protocol.EncodePairingPayload(payload)
	if err != nil {
		return nil, nil, fmt.Errorf("encode pairing payload: %w", err)
	}
	pngBytes, err := qrcode.Encode(string(encoded), qrcode.Medium, size)
	if err != nil {
		return nil, nil, fmt.Errorf("encode pairing qr png: %w", err)
	}
	return encoded, pngBytes, nil
}

// decodeQRImage decodes QR PNG bytes into a ui.ImageSource with pixelated
// sampling so module edges stay sharp at every display scale.
func decodeQRImage(pngBytes []byte) (ui.ImageSource, error) {
	src, err := ui.DecodeImage(pngBytes)
	if err != nil {
		return nil, fmt.Errorf("decode qr image: %w", err)
	}
	if bmp, ok := src.(*ui.Bitmap); ok {
		bmp.Pixelated()
	}
	return src, nil
}
