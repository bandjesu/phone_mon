package httpapi_test

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"math"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"phone_mon/server/internal/deviceauth"
	"phone_mon/server/internal/httpapi"
	"phone_mon/server/internal/model"
	"phone_mon/server/internal/storage"
)

func TestCryptographicPairingAndAntiTamperEnforcement(t *testing.T) {
	store, err := storage.OpenSQLite(filepath.Join(t.TempDir(), "pair.db"))
	if err != nil {
		t.Fatalf("open sqlite: %v", err)
	}
	defer func() {
		if err := store.Close(); err != nil {
			t.Errorf("close store: %v", err)
		}
	}()

	nowMs := int64(1700000000000)
	h := httpapi.NewHandler(httpapi.Config{
		Store:             store,
		IngestPrefix:      "/ingest/v1",
		ClientCertHeader:  "X-Client-Cert-CN",
		RequireCertHeader: true,
		RequireDeviceSig:  true,
		Now:               func() time.Time { return time.UnixMilli(nowMs) },
	})

	startPairing := func(deviceID string) string {
		raw, err := json.Marshal(map[string]string{"device_id": deviceID})
		if err != nil {
			t.Fatalf("marshal start pairing: %v", err)
		}
		req := httptest.NewRequest(http.MethodPost, "/api/v1/pairing/start", bytes.NewReader(raw))
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("start pairing failed: %d %s", rec.Code, rec.Body.String())
		}
		var out struct {
			PairingToken string `json:"pairing_token"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
			t.Fatalf("decode pairing token: %v", err)
		}
		return out.PairingToken
	}

	genKey := func() (*ecdsa.PrivateKey, []byte) {
		priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatalf("generate ECDSA P-256 key: %v", err)
		}
		spki, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
		if err != nil {
			t.Fatalf("marshal SPKI: %v", err)
		}
		return priv, spki
	}

	sign := func(priv *ecdsa.PrivateKey, payload []byte) string {
		digest := sha256.Sum256(payload)
		sig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
		if err != nil {
			t.Fatalf("sign: %v", err)
		}
		return base64.StdEncoding.EncodeToString(sig)
	}

	pairWith := func(token, deviceID, certCN string, priv *ecdsa.PrivateKey, spki []byte) *httptest.ResponseRecorder {
		tokHash := deviceauth.HashToken(token)
		spkiHash := deviceauth.SHA256Hex(spki)
		canonical := deviceauth.CanonicalPairPayload(deviceID, tokHash, nowMs, spkiHash)
		body, err := json.Marshal(model.PairRequest{
			PairingToken:     token,
			DeviceID:         deviceID,
			DeviceLabel:      "Kid Pixel",
			PublicKeySPKIB64: base64.StdEncoding.EncodeToString(spki),
			HardwareBacked:   true,
			TimestampMs:      nowMs,
			SignatureB64:     sign(priv, canonical),
		})
		if err != nil {
			t.Fatalf("marshal pair request: %v", err)
		}
		req := httptest.NewRequest(http.MethodPost, "/ingest/v1/pair", bytes.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Client-Cert-CN", certCN)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}

	sendSignedReport := func(batch model.ReportBatch, certCN string, priv *ecdsa.PrivateKey, tsMs int64, seq uint64, tamperBody bool) *httptest.ResponseRecorder {
		raw, err := json.Marshal(batch)
		if err != nil {
			t.Fatalf("marshal batch: %v", err)
		}
		canonical := deviceauth.CanonicalRequestPayload("POST", "/ingest/v1/report", batch.DeviceID, tsMs, seq, deviceauth.SHA256Hex(raw))
		sigB64 := sign(priv, canonical)
		wireBody := raw
		if tamperBody {
			wireBody = append(append([]byte{}, raw...), ' ')
		}
		req := httptest.NewRequest(http.MethodPost, "/ingest/v1/report", bytes.NewReader(wireBody))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Client-Cert-CN", certCN)
		req.Header.Set("X-PhoneMon-Device-Id", batch.DeviceID)
		req.Header.Set("X-PhoneMon-Timestamp", strconv.FormatInt(tsMs, 10))
		req.Header.Set("X-PhoneMon-Seq", strconv.FormatUint(seq, 10))
		req.Header.Set("X-PhoneMon-Signature", sigB64)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}

	realPriv, realSPKI := genKey()
	fakePriv, fakeSPKI := genKey()

	// 1. Unsigned report must fail with 401 when RequireDeviceSig is true.
	unsignedRaw, err := json.Marshal(model.ReportBatch{BatchID: "u1", DeviceID: "kid-pixel", SentAtMs: nowMs})
	if err != nil {
		t.Fatalf("marshal unsigned: %v", err)
	}
	uReq := httptest.NewRequest(http.MethodPost, "/ingest/v1/report", bytes.NewReader(unsignedRaw))
	uReq.Header.Set("X-Client-Cert-CN", "kid-pixel-cn")
	uRec := httptest.NewRecorder()
	h.ServeHTTP(uRec, uReq)
	if uRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unsigned report, got %d", uRec.Code)
	}

	// 2. Pair legitimate hardware key with one-time token.
	token1 := startPairing("kid-pixel")
	if rec := pairWith(token1, "kid-pixel", "kid-pixel-cn", realPriv, realSPKI); rec.Code != http.StatusOK {
		t.Fatalf("expected 200 on pairing, got %d: %s", rec.Code, rec.Body.String())
	}

	// 3. Reusing the consumed token fails with 401.
	if rec := pairWith(token1, "other-dev", "other-cn", fakePriv, fakeSPKI); rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 reusing token, got %d", rec.Code)
	}

	// 4. Attempting to re-pair an already paired device fails with 409 even with a new token.
	token2 := startPairing("kid-pixel")
	if rec := pairWith(token2, "kid-pixel", "kid-pixel-cn", fakePriv, fakeSPKI); rec.Code != http.StatusConflict {
		t.Fatalf("expected 409 re-pairing already paired device, got %d: %s", rec.Code, rec.Body.String())
	}

	// 5. Valid signed report (seq=1) succeeds.
	b1 := model.ReportBatch{BatchID: "b1", DeviceID: "kid-pixel", SentAtMs: nowMs}
	if rec := sendSignedReport(b1, "kid-pixel-cn", realPriv, nowMs, 1, false); rec.Code != http.StatusOK {
		t.Fatalf("expected 200 on valid signed report, got %d: %s", rec.Code, rec.Body.String())
	}

	// 6. Replaying seq=1 fails with 409 Conflict.
	b2 := model.ReportBatch{BatchID: "b2", DeviceID: "kid-pixel", SentAtMs: nowMs}
	if rec := sendSignedReport(b2, "kid-pixel-cn", realPriv, nowMs, 1, false); rec.Code != http.StatusConflict ||
		!strings.Contains(rec.Body.String(), "request sequence number repeats or decreases") {
		t.Fatalf("expected 409 sequence replay error, got %d: %s", rec.Code, rec.Body.String())
	}

	// 7. Fake alternate app with different ECDSA key fails with 401.
	if rec := sendSignedReport(b2, "kid-pixel-cn", fakePriv, nowMs, 2, false); rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for alternate-app forged signature, got %d: %s", rec.Code, rec.Body.String())
	}

	// 8. 1-byte body tampering after signing fails with 401.
	if rec := sendSignedReport(b2, "kid-pixel-cn", realPriv, nowMs, 2, true); rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for tampered body, got %d: %s", rec.Code, rec.Body.String())
	}

	// 9. Stale timestamp (>10m skew) fails with 401.
	if rec := sendSignedReport(b2, "kid-pixel-cn", realPriv, nowMs-(11*60*1000), 2, false); rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for stale timestamp, got %d: %s", rec.Code, rec.Body.String())
	}

	// 10. Signed ping returns paired_verified=true.
	pingCanonical := deviceauth.CanonicalRequestPayload("GET", "/ingest/v1/ping", "kid-pixel", nowMs, 2, deviceauth.SHA256Hex(nil))
	pingReq := httptest.NewRequest(http.MethodGet, "/ingest/v1/ping?device_id=kid-pixel", nil)
	pingReq.Header.Set("X-Client-Cert-CN", "kid-pixel-cn")
	pingReq.Header.Set("X-PhoneMon-Device-Id", "kid-pixel")
	pingReq.Header.Set("X-PhoneMon-Timestamp", strconv.FormatInt(nowMs, 10))
	pingReq.Header.Set("X-PhoneMon-Seq", "2")
	pingReq.Header.Set("X-PhoneMon-Signature", sign(realPriv, pingCanonical))
	pingRec := httptest.NewRecorder()
	h.ServeHTTP(pingRec, pingReq)
	if pingRec.Code != http.StatusOK || !bytes.Contains(pingRec.Body.Bytes(), []byte(`"paired_verified":true`)) {
		t.Fatalf("expected 200 paired_verified=true on signed ping, got %d: %s", pingRec.Code, pingRec.Body.String())
	}

	// 11. Tamper events API exposes the recorded forgery and replay alerts.
	tamperReq := httptest.NewRequest(http.MethodGet, "/api/v1/tamper", nil)
	tamperRec := httptest.NewRecorder()
	h.ServeHTTP(tamperRec, tamperReq)
	if tamperRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on /api/v1/tamper, got %d", tamperRec.Code)
	}
	var tamperResp struct {
		Events []model.TamperEvent `json:"events"`
	}
	if err := json.Unmarshal(tamperRec.Body.Bytes(), &tamperResp); err != nil {
		t.Fatalf("decode tamper events: %v", err)
	}
	if len(tamperResp.Events) < 4 {
		t.Fatalf("expected at least 4 recorded tamper events, got %d", len(tamperResp.Events))
	}

	// 12. Parent unpairs device and re-pairing with token2 now succeeds.
	unpairReq := httptest.NewRequest(http.MethodDelete, "/api/v1/devices/pairing?device_id=kid-pixel", nil)
	unpairRec := httptest.NewRecorder()
	h.ServeHTTP(unpairRec, unpairReq)
	if unpairRec.Code != http.StatusOK {
		t.Fatalf("expected 200 unpairing device, got %d: %s", unpairRec.Code, unpairRec.Body.String())
	}
	if rec := pairWith(token2, "kid-pixel", "kid-pixel-cn", fakePriv, fakeSPKI); rec.Code != http.StatusOK {
		t.Fatalf("expected 200 re-pairing after explicit unpair, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestMixedModeSignatureEnforcement(t *testing.T) {
	store := openTestStore(t)
	nowMs := int64(1700000000000)

	h := httpapi.NewHandler(httpapi.Config{
		Store:             store,
		IngestPrefix:      "/ingest/v1",
		ClientCertHeader:  "X-Client-Cert-CN",
		RequireCertHeader: true,
		RequireDeviceSig:  false,
		Now:               func() time.Time { return time.UnixMilli(nowMs) },
	})

	postUnsigned := func(batchID, deviceID, certCN string) *httptest.ResponseRecorder {
		raw, err := json.Marshal(model.ReportBatch{
			BatchID:  batchID,
			DeviceID: deviceID,
			SentAtMs: nowMs,
		})
		if err != nil {
			t.Fatalf("marshal batch: %v", err)
		}
		req := httptest.NewRequest(http.MethodPost, "/ingest/v1/report", bytes.NewReader(raw))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Client-Cert-CN", certCN)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}

	// Unpaired device is accepted unsigned when RequireDeviceSig is false.
	if rec := postUnsigned("u-1", "unpaired-dev", "unpaired-cn"); rec.Code != http.StatusOK {
		t.Fatalf("expected 200 for unpaired device in mixed mode, got %d: %s", rec.Code, rec.Body.String())
	}

	// Pair a second device.
	startReq := httptest.NewRequest(http.MethodPost, "/api/v1/pairing/start", strings.NewReader(`{"device_id":"paired-dev"}`))
	startReq.Header.Set("Content-Type", "application/json")
	startRec := httptest.NewRecorder()
	h.ServeHTTP(startRec, startReq)
	if startRec.Code != http.StatusOK {
		t.Fatalf("start pairing failed: %d %s", startRec.Code, startRec.Body.String())
	}
	var tokenOut struct {
		PairingToken string `json:"pairing_token"`
	}
	if err := json.Unmarshal(startRec.Body.Bytes(), &tokenOut); err != nil {
		t.Fatalf("decode pairing token: %v", err)
	}

	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate key: %v", err)
	}
	spki, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		t.Fatalf("marshal spki: %v", err)
	}
	canonical := deviceauth.CanonicalPairPayload("paired-dev", deviceauth.HashToken(tokenOut.PairingToken), nowMs, deviceauth.SHA256Hex(spki))
	digest := sha256.Sum256(canonical)
	sig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatalf("sign pair payload: %v", err)
	}
	pairBody, err := json.Marshal(model.PairRequest{
		PairingToken:     tokenOut.PairingToken,
		DeviceID:         "paired-dev",
		PublicKeySPKIB64: base64.StdEncoding.EncodeToString(spki),
		TimestampMs:      nowMs,
		SignatureB64:     base64.StdEncoding.EncodeToString(sig),
	})
	if err != nil {
		t.Fatalf("marshal pair request: %v", err)
	}
	pairReq := httptest.NewRequest(http.MethodPost, "/ingest/v1/pair", bytes.NewReader(pairBody))
	pairReq.Header.Set("Content-Type", "application/json")
	pairReq.Header.Set("X-Client-Cert-CN", "paired-cn")
	pairRec := httptest.NewRecorder()
	h.ServeHTTP(pairRec, pairReq)
	if pairRec.Code != http.StatusOK {
		t.Fatalf("pair device failed: %d %s", pairRec.Code, pairRec.Body.String())
	}

	// Already-paired device must be rejected unsigned with 401 even when RequireDeviceSig is false.
	if rec := postUnsigned("p-1", "paired-dev", "paired-cn"); rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unsigned report from paired device, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestMixedModeFailsClosedOnDeviceKeyLookupError(t *testing.T) {
	store := openTestStore(t)
	nowMs := int64(1700000000000)

	h := httpapi.NewHandler(httpapi.Config{
		Store:             store,
		IngestPrefix:      "/ingest/v1",
		ClientCertHeader:  "X-Client-Cert-CN",
		RequireCertHeader: true,
		RequireDeviceSig:  false,
		Now:               func() time.Time { return time.UnixMilli(nowMs) },
	})

	// Close the store so GetDeviceKey returns a non-ErrNotFound database error.
	if err := store.Close(); err != nil {
		t.Fatalf("close store: %v", err)
	}

	raw, err := json.Marshal(model.ReportBatch{
		BatchID:  "err-1",
		DeviceID: "any-dev",
		SentAtMs: nowMs,
	})
	if err != nil {
		t.Fatalf("marshal batch: %v", err)
	}
	req := httptest.NewRequest(http.MethodPost, "/ingest/v1/report", bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Client-Cert-CN", "any-cn")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on device key lookup failure, got %d: %s", rec.Code, rec.Body.String())
	}
}

func TestClockSkewRejectsExtremeTimestamps(t *testing.T) {
	store := openTestStore(t)
	nowMs := int64(1700000000000)

	h := httpapi.NewHandler(httpapi.Config{
		Store:             store,
		IngestPrefix:      "/ingest/v1",
		ClientCertHeader:  "X-Client-Cert-CN",
		RequireCertHeader: true,
		RequireDeviceSig:  true,
		Now:               func() time.Time { return time.UnixMilli(nowMs) },
	})

	extremeTimestamps := []int64{
		math.MinInt64,
		nowMs + math.MinInt64,
		-1,
		0,
		math.MaxInt64,
	}

	for _, ts := range extremeTimestamps {
		// Pairing endpoint rejects extreme timestamp with 401.
		pairBody, err := json.Marshal(model.PairRequest{
			PairingToken:     "tok-test",
			DeviceID:         "skew-dev",
			PublicKeySPKIB64: "AAAA",
			TimestampMs:      ts,
			SignatureB64:     "AAAA",
		})
		if err != nil {
			t.Fatalf("marshal pair request: %v", err)
		}
		pReq := httptest.NewRequest(http.MethodPost, "/ingest/v1/pair", bytes.NewReader(pairBody))
		pReq.Header.Set("Content-Type", "application/json")
		pReq.Header.Set("X-Client-Cert-CN", "skew-cn")
		pRec := httptest.NewRecorder()
		h.ServeHTTP(pRec, pReq)
		if pRec.Code != http.StatusUnauthorized {
			t.Fatalf("pair ts=%d: expected 401, got %d: %s", ts, pRec.Code, pRec.Body.String())
		}

		// Signed report endpoint rejects extreme timestamp with 401.
		repBody, err := json.Marshal(model.ReportBatch{
			BatchID:  "b-skew",
			DeviceID: "skew-dev",
			SentAtMs: nowMs,
		})
		if err != nil {
			t.Fatalf("marshal report batch: %v", err)
		}
		rReq := httptest.NewRequest(http.MethodPost, "/ingest/v1/report", bytes.NewReader(repBody))
		rReq.Header.Set("Content-Type", "application/json")
		rReq.Header.Set("X-Client-Cert-CN", "skew-cn")
		rReq.Header.Set("X-PhoneMon-Device-Id", "skew-dev")
		rReq.Header.Set("X-PhoneMon-Timestamp", strconv.FormatInt(ts, 10))
		rReq.Header.Set("X-PhoneMon-Seq", "1")
		rReq.Header.Set("X-PhoneMon-Signature", "AAAA")
		rRec := httptest.NewRecorder()
		h.ServeHTTP(rRec, rReq)
		if rRec.Code != http.StatusUnauthorized {
			t.Fatalf("report ts=%d: expected 401, got %d: %s", ts, rRec.Code, rRec.Body.String())
		}
	}
}

func TestUnlockQrGenerationAndIntegrityAlerts(t *testing.T) {
	store := openTestStore(t)
	nowMs := int64(1700000000000)

	h := httpapi.NewHandler(httpapi.Config{
		Store:             store,
		IngestPrefix:      "/ingest/v1",
		ClientCertHeader:  "X-Client-Cert-CN",
		RequireCertHeader: true,
		RequireDeviceSig:  true,
		Now:               func() time.Time { return time.UnixMilli(nowMs) },
	})

	// 1. Start pairing and complete pairing; verify unlock_public_key_spki_b64 is returned.
	startReq := httptest.NewRequest(http.MethodPost, "/api/v1/pairing/start", bytes.NewReader([]byte(`{"device_id":"kid-lock"}`)))
	startReq.Header.Set("Content-Type", "application/json")
	startRec := httptest.NewRecorder()
	h.ServeHTTP(startRec, startReq)
	if startRec.Code != http.StatusOK {
		t.Fatalf("pairing start failed: %d %s", startRec.Code, startRec.Body.String())
	}
	var startResp struct {
		PairingToken string `json:"pairing_token"`
	}
	if err := json.Unmarshal(startRec.Body.Bytes(), &startResp); err != nil {
		t.Fatalf("unmarshal start resp: %v", err)
	}

	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate device key: %v", err)
	}
	spkiDER, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		t.Fatalf("marshal device spki: %v", err)
	}
	tokenHash := deviceauth.HashToken(startResp.PairingToken)
	spkiHash := deviceauth.SHA256Hex(spkiDER)
	pairSig, err := deviceauth.SignPayload(priv, deviceauth.CanonicalPairPayload("kid-lock", tokenHash, nowMs, spkiHash))
	if err != nil {
		t.Fatalf("sign pair payload: %v", err)
	}
	pairBody, err := json.Marshal(model.PairRequest{
		PairingToken:     startResp.PairingToken,
		DeviceID:         "kid-lock",
		DeviceLabel:      "Kid Pixel",
		PublicKeySPKIB64: base64.StdEncoding.EncodeToString(spkiDER),
		HardwareBacked:   true,
		TimestampMs:      nowMs,
		SignatureB64:     base64.StdEncoding.EncodeToString(pairSig),
	})
	if err != nil {
		t.Fatalf("marshal pair: %v", err)
	}
	pairReq := httptest.NewRequest(http.MethodPost, "/ingest/v1/pair", bytes.NewReader(pairBody))
	pairReq.Header.Set("Content-Type", "application/json")
	pairReq.Header.Set("X-Client-Cert-CN", "kid-cn")
	pairRec := httptest.NewRecorder()
	h.ServeHTTP(pairRec, pairReq)
	if pairRec.Code != http.StatusOK {
		t.Fatalf("pair failed: %d %s", pairRec.Code, pairRec.Body.String())
	}
	var pairResp struct {
		UnlockPublicKeySPKIB64 string `json:"unlock_public_key_spki_b64"`
	}
	if err := json.Unmarshal(pairRec.Body.Bytes(), &pairResp); err != nil {
		t.Fatalf("unmarshal pair resp: %v", err)
	}
	if pairResp.UnlockPublicKeySPKIB64 == "" {
		t.Fatalf("expected unlock_public_key_spki_b64 in pair response")
	}

	// 2. Generate a 3-minute unlock QR code and verify its signature against the paired unlock public key.
	unlockReq := httptest.NewRequest(http.MethodPost, "/api/v1/unlock/start", bytes.NewReader([]byte(`{"device_id":"kid-lock"}`)))
	unlockReq.Header.Set("Content-Type", "application/json")
	unlockRec := httptest.NewRecorder()
	h.ServeHTTP(unlockRec, unlockReq)
	if unlockRec.Code != http.StatusOK {
		t.Fatalf("unlock start failed: %d %s", unlockRec.Code, unlockRec.Body.String())
	}
	var unlockResp struct {
		DeviceID      string `json:"device_id"`
		IssuedAtMs    int64  `json:"issued_at_ms"`
		ExpiresAtMs   int64  `json:"expires_at_ms"`
		WindowMs      int64  `json:"window_ms"`
		Nonce         string `json:"nonce"`
		SignatureB64u string `json:"signature_b64u"`
		QRURI         string `json:"qr_uri"`
	}
	if err := json.Unmarshal(unlockRec.Body.Bytes(), &unlockResp); err != nil {
		t.Fatalf("unmarshal unlock resp: %v", err)
	}
	if unlockResp.WindowMs != deviceauth.UnlockWindowMs || unlockResp.ExpiresAtMs-unlockResp.IssuedAtMs != 3*60*1000 {
		t.Fatalf("expected 3-minute unlock window, got window=%d delta=%d", unlockResp.WindowMs, unlockResp.ExpiresAtMs-unlockResp.IssuedAtMs)
	}
	unlockPubDER, err := base64.StdEncoding.DecodeString(pairResp.UnlockPublicKeySPKIB64)
	if err != nil {
		t.Fatalf("decode unlock pubkey: %v", err)
	}
	unlockPub, err := deviceauth.ParseECDSAP256PublicKey(unlockPubDER)
	if err != nil {
		t.Fatalf("parse unlock pubkey: %v", err)
	}
	sigDER, err := base64.RawURLEncoding.DecodeString(unlockResp.SignatureB64u)
	if err != nil {
		t.Fatalf("decode unlock sig: %v", err)
	}
	canonicalUnlock := deviceauth.CanonicalUnlockPayload(unlockResp.DeviceID, unlockResp.IssuedAtMs, unlockResp.Nonce)
	if !deviceauth.VerifySignature(unlockPub, canonicalUnlock, sigDER) {
		t.Fatalf("unlock QR signature failed verification")
	}

	// 3. Submit a signed report with integrity_alerts and verify it appears in /api/v1/tamper.
	reportBody, err := json.Marshal(model.ReportBatch{
		BatchID:         "b-integrity-1",
		DeviceID:        "kid-lock",
		DeviceLabel:     "Kid Pixel",
		SentAtMs:        nowMs,
		IntegrityAlerts: []string{"Local database rows do not match the hardware-signed digest."},
	})
	if err != nil {
		t.Fatalf("marshal report: %v", err)
	}
	bodyHash := deviceauth.SHA256Hex(reportBody)
	reqSig, err := deviceauth.SignPayload(priv, deviceauth.CanonicalRequestPayload(http.MethodPost, "/ingest/v1/report", "kid-lock", nowMs, 1, bodyHash))
	if err != nil {
		t.Fatalf("sign report payload: %v", err)
	}
	repReq := httptest.NewRequest(http.MethodPost, "/ingest/v1/report", bytes.NewReader(reportBody))
	repReq.Header.Set("Content-Type", "application/json")
	repReq.Header.Set("X-Client-Cert-CN", "kid-cn")
	repReq.Header.Set("X-PhoneMon-Device-Id", "kid-lock")
	repReq.Header.Set("X-PhoneMon-Timestamp", strconv.FormatInt(nowMs, 10))
	repReq.Header.Set("X-PhoneMon-Seq", "1")
	repReq.Header.Set("X-PhoneMon-Signature", base64.StdEncoding.EncodeToString(reqSig))
	repRec := httptest.NewRecorder()
	h.ServeHTTP(repRec, repReq)
	if repRec.Code != http.StatusOK {
		t.Fatalf("signed report failed: %d %s", repRec.Code, repRec.Body.String())
	}

	tamperRec := httptest.NewRecorder()
	h.ServeHTTP(tamperRec, httptest.NewRequest(http.MethodGet, "/api/v1/tamper", nil))
	if tamperRec.Code != http.StatusOK {
		t.Fatalf("list tamper failed: %d", tamperRec.Code)
	}
	if !bytes.Contains(tamperRec.Body.Bytes(), []byte("db_integrity_tampered")) {
		t.Fatalf("expected db_integrity_tampered event in tamper log, got: %s", tamperRec.Body.String())
	}
}
