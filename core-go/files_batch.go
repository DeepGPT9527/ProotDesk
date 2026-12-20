package main

import (
	"archive/tar"
	"compress/gzip"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path"
	"strings"
)

// The request is a private snapshot of visible guest entries. Open every
// selected node before the first mutation, then use the same checked nodes.
type fsBatch struct {
	Action    string    `json:"action"`
	Target    string    `json:"target"`
	Entries   []fsEntry `json:"entries"`
	Recursive bool      `json:"recursive"`
}

func (n *fsNamespace) batchFile(file string) (map[string]any, error) {
	f, _, err := fsRegularHost(file, fsMaxManifest)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var req fsBatch
	d := json.NewDecoder(io.LimitReader(f, fsMaxManifest+1))
	d.DisallowUnknownFields()
	if err = d.Decode(&req); err != nil {
		return nil, err
	}
	if d.Decode(new(any)) != io.EOF {
		return nil, errors.New("unexpected selection data")
	}
	return n.batch(req)
}

func (n *fsNamespace) batch(req fsBatch) (map[string]any, error) {
	if len(req.Entries) < 1 || len(req.Entries) > 64 {
		return nil, errors.New("invalid selection count")
	}
	switch req.Action {
	case "copy", "move", "archive":
		if req.Recursive || path.Clean(req.Target) != req.Target || fsGuest(req.Target) != nil {
			return nil, errors.New("invalid batch destination")
		}
	case "delete":
		if req.Target != "" {
			return nil, errors.New("unexpected delete destination")
		}
	default:
		return nil, errors.New("unknown batch operation")
	}
	var sources, targets []*fsNode
	directory := path.Dir(req.Entries[0].Path)
	seen := map[string]bool{}
	for _, entry := range req.Entries {
		if seen[entry.Path] || path.Dir(entry.Path) != directory || path.Clean(entry.Path) != entry.Path {
			return nil, errors.New("invalid selection paths")
		}
		seen[entry.Path] = true
		src, err := n.resolve(entry.Path, false, false)
		if err != nil {
			return nil, err
		}
		defer src.close()
		if err = n.mutable(src); err != nil {
			return nil, err
		}
		if n.entryFor(src) != entry {
			return nil, errors.New("selected entry changed")
		}
		sources = append(sources, src)
		if req.Action == "delete" {
			if entry.Kind == "directory" && !req.Recursive {
				return nil, errors.New("directory deletion requires confirmation")
			}
			continue
		}
		dest := req.Target
		if req.Action != "archive" {
			dest = path.Join(dest, entry.Name)
		}
		// Check against the entire selection. Writing into a later selected
		// directory would change its contents before it could be processed.
		if len(targets) == 0 || req.Action != "archive" {
			dst, err := n.resolve(dest, false, true)
			if err != nil {
				return nil, err
			}
			defer dst.close()
			if err = n.mutable(dst); err != nil {
				return nil, err
			}
			if dst.guest != dest {
				return nil, errors.New("destination path changed")
			}
			if !dst.missing {
				return nil, errors.New("batch never overwrites")
			}
			if req.Action == "move" && src.fence != dst.fence {
				return nil, errors.New("rename across mount fence is forbidden")
			}
			targets = append(targets, dst)
		}
	}
	for _, dst := range targets {
		for _, src := range sources {
			if dst.host == src.host || strings.HasPrefix(dst.host, src.host+"/") {
				return nil, errors.New("cannot place selection inside itself")
			}
		}
	}
	result := map[string]any{"stage": "fs", "type": "batch", "completed": 0}
	if req.Action == "archive" {
		if err := archiveSelection(sources, targets[0]); err != nil {
			return result, err
		}
		result["completed"] = len(sources)
		return result, nil
	}
	for i, src := range sources {
		if err := src.checkParent(); err != nil {
			return result, err
		}
		var err error
		switch req.Action {
		case "delete":
			_, err = n.deleteNode(src, req.Recursive)
		case "move":
			_, err = n.renameNodes(src, targets[i])
		case "copy":
			dst := targets[i]
			if err = dst.checkParent(); err != nil {
				return result, err
			}
			err = copyPathChecked(src.host, dst.host, defaultTransferLimits, func(payload, to string) error {
				if e := src.checkParent(); e != nil {
					return e
				}
				if e := dst.checkParent(); e != nil {
					return e
				}
				return renameNewPath(payload, to)
			}, false)
		}
		if err != nil {
			return result, err
		}
		result["completed"] = i + 1
	}
	return result, nil
}

func archiveSelection(sources []*fsNode, dst *fsNode) error {
	check := func() error {
		for _, src := range sources {
			if err := src.checkParent(); err != nil {
				return err
			}
		}
		return nil
	}
	return fsPublish(dst, false, check, func(payload string) (err error) {
		out, err := os.OpenFile(payload, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return err
		}
		defer func() {
			if e := out.Close(); err == nil {
				err = e
			}
		}()
		gz := gzip.NewWriter(&backupWriter{out, fsMaxExport})
		tw := tar.NewWriter(gz)
		left := defaultTransferLimits
		admit := func(h *tar.Header) error {
			if h.Size < 0 || h.Size > left.bytes || left.files < 1 || len(h.Name) > 4096 {
				return errors.New("archive selection limit exceeded")
			}
			left.files--
			left.bytes -= h.Size
			return nil
		}
		for _, src := range sources {
			if err = src.checkParent(); err != nil {
				return err
			}
			if err = appendTarTree(tw, src.host, src.name, left, admit); err != nil {
				return err
			}
		}
		if err = tw.Close(); err != nil {
			return err
		}
		if err = gz.Close(); err != nil {
			return err
		}
		return out.Sync()
	})
}
