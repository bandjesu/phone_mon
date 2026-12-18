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

// MaxClockSkewMs bounds how far a signed request or phone clock may differ from server time (5 minutes).
const MaxClockSkewMs = 5 * 60 * 1000

// UnlockWindowMs bounds how long a generated settings-unlock QR code remains valid (3 minutes).
const UnlockWindowMs = 3 * 60 * 1000

// GenerateECDSAP256KeyPair creates a new ECDSA P-256 key pair encoded as PKCS#8 and SPKI DER.
func GenerateECDSAP256KeyPair() ([]byte, []byte, error) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, nil, fmt.Errorf("generate P-256 key: %w", err)
	}
	privDER, err := x509.MarshalPKCS8PrivateKey(priv)
	if err != nil {
		return nil, nil, fmt.Errorf("marshal private key: %w", err)
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		return nil, nil, fmt.Errorf("marshal public key: %w", err)
	}
	return privDER, pubDER, nil
}

// ParseECDSAP256PrivateKey decodes a PKCS#8 DER private key and requires the P-256 curve.
func ParseECDSAP256PrivateKey(pkcs8DER []byte) (*ecdsa.PrivateKey, error) {
	parsed, err := x509.ParsePKCS8PrivateKey(pkcs8DER)
	if err != nil {
		return nil, fmt.Errorf("parse private key: %w", err)
	}
	priv, ok := parsed.(*ecdsa.PrivateKey)
	if !ok {
		return nil, errors.New("private key must use ECDSA")
	}
	if priv.Curve != elliptic.P256() {
		return nil, errors.New("private key must use curve P-256")
	}
	return priv, nil
}

// GenerateUnlockNonce creates a 128-bit random base64url nonce for one unlock QR code.
func GenerateUnlockNonce() (string, error) {
	raw := make([]byte, 16)
	if _, err := rand.Read(raw); err != nil {
		return "", fmt.Errorf("read random bytes: %w", err)
	}
	return base64.RawURLEncoding.EncodeToString(raw), nil
}

// CanonicalUnlockPayload builds the exact byte sequence signed for a settings-unlock QR code.
func CanonicalUnlockPayload(deviceID string, issuedAtMs int64, nonce string) []byte {
	var b strings.Builder
	b.WriteString("unlock-v1\n")
	b.WriteString(strings.TrimSpace(deviceID))
	b.WriteByte('\n')
	b.WriteString(strconv.FormatInt(issuedAtMs, 10))
	b.WriteByte('\n')
	b.WriteString(strings.TrimSpace(nonce))
	return []byte(b.String())
}

// SignPayload creates an ASN.1 DER ECDSA-SHA256 signature over payload.
func SignPayload(priv *ecdsa.PrivateKey, payload []byte) ([]byte, error) {
	if priv == nil {
		return nil, errors.New("private key is required")
	}
	digest := sha256.Sum256(payload)
	sig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
	if err != nil {
		return nil, fmt.Errorf("sign payload: %w", err)
	}
	return sig, nil
}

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
