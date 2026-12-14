package main

import (
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"
)

func mapGetenv(env map[string]string) func(string) (string, bool) {
	return func(key string) (string, bool) {
		v, ok := env[key]
		return v, ok
	}
}

func TestParseConfigDefaultsFailClosed(t *testing.T) {
	cfg, err := parseConfig(nil, mapGetenv(nil), io.Discard)
	if err != nil {
		t.Fatalf("parseConfig returned error: %v", err)
	}
	if cfg.listenAddr != "127.0.0.1:8080" {
		t.Fatalf("expected default listen 127.0.0.1:8080, got %q", cfg.listenAddr)
	}
	if cfg.dbPath != "./phonemon.db" {
		t.Fatalf("expected default db ./phonemon.db, got %q", cfg.dbPath)
	}
	if cfg.ingestPrefix != "/ingest/v1" {
		t.Fatalf("expected default ingest-prefix /ingest/v1, got %q", cfg.ingestPrefix)
	}
	if cfg.certHeader != "X-Client-Cert-CN" {
		t.Fatalf("expected default cert-header X-Client-Cert-CN, got %q", cfg.certHeader)
	}
	if !cfg.requireCertHeader {
		t.Fatalf("expected require-cert-header to default to true")
	}
}

func TestParseConfigEnvAndFlagPrecedence(t *testing.T) {
	env := map[string]string{
		"PHONEMON_LISTEN":              "127.0.0.1:9090",
		"PHONEMON_DB":                  "/tmp/env.db",
		"PHONEMON_INGEST_PREFIX":       "/env/v1",
		"PHONEMON_CERT_HEADER":         "X-Env-Cert",
		"PHONEMON_REQUIRE_CERT_HEADER": "false",
	}

	cfg, err := parseConfig(nil, mapGetenv(env), io.Discard)
	if err != nil {
		t.Fatalf("parseConfig with env returned error: %v", err)
	}
	if cfg.listenAddr != "127.0.0.1:9090" || cfg.dbPath != "/tmp/env.db" || cfg.ingestPrefix != "/env/v1" || cfg.certHeader != "X-Env-Cert" || cfg.requireCertHeader {
		t.Fatalf("unexpected env config: %+v", cfg)
	}

	cfg, err = parseConfig([]string{
		"-listen", "127.0.0.1:9191",
		"-require-cert-header=true",
	}, mapGetenv(env), io.Discard)
	if err != nil {
		t.Fatalf("parseConfig with flag override returned error: %v", err)
	}
	if cfg.listenAddr != "127.0.0.1:9191" || !cfg.requireCertHeader {
		t.Fatalf("expected flags to override env, got %+v", cfg)
	}
}

func TestParseConfigRejectsInvalidBoolEnv(t *testing.T) {
	for _, bad := range []string{"", "yes", "no", "notabool", "2"} {
		_, err := parseConfig(nil, mapGetenv(map[string]string{
			"PHONEMON_REQUIRE_CERT_HEADER": bad,
		}), io.Discard)
		if err == nil {
			t.Fatalf("expected error for PHONEMON_REQUIRE_CERT_HEADER=%q", bad)
		}
		var uErr usageError
		if !errors.As(err, &uErr) {
			t.Fatalf("expected usageError for %q, got %T: %v", bad, err, err)
		}
	}
}

func TestParseConfigRejectsStrayPositionalArgs(t *testing.T) {
	_, err := parseConfig([]string{"-listen", "127.0.0.1:8080", "extra-arg"}, mapGetenv(nil), io.Discard)
	if err == nil {
		t.Fatalf("expected error for stray positional argument")
	}
	var uErr usageError
	if !errors.As(err, &uErr) {
		t.Fatalf("expected usageError, got %T: %v", err, err)
	}
}

func TestRunGracefulStartupAndShutdown(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "run.db")
	sigCh := make(chan os.Signal, 2)
	readyCh := make(chan string, 1)
	doneCh := make(chan error, 1)

	go func() {
		doneCh <- runWithReady([]string{
			"-listen", "127.0.0.1:0",
			"-db", dbPath,
		}, mapGetenv(nil), sigCh, readyCh)
	}()

	select {
	case addr := <-readyCh:
		conn, err := net.DialTimeout("tcp", addr, time.Second)
		if err != nil {
			t.Fatalf("dial listening server %s: %v", addr, err)
		}
		if cerr := conn.Close(); cerr != nil {
			t.Fatalf("close probe connection: %v", cerr)
		}
	case err := <-doneCh:
		t.Fatalf("runWithReady exited before ready: %v", err)
	case <-time.After(5 * time.Second):
		t.Fatalf("server did not become ready")
	}

	sigCh <- syscall.SIGINT

	select {
	case err := <-doneCh:
		if err != nil {
			t.Fatalf("run returned error on graceful shutdown: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("server did not stop after SIGINT")
	}
}

func TestRunReturnsErrorOnListenFailure(t *testing.T) {
	occupied, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen occupied port: %v", err)
	}
	defer func() {
		if cerr := occupied.Close(); cerr != nil {
			t.Errorf("close occupied listener: %v", cerr)
		}
	}()

	dbPath := filepath.Join(t.TempDir(), "fail.db")
	sigCh := make(chan os.Signal, 1)

	err = run([]string{
		"-listen", occupied.Addr().String(),
		"-db", dbPath,
	}, mapGetenv(nil), sigCh)
	if err == nil {
		t.Fatalf("expected listen error when address is already in use")
	}
}
