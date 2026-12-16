package main

import (
	"encoding/json"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"os"
	"path/filepath"
	"testing"
)

func objectFixture(t *testing.T) string {
	t.Helper()
	p := t.TempDir()
	if e := os.MkdirAll(filepath.Join(p, "rootfs/app/data"), 0755); e != nil {
		t.Fatal(e)
	}
	config := filepath.Join(p, "rootfs/app/data/config")
	if e := os.WriteFile(config, []byte("original"), 0750); e != nil {
		t.Fatal(e)
	}
	// Creation mode is filtered by umask (Termux commonly uses 077).
	// Make the fixture deterministic without changing copyTree's mode preservation.
	if e := os.Chmod(config, 0750); e != nil {
		t.Fatal(e)
	}
	return p
}
func TestMetadataPortsVolumesAndBytes(t *testing.T) {
	p := objectFixture(t)
	cfg, e := metadataConfig("fixture:latest", "sha256:fixture", v1.Config{WorkingDir: "/app", Cmd: []string{"serve", "hello world"}, Env: []string{"A=x=y"}, ExposedPorts: map[string]struct{}{"443/tcp": {}, "80/tcp": {}, "53/udp": {}}, Volumes: map[string]struct{}{"/app/data": {}, "/app/config": {}}}, filepath.Join(p, "rootfs"))
	if e != nil {
		t.Fatal(e)
	}
	if len(cfg.ExposedPorts) != 3 || cfg.ExposedPorts[0] != "443/tcp" || cfg.Volumes[0] != "/app/config" || cfg.RootfsBytes != 8 {
		t.Fatalf("bad metadata: %+v", cfg)
	}
}
func TestLegacyConfigStillLoads(t *testing.T) {
	var c Config
	if e := json.Unmarshal([]byte(`{"image":"old","cmd":["/app"]}`), &c); e != nil {
		t.Fatal(e)
	}
	if len(c.Volumes) != 0 || len(c.ExposedPorts) != 0 || c.Image != "old" {
		t.Fatal(c)
	}
}
func TestVolumeCopiesDefaultsIndependently(t *testing.T) {
	p := objectFixture(t)
	dest := filepath.Join(t.TempDir(), "volume")
	if e := initVolume(p, "/app/data", dest); e != nil {
		t.Fatal(e)
	}
	b, e := os.ReadFile(filepath.Join(dest, "config"))
	if e != nil || string(b) != "original" {
		t.Fatal(e)
	}
	os.WriteFile(filepath.Join(dest, "config"), []byte("changed"), 0750)
	b, _ = os.ReadFile(filepath.Join(p, "rootfs/app/data/config"))
	if string(b) != "original" {
		t.Fatal("shared file")
	}
	st, _ := os.Stat(filepath.Join(dest, "config"))
	if st.Mode().Perm() != 0750 {
		t.Fatal(st.Mode())
	}
}
func TestVolumeMissingTargetCreatesEmpty(t *testing.T) {
	p := objectFixture(t)
	dest := filepath.Join(t.TempDir(), "volume")
	if e := initVolume(p, "/missing/data", dest); e != nil {
		t.Fatal(e)
	}
	entries, e := os.ReadDir(dest)
	if e != nil || len(entries) != 0 {
		t.Fatal(e)
	}
}
func TestVolumeCannotOverwriteExisting(t *testing.T) {
	p := objectFixture(t)
	dest := t.TempDir()
	os.WriteFile(filepath.Join(dest, "keep"), []byte("safe"), 0600)
	if initVolume(p, "/app/data", dest) == nil {
		t.Fatal("overwrite accepted")
	}
	b, _ := os.ReadFile(filepath.Join(dest, "keep"))
	if string(b) != "safe" {
		t.Fatal("data lost")
	}
}
func TestVolumeResolvesGuestLinkNotHost(t *testing.T) {
	p := objectFixture(t)
	os.Symlink("/app/data", filepath.Join(p, "rootfs/linked"))
	dest := filepath.Join(t.TempDir(), "volume")
	if e := initVolume(p, "/linked", dest); e != nil {
		t.Fatal(e)
	}
	if _, e := os.Stat(filepath.Join(dest, "config")); e != nil {
		t.Fatal(e)
	}
	outside := t.TempDir()
	os.WriteFile(filepath.Join(outside, "secret"), []byte("host"), 0600)
	os.Symlink(outside, filepath.Join(p, "rootfs/outside"))
	d2 := filepath.Join(t.TempDir(), "volume")
	if e := initVolume(p, "/outside", d2); e != nil {
		t.Fatal(e)
	}
	if _, e := os.Stat(filepath.Join(d2, "secret")); !os.IsNotExist(e) {
		t.Fatal("host followed")
	}
}
func TestVolumeRejectsUnsafeAndFileTargets(t *testing.T) {
	p := objectFixture(t)
	for _, guest := range []string{"/", "relative", "/app/../data", "/app/data/config"} {
		dest := filepath.Join(t.TempDir(), "volume")
		if initVolume(p, guest, dest) == nil {
			t.Fatal(guest)
		}
		if _, e := os.Stat(dest); !os.IsNotExist(e) {
			t.Fatal("failed target committed")
		}
	}
}
func TestVolumePreservesLinksAndSizeIgnoresHost(t *testing.T) {
	p := objectFixture(t)
	outside := t.TempDir()
	os.WriteFile(filepath.Join(outside, "large"), make([]byte, 100), 0600)
	os.Symlink(outside, filepath.Join(p, "rootfs/app/data/link"))
	size, e := treeBytes(filepath.Join(p, "rootfs"))
	if e != nil || size != 8 {
		t.Fatal(size, e)
	}
	dest := filepath.Join(t.TempDir(), "volume")
	if e := initVolume(p, "/app/data", dest); e != nil {
		t.Fatal(e)
	}
	target, e := os.Readlink(filepath.Join(dest, "link"))
	if e != nil || target != outside {
		t.Fatal(target, e)
	}
}
