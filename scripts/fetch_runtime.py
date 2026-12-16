#!/usr/bin/env python3
"""Fetch the pinned Termux runtime, or check the bundled binaries offline."""
import argparse
import hashlib
import json
import subprocess
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JNI = ROOT / 'android-app/app/src/main/jniLibs/arm64-v8a'
REPO = 'https://packages.termux.dev/apt/termux-main/pool/main'
# Hashes of the bundled files let offline builds check the exact extracted bytes.
# Fetching also checks the upstream .deb digest in docs/runtime-dependencies.json.
PACKAGES = {
    'proot': {
        'proot': ('libproot.so', '3621937c1c5a98d0d39ca599af573a6bc15128690606d535e8b05da00cec4f41'),
        'loader': ('libproot-loader.so', '1da54355333cca3fb6ee10e3b82a24df24fb230c99241ce83809bf9e240609b5'),
        'loader32': ('libproot-loader32.so', 'c429996fee730e1a4fe12625b22dab5a5bc2847a4cae274d36fd4a19cd8299a8'),
    },
    'libtalloc': {
        'libtalloc.so.2': ('libtalloc.so', '742b438c4d09e276985a61d44164c9de207b6d8cc268f3018cb3001961bcb309'),
    },
    'libandroid-shmem': {
        'libandroid-shmem.so': ('libandroid-shmem.so', '84475798e07c8174dbbfaec70a827fdb02f19ffa69a589380c13e7507fd0e731'),
    },
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def runtime_manifest():
    packages = {}
    for entry in json.loads((ROOT / 'docs/runtime-dependencies.json').read_text()):
        name = entry['package']
        require(name in PACKAGES and name not in packages, f'Unknown or duplicate package {name}')
        version = entry['version']
        require(all(n.isdecimal() for n in version.split('.')), f'Invalid version for {name}')
        bucket = name[:4] if name.startswith('lib') else name[0]
        url = f'{REPO}/{bucket}/{name}/{name}_{version}_aarch64.deb'
        require(entry['url'] == url, f'Unexpected package URL for {name}')
        digest = entry['sha256']
        require(len(digest) == 64 and all(c in '0123456789abcdef' for c in digest), f'Invalid SHA256 for {name}')
        packages[name] = entry
    require(packages.keys() == PACKAGES.keys(), 'Incomplete Termux package manifest')
    return packages


def verify_elf(name, content):
    loader32 = name == 'libproot-loader32.so'
    require(content[:6] == (b'\x7fELF\x01\x01' if loader32 else b'\x7fELF\x02\x01') and
            int.from_bytes(content[18:20], 'little') == (40 if loader32 else 183), f'Wrong ABI for {name}')


def check_runtime(directory=JNI):
    runtime_manifest()
    for mapping in PACKAGES.values():
        for name, expected in mapping.values():
            path = directory / name
            require(path.is_file() and not path.is_symlink(), f'Missing runtime file {name}')
            data = path.read_bytes()
            verify_elf(name, data)
            require(sha(data) == expected, f'Unexpected runtime SHA256 for {name}')


def fetch():
    with tempfile.TemporaryDirectory() as tmp:
        staging = Path(tmp)
        for name, entry in runtime_manifest().items():
            package = staging / name
            package.mkdir()
            with urllib.request.urlopen(entry['url'], timeout=60) as response:
                data = response.read()
            require(sha(data) == entry['sha256'], f'Package SHA256 mismatch for {name}')
            (package / 'package.deb').write_bytes(data)
            subprocess.run(['ar', 'x', 'package.deb'], cwd=package, check=True)
            archive, = package.glob('data.tar.*')
            subprocess.run(['tar', 'xf', archive], cwd=package, check=True)
            for src, (target, _) in PACKAGES[name].items():
                source, = [path for path in package.rglob(src) if path.is_file()]
                require(source.resolve().is_relative_to(package), f'Invalid package path for {src}')
                (staging / target).write_bytes(source.read_bytes())
        # A failed download or digest check must leave the whole installed set intact.
        check_runtime(staging)
        JNI.mkdir(parents=True, exist_ok=True)
        for path in staging.glob('*.so'):
            dest = JNI / path.name
            require(not dest.is_symlink(), f'Refusing output symlink {dest}')
            dest.write_bytes(path.read_bytes())
            dest.chmod(0o755)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Verify local runtime files without downloading')
    if not parser.parse_args().check:
        fetch()
    check_runtime()
    print('Verified five pinned Termux runtime files')
