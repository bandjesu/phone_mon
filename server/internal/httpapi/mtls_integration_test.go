package httpapi_test

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"phone_mon/server/internal/aggregate"
	"phone_mon/server/internal/httpapi"
	"phone_mon/server/internal/model"
	"phone_mon/server/internal/storage"
	"phone_mon/server/internal/web"
)

// TestMtlsReverseProxyIntegration verifies the full production topology:
// 1. A reverse proxy terminates TLS with RequireAndVerifyClientCert.
// 2. The proxy exposes ONLY /ingest/v1/ publicly and forwards X-Client-Cert-CN.
// 3. Clients without a valid client certificate are rejected at TLS handshake.
// 4. Authenticated clients cannot access the private dashboard (/) through the public proxy.
// 5. Private LAN requests reach / and /api/v1/timeline and see ingested data.
func TestMtlsReverseProxyIntegration(t *testing.T) {
	caCert, caKey := generateCA(t)
	serverTLSCert := generateLeaf(t, caCert, caKey, "localhost", []net.IP{net.ParseIP("127.0.0.1")}, true)
	clientTLSCert := generateLeaf(t, caCert, caKey, "kid-xiaomi-13", nil, false)

	caPool := x509.NewCertPool()
	caPool.AddCert(caCert)

	// Start backend PhoneMon server.
	store, err := storage.OpenSQLite(filepath.Join(t.TempDir(), "mtls.db"))
	if err != nil {
		t.Fatalf("open sqlite: %v", err)
	}
	defer func() {
		if err := store.Close(); err != nil {
			t.Errorf("close sqlite: %v", err)
		}
	}()

	backend := httptest.NewServer(httpapi.NewHandler(httpapi.Config{
		Store:             store,
		StaticFS:          web.StaticFS(),
		IngestPrefix:      "/ingest/v1",
		ClientCertHeader:  "X-Client-Cert-CN",
		RequireCertHeader: true,
		Now:               func() time.Time { return time.UnixMilli(1700000300000) },
	}))
	defer backend.Close()

	backendURL, err := url.Parse(backend.URL)
	if err != nil {
		t.Fatalf("parse backend URL: %v", err)
	}
	proxy := httputil.NewSingleHostReverseProxy(backendURL)

	// Public mTLS reverse proxy exposing ONLY /ingest/v1/.
	publicProxy := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.HasPrefix(r.URL.Path, "/ingest/v1/") {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		if r.TLS == nil || len(r.TLS.PeerCertificates) == 0 {
			http.Error(w, "client cert required", http.StatusUnauthorized)
			return
		}
		r.Header.Set("X-Client-Cert-CN", r.TLS.PeerCertificates[0].Subject.CommonName)
		proxy.ServeHTTP(w, r)
	}))
	publicProxy.TLS = &tls.Config{
		Certificates: []tls.Certificate{serverTLSCert},
		ClientCAs:    caPool,
		ClientAuth:   tls.RequireAndVerifyClientCert,
		MinVersion:   tls.VersionTLS12,
	}
	publicProxy.StartTLS()
	defer publicProxy.Close()

	// Client WITH valid mTLS certificate.
	mtlsClient := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{
				RootCAs:      caPool,
				Certificates: []tls.Certificate{clientTLSCert},
				MinVersion:   tls.VersionTLS12,
			},
		},
	}

	// Client WITHOUT client certificate.
	unauthClient := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{
				RootCAs:    caPool,
				MinVersion: tls.VersionTLS12,
			},
		},
	}

	// 1. Unauthenticated client must fail TLS handshake.
	if _, err := unauthClient.Get(publicProxy.URL + "/ingest/v1/ping"); err == nil {
		t.Fatalf("expected TLS handshake error for client without certificate")
	}

	// 2. Authenticated client succeeds on /ingest/v1/ping and receives its CN.
	resp, err := mtlsClient.Get(publicProxy.URL + "/ingest/v1/ping")
	if err != nil {
		t.Fatalf("mTLS ping failed: %v", err)
	}
	defer func() {
		if err := resp.Body.Close(); err != nil {
			t.Errorf("close ping response body: %v", err)
		}
	}()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on mTLS ping, got %d", resp.StatusCode)
	}
	var pingBody map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&pingBody); err != nil {
		t.Fatalf("decode ping: %v", err)
	}
	if pingBody["client_cert_cn"] != "kid-xiaomi-13" {
		t.Fatalf("expected client_cert_cn=kid-xiaomi-13, got %q", pingBody["client_cert_cn"])
	}

	// 3. Authenticated client is blocked from accessing dashboard (/) via public proxy.
	dashResp, err := mtlsClient.Get(publicProxy.URL + "/")
	if err != nil {
		t.Fatalf("dashboard request failed: %v", err)
	}
	if err := dashResp.Body.Close(); err != nil {
		t.Errorf("close dashboard response body: %v", err)
	}
	if dashResp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 on public dashboard path, got %d", dashResp.StatusCode)
	}

	// 4. Authenticated client uploads report with PiP + locked media.
	const base int64 = 1700000000000
	batch := model.ReportBatch{
		BatchID:     "mtls-batch-1",
		DeviceID:    "xiaomi-kid",
		DeviceLabel: "Kid Xiaomi",
		SentAtMs:    base + 300000,
		PipSessions: []model.PipSession{
			{
				ID: "p-mtls", PipPackage: "com.netflix.mediaclient", PipAppLabel: "Netflix",
				UnderPackage: "com.whatsapp", UnderAppLabel: "WhatsApp",
				StartMs: base, EndMs: base + 120000, Source: "accessibility",
			},
		},
		MediaSessions: []model.MediaSession{
			{
				ID: "m-mtls", PackageName: "com.spotify.music", AppLabel: "Spotify",
				StartMs: base + 120000, EndMs: base + 300000,
				ScreenState: "locked", AudioOutput: "earphones_wired",
			},
		},
	}
	raw, err := json.Marshal(batch)
	if err != nil {
		t.Fatalf("marshal batch: %v", err)
	}
	repResp, err := mtlsClient.Post(publicProxy.URL+"/ingest/v1/report", "application/json", bytes.NewReader(raw))
	if err != nil {
		t.Fatalf("mTLS report failed: %v", err)
	}
	if err := repResp.Body.Close(); err != nil {
		t.Errorf("close report response body: %v", err)
	}
	if repResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on mTLS report, got %d", repResp.StatusCode)
	}

	// 5. Private LAN access to backend sees dashboard and timeline data.
	lanDash, err := http.Get(backend.URL + "/")
	if err != nil {
		t.Fatalf("LAN dashboard failed: %v", err)
	}
	if err := lanDash.Body.Close(); err != nil {
		t.Errorf("close LAN dashboard response body: %v", err)
	}
	if lanDash.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on LAN dashboard, got %d", lanDash.StatusCode)
	}

	tlResp, err := http.Get(backend.URL + "/api/v1/timeline?device_id=xiaomi-kid&start_ms=1700000000000&end_ms=1700000300000&bucket_minutes=5")
	if err != nil {
		t.Fatalf("LAN timeline failed: %v", err)
	}
	defer func() {
		if err := tlResp.Body.Close(); err != nil {
			t.Errorf("close timeline response body: %v", err)
		}
	}()
	var tl aggregate.TimelineSummary
	if err := json.NewDecoder(tlResp.Body).Decode(&tl); err != nil {
		t.Fatalf("decode timeline: %v", err)
	}
	if tl.TotalPipMs != 120000 || tl.TotalLockedMediaMs != 180000 {
		t.Fatalf("unexpected timeline totals: pip=%d locked=%d", tl.TotalPipMs, tl.TotalLockedMediaMs)
	}
}

func generateCA(t *testing.T) (*x509.Certificate, *ecdsa.PrivateKey) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate CA key: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "PhoneMon Test CA"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("create CA cert: %v", err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatalf("parse CA cert: %v", err)
	}
	return cert, key
}

func generateLeaf(
	t *testing.T,
	caCert *x509.Certificate,
	caKey *ecdsa.PrivateKey,
	cn string,
	ips []net.IP,
	isServer bool,
) tls.Certificate {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate leaf key: %v", err)
	}
	extUsage := []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth}
	if isServer {
		extUsage = []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()),
		Subject:      pkix.Name{CommonName: cn},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  extUsage,
		IPAddresses:  ips,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, caCert, &key.PublicKey, caKey)
	if err != nil {
		t.Fatalf("create leaf cert: %v", err)
	}
	return tls.Certificate{
		Certificate: [][]byte{der, caCert.Raw},
		PrivateKey:  key,
	}
}
