#!/usr/bin/env python3
"""Restore pinned native sources and Go notices, preserving the reviewed source manifest."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import urllib.request
import zipfile

from fetch_runtime import ROOT, require, runtime_manifest, sha

OUT = ROOT / 'third_party'
RECIPES = 'termux-package-build'
ICONS = 'lucide-0.460.0'
FONTS = {f'jetbrains-mono-2.304/JetBrainsMono-{style}.ttf' for style in ('Regular', 'Medium', 'Bold')}
# Directory hashes cover the files we ship. The SHA256 in sources.json for
# termux-package-build covers the entire upstream ZIP, not this subset.
SNAPSHOTS = {
    RECIPES: '5b32b91b6c3c4a06923823f8acec5425a2694df000290a0986d18319d4ece95d',
    ICONS: 'e9111f88caddb6e9bd188adf3cc08f7e26d5b27912b5d4f01954202f49b64ae0',
}


def archive_names():
    packages = runtime_manifest()
    return {
        'proot': f"proot-v{packages['proot']['version']}.zip",
        'libtalloc': f"talloc-{packages['libtalloc']['version']}.tar.gz",
        'libandroid-shmem': f"libandroid-shmem-v{packages['libandroid-shmem']['version']}.tar.gz",
    }


def source_manifest():
    sources = {}
    for entry in json.loads((OUT / 'sources.json').read_text()):
        name = entry['name']
        require(name not in sources and (OUT / name).resolve().is_relative_to(OUT), f'Invalid source {name}')
        require(entry['url'].startswith('https://'), f'Expected HTTPS source URL for {name}')
        if name != ICONS:
            require(re.fullmatch('[0-9a-f]{64}', entry['sha256']), f'Missing SHA256 for {name}')
        sources[name] = entry
    required = set(archive_names().values()) | FONTS | SNAPSHOTS.keys()
    require(required <= sources.keys(), f'Missing source manifest entries {required - sources.keys()}')
    revision = sources[RECIPES]['revision']
    require(re.fullmatch('[0-9a-f]{40}', revision) and sources[RECIPES]['url'] ==
            f'https://codeload.github.com/termux/termux-packages/zip/{revision}', 'Invalid Termux snapshot revision')
    return sources


def check_sources():
    sources = source_manifest()
    for name, entry in sources.items():
        path = OUT / name
        if name in SNAPSHOTS:
            digest = hashlib.sha256()
            for child in sorted(path.rglob('*')):
                require(not child.is_symlink(), f'Unexpected source link {child}')
                if child.is_file():
                    digest.update(child.relative_to(path).as_posix().encode() + b'\0' + hashlib.sha256(child.read_bytes()).digest())
            require(digest.hexdigest() == SNAPSHOTS[name], f'Missing or changed source snapshot {name}')
        else:
            require(path.is_file() and not path.is_symlink() and sha(path.read_bytes()) == entry['sha256'],
                    f'Missing or changed source {name}')
    check_framework(sources[RECIPES])
    for package, name in archive_names().items():
        recipe = (OUT / RECIPES / 'packages' / package / 'build.sh').read_text()
        require(f"TERMUX_PKG_SHA256={sources[name]['sha256']}" in recipe, f'Wrong source for {package}')
    modules = re.findall(r'^\s*([\w.\-/]+)\s+(v\S+)', (ROOT / 'core-go/go.mod').read_text(), re.M)
    require(modules, 'No versioned Go modules found')
    for module, version in modules:
        notice = OUT / 'go-notices' / (module.replace('/', '_') + '@' + version) / 'LICENSE'
        require(notice.is_file() and notice.stat().st_size, f'Missing {notice}')


def check_framework(snapshot):
    framework = OUT / 'termux-build-framework.zip'
    require(framework.is_file() and not framework.is_symlink(), 'Missing Termux build framework')
    require(sha(framework.read_bytes()) == snapshot['frameworkSha256'], 'Termux build framework mismatch')


def framework_zip(full, prefix):
    # Keep original ZIP metadata (including Unix executable bits and symlinks)
    # and the build framework, without redistributing unrelated package trees.
    content = io.BytesIO()
    with zipfile.ZipFile(content, 'w') as dest:
        for item in sorted(full.infolist(), key=lambda entry: entry.filename):
            if item.is_dir() or not item.filename.startswith(prefix):
                continue
            rel = item.filename[len(prefix):]
            if '/' not in rel or rel.startswith(('scripts/', 'ndk-patches/', 'packages/proot/',
                                                 'packages/libtalloc/', 'packages/libandroid-shmem/')):
                data = full.read(item)
                item.compress_type = zipfile.ZIP_STORED
                dest.writestr(item, data)
    return content.getvalue()


def download(entry):
    with urllib.request.urlopen(entry['url'], timeout=90) as response:
        data = response.read()
    require(sha(data) == entry['sha256'], f"Archive digest mismatch for {entry['name']}")
    return data


def save(name, data):
    path = OUT / name
    require(path.resolve().is_relative_to(OUT) and not path.is_symlink(), f'Unexpected output path {name}')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def bundle():
    sources = source_manifest()
    for name in archive_names().values():
        save(name, download(sources[name]))
    snapshot = sources[RECIPES]
    prefix = 'termux-packages-' + snapshot['revision'] + '/'
    packages = tuple(f'packages/{p}/' for p in archive_names())
    with zipfile.ZipFile(io.BytesIO(download(snapshot))) as archive:
        framework = framework_zip(archive, prefix)
        require(sha(framework) == snapshot['frameworkSha256'], 'Termux framework extraction mismatch')
        save('termux-build-framework.zip', framework)
        for item in archive.infolist():
            if item.is_dir() or not item.filename.startswith(prefix):
                continue
            rel = item.filename[len(prefix):]
            if rel.startswith(packages) or rel in ('LICENSE', 'README.md', 'build-package.sh'):
                save(Path(RECIPES) / rel, archive.read(item))
    # Query the packages linked into the actual target, including transitive modules.
    modules = subprocess.check_output([
        'go', 'list', '-mod=readonly', '-deps', '-f',
        '{{with .Module}}{{if .Version}}{{.Path}}\t{{.Version}}\t{{.Dir}}{{end}}{{end}}', '.',
    ], cwd=ROOT / 'core-go', env={**os.environ, 'CGO_ENABLED': '0', 'GOOS': 'linux', 'GOARCH': 'arm64'}, text=True)
    for line in sorted(set(modules.splitlines()) - {''}):
        module, version, directory = line.split('\t')
        require(directory, f'Missing module source {module}')
        dest = Path('go-notices') / (module.replace('/', '_') + '@' + version)
        for path in Path(directory).iterdir():
            if path.is_file() and path.name.upper().startswith(('LICENSE', 'COPYING', 'NOTICE', 'AUTHORS', 'PATENTS')):
                save(dest / path.name, path.read_bytes())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Check existing snapshots and licenses offline')
    if not parser.parse_args().check:
        bundle()
    check_sources()
    print('Verified bundled native sources, build snapshot, fonts, icons and Go licenses')
