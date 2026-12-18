// Package web embeds the dashboard static assets into the server binary.
package web

import (
	"embed"
	"io/fs"
)

//go:generate tsc -p tsconfig.json
//go:embed static/*
var rawFS embed.FS

// StaticFS returns the embedded filesystem rooted at static/.
func StaticFS() fs.FS {
	sub, err := fs.Sub(rawFS, "static")
	if err != nil {
		panic(err)
	}
	return sub
}
