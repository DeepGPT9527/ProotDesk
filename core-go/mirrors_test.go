package main

import (
	"strings"
	"testing"
)

func TestMirrorAddsLibraryAndPreservesOrder(t *testing.T) {
	got, e := mirrorCandidates("alpine:latest", []string{"first.example", "second.example", "first.example"})
	if e != nil {
		t.Fatal(e)
	}
	want := []string{"first.example/library/alpine:latest", "second.example/library/alpine:latest", "alpine:latest"}
	if len(got) != len(want) {
		t.Fatal(got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatal(got)
		}
	}
}
func TestMirrorPreservesNamespace(t *testing.T) {
	got, e := mirrorCandidates("owner/app:v2", []string{"mirror.example"})
	if e != nil || got[0] != "mirror.example/owner/app:v2" {
		t.Fatal(got, e)
	}
}
func TestMirrorDoesNotRewriteOtherRegistry(t *testing.T) {
	ref := "ghcr.io/owner/app:v1"
	got, e := mirrorCandidates(ref, []string{"mirror.example"})
	if e != nil || len(got) != 1 || got[0] != ref {
		t.Fatal(got, e)
	}
}
func TestMirrorPreservesDigest(t *testing.T) {
	hash := "sha256:" + strings.Repeat("a", 64)
	got, e := mirrorCandidates("alpine@"+hash, []string{"mirror.example"})
	if e != nil || got[0] != "mirror.example/library/alpine@"+hash {
		t.Fatal(got, e)
	}
}
func TestMirrorRejectsUrlOrCredentials(t *testing.T) {
	for _, m := range []string{"https://mirror.example", "user:secret@mirror.example"} {
		if _, e := mirrorCandidates("alpine", []string{m}); e == nil {
			t.Fatal(m)
		}
	}
}
