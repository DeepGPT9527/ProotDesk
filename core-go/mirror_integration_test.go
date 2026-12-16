package main

import (
	"encoding/json"
	"github.com/google/go-containerregistry/pkg/name"
	"github.com/google/go-containerregistry/pkg/registry"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/mutate"
	"github.com/google/go-containerregistry/pkg/v1/random"
	"github.com/google/go-containerregistry/pkg/v1/remote"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestMirrorFallbackPullsArmImageAndMetadata(t *testing.T) {
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	good := httptest.NewServer(registry.New())
	defer good.Close()
	bad := httptest.NewServer(http.NotFoundHandler())
	defer bad.Close()
	img, err := random.Image(16, 1)
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := img.ConfigFile()
	if err != nil {
		t.Fatal(err)
	}
	cfg.OS = "linux"
	cfg.Architecture = "arm64"
	cfg.Config.WorkingDir = "/app"
	cfg.Config.Cmd = []string{"serve", "hello world"}
	cfg.Config.ExposedPorts = map[string]struct{}{"8080/tcp": {}, "5353/udp": {}}
	cfg.Config.Volumes = map[string]struct{}{"/var/lib/demo": {}}
	img, err = mutate.ConfigFile(img, cfg)
	if err != nil {
		t.Fatal(err)
	}
	tag, err := name.NewTag(good.Listener.Addr().String()+"/library/demo:latest", name.Insecure)
	if err != nil {
		t.Fatal(err)
	}
	if err = remote.Write(tag, img); err != nil {
		t.Fatal(err)
	}
	raw, _ := json.Marshal([]string{bad.Listener.Addr().String(), good.Listener.Addr().String()})
	t.Setenv("PROOTDESK_MIRRORS", string(raw))
	dest := filepath.Join(t.TempDir(), "image")
	if err = pull("demo:latest", dest); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(filepath.Join(dest, "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	var out Config
	if err = json.Unmarshal(data, &out); err != nil {
		t.Fatal(err)
	}
	if out.Image != "demo:latest" || out.Platform != "linux/arm64" || out.WorkingDir != "/app" || len(out.ExposedPorts) != 2 || len(out.Volumes) != 1 || out.RootfsBytes <= 0 {
		t.Fatalf("bad config %+v", out)
	}
	if err = verify(filepath.Join(dest, "rootfs")); err != nil {
		t.Fatal(err)
	}
	var _ v1.Image = img
}
