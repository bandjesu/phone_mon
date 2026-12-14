package storage

import (
	"context"
	"database/sql"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"phone_mon/server/internal/model"
)

func openTestStore(t *testing.T) *SQLiteStore {
	t.Helper()
	store, err := OpenSQLite(":memory:")
	if err != nil {
		t.Fatalf("OpenSQLite(:memory:) failed: %v", err)
	}
	t.Cleanup(func() {
		if err := store.Close(); err != nil {
			t.Errorf("Close() failed: %v", err)
		}
	})
	return store
}

func sampleBatch(deviceID, batchID string, baseMs int64) model.ReportBatch {
	return model.ReportBatch{
		BatchID:     batchID,
		DeviceID:    deviceID,
		DeviceLabel: "Label " + deviceID,
		SentAtMs:    baseMs + 5000,
		AppSessions: []model.AppSession{
			{
				ID:          "app-1",
				PackageName: "com.whatsapp",
				AppLabel:    "WhatsApp",
				StartMs:     baseMs,
				EndMs:       baseMs + 60000,
				Category:    "foreground",
			},
		},
		PipSessions: []model.PipSession{
			{
				ID:            "pip-1",
				PipPackage:    "com.netflix.mediaclient",
				PipAppLabel:   "Netflix",
				UnderPackage:  "com.whatsapp",
				UnderAppLabel: "WhatsApp",
				StartMs:       baseMs + 10000,
				EndMs:         baseMs + 40000,
				Source:        "accessibility",
			},
		},
		MediaSessions: []model.MediaSession{
			{
				ID:          "med-1",
				PackageName: "com.spotify.music",
				AppLabel:    "Spotify",
				StartMs:     baseMs + 70000,
				EndMs:       baseMs + 120000,
				ScreenState: "locked",
				AudioOutput: "earphones_bt",
			},
		},
		Heartbeat: &model.Heartbeat{
			TimestampMs:               baseMs + 120000,
			UsageAccessGranted:        true,
			NotificationAccessGranted: true,
			AccessibilityEnabled:      false,
			BatteryOptIgnored:         true,
			AppVersion:                "1.0.0",
			AndroidSDK:                35,
			DeviceModel:               "Pixel 7a",
		},
	}
}

func TestOpenSQLiteFilePermissionsAndPragmas(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "phonemon.db")
	store, err := OpenSQLite(dbPath)
	if err != nil {
		t.Fatalf("OpenSQLite(%q) failed: %v", dbPath, err)
	}
	defer func() {
		if err := store.Close(); err != nil {
			t.Errorf("Close() failed: %v", err)
		}
	}()

	info, err := os.Stat(dbPath)
	if err != nil {
		t.Fatalf("os.Stat(%q) failed: %v", dbPath, err)
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		t.Fatalf("db file permissions = %04o, want 0600", perm)
	}

	var foreignKeys int
	if err := store.db.QueryRow(`PRAGMA foreign_keys;`).Scan(&foreignKeys); err != nil {
		t.Fatalf("query foreign_keys pragma: %v", err)
	}
	if foreignKeys != 1 {
		t.Fatalf("PRAGMA foreign_keys = %d, want 1", foreignKeys)
	}

	var busyTimeout int
	if err := store.db.QueryRow(`PRAGMA busy_timeout;`).Scan(&busyTimeout); err != nil {
		t.Fatalf("query busy_timeout pragma: %v", err)
	}
	if busyTimeout != 5000 {
		t.Fatalf("PRAGMA busy_timeout = %d, want 5000", busyTimeout)
	}
}

func TestSaveBatchAndIdempotentDuplicate(t *testing.T) {
	store := openTestStore(t)
	ctx := context.Background()
	const base int64 = 1700000000000

	batch := sampleBatch("kid-1", "batch-001", base)
	inserted, err := store.SaveBatch(ctx, batch, "kid-1", base+200000)
	if err != nil {
		t.Fatalf("SaveBatch failed: %v", err)
	}
	if !inserted {
		t.Fatalf("expected inserted=true for new batch")
	}

	inserted, err = store.SaveBatch(ctx, batch, "kid-1", base+300000)
	if err != nil {
		t.Fatalf("duplicate SaveBatch failed: %v", err)
	}
	if inserted {
		t.Fatalf("expected inserted=false for duplicate batch")
	}

	apps, pips, media, err := store.QuerySessions(ctx, "kid-1", base, base+200000)
	if err != nil {
		t.Fatalf("QuerySessions failed: %v", err)
	}
	if len(apps) != 1 || len(pips) != 1 || len(media) != 1 {
		t.Fatalf("expected 1 session each, got apps=%d pips=%d media=%d", len(apps), len(pips), len(media))
	}
}

func TestSaveBatchCrossDevicePrimaryKeyIsolation(t *testing.T) {
	store := openTestStore(t)
	ctx := context.Background()
	const base int64 = 1700000000000

	b1 := sampleBatch("kid-1", "shared-batch-id", base)
	b2 := sampleBatch("kid-2", "shared-batch-id", base)
	b2.AppSessions[0].PackageName = "com.youtube"

	inserted, err := store.SaveBatch(ctx, b1, "kid-1", base+1000)
	if err != nil || !inserted {
		t.Fatalf("SaveBatch kid-1: inserted=%v err=%v", inserted, err)
	}

	inserted, err = store.SaveBatch(ctx, b2, "kid-2", base+2000)
	if err != nil || !inserted {
		t.Fatalf("SaveBatch kid-2 with same batch_id and session IDs: inserted=%v err=%v", inserted, err)
	}

	apps1, pips1, media1, err := store.QuerySessions(ctx, "kid-1", base, base+200000)
	if err != nil {
		t.Fatalf("QuerySessions kid-1 failed: %v", err)
	}
	apps2, pips2, media2, err := store.QuerySessions(ctx, "kid-2", base, base+200000)
	if err != nil {
		t.Fatalf("QuerySessions kid-2 failed: %v", err)
	}

	if len(apps1) != 1 || apps1[0].PackageName != "com.whatsapp" || len(pips1) != 1 || len(media1) != 1 {
		t.Fatalf("unexpected kid-1 sessions: apps=%+v pips=%+v media=%+v", apps1, pips1, media1)
	}
	if len(apps2) != 1 || apps2[0].PackageName != "com.youtube" || len(pips2) != 1 || len(media2) != 1 {
		t.Fatalf("unexpected kid-2 sessions: apps=%+v pips=%+v media=%+v", apps2, pips2, media2)
	}
}

func TestSaveBatchDeviceOwnerMismatch(t *testing.T) {
	store := openTestStore(t)
	ctx := context.Background()
	const base int64 = 1700000000000

	// First upload without cert CN leaves client_cert_cn empty.
	b0 := sampleBatch("kid-1", "batch-0", base)
	if inserted, err := store.SaveBatch(ctx, b0, "", base+1000); err != nil || !inserted {
		t.Fatalf("initial SaveBatch without cert: inserted=%v err=%v", inserted, err)
	}

	// Claiming the device with a non-empty cert CN succeeds.
	b1 := sampleBatch("kid-1", "batch-1", base+200000)
	if inserted, err := store.SaveBatch(ctx, b1, "cert-owner-1", base+201000); err != nil || !inserted {
		t.Fatalf("claim SaveBatch with cert-owner-1: inserted=%v err=%v", inserted, err)
	}

	// Uploading with a different cert CN returns ErrDeviceOwnerMismatch without mutating data.
	b2 := sampleBatch("kid-1", "batch-2", base+400000)
	b2.DeviceLabel = "Spoofed Label"
	b2.AppSessions[0].ID = "spoofed-app"
	inserted, err := store.SaveBatch(ctx, b2, "cert-attacker", base+500000)
	if !errors.Is(err, ErrDeviceOwnerMismatch) {
		t.Fatalf("expected ErrDeviceOwnerMismatch, got inserted=%v err=%v", inserted, err)
	}
	if inserted {
		t.Fatalf("expected inserted=false on owner mismatch")
	}

	// Verify device label, last_seen_ms, and sessions were not modified.
	devices, err := store.ListDevices(ctx)
	if err != nil {
		t.Fatalf("ListDevices failed: %v", err)
	}
	if len(devices) != 1 || devices[0].ClientCertCN != "cert-owner-1" || devices[0].DeviceLabel == "Spoofed Label" {
		t.Fatalf("device was unexpectedly modified: %+v", devices)
	}
	apps, _, _, err := store.QuerySessions(ctx, "kid-1", base+400000, base+600000)
	if err != nil {
		t.Fatalf("QuerySessions failed: %v", err)
	}
	if len(apps) != 0 {
		t.Fatalf("expected 0 spoofed sessions, got %d", len(apps))
	}

	// The rightful owner can still upload using batch-2 because the rejected attempt rolled back.
	if inserted, err := store.SaveBatch(ctx, b2, "cert-owner-1", base+500000); err != nil || !inserted {
		t.Fatalf("owner retry SaveBatch failed: inserted=%v err=%v", inserted, err)
	}
}

func TestListDevicesWithAndWithoutHeartbeats(t *testing.T) {
	store := openTestStore(t)
	ctx := context.Background()
	const base int64 = 1700000000000

	empty, err := store.ListDevices(ctx)
	if err != nil {
		t.Fatalf("ListDevices on empty db failed: %v", err)
	}
	if empty == nil || len(empty) != 0 {
		t.Fatalf("expected non-nil empty slice, got %#v", empty)
	}

	// Device A with two heartbeats (ensure only latest is returned).
	bA1 := sampleBatch("dev-a", "b1", base)
	bA1.Heartbeat.TimestampMs = base + 1000
	bA1.Heartbeat.AppVersion = "1.0.0"
	if _, err := store.SaveBatch(ctx, bA1, "cn-a", base+1000); err != nil {
		t.Fatalf("SaveBatch dev-a b1: %v", err)
	}

	bA2 := sampleBatch("dev-a", "b2", base+10000)
	bA2.Heartbeat.TimestampMs = base + 50000
	bA2.Heartbeat.AppVersion = "1.2.0"
	bA2.Heartbeat.AccessibilityEnabled = true
	if _, err := store.SaveBatch(ctx, bA2, "cn-a", base+50000); err != nil {
		t.Fatalf("SaveBatch dev-a b2: %v", err)
	}

	// Device B without any heartbeat, with a newer last_seen_ms.
	bB := sampleBatch("dev-b", "b1", base+100000)
	bB.DeviceLabel = ""
	bB.Heartbeat = nil
	if _, err := store.SaveBatch(ctx, bB, "cn-b", base+100000); err != nil {
		t.Fatalf("SaveBatch dev-b b1: %v", err)
	}

	devices, err := store.ListDevices(ctx)
	if err != nil {
		t.Fatalf("ListDevices failed: %v", err)
	}
	if len(devices) != 2 {
		t.Fatalf("expected 2 devices, got %d", len(devices))
	}

	// Ordered by last_seen_ms DESC: dev-b first, dev-a second.
	if devices[0].DeviceID != "dev-b" || devices[0].DeviceLabel != "dev-b" || devices[0].LatestHeartbeat != nil {
		t.Fatalf("unexpected devices[0]: %+v", devices[0])
	}
	if devices[1].DeviceID != "dev-a" || devices[1].LatestHeartbeat == nil {
		t.Fatalf("unexpected devices[1]: %+v", devices[1])
	}
	if devices[1].LatestHeartbeat.AppVersion != "1.2.0" || !devices[1].LatestHeartbeat.AccessibilityEnabled {
		t.Fatalf("expected latest heartbeat v1.2.0, got %+v", devices[1].LatestHeartbeat)
	}
}

func TestQuerySessionsWindowBoundaries(t *testing.T) {
	store := openTestStore(t)
	ctx := context.Background()
	const base int64 = 1700000000000

	batch := model.ReportBatch{
		BatchID:  "b-win",
		DeviceID: "kid-1",
		SentAtMs: base + 100000,
		AppSessions: []model.AppSession{
			{ID: "before", PackageName: "p1", StartMs: base, EndMs: base + 1000, Category: "foreground"},
			{ID: "overlap-start", PackageName: "p2", StartMs: base + 500, EndMs: base + 1500, Category: "foreground"},
			{ID: "inside", PackageName: "p3", StartMs: base + 1200, EndMs: base + 1800, Category: "foreground"},
			{ID: "overlap-end", PackageName: "p4", StartMs: base + 1900, EndMs: base + 2500, Category: "foreground"},
			{ID: "after", PackageName: "p5", StartMs: base + 2000, EndMs: base + 3000, Category: "foreground"},
		},
	}
	if _, err := store.SaveBatch(ctx, batch, "kid-1", base+5000); err != nil {
		t.Fatalf("SaveBatch failed: %v", err)
	}

	apps, pips, media, err := store.QuerySessions(ctx, "kid-1", base+1000, base+2000)
	if err != nil {
		t.Fatalf("QuerySessions failed: %v", err)
	}
	if len(apps) != 3 {
		t.Fatalf("expected 3 overlapping app sessions, got %d: %+v", len(apps), apps)
	}
	if apps[0].ID != "overlap-start" || apps[1].ID != "inside" || apps[2].ID != "overlap-end" {
		t.Fatalf("unexpected session IDs: %+v", apps)
	}
	if len(pips) != 0 || len(media) != 0 {
		t.Fatalf("expected 0 pip/media sessions, got pips=%d media=%d", len(pips), len(media))
	}
}

func TestClose(t *testing.T) {
	store, err := OpenSQLite(":memory:")
	if err != nil {
		t.Fatalf("OpenSQLite failed: %v", err)
	}
	if err := store.Close(); err != nil {
		t.Fatalf("Close failed: %v", err)
	}
	if _, err := store.ListDevices(context.Background()); err == nil {
		t.Fatalf("expected error querying closed store, got nil")
	}
}

func TestProfilesAndMultiDeviceQueries(t *testing.T) {
	ctx := context.Background()
	store, err := OpenSQLite(filepath.Join(t.TempDir(), "profiles.db"))
	if err != nil {
		t.Fatalf("OpenSQLite failed: %v", err)
	}
	defer func() {
		if err := store.Close(); err != nil {
			t.Errorf("close store: %v", err)
		}
	}()

	const base int64 = 1700000000000
	phoneBatch := model.ReportBatch{
		BatchID:     "p-b1",
		DeviceID:    "alex-phone",
		DeviceLabel: "Alex Phone",
		SentAtMs:    base + 300000,
		AppSessions: []model.AppSession{
			{ID: "s1", PackageName: "com.whatsapp", AppLabel: "WhatsApp", StartMs: base, EndMs: base + 180000, Category: "foreground"},
		},
		PipSessions: []model.PipSession{
			{ID: "p1", PipPackage: "com.netflix.mediaclient", PipAppLabel: "Netflix", UnderPackage: "com.whatsapp", UnderAppLabel: "WhatsApp", StartMs: base, EndMs: base + 60000, Source: "accessibility"},
		},
	}
	tabletBatch := model.ReportBatch{
		BatchID:     "t-b1",
		DeviceID:    "alex-tablet",
		DeviceLabel: "Alex Tablet",
		SentAtMs:    base + 300000,
		AppSessions: []model.AppSession{
			{ID: "s1", PackageName: "com.google.android.youtube", AppLabel: "YouTube", StartMs: base + 120000, EndMs: base + 300000, Category: "foreground"},
		},
		MediaSessions: []model.MediaSession{
			{ID: "m1", PackageName: "com.spotify.music", AppLabel: "Spotify", StartMs: base + 180000, EndMs: base + 300000, ScreenState: "locked", AudioOutput: "earphones_bt"},
		},
	}
	if _, err := store.SaveBatch(ctx, phoneBatch, "alex-phone-cn", base+300000); err != nil {
		t.Fatalf("SaveBatch phone: %v", err)
	}
	if _, err := store.SaveBatch(ctx, tabletBatch, "alex-tablet-cn", base+300000); err != nil {
		t.Fatalf("SaveBatch tablet: %v", err)
	}

	if err := store.UpsertProfile(ctx, "alex", "Alex", base); err != nil {
		t.Fatalf("UpsertProfile: %v", err)
	}
	if err := store.AssignDeviceProfile(ctx, "alex-phone", "alex"); err != nil {
		t.Fatalf("AssignDeviceProfile phone: %v", err)
	}
	if err := store.AssignDeviceProfile(ctx, "alex-tablet", "alex"); err != nil {
		t.Fatalf("AssignDeviceProfile tablet: %v", err)
	}
	if err := store.AssignDeviceProfile(ctx, "missing-dev", "alex"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound for missing device, got %v", err)
	}
	if err := store.AssignDeviceProfile(ctx, "alex-phone", "missing-profile"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound for missing profile, got %v", err)
	}

	profiles, err := store.ListProfiles(ctx)
	if err != nil {
		t.Fatalf("ListProfiles: %v", err)
	}
	if len(profiles) != 1 || profiles[0].DisplayName != "Alex" || len(profiles[0].Devices) != 2 {
		t.Fatalf("unexpected profiles: %+v", profiles)
	}

	apps, pips, media, err := store.QueryProfileSessions(ctx, "alex", base, base+300000)
	if err != nil {
		t.Fatalf("QueryProfileSessions: %v", err)
	}
	if len(apps) != 2 || len(pips) != 1 || len(media) != 1 {
		t.Fatalf("expected 2 apps, 1 pip, 1 media; got apps=%d pips=%d media=%d", len(apps), len(pips), len(media))
	}

	if _, _, _, err := store.QueryProfileSessions(ctx, "unknown", base, base+300000); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound for unknown profile, got %v", err)
	}

	// Deleting a profile unassigns devices and keeps their telemetry intact.
	if err := store.DeleteProfile(ctx, "alex"); err != nil {
		t.Fatalf("DeleteProfile: %v", err)
	}
	if err := store.DeleteProfile(ctx, "alex"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound deleting missing profile, got %v", err)
	}
	remainingApps, _, _, err := store.QuerySessions(ctx, "alex-phone", base, base+300000)
	if err != nil || len(remainingApps) != 1 {
		t.Fatalf("expected phone telemetry to remain after profile delete, got len=%d err=%v", len(remainingApps), err)
	}
}

func TestOpenSQLiteMigratesLegacyDevicesTable(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "legacy.db")
	rawDB, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatalf("open legacy db: %v", err)
	}
	_, err = rawDB.Exec(`CREATE TABLE devices (
		device_id TEXT PRIMARY KEY,
		device_label TEXT NOT NULL,
		client_cert_cn TEXT NOT NULL DEFAULT '',
		last_seen_ms INTEGER NOT NULL
	);`)
	if err != nil {
		t.Fatalf("create legacy table: %v", err)
	}
	if err := rawDB.Close(); err != nil {
		t.Fatalf("close legacy db: %v", err)
	}

	store, err := OpenSQLite(dbPath)
	if err != nil {
		t.Fatalf("OpenSQLite migration failed: %v", err)
	}
	defer func() {
		if err := store.Close(); err != nil {
			t.Errorf("close migrated store: %v", err)
		}
	}()

	if err := store.UpsertProfile(context.Background(), "sam", "Sam", 1700000000000); err != nil {
		t.Fatalf("UpsertProfile after migration: %v", err)
	}
}
