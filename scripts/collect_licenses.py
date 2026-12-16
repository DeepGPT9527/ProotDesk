#!/usr/bin/env python3
"""Collect offline notices from local archives and a resolved Gradle runtime report.

Use --check for read-only validation. No Gradle invocation or network is required.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
THIRD = ROOT / 'third_party'
MAIN = ROOT / 'android-app/app/src/main'
OUT = MAIN / 'assets/licenses'
NANO = 'org.nanohttpd:nanohttpd:2.3.1'
NATIVE = {
    'proot-v5.1.107.102.zip': ('proot-5.1.107.102/COPYING', 'COPYING-PRoot.txt'),
    'talloc-2.5.0.tar.gz': ('talloc-2.5.0/LICENSE', 'LICENSE-talloc.txt'),
    'libandroid-shmem-v0.7.tar.gz': ('libandroid-shmem-0.7/LICENSE', 'LICENSE-libandroid-shmem.txt'),
}


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def native_licenses():
    sources = {r['name']: r for r in json.loads((THIRD / 'sources.json').read_text())}
    for name, (member, asset) in NATIVE.items():
        path = THIRD / name
        require(sha(path.read_bytes()) == sources[name]['sha256'], f'Source hash mismatch: {name}')
        if name.endswith('.zip'):
            with zipfile.ZipFile(path) as archive:
                data = archive.read(member)
        else:
            with tarfile.open(path) as archive:
                data = archive.extractfile(member).read()
        yield asset, data


def go_notices(go):
    # Module versions actually linked into the shipped core, excluding test-only modules.
    report = subprocess.check_output([go, 'version', '-m', MAIN / 'jniLibs/arm64-v8a/libcore.so'], text=True)
    modules = sorted((fields[1], fields[2]) for fields in map(str.split, report.splitlines())
                     if fields and fields[0] == 'dep')
    require(modules and '\n\t=>' not in report, 'Missing Go metadata or unreviewed replacement module')
    result = []
    for module, version in modules:
        folder = THIRD / 'go-notices' / (module.replace('/', '_') + '@' + version)
        require((folder / 'LICENSE').is_file(), f'Missing license for {module} {version}')
        for file in sorted(folder.iterdir()):
            if file.is_file():
                result.append(f'--- {module} {version} / {file.name} ---\n'.encode() + file.read_bytes())
    print(f'Go: {len(modules)} modules, {len(result)} documents')
    return b'\n\n'.join(result)


def resolved_modules(report):
    text = report.read_text(encoding='utf-8')
    require('BUILD SUCCESSFUL' in text and ' FAILED' not in text, 'Incomplete dependency report')
    modules = set()
    in_tree = False
    for line in text.splitlines():
        if re.match(r'\w*RuntimeClasspath - ', line):
            in_tree = True
            continue
        if not in_tree:
            continue
        if not line.strip():
            break
        if '(c)' in line:
            continue  # Gradle constraints are not dependency edges.
        match = re.fullmatch(r'[ |]*[+\\]--- ([\w.-]+:[\w.-]+)(?::([^ ]+))?(?: -> ([^ ]+))?(?: \(\*\))?', line)
        require(match, f'Unrecognized dependency line: {line}')
        key, requested, selected = match.groups()
        version = selected or requested
        require(version and re.fullmatch(r'[\w.+-]+', version), f'Unreviewed substitution: {line}')
        modules.add(f'{key}:{version}')
    require(NANO in modules and any(c.startswith('androidx.core:core:') for c in modules),
            'Expected a complete Android app runtime classpath report')
    return sorted(modules)


def cached(cache, coord, suffix):
    folder = cache.joinpath(*coord.split(':'))
    matches = list(folder.glob('*/*' + suffix))
    require(len(matches) == 1, f'Expected one cached {suffix} for {coord}')
    return matches[0]


def license_name(cache, coord):
    root = ET.parse(cached(cache, coord, '.pom')).getroot()
    licenses = root.findall('./{*}licenses/{*}license/{*}name')
    if not licenses:
        parent = root.find('./{*}parent')
        require(parent is not None, f'Missing POM license for {coord}')
        parent_coord = ':'.join(parent.findtext('{*}' + key) for key in ('groupId', 'artifactId', 'version'))
        parent_root = ET.parse(cached(cache, parent_coord, '.pom')).getroot()
        licenses = parent_root.findall('./{*}licenses/{*}license/{*}name')
    require(len(licenses) == 1, f'Review POM licenses for {coord}')
    return licenses[0].text


def android_notices(cache, modules):
    rows = ['Android runtime dependency graph / Android 运行时依赖图',
            'Includes platform mappings and BOMs / 包含平台映射和 BOM', '']
    for coord in modules:
        license = license_name(cache, coord)
        if coord == NANO:
            require(license == 'The BSD 3-Clause License', f'Check {coord}')
            with zipfile.ZipFile(cached(cache, coord, '.jar')) as jar:
                require(jar.read('LICENSE.txt') == (OUT / 'LICENSE-NanoHTTPD.txt').read_bytes(),
                        'NanoHTTPD JAR license mismatch')
            rows.append(f'{coord}   BSD-3-Clause')
        else:
            require(license in ('The Apache Software License, Version 2.0', 'The Apache License, Version 2.0'),
                    f'Review {coord}: {license}')
            rows.append(f'{coord}   Apache-2.0')
    print(f'Android: {len(modules)} resolved coordinates')
    return ('\n'.join(rows) + '\n').encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--deps', type=Path, required=True, help='Gradle :app:dependencies --configuration debugRuntimeClasspath output')
    parser.add_argument('--cache', type=Path, default=Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'caches/modules-2/files-2.1')
    parser.add_argument('--go', default='go', help='Go executable used to read the compiled core metadata')
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    generated = dict(native_licenses())
    generated['LICENSE-ProotDesk.txt'] = (ROOT / 'LICENSE').read_bytes()
    generated['THIRD_PARTY_NOTICES.txt'] = (ROOT / 'THIRD_PARTY_NOTICES.md').read_bytes()
    generated['Apache-2.0.txt'] = (THIRD / 'go-notices/github.com_containerd_stargz-snapshotter_estargz@v0.16.3/LICENSE').read_bytes()
    generated['go-modules.txt'] = go_notices(args.go)
    generated['android-runtime.txt'] = android_notices(args.cache, resolved_modules(args.deps))
    for name, expected in {
        'GPL-3.0.txt': '3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986',
        'LICENSE-Go.txt': '911f8f5782931320f5b8d1160a76365b83aea6447ee6c04fa6d5591467db9dad',
        'LICENSE-NanoHTTPD.txt': '3825e0f8f684b3b89ecd56ea6b2faa2dda2b7a9c4127b2baf302d6d2b0cea765',
    }.items():
        require(sha((OUT / name).read_bytes()) == expected, f'Check license text for {name}')
    for name, data in generated.items():
        output = OUT / name
        data.decode('utf-8')
        if args.check:
            require(output.is_file() and output.read_bytes() == data, f'Stale license asset: {name}')
        else:
            output.write_bytes(data)
    print('License assets verified' if args.check else 'License assets updated')


if __name__ == '__main__':
    main()
