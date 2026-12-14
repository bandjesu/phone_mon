package model

import (
	"strings"
	"testing"
)

func TestReportBatchValidate(t *testing.T) {
	validBatch := func() ReportBatch {
		return ReportBatch{
			BatchID:     "batch-001",
			DeviceID:    "pixel-7a-kid",
			DeviceLabel: "Kid Pixel",
			SentAtMs:    1700000000000,
			AppSessions: []AppSession{
				{
					ID:          "app-1",
					PackageName: "com.whatsapp",
					AppLabel:    "WhatsApp",
					StartMs:     1700000000000,
					EndMs:       1700000300000,
					Category:    "foreground",
				},
			},
			PipSessions: []PipSession{
				{
					ID:           "pip-1",
					PipPackage:   "com.netflix.mediaclient",
					PipAppLabel:  "Netflix",
					UnderPackage: "com.whatsapp",
					StartMs:      1700000060000,
					EndMs:        1700000180000,
					Source:       "accessibility",
				},
			},
			MediaSessions: []MediaSession{
				{
					ID:          "med-1",
					PackageName: "com.spotify.music",
					AppLabel:    "Spotify",
					StartMs:     1700000400000,
					EndMs:       1700000900000,
					ScreenState: "locked",
					AudioOutput: "earphones_bt",
				},
			},
			Heartbeat: &Heartbeat{
				TimestampMs:               1700000900000,
				UsageAccessGranted:        true,
				NotificationAccessGranted: true,
				AccessibilityEnabled:      true,
				BatteryOptIgnored:         true,
				AppVersion:                "1.0.0",
				AndroidSDK:                35,
				DeviceModel:               "Pixel 7a",
			},
		}
	}

	cases := []struct {
		name    string
		mutate  func(*ReportBatch)
		wantErr bool
	}{
		{name: "valid full batch", mutate: func(*ReportBatch) {}, wantErr: false},
		{name: "empty batch id", mutate: func(b *ReportBatch) { b.BatchID = "" }, wantErr: true},
		{name: "invalid device id chars", mutate: func(b *ReportBatch) { b.DeviceID = "../bad" }, wantErr: true},
		{name: "non-positive sent_at_ms", mutate: func(b *ReportBatch) { b.SentAtMs = 0 }, wantErr: true},
		{name: "inverted app interval", mutate: func(b *ReportBatch) { b.AppSessions[0].EndMs = b.AppSessions[0].StartMs }, wantErr: true},
		{name: "invalid app category", mutate: func(b *ReportBatch) { b.AppSessions[0].Category = "background" }, wantErr: true},
		{name: "invalid pip source", mutate: func(b *ReportBatch) { b.PipSessions[0].Source = "guess" }, wantErr: true},
		{name: "invalid media screen state", mutate: func(b *ReportBatch) { b.MediaSessions[0].ScreenState = "off" }, wantErr: true},
		{name: "invalid media audio output", mutate: func(b *ReportBatch) { b.MediaSessions[0].AudioOutput = "hdmi" }, wantErr: true},
		{name: "duration over 24h", mutate: func(b *ReportBatch) {
			b.AppSessions[0].EndMs = b.AppSessions[0].StartMs + MaxSessionDurationMs + 1
		}, wantErr: true},
		{name: "invalid heartbeat ts", mutate: func(b *ReportBatch) { b.Heartbeat.TimestampMs = 0 }, wantErr: true},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			b := validBatch()
			tc.mutate(&b)
			err := b.Validate()
			if tc.wantErr && err == nil {
				t.Fatalf("expected error, got nil")
			}
			if !tc.wantErr && err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
		})
	}
}

func TestValidDeviceID(t *testing.T) {
	cases := []struct {
		name string
		id   string
		want bool
	}{
		{name: "alphanumeric with hyphen", id: "kid-phone-1", want: true},
		{name: "dots and underscores", id: "device_01.home", want: true},
		{name: "max length 64", id: strings.Repeat("a", 64), want: true},
		{name: "empty", id: "", want: false},
		{name: "too long 65", id: strings.Repeat("a", 65), want: false},
		{name: "path traversal", id: "../bad", want: false},
		{name: "whitespace", id: "kid phone", want: false},
		{name: "slash", id: "kid/phone", want: false},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := ValidDeviceID(tc.id); got != tc.want {
				t.Fatalf("ValidDeviceID(%q) = %v, want %v", tc.id, got, tc.want)
			}
		})
	}
}

func TestNormalizeClientCertCN(t *testing.T) {
	cases := []struct {
		name string
		raw  string
		want string
	}{
		{name: "empty", raw: "", want: ""},
		{name: "whitespace only", raw: "   \t  ", want: ""},
		{name: "bare CN", raw: "kid-phone-1", want: "kid-phone-1"},
		{name: "bare CN with spaces", raw: "  kid-phone-1  ", want: "kid-phone-1"},
		{name: "RFC 2253 CN first", raw: "CN=kid-phone-1,O=Home", want: "kid-phone-1"},
		{name: "RFC 2253 CN middle with spaces", raw: "O=Home, CN=kid-phone-1 , C=US", want: "kid-phone-1"},
		{name: "RFC 2253 single CN", raw: "CN=kid-phone-1", want: "kid-phone-1"},
		{name: "RFC 2253 lowercase cn", raw: "o=Home,cn=kid-phone-1", want: "kid-phone-1"},
		{name: "RFC 2253 multi-valued RDN", raw: "OU=Kids+CN=kid-phone-1,O=Home", want: "kid-phone-1"},
		{name: "RFC 2253 escaped comma in O", raw: `O=Home\, Inc,CN=kid-phone-1`, want: "kid-phone-1"},
		{name: "RFC 2253 missing CN", raw: "O=Home,C=US", want: ""},
		{name: "RFC 2253 empty CN value", raw: "CN=,O=Home", want: ""},
		{name: "OpenSSL slash CN only", raw: "/CN=kid-phone-1", want: "kid-phone-1"},
		{name: "OpenSSL slash full DN", raw: "/C=US/O=Home/CN=kid-phone-1/OU=Kids", want: "kid-phone-1"},
		{name: "OpenSSL slash lowercase cn", raw: "/O=Home/cn=kid-phone-1 ", want: "kid-phone-1"},
		{name: "OpenSSL slash missing CN", raw: "/C=US/O=Home", want: ""},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := NormalizeClientCertCN(tc.raw); got != tc.want {
				t.Fatalf("NormalizeClientCertCN(%q) = %q, want %q", tc.raw, got, tc.want)
			}
		})
	}
}

func TestProfileValidation(t *testing.T) {
	if !ValidProfileID("alex-1") {
		t.Fatalf("expected alex-1 to be valid")
	}
	if ValidProfileID("../bad") || ValidProfileID("") {
		t.Fatalf("expected invalid profile IDs to fail")
	}
	if err := ValidateProfileName("Alex"); err != nil {
		t.Fatalf("expected valid display name, got %v", err)
	}
	if err := ValidateProfileName("   "); err == nil {
		t.Fatalf("expected blank display name to fail")
	}
}
