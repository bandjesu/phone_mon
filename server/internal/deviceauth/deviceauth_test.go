package deviceauth

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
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

func TestGenerateAndParseECDSAP256KeyPair(t *testing.T) {
	privDER1, pubDER1, err := GenerateECDSAP256KeyPair()
	if err != nil {
		t.Fatalf("GenerateECDSAP256KeyPair first: %v", err)
	}
	privDER2, pubDER2, err := GenerateECDSAP256KeyPair()
	if err != nil {
		t.Fatalf("GenerateECDSAP256KeyPair second: %v", err)
	}
	if bytes.Equal(privDER1, privDER2) || bytes.Equal(pubDER1, pubDER2) {
		t.Fatalf("expected distinct key pairs")
	}

	priv, err := ParseECDSAP256PrivateKey(privDER1)
	if err != nil {
		t.Fatalf("ParseECDSAP256PrivateKey: %v", err)
	}
	pub, err := ParseECDSAP256PublicKey(pubDER1)
	if err != nil {
		t.Fatalf("ParseECDSAP256PublicKey: %v", err)
	}
	if !priv.PublicKey.Equal(pub) {
		t.Fatalf("parsed private key does not match parsed public key")
	}
}

func TestParseECDSAP256PrivateKeyRejectsInvalidKeys(t *testing.T) {
	p384, err := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	if err != nil {
		t.Fatalf("generate P-384 key: %v", err)
	}
	p384DER, err := x509.MarshalPKCS8PrivateKey(p384)
	if err != nil {
		t.Fatalf("marshal P-384 PKCS#8: %v", err)
	}

	rsaKey, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("generate RSA key: %v", err)
	}
	rsaDER, err := x509.MarshalPKCS8PrivateKey(rsaKey)
	if err != nil {
		t.Fatalf("marshal RSA PKCS#8: %v", err)
	}

	cases := []struct {
		name string
		der  []byte
	}{
		{name: "nil input", der: nil},
		{name: "empty input", der: []byte{}},
		{name: "malformed DER", der: []byte("not-a-pkcs8-key")},
		{name: "RSA key", der: rsaDER},
		{name: "P-384 key", der: p384DER},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := ParseECDSAP256PrivateKey(tc.der); err == nil {
				t.Fatalf("ParseECDSAP256PrivateKey(%s) = nil error, want error", tc.name)
			}
		})
	}
}

func TestGenerateUnlockNonce(t *testing.T) {
	n1, err := GenerateUnlockNonce()
	if err != nil {
		t.Fatalf("GenerateUnlockNonce first: %v", err)
	}
	n2, err := GenerateUnlockNonce()
	if err != nil {
		t.Fatalf("GenerateUnlockNonce second: %v", err)
	}
	if n1 == n2 {
		t.Fatalf("expected distinct nonces, got %q", n1)
	}
	raw, err := base64.RawURLEncoding.DecodeString(n1)
	if err != nil {
		t.Fatalf("decode base64url nonce: %v", err)
	}
	if len(raw) != 16 {
		t.Fatalf("decoded nonce length = %d, want 16", len(raw))
	}
}

func TestCanonicalUnlockPayloadAndSignPayload(t *testing.T) {
	got := CanonicalUnlockPayload("  kid-pixel \n", 1700000000456, " nonce-abc \t")
	want := []byte("unlock-v1\nkid-pixel\n1700000000456\nnonce-abc")
	if !bytes.Equal(got, want) {
		t.Fatalf("CanonicalUnlockPayload = %q, want %q", got, want)
	}

	if _, err := SignPayload(nil, got); err == nil {
		t.Fatalf("SignPayload(nil) = nil error, want error")
	}

	privDER, pubDER, err := GenerateECDSAP256KeyPair()
	if err != nil {
		t.Fatalf("GenerateECDSAP256KeyPair: %v", err)
	}
	priv, err := ParseECDSAP256PrivateKey(privDER)
	if err != nil {
		t.Fatalf("ParseECDSAP256PrivateKey: %v", err)
	}
	pub, err := ParseECDSAP256PublicKey(pubDER)
	if err != nil {
		t.Fatalf("ParseECDSAP256PublicKey: %v", err)
	}

	sig, err := SignPayload(priv, got)
	if err != nil {
		t.Fatalf("SignPayload: %v", err)
	}
	if !VerifySignature(pub, got, sig) {
		t.Fatalf("VerifySignature failed for SignPayload output")
	}
	tampered := CanonicalUnlockPayload("kid-pixel", 1700000000457, "nonce-abc")
	if VerifySignature(pub, tampered, sig) {
		t.Fatalf("VerifySignature accepted tampered unlock payload")
	}
}
