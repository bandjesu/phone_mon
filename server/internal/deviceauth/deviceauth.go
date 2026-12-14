// Package deviceauth implements ECDSA P-256 device pairing and request signature verification.
package deviceauth

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"strconv"
	"strings"
)

// MaxClockSkewMs bounds how far a signed request timestamp may differ from server time.
const MaxClockSkewMs = 10 * 60 * 1000

// GeneratePairingToken creates a 256-bit random base64url token and its SHA-256 hex digest.
func GeneratePairingToken() (string, string, error) {
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return "", "", fmt.Errorf("read random bytes: %w", err)
	}
	plain := base64.RawURLEncoding.EncodeToString(raw)
	return plain, HashToken(plain), nil
}

// HashToken returns the lowercase SHA-256 hex digest of a trimmed pairing token.
func HashToken(token string) string {
	return SHA256Hex([]byte(strings.TrimSpace(token)))
}

// SHA256Hex returns the lowercase SHA-256 hex digest of data.
func SHA256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// KeyFingerprint returns the first 16 hex characters of the SPKI SHA-256 digest.
func KeyFingerprint(spkiDER []byte) string {
	return SHA256Hex(spkiDER)[:16]
}

// ParseECDSAP256PublicKey decodes an X.509 SPKI DER public key and requires the P-256 curve.
func ParseECDSAP256PublicKey(spkiDER []byte) (*ecdsa.PublicKey, error) {
	if len(spkiDER) == 0 || len(spkiDER) > 1024 {
		return nil, errors.New("public key size is invalid")
	}
	parsed, err := x509.ParsePKIXPublicKey(spkiDER)
	if err != nil {
		return nil, fmt.Errorf("parse public key: %w", err)
	}
	pub, ok := parsed.(*ecdsa.PublicKey)
	if !ok {
		return nil, errors.New("public key must use ECDSA")
	}
	if pub.Curve != elliptic.P256() {
		return nil, errors.New("public key must use curve P-256")
	}
	return pub, nil
}

// CanonicalPairPayload builds the exact byte sequence signed during device pairing.
func CanonicalPairPayload(deviceID, tokenSHA256Hex string, timestampMs int64, spkiSHA256Hex string) []byte {
	var b strings.Builder
	b.WriteString("pair-v1\n")
	b.WriteString(deviceID)
	b.WriteByte('\n')
	b.WriteString(strings.ToLower(tokenSHA256Hex))
	b.WriteByte('\n')
	b.WriteString(strconv.FormatInt(timestampMs, 10))
	b.WriteByte('\n')
	b.WriteString(strings.ToLower(spkiSHA256Hex))
	return []byte(b.String())
}

// CanonicalRequestPayload builds the exact byte sequence signed on every ingest request.
func CanonicalRequestPayload(method, path, deviceID string, timestampMs int64, seq uint64, bodySHA256Hex string) []byte {
	var b strings.Builder
	b.WriteString("req-v1\n")
	b.WriteString(strings.ToUpper(method))
	b.WriteByte('\n')
	b.WriteString(path)
	b.WriteByte('\n')
	b.WriteString(deviceID)
	b.WriteByte('\n')
	b.WriteString(strconv.FormatInt(timestampMs, 10))
	b.WriteByte('\n')
	b.WriteString(strconv.FormatUint(seq, 10))
	b.WriteByte('\n')
	b.WriteString(strings.ToLower(bodySHA256Hex))
	return []byte(b.String())
}

// VerifySignature verifies an ASN.1 DER ECDSA-SHA256 signature against pub and payload.
func VerifySignature(pub *ecdsa.PublicKey, payload, sigASN1 []byte) bool {
	if pub == nil || len(sigASN1) == 0 || len(sigASN1) > 256 {
		return false
	}
	digest := sha256.Sum256(payload)
	return ecdsa.VerifyASN1(pub, digest[:], sigASN1)
}
