package deviceauth

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"testing"
)

func TestGeneratePairingToken(t *testing.T) {
	t1, h1, err := GeneratePairingToken()
	if err != nil {
		t.Fatalf("GeneratePairingToken: %v", err)
	}
	t2, h2, err := GeneratePairingToken()
	if err != nil {
		t.Fatalf("GeneratePairingToken second: %v", err)
	}
	if t1 == t2 || h1 == h2 {
		t.Fatalf("expected distinct random tokens")
	}
	if HashToken("  "+t1+"\n") != h1 {
		t.Fatalf("HashToken did not match generated digest")
	}
}

func TestParseAndVerifyECDSAP256(t *testing.T) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate P-256 key: %v", err)
	}
	spki, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		t.Fatalf("marshal SPKI: %v", err)
	}

	pub, err := ParseECDSAP256PublicKey(spki)
	if err != nil {
		t.Fatalf("ParseECDSAP256PublicKey: %v", err)
	}
	if len(KeyFingerprint(spki)) != 16 {
		t.Fatalf("expected 16-char fingerprint, got %q", KeyFingerprint(spki))
	}

	bodyHash := SHA256Hex([]byte(`{"batch_id":"b1"}`))
	payload := CanonicalRequestPayload("POST", "/ingest/v1/report", "kid-pixel", 1700000000000, 1, bodyHash)
	digest := sha256.Sum256(payload)
	sig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatalf("sign: %v", err)
	}

	if !VerifySignature(pub, payload, sig) {
		t.Fatalf("expected valid signature to verify")
	}

	// Mutating body hash or sequence number must fail verification.
	tampered := CanonicalRequestPayload("POST", "/ingest/v1/report", "kid-pixel", 1700000000000, 2, bodyHash)
	if VerifySignature(pub, tampered, sig) {
		t.Fatalf("expected tampered sequence payload to fail verification")
	}
}

func TestParseECDSAP256RejectsWrongKeyTypes(t *testing.T) {
	p384, err := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	if err != nil {
		t.Fatalf("generate P-384: %v", err)
	}
	p384SPKI, err := x509.MarshalPKIXPublicKey(&p384.PublicKey)
	if err != nil {
		t.Fatalf("marshal P-384: %v", err)
	}
	if _, err := ParseECDSAP256PublicKey(p384SPKI); err == nil {
		t.Fatalf("expected P-384 key to be rejected")
	}

	rsaKey, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("generate RSA: %v", err)
	}
	rsaSPKI, err := x509.MarshalPKIXPublicKey(&rsaKey.PublicKey)
	if err != nil {
		t.Fatalf("marshal RSA: %v", err)
	}
	if _, err := ParseECDSAP256PublicKey(rsaSPKI); err == nil {
		t.Fatalf("expected RSA key to be rejected")
	}
	if _, err := ParseECDSAP256PublicKey(nil); err == nil {
		t.Fatalf("expected empty key to be rejected")
	}
	if _, err := ParseECDSAP256PublicKey(make([]byte, 1025)); err == nil {
		t.Fatalf("expected oversized key to be rejected")
	}
	if _, err := ParseECDSAP256PublicKey([]byte("not-der")); err == nil {
		t.Fatalf("expected malformed DER key to be rejected")
	}
}

func TestCanonicalPairPayload(t *testing.T) {
	got := CanonicalPairPayload("kid-pixel", "AABBCC", 1700000000123, "DDEEFF")
	want := []byte("pair-v1\nkid-pixel\naabbcc\n1700000000123\nddeeff")
	if !bytes.Equal(got, want) {
		t.Fatalf("CanonicalPairPayload = %q, want %q", got, want)
	}

	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate P-256 key: %v", err)
	}
	digest := sha256.Sum256(got)
	sig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatalf("sign pair payload: %v", err)
	}
	if !VerifySignature(&priv.PublicKey, got, sig) {
		t.Fatalf("expected CanonicalPairPayload signature to verify")
	}
	mutated := CanonicalPairPayload("kid-pixel", "AABBCC", 1700000000124, "DDEEFF")
	if VerifySignature(&priv.PublicKey, mutated, sig) {
		t.Fatalf("expected mutated pair payload to fail verification")
	}
}

func TestVerifySignatureEdgeCases(t *testing.T) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate P-256 key: %v", err)
	}
	otherPriv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate second P-256 key: %v", err)
	}

	payload := []byte("sample-payload")
	digest := sha256.Sum256(payload)
	validSig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatalf("sign payload: %v", err)
	}

	cases := []struct {
		name    string
		pub     *ecdsa.PublicKey
		payload []byte
		sig     []byte
		want    bool
	}{
		{name: "nil public key", pub: nil, payload: payload, sig: validSig, want: false},
		{name: "nil signature", pub: &priv.PublicKey, payload: payload, sig: nil, want: false},
		{name: "empty signature", pub: &priv.PublicKey, payload: payload, sig: []byte{}, want: false},
		{name: "malformed signature", pub: &priv.PublicKey, payload: payload, sig: []byte{0x30, 0x00, 0xff}, want: false},
		{name: "oversized signature", pub: &priv.PublicKey, payload: payload, sig: bytes.Repeat([]byte{0x01}, 257), want: false},
		{name: "wrong public key", pub: &otherPriv.PublicKey, payload: payload, sig: validSig, want: false},
		{name: "valid signature", pub: &priv.PublicKey, payload: payload, sig: validSig, want: true},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := VerifySignature(tc.pub, tc.payload, tc.sig); got != tc.want {
				t.Fatalf("VerifySignature(%s) = %v, want %v", tc.name, got, tc.want)
			}
		})
	}

	// Verify that large payloads hash cleanly and still reject mutations.
	largePayload := bytes.Repeat([]byte("a"), 256*1024)
	largeDigest := sha256.Sum256(largePayload)
	largeSig, err := ecdsa.SignASN1(rand.Reader, priv, largeDigest[:])
	if err != nil {
		t.Fatalf("sign large payload: %v", err)
	}
	if !VerifySignature(&priv.PublicKey, largePayload, largeSig) {
		t.Fatalf("expected large payload signature to verify")
	}
	largePayload[len(largePayload)-1] = 'b'
	if VerifySignature(&priv.PublicKey, largePayload, largeSig) {
		t.Fatalf("expected mutated large payload to fail verification")
	}
}
