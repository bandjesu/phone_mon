// Command phonemon-server runs the PhoneMon ingest API and local dashboard.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"phone_mon/server/internal/httpapi"
	"phone_mon/server/internal/storage"
	"phone_mon/server/internal/web"
)

type usageError struct {
	err error
}

func (e usageError) Error() string {
	return e.err.Error()
}

func (e usageError) Unwrap() error {
	return e.err
}

type serverConfig struct {
	listenAddr        string
	dbPath            string
	ingestPrefix      string
	certHeader        string
	requireCertHeader bool
	requireDeviceSig  bool
}

func main() {
	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM, syscall.SIGHUP)
	defer signal.Stop(sigCh)

	err := run(os.Args[1:], os.LookupEnv, sigCh)
	if err == nil {
		return
	}
	if errors.Is(err, flag.ErrHelp) {
		os.Exit(0)
	}
	var uErr usageError
	if errors.As(err, &uErr) {
		log.Printf("invalid arguments: %v", err)
		os.Exit(2)
	}
	log.Printf("server exited with error: %v", err)
	os.Exit(1)
}

func parseConfig(args []string, getenv func(string) (string, bool), errOut io.Writer) (serverConfig, error) {
	requireDefault, err := envBoolOrDefault(getenv, "PHONEMON_REQUIRE_CERT_HEADER", true)
	if err != nil {
		return serverConfig{}, usageError{err: err}
	}
	requireSigDefault, err := envBoolOrDefault(getenv, "PHONEMON_REQUIRE_DEVICE_SIG", true)
	if err != nil {
		return serverConfig{}, usageError{err: err}
	}

	fs := flag.NewFlagSet("phonemon-server", flag.ContinueOnError)
	fs.SetOutput(errOut)

	var cfg serverConfig
	fs.StringVar(&cfg.listenAddr, "listen", envOrDefault(getenv, "PHONEMON_LISTEN", "127.0.0.1:8080"), "Listen address for HTTP requests")
	fs.StringVar(&cfg.dbPath, "db", envOrDefault(getenv, "PHONEMON_DB", "./phonemon.db"), "Path to the SQLite database file")
	fs.StringVar(&cfg.ingestPrefix, "ingest-prefix", envOrDefault(getenv, "PHONEMON_INGEST_PREFIX", "/ingest/v1"), "URL prefix for report ingest routes")
	fs.StringVar(&cfg.certHeader, "cert-header", envOrDefault(getenv, "PHONEMON_CERT_HEADER", "X-Client-Cert-CN"), "Header name for the client certificate CN or DN")
	fs.BoolVar(&cfg.requireCertHeader, "require-cert-header", requireDefault, "Reject ingest requests that omit the client certificate header")
	fs.BoolVar(&cfg.requireDeviceSig, "require-device-sig", requireSigDefault, "Reject report uploads that lack a valid paired device signature")

	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return serverConfig{}, err
		}
		return serverConfig{}, usageError{err: err}
	}
	if fs.NArg() > 0 {
		return serverConfig{}, usageError{err: fmt.Errorf("unexpected positional arguments: %s", strings.Join(fs.Args(), " "))}
	}
	cfg.listenAddr = strings.TrimSpace(cfg.listenAddr)
	if cfg.listenAddr == "" {
		return serverConfig{}, usageError{err: errors.New("listen address must not be empty")}
	}
	if _, _, err := net.SplitHostPort(cfg.listenAddr); err != nil {
		return serverConfig{}, usageError{err: fmt.Errorf("listen address must use host:port format: %w", err)}
	}
	cfg.dbPath = strings.TrimSpace(cfg.dbPath)
	if cfg.dbPath == "" {
		return serverConfig{}, usageError{err: errors.New("db path must not be empty")}
	}
	cfg.certHeader = strings.TrimSpace(cfg.certHeader)
	if cfg.requireCertHeader && cfg.certHeader == "" {
		return serverConfig{}, usageError{err: errors.New("cert-header must not be empty when require-cert-header is true")}
	}
	return cfg, nil
}

func run(args []string, getenv func(string) (string, bool), sigCh <-chan os.Signal) error {
	return runWithReady(args, getenv, sigCh, nil)
}
func warnIfCertHeaderTrustBoundaryIsWeak(cfg serverConfig) {
	if !cfg.requireCertHeader {
		return
	}
	host, _, err := net.SplitHostPort(cfg.listenAddr)
	if err != nil {
		return
	}
	if host == "" {
		host = "0.0.0.0"
	}
	ip := net.ParseIP(host)
	isLoopback := ip != nil && ip.IsLoopback()
	isLoopbackHostname := strings.EqualFold(host, "localhost")
	if isLoopback || isLoopbackHostname {
		return
	}
	log.Printf(
		"WARNING: listening on %s while trusting the %q header for client identity. "+
			"This header is only trustworthy behind a reverse proxy that strips any "+
			"client-supplied copy of it before setting the verified mTLS CN. Prefer "+
			"binding to 127.0.0.1 and placing a proxy in front, or confirm your proxy "+
			"config clears incoming %q headers before overwriting them.",
		cfg.listenAddr, cfg.certHeader, cfg.certHeader,
	)
}

func runWithReady(args []string, getenv func(string) (string, bool), sigCh <-chan os.Signal, readyCh chan<- string) error {
	cfg, err := parseConfig(args, getenv, os.Stderr)
	if err != nil {
		return err
	}
	warnIfCertHeaderTrustBoundaryIsWeak(cfg)
	store, err := storage.OpenSQLite(cfg.dbPath)
	if err != nil {
		return fmt.Errorf("open database: %w", err)
	}
	defer func() {
		if cerr := store.Close(); cerr != nil {
			log.Printf("close database failed: %v", cerr)
		}
	}()

	ln, err := net.Listen("tcp", cfg.listenAddr)
	if err != nil {
		return fmt.Errorf("listen on %s: %w", cfg.listenAddr, err)
	}

	handler := httpapi.NewHandler(httpapi.Config{
		Store:             store,
		StaticFS:          web.StaticFS(),
		IngestPrefix:      cfg.ingestPrefix,
		ClientCertHeader:  cfg.certHeader,
		RequireCertHeader: cfg.requireCertHeader,
		RequireDeviceSig:  cfg.requireDeviceSig,
	})

	srv := &http.Server{
		Addr:              cfg.listenAddr,
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    1 << 20,
	}

	errCh := make(chan error, 1)
	go func() {
		log.Printf("PhoneMon server listening on %s (ingest prefix: %s)", ln.Addr().String(), cfg.ingestPrefix)
		if serveErr := srv.Serve(ln); serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
			errCh <- serveErr
		}
		close(errCh)
	}()

	if readyCh != nil {
		readyCh <- ln.Addr().String()
	}

	var secondSigCh <-chan os.Signal
	select {
	case sig, ok := <-sigCh:
		if ok {
			log.Printf("received signal %s, stopping server", sig)
			secondSigCh = sigCh
		}
	case serveErr := <-errCh:
		if serveErr != nil {
			return fmt.Errorf("serve HTTP: %w", serveErr)
		}
		return nil
	}

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	shutdownErrCh := make(chan error, 1)
	go func() {
		shutdownErrCh <- srv.Shutdown(ctx)
	}()

	select {
	case shutdownErr := <-shutdownErrCh:
		if shutdownErr != nil {
			return finishShutdownError(srv, shutdownErr)
		}
	case sig, ok := <-secondSigCh:
		if ok {
			log.Printf("received second signal %s, closing server immediately", sig)
			if closeErr := srv.Close(); closeErr != nil {
				return fmt.Errorf("close server: %w", closeErr)
			}
			// Drain shutdownErrCh after forced close. Shutdown returns ErrServerClosed or context error.
			if shutdownErr := <-shutdownErrCh; shutdownErr != nil && !errors.Is(shutdownErr, http.ErrServerClosed) {
				log.Printf("server shutdown after forced close: %v", shutdownErr)
			}
		} else {
			if shutdownErr := <-shutdownErrCh; shutdownErr != nil {
				return finishShutdownError(srv, shutdownErr)
			}
		}
	}

	return nil
}

// Force-close active connections so handlers cannot hit the closed SQLite store.
func finishShutdownError(srv *http.Server, shutdownErr error) error {
	if closeErr := srv.Close(); closeErr != nil {
		return fmt.Errorf("stop server: %w", errors.Join(shutdownErr, closeErr))
	}
	return fmt.Errorf("stop server: %w", shutdownErr)
}

func envOrDefault(getenv func(string) (string, bool), key, fallback string) string {
	if v, ok := getenv(key); ok && v != "" {
		return v
	}
	return fallback
}

func envBoolOrDefault(getenv func(string) (string, bool), key string, fallback bool) (bool, error) {
	v, ok := getenv(key)
	if !ok {
		return fallback, nil
	}
	parsed, err := strconv.ParseBool(strings.TrimSpace(v))
	if err != nil {
		return false, fmt.Errorf("%s must be a boolean value: %w", key, err)
	}
	return parsed, nil
}
