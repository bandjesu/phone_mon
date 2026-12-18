package aggregate

import (
	"math"
	"testing"

	"phone_mon/server/internal/model"
)

func TestBuildTimeline(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	appSessions := []model.AppSession{
		{
			ID:          "screen-1",
			PackageName: "_screen_",
			StartMs:     base,
			EndMs:       base + 10*minMs,
			Category:    "screen_on",
		},
		{
			ID:          "app-1",
			PackageName: "com.whatsapp",
			AppLabel:    "WhatsApp",
			StartMs:     base + 2*minMs,
			EndMs:       base + 8*minMs,
			Category:    "foreground",
		},
	}
	pipSessions := []model.PipSession{
		{
			ID:            "pip-1",
			PipPackage:    "com.netflix.mediaclient",
			PipAppLabel:   "Netflix",
			UnderPackage:  "com.whatsapp",
			UnderAppLabel: "WhatsApp",
			StartMs:       base + 3*minMs,
			EndMs:         base + 7*minMs,
			Source:        "accessibility",
		},
	}
	mediaSessions := []model.MediaSession{
		{
			ID:          "med-locked",
			PackageName: "com.spotify.music",
			AppLabel:    "Spotify",
			StartMs:     base + 10*minMs,
			EndMs:       base + 15*minMs,
			ScreenState: "locked",
			AudioOutput: "earphones_bt",
		},
		{
			ID:          "med-screen-on",
			PackageName: "com.spotify.music",
			AppLabel:    "Spotify",
			StartMs:     base + 1*minMs,
			EndMs:       base + 2*minMs,
			ScreenState: "screen_on",
			AudioOutput: "speaker",
		},
	}

	summary := BuildTimeline(base, base+20*minMs, 5, appSessions, pipSessions, mediaSessions)

	if len(summary.Buckets) != 4 {
		t.Fatalf("expected 4 buckets, got %d", len(summary.Buckets))
	}
	if summary.TotalScreenOnMs != 10*minMs {
		t.Fatalf("expected 10m screen_on, got %d", summary.TotalScreenOnMs)
	}
	if summary.TotalForegroundMs != 6*minMs {
		t.Fatalf("expected 6m foreground, got %d", summary.TotalForegroundMs)
	}
	if summary.TotalPipMs != 4*minMs {
		t.Fatalf("expected 4m pip, got %d", summary.TotalPipMs)
	}
	if summary.TotalLockedMediaMs != 5*minMs {
		t.Fatalf("expected 5m locked media, got %d", summary.TotalLockedMediaMs)
	}

	if summary.Buckets[0].ForegroundMs != 3*minMs || summary.Buckets[0].PipMs != 2*minMs {
		t.Fatalf("unexpected bucket 0: %+v", summary.Buckets[0])
	}
	if summary.Buckets[1].ForegroundMs != 3*minMs || summary.Buckets[1].PipMs != 2*minMs {
		t.Fatalf("unexpected bucket 1: %+v", summary.Buckets[1])
	}
	if summary.Buckets[2].LockedMediaMs != 5*minMs {
		t.Fatalf("unexpected bucket 2: %+v", summary.Buckets[2])
	}
	if summary.Buckets[3].ScreenOnMs != 0 || summary.Buckets[3].LockedMediaMs != 0 {
		t.Fatalf("unexpected bucket 3: %+v", summary.Buckets[3])
	}

	if len(summary.PipTotals) != 1 || summary.PipTotals[0].PipAppLabel != "Netflix" || summary.PipTotals[0].UnderAppLabel != "WhatsApp" {
		t.Fatalf("unexpected pip totals: %+v", summary.PipTotals)
	}
	if len(summary.LockedMediaTotals) != 1 || summary.LockedMediaTotals[0].AudioOutput != "earphones_bt" {
		t.Fatalf("unexpected locked totals: %+v", summary.LockedMediaTotals)
	}
}

func TestBuildTimelineMergesOverlappingIntervals(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	appSessions := []model.AppSession{
		{ID: "s1", PackageName: "_screen_", StartMs: base, EndMs: base + 6*minMs, Category: "screen_on"},
		{ID: "s2", PackageName: "_screen_", StartMs: base + 2*minMs, EndMs: base + 8*minMs, Category: "screen_on"},
		{ID: "f1", PackageName: "com.app.a", AppLabel: "App A", StartMs: base, EndMs: base + 4*minMs, Category: "foreground"},
		{ID: "f2", PackageName: "com.app.a", AppLabel: "App A", StartMs: base + 2*minMs, EndMs: base + 6*minMs, Category: "foreground"},
		{ID: "f3", PackageName: "com.app.b", AppLabel: "App B", StartMs: base + 4*minMs, EndMs: base + 7*minMs, Category: "foreground"},
	}
	pipSessions := []model.PipSession{
		{ID: "p1", PipPackage: "com.yt", PipAppLabel: "YouTube", UnderPackage: "com.app.a", StartMs: base + 1*minMs, EndMs: base + 5*minMs, Source: "accessibility"},
		{ID: "p2", PipPackage: "com.yt", PipAppLabel: "YouTube", UnderPackage: "com.app.a", StartMs: base + 3*minMs, EndMs: base + 6*minMs, Source: "media_overlap"},
	}
	mediaSessions := []model.MediaSession{
		{ID: "m1", PackageName: "com.spotify", AppLabel: "Spotify", StartMs: base + 1*minMs, EndMs: base + 4*minMs, ScreenState: "locked", AudioOutput: "earphones_bt"},
		{ID: "m2", PackageName: "com.spotify", AppLabel: "Spotify", StartMs: base + 2*minMs, EndMs: base + 5*minMs, ScreenState: "locked", AudioOutput: "earphones_bt"},
		{ID: "m3", PackageName: "com.podcast", AppLabel: "Podcast", StartMs: base + 4*minMs, EndMs: base + 7*minMs, ScreenState: "locked", AudioOutput: "speaker"},
	}

	summary := BuildTimeline(base, base+10*minMs, 5, appSessions, pipSessions, mediaSessions)

	if summary.TotalScreenOnMs != 8*minMs {
		t.Fatalf("TotalScreenOnMs = %d, want %d", summary.TotalScreenOnMs, 8*minMs)
	}
	if summary.TotalForegroundMs != 7*minMs {
		t.Fatalf("TotalForegroundMs = %d, want %d", summary.TotalForegroundMs, 7*minMs)
	}
	if summary.TotalPipMs != 5*minMs {
		t.Fatalf("TotalPipMs = %d, want %d", summary.TotalPipMs, 5*minMs)
	}
	if summary.TotalLockedMediaMs != 6*minMs {
		t.Fatalf("TotalLockedMediaMs = %d, want %d", summary.TotalLockedMediaMs, 6*minMs)
	}

	var sumScreen, sumFg, sumPip, sumLocked int64
	appBucketSums := make(map[string]int64)
	for _, b := range summary.Buckets {
		width := b.EndMs - b.StartMs
		if b.ScreenOnMs > width || b.ForegroundMs > width || b.PipMs > width || b.LockedMediaMs > width {
			t.Fatalf("bucket metric exceeds width %d: %+v", width, b)
		}
		sumScreen += b.ScreenOnMs
		sumFg += b.ForegroundMs
		sumPip += b.PipMs
		sumLocked += b.LockedMediaMs
		for pkg, dur := range b.Apps {
			appBucketSums[pkg] += dur
		}
	}

	if sumScreen != summary.TotalScreenOnMs {
		t.Fatalf("sum(buckets.ScreenOnMs) = %d, want %d", sumScreen, summary.TotalScreenOnMs)
	}
	if sumFg != summary.TotalForegroundMs {
		t.Fatalf("sum(buckets.ForegroundMs) = %d, want %d", sumFg, summary.TotalForegroundMs)
	}
	if sumPip != summary.TotalPipMs {
		t.Fatalf("sum(buckets.PipMs) = %d, want %d", sumPip, summary.TotalPipMs)
	}
	if sumLocked != summary.TotalLockedMediaMs {
		t.Fatalf("sum(buckets.LockedMediaMs) = %d, want %d", sumLocked, summary.TotalLockedMediaMs)
	}

	if len(summary.AppTotals) != 2 {
		t.Fatalf("expected 2 app totals, got %d", len(summary.AppTotals))
	}
	if summary.AppTotals[0].PackageName != "com.app.a" || summary.AppTotals[0].DurationMs != 6*minMs {
		t.Fatalf("unexpected AppTotals[0]: %+v", summary.AppTotals[0])
	}
	if summary.AppTotals[1].PackageName != "com.app.b" || summary.AppTotals[1].DurationMs != 3*minMs {
		t.Fatalf("unexpected AppTotals[1]: %+v", summary.AppTotals[1])
	}
	for _, at := range summary.AppTotals {
		if appBucketSums[at.PackageName] != at.DurationMs {
			t.Fatalf("bucket sum for %s = %d, want %d", at.PackageName, appBucketSums[at.PackageName], at.DurationMs)
		}
	}

	if len(summary.PipTotals) != 1 || summary.PipTotals[0].DurationMs != 5*minMs {
		t.Fatalf("unexpected PipTotals: %+v", summary.PipTotals)
	}
	if len(summary.LockedMediaTotals) != 2 {
		t.Fatalf("expected 2 locked totals, got %d", len(summary.LockedMediaTotals))
	}
	if summary.LockedMediaTotals[0].PackageName != "com.spotify" || summary.LockedMediaTotals[0].DurationMs != 4*minMs {
		t.Fatalf("unexpected LockedMediaTotals[0]: %+v", summary.LockedMediaTotals[0])
	}
	if summary.LockedMediaTotals[1].PackageName != "com.podcast" || summary.LockedMediaTotals[1].DurationMs != 3*minMs {
		t.Fatalf("unexpected LockedMediaTotals[1]: %+v", summary.LockedMediaTotals[1])
	}
}

func TestBuildTimelineSortTieBreakers(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	apps := []model.AppSession{
		{ID: "a2", PackageName: "com.zeta", StartMs: base, EndMs: base + 2*minMs, Category: "foreground"},
		{ID: "a1", PackageName: "com.alpha", StartMs: base + 2*minMs, EndMs: base + 4*minMs, Category: "foreground"},
	}
	pips := []model.PipSession{
		{ID: "p2", PipPackage: "com.yt", UnderPackage: "com.zeta", StartMs: base, EndMs: base + 2*minMs, Source: "accessibility"},
		{ID: "p1", PipPackage: "com.yt", UnderPackage: "com.alpha", StartMs: base + 2*minMs, EndMs: base + 4*minMs, Source: "accessibility"},
		{ID: "p0", PipPackage: "com.netflix", UnderPackage: "com.zeta", StartMs: base + 4*minMs, EndMs: base + 6*minMs, Source: "accessibility"},
	}
	media := []model.MediaSession{
		{ID: "m2", PackageName: "com.spotify", StartMs: base, EndMs: base + 2*minMs, ScreenState: "locked", AudioOutput: "speaker"},
		{ID: "m1", PackageName: "com.spotify", StartMs: base + 2*minMs, EndMs: base + 4*minMs, ScreenState: "locked", AudioOutput: "earphones_bt"},
	}

	summary := BuildTimeline(base, base+10*minMs, 5, apps, pips, media)

	if summary.AppTotals[0].PackageName != "com.alpha" || summary.AppTotals[1].PackageName != "com.zeta" {
		t.Fatalf("unexpected AppTotals order: %+v", summary.AppTotals)
	}
	if len(summary.PipTotals) != 3 ||
		summary.PipTotals[0].PipPackage != "com.netflix" ||
		summary.PipTotals[1].UnderPackage != "com.alpha" ||
		summary.PipTotals[2].UnderPackage != "com.zeta" {
		t.Fatalf("unexpected PipTotals order: %+v", summary.PipTotals)
	}
	if len(summary.LockedMediaTotals) != 2 ||
		summary.LockedMediaTotals[0].AudioOutput != "earphones_bt" ||
		summary.LockedMediaTotals[1].AudioOutput != "speaker" {
		t.Fatalf("unexpected LockedMediaTotals order: %+v", summary.LockedMediaTotals)
	}
}

func TestBuildTimelineEmptyAndGuardConditions(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	cases := []struct {
		name          string
		startMs       int64
		endMs         int64
		bucketMinutes int
	}{
		{name: "equal window bounds", startMs: base, endMs: base, bucketMinutes: 5},
		{name: "inverted window bounds", startMs: base + minMs, endMs: base, bucketMinutes: 5},
		{name: "unbounded bucket count", startMs: base, endMs: base + (maxBuckets+1)*minMs, bucketMinutes: 1},
		{name: "int64 span overflow", startMs: math.MinInt64 / 2, endMs: math.MaxInt64, bucketMinutes: 60},
		{name: "bucket minutes overflow", startMs: base, endMs: base + minMs, bucketMinutes: math.MaxInt},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := BuildTimeline(tc.startMs, tc.endMs, tc.bucketMinutes, nil, nil, nil)
			if s.Buckets == nil || len(s.Buckets) != 0 {
				t.Fatalf("Buckets must be non-nil empty slice, got %#v", s.Buckets)
			}
			if s.AppTotals == nil || len(s.AppTotals) != 0 {
				t.Fatalf("AppTotals must be non-nil empty slice, got %#v", s.AppTotals)
			}
			if s.PipTotals == nil || len(s.PipTotals) != 0 {
				t.Fatalf("PipTotals must be non-nil empty slice, got %#v", s.PipTotals)
			}
			if s.LockedMediaTotals == nil || len(s.LockedMediaTotals) != 0 {
				t.Fatalf("LockedMediaTotals must be non-nil empty slice, got %#v", s.LockedMediaTotals)
			}
			if s.PipSessions == nil || len(s.PipSessions) != 0 {
				t.Fatalf("PipSessions must be non-nil empty slice, got %#v", s.PipSessions)
			}
			if s.LockedSessions == nil || len(s.LockedSessions) != 0 {
				t.Fatalf("LockedSessions must be non-nil empty slice, got %#v", s.LockedSessions)
			}
		})
	}
}

func TestBuildTimelineClipsBoundarySessions(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	cases := []struct {
		name      string
		startMs   int64
		endMs     int64
		wantTotal int64
	}{
		{name: "starts before window", startMs: base - 5*minMs, endMs: base + 3*minMs, wantTotal: 3 * minMs},
		{name: "ends after window", startMs: base + 2*minMs, endMs: base + 10*minMs, wantTotal: 3 * minMs},
		{name: "spans entire window", startMs: base - 2*minMs, endMs: base + 10*minMs, wantTotal: 5 * minMs},
		{name: "completely before window", startMs: base - 5*minMs, endMs: base, wantTotal: 0},
		{name: "completely after window", startMs: base + 5*minMs, endMs: base + 10*minMs, wantTotal: 0},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			apps := []model.AppSession{
				{
					ID:          "cross-boundary",
					PackageName: "com.example.game",
					StartMs:     tc.startMs,
					EndMs:       tc.endMs,
					Category:    "foreground",
				},
			}
			summary := BuildTimeline(base, base+5*minMs, 5, apps, nil, nil)
			if summary.TotalForegroundMs != tc.wantTotal {
				t.Fatalf("TotalForegroundMs = %d, want %d", summary.TotalForegroundMs, tc.wantTotal)
			}
			if summary.Buckets[0].ForegroundMs != tc.wantTotal {
				t.Fatalf("Buckets[0].ForegroundMs = %d, want %d", summary.Buckets[0].ForegroundMs, tc.wantTotal)
			}
		})
	}
}

func TestAttachHealthClassifiesAliveDegradedMissingAndCheckins(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	// 1-hour window (12 five-minute buckets: [0..5m), [5..10m), ..., [55..60m)).
	summary := BuildTimeline(base, base+60*minMs, 5, nil, nil, nil)
	hbs := []model.Heartbeat{
		{
			TimestampMs:               base + 15*minMs,
			UsageAccessGranted:        true,
			NotificationAccessGranted: true,
			AccessibilityEnabled:      true,
			BatteryOptIgnored:         true,
			ReportIntervalMinutes:     15,
			Source:                    "periodic",
		},
		{
			TimestampMs:               base + 55*minMs,
			UsageAccessGranted:        true,
			NotificationAccessGranted: true,
			AccessibilityEnabled:      false,
			BatteryOptIgnored:         true,
			ReportIntervalMinutes:     15,
			Source:                    "periodic",
		},
	}
	checkins := []model.ServerCheckin{
		{DeviceID: "kid-1", ReceivedAtMs: base + 15*minMs, Endpoint: "report"},
		{DeviceID: "kid-1", ReceivedAtMs: base + 56*minMs, Endpoint: "ping"},
	}

	AttachHealth(&summary, hbs, checkins)

	if summary.TotalHeartbeats != 2 || summary.TotalServerCheckins != 2 {
		t.Fatalf("unexpected totals: hbs=%d checkins=%d", summary.TotalHeartbeats, summary.TotalServerCheckins)
	}
	// Bucket 0 [0..5m) is covered by 15m healthy heartbeat -> alive.
	if summary.Buckets[0].Status != "alive" {
		t.Fatalf("expected bucket 0 alive, got %q", summary.Buckets[0].Status)
	}
	// Bucket 3 [15..20m) has the 15m heartbeat and report checkin -> alive, count 1/1.
	if summary.Buckets[3].Status != "alive" || summary.Buckets[3].HeartbeatCount != 1 || summary.Buckets[3].ServerCheckinCount != 1 {
		t.Fatalf("unexpected bucket 3: %+v", summary.Buckets[3])
	}
	// Bucket 5 [25..30m) is in the gap between 15m+5m=20m and 55m-15m=40m -> missing.
	if summary.Buckets[5].Status != "missing" {
		t.Fatalf("expected bucket 5 missing, got %q", summary.Buckets[5].Status)
	}
	// Bucket 10 [50..55m) is covered by 55m heartbeat with Accessibility OFF -> degraded.
	if summary.Buckets[10].Status != "degraded" || len(summary.Buckets[10].DisabledPermissions) != 1 || summary.Buckets[10].DisabledPermissions[0] != "accessibility" {
		t.Fatalf("unexpected bucket 10: %+v", summary.Buckets[10])
	}
	if summary.AliveBuckets == 0 || summary.DegradedBuckets == 0 || summary.MissingBuckets == 0 {
		t.Fatalf("expected non-zero alive/degraded/missing buckets: %d/%d/%d",
			summary.AliveBuckets, summary.DegradedBuckets, summary.MissingBuckets)
	}
}

func TestAttachHotspot(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	// Nil summary must not panic.
	AttachHotspot(nil, []model.HotspotSession{{ID: "h1", StartMs: base, EndMs: base + minMs, Source: "wifi_ap"}})

	// Nil HotspotSessions slice is normalized to an empty slice when sessions are empty or buckets are empty.
	emptyBuckets := TimelineSummary{WindowStartMs: base, WindowEndMs: base + 10*minMs, BucketMinutes: 5}
	AttachHotspot(&emptyBuckets, []model.HotspotSession{{ID: "h1", StartMs: base, EndMs: base + minMs, Source: "wifi_ap"}})
	if emptyBuckets.HotspotSessions == nil || len(emptyBuckets.HotspotSessions) != 0 || emptyBuckets.TotalHotspotMs != 0 {
		t.Fatalf("expected empty hotspot result for empty buckets, got %+v", emptyBuckets)
	}

	// Non-positive BucketMinutes falls back to 5 minutes.
	fallbackSummary := BuildTimeline(base, base+10*minMs, 5, nil, nil, nil)
	fallbackSummary.BucketMinutes = 0
	AttachHotspot(&fallbackSummary, []model.HotspotSession{
		{ID: "fb", StartMs: base + 3*minMs, EndMs: base + 7*minMs, Source: "wifi_ap"},
	})
	if fallbackSummary.TotalHotspotMs != 4*minMs || fallbackSummary.Buckets[0].HotspotMs != 2*minMs || fallbackSummary.Buckets[1].HotspotMs != 2*minMs {
		t.Fatalf("unexpected fallback bucket hotspot distribution: total=%d buckets=%+v", fallbackSummary.TotalHotspotMs, fallbackSummary.Buckets)
	}

	cases := []struct {
		name           string
		sessions       []model.HotspotSession
		wantTotalMs    int64
		wantBucketMs   []int64
		wantSessionLen int
	}{
		{
			name:           "empty sessions",
			sessions:       nil,
			wantTotalMs:    0,
			wantBucketMs:   []int64{0, 0, 0},
			wantSessionLen: 0,
		},
		{
			name: "zero width and inverted sessions",
			sessions: []model.HotspotSession{
				{ID: "z1", StartMs: base + 2*minMs, EndMs: base + 2*minMs, Source: "wifi_ap"},
				{ID: "z2", StartMs: base + 5*minMs, EndMs: base + 3*minMs, Source: "wifi_ap"},
			},
			wantTotalMs:    0,
			wantBucketMs:   []int64{0, 0, 0},
			wantSessionLen: 0,
		},
		{
			name: "outside window",
			sessions: []model.HotspotSession{
				{ID: "before", StartMs: base - 5*minMs, EndMs: base, Source: "wifi_ap"},
				{ID: "after", StartMs: base + 15*minMs, EndMs: base + 20*minMs, Source: "wifi_ap"},
			},
			wantTotalMs:    0,
			wantBucketMs:   []int64{0, 0, 0},
			wantSessionLen: 0,
		},
		{
			name: "clipped at start and end",
			sessions: []model.HotspotSession{
				{ID: "clip-start", StartMs: base - 4*minMs, EndMs: base + 2*minMs, Source: "wifi_ap"},
				{ID: "clip-end", StartMs: base + 12*minMs, EndMs: base + 20*minMs, Source: "tethering"},
			},
			wantTotalMs:    5 * minMs,
			wantBucketMs:   []int64{2 * minMs, 0, 3 * minMs},
			wantSessionLen: 2,
		},
		{
			name: "overlapping sessions merged across buckets",
			sessions: []model.HotspotSession{
				{ID: "o1", StartMs: base + 2*minMs, EndMs: base + 8*minMs, Source: "wifi_ap"},
				{ID: "o2", StartMs: base + 6*minMs, EndMs: base + 12*minMs, Source: "tethering"},
			},
			wantTotalMs:    10 * minMs,
			wantBucketMs:   []int64{3 * minMs, 5 * minMs, 2 * minMs},
			wantSessionLen: 2,
		},
		{
			name: "spans entire window",
			sessions: []model.HotspotSession{
				{ID: "full", StartMs: base - minMs, EndMs: base + 20*minMs, Source: "wifi_ap"},
			},
			wantTotalMs:    15 * minMs,
			wantBucketMs:   []int64{5 * minMs, 5 * minMs, 5 * minMs},
			wantSessionLen: 1,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			summary := BuildTimeline(base, base+15*minMs, 5, nil, nil, nil)
			AttachHotspot(&summary, tc.sessions)

			if summary.TotalHotspotMs != tc.wantTotalMs {
				t.Fatalf("TotalHotspotMs = %d, want %d", summary.TotalHotspotMs, tc.wantTotalMs)
			}
			if len(summary.HotspotSessions) != tc.wantSessionLen {
				t.Fatalf("len(HotspotSessions) = %d, want %d", len(summary.HotspotSessions), tc.wantSessionLen)
			}
			for _, hs := range summary.HotspotSessions {
				if hs.StartMs < base || hs.EndMs > base+15*minMs || hs.EndMs <= hs.StartMs {
					t.Fatalf("clipped session out of bounds: %+v", hs)
				}
			}
			var bucketSum int64
			for i, want := range tc.wantBucketMs {
				if summary.Buckets[i].HotspotMs != want {
					t.Fatalf("Buckets[%d].HotspotMs = %d, want %d", i, summary.Buckets[i].HotspotMs, want)
				}
				bucketSum += summary.Buckets[i].HotspotMs
			}
			if bucketSum != summary.TotalHotspotMs {
				t.Fatalf("bucket sum = %d, want TotalHotspotMs %d", bucketSum, summary.TotalHotspotMs)
			}
		})
	}
}

func TestAttachMissedCheckinsAndTamperEvents(t *testing.T) {
	const base int64 = 1700000000000
	const minMs int64 = 60 * 1000

	summary := BuildTimeline(base, base+60*minMs, 5, nil, nil, nil)
	hbs := []model.Heartbeat{{TimestampMs: base + 5*minMs, ReportIntervalMinutes: 15}}
	// Check-ins at +0m, +18m (within 15m + 5m leeway -> NOT missed), then +48m (30m gap -> 1 missed at +33m).
	checkins := []model.ServerCheckin{
		{DeviceID: "d1", ReceivedAtMs: base},
		{DeviceID: "d1", ReceivedAtMs: base + 18*minMs},
		{DeviceID: "d1", ReceivedAtMs: base + 48*minMs},
	}
	AttachMissedCheckins(&summary, hbs, checkins, base+55*minMs)
	if summary.TotalMissedCheckins != 1 {
		t.Fatalf("TotalMissedCheckins = %d, want 1", summary.TotalMissedCheckins)
	}
	// +33m falls in bucket 6 (30m..35m).
	if !summary.Buckets[6].MissedCheckin {
		t.Fatalf("expected Buckets[6].MissedCheckin = true")
	}

	events := []model.TamperEvent{
		{ID: 1, DeviceID: "d1", TimestampMs: base + 22*minMs, EventType: "ping_clock_drift", Details: "drifted"},
		{ID: 2, DeviceID: "d1", TimestampMs: base + 90*minMs, EventType: "sig_invalid", Details: "out of window"},
	}
	AttachTamperEvents(&summary, events)
	if summary.TotalTamperEvents != 1 || len(summary.TamperEvents) != 1 {
		t.Fatalf("TotalTamperEvents = %d, want 1", summary.TotalTamperEvents)
	}
	if len(summary.Buckets[4].TamperEvents) != 1 || summary.Buckets[4].TamperEvents[0].EventType != "ping_clock_drift" {
		t.Fatalf("unexpected Buckets[4].TamperEvents: %+v", summary.Buckets[4].TamperEvents)
	}
}
