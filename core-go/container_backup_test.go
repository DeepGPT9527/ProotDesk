package main

import (
	"archive/tar"
	"compress/gzip"
	"fmt"
	"io"
	"os"
	"testing"
)

func TestContainerBackupIncludesMountedData(t *testing.T) {
	d := t.TempDir()
	for _, s := range []string{"rootfs", "volume"} {
		if e := os.Mkdir(d+"/"+s, 0700); e != nil {
			t.Fatal(e)
		}
	}
	for _, s := range []string{"rootfs/data", "volume/file", "config.json", "meta.json", "single"} {
		if e := os.WriteFile(d+"/"+s, []byte(s), 0600); e != nil {
			t.Fatal(e)
		}
	}
	m := fmt.Sprintf(`{"rootfs":"%s/rootfs","mounts":[{"source":"%s/volume","target":"/data","kind":"directory"},{"source":"%s/single","target":"/single","kind":"file"}]}`, d, d, d)
	if e := os.WriteFile(d+"/ns", []byte(m), 0600); e != nil {
		t.Fatal(e)
	}
	if e := containerBackup(d+"/ns", d+"/out", io.Discard); e != nil {
		t.Fatal(e)
	}
	f, e := os.Open(d + "/out")
	if e != nil {
		t.Fatal(e)
	}
	defer f.Close()
	g, e := gzip.NewReader(f)
	if e != nil {
		t.Fatal(e)
	}
	defer g.Close()
	r := tar.NewReader(g)
	files := map[string]string{}
	for {
		h, e := r.Next()
		if e == io.EOF {
			break
		}
		if e != nil {
			t.Fatal(e)
		}
		b, e := io.ReadAll(r)
		if e != nil {
			t.Fatal(e)
		}
		files[h.Name] = string(b)
	}
	for k, v := range map[string]string{"rootfs/data": "rootfs/data", "mounts/0/file": "volume/file", "mounts/1": "single", "meta.json": "meta.json", "config.json": "config.json"} {
		if files[k] != v {
			t.Fatal(k)
		}
	}
}
