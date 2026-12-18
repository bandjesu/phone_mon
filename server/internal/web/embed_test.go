package web

import (
	"io/fs"
	"regexp"
	"strings"
	"testing"
)

func TestStaticFSEmbedsAssets(t *testing.T) {
	t.Parallel()
	staticFS := StaticFS()
	assets := []string{"index.html", "app.css", "helpers.js", "qr.js", "app.js"}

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

	entries, err := fs.ReadDir(staticFS, ".")
	if err != nil {
		t.Fatalf("fs.ReadDir failed: %v", err)
	}
	jsCount := 0
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".js") {
			continue
		}
		jsCount++
		data, readErr := fs.ReadFile(staticFS, entry.Name())
		if readErr != nil {
			t.Fatalf("fs.ReadFile(%q) failed: %v", entry.Name(), readErr)
		}
		if len(data) == 0 {
			t.Fatalf("embedded JS asset %q is empty", entry.Name())
		}
	}
	if jsCount < 3 {
		t.Fatalf("expected at least 3 embedded JS files, found %d", jsCount)
	}
}

func TestRequiredElementsExistInIndexHTML(t *testing.T) {
	t.Parallel()
	staticFS := StaticFS()

	htmlBytes, err := fs.ReadFile(staticFS, "index.html")
	if err != nil {
		t.Fatalf("fs.ReadFile(index.html) failed: %v", err)
	}
	jsBytes, err := fs.ReadFile(staticFS, "app.js")
	if err != nil {
		t.Fatalf("fs.ReadFile(app.js) failed: %v", err)
	}

	html := string(htmlBytes)
	js := string(jsBytes)

	re := regexp.MustCompile(`requireElement\(['"]([A-Za-z0-9_-]+)['"]\)`)
	matches := re.FindAllStringSubmatch(js, -1)
	if len(matches) == 0 {
		t.Fatal("expected at least one requireElement call in app.js")
	}

	seen := make(map[string]struct{}, len(matches))
	for _, m := range matches {
		id := m[1]
		if _, ok := seen[id]; ok {
			continue
		}
		seen[id] = struct{}{}
		needle := `id="` + id + `"`
		if !strings.Contains(html, needle) {
			t.Errorf("index.html is missing required element %s referenced by app.js", needle)
		}
	}
}

func TestIndexHTMLStrictCSPCompliance(t *testing.T) {
	t.Parallel()
	staticFS := StaticFS()

	htmlBytes, err := fs.ReadFile(staticFS, "index.html")
	if err != nil {
		t.Fatalf("fs.ReadFile(index.html) failed: %v", err)
	}
	html := string(htmlBytes)

	// Reject any <script> tag that omits a src attribute.
	scriptTagRe := regexp.MustCompile(`(?i)<script\b[^>]*>`)
	srcAttrRe := regexp.MustCompile(`(?i)\bsrc\s*=`)
	for _, tag := range scriptTagRe.FindAllString(html, -1) {
		if !srcAttrRe.MatchString(tag) {
			t.Errorf("index.html contains inline script tag without src: %s", tag)
		}
	}

	// Reject inline event handlers such as onclick= or onload=.
	inlineHandlerRe := regexp.MustCompile(`(?i)\bon[a-z]+\s*=`)
	if match := inlineHandlerRe.FindString(html); match != "" {
		t.Errorf("index.html contains inline event handler: %s", match)
	}

	// Reject inline style attributes.
	inlineStyleRe := regexp.MustCompile(`(?i)\bstyle\s*=`)
	if match := inlineStyleRe.FindString(html); match != "" {
		t.Errorf("index.html contains inline style attribute: %s", match)
	}
}
