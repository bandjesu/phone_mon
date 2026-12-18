package web

import (
	"io/fs"
	"testing"
)

func TestStaticFSEmbedsAssets(t *testing.T) {
	t.Parallel()
	staticFS := StaticFS()
	assets := []string{"index.html", "app.css", "app.js", "qr.js"}

	for _, name := range assets {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			data, err := fs.ReadFile(staticFS, name)
			if err != nil {
				t.Fatalf("fs.ReadFile(%q) failed: %v", name, err)
			}
			if len(data) == 0 {
				t.Fatalf("embedded asset %q is empty", name)
			}
		})
	}
}
