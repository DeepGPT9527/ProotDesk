#!/usr/bin/env python3
"""Validate an APK and default test reports, then package reviewed Git sources."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import zipfile

from bundle_sources import check_sources
from fetch_runtime import JNI, PACKAGES, ROOT, check_runtime, require, sha, verify_elf

APP = ROOT / 'android-app/app'
DIST = ROOT / 'dist'
DEFAULT_APK = APP / 'build/outputs/apk/debug/app-debug.apk'
ABI = 'arm64-v8a'
MIN_TESTS = 1003
NATIVE = {'libcore.so'} | {name for files in PACKAGES.values() for name, _ in files.values()}
BASE_FILES = {
    'LICENSE', 'THIRD_PARTY_NOTICES.md', 'README.md', 'README.en.md', 'CONTRIBUTING.md',
    'CHANGELOG.md', '.gitignore', '.github/workflows/ci.yml', 'SECURITY.md', 'CODE_OF_CONDUCT.md',
    '.github/dependabot.yml', '.github/ISSUE_TEMPLATE/bug.yml', '.github/ISSUE_TEMPLATE/feature.yml',
    '.github/pull_request_template.md',
    'docs/screenshots/overview-zh.png', 'docs/screenshots/overview-en.png',
    'docs/screenshots/restore-progress-zh.png', 'docs/screenshots/recovery-zh.png',
    'docs/screenshots/file-selection-zh.png', 'docs/screenshots/daily-action-zh.png', 'docs/screenshots/clone-zh.png',
    'android-app/gradlew', 'android-app/gradlew.bat', 'android-app/gradle.properties',
    'android-app/gradle/wrapper/gradle-wrapper.jar', 'android-app/gradle/wrapper/gradle-wrapper.properties',
    'android-app/settings.gradle.kts', 'android-app/build.gradle.kts', 'android-app/app/build.gradle.kts',
    'android-app/app/src/main/AndroidManifest.xml', 'android-app/app/src/test/js/terminal.test.cjs',
    'core-go/go.mod', 'core-go/go.sum', 'core-go/main.go', 'core-go/process_run.go',
    'third_party/sources.json', 'docs/runtime-dependencies.json',
    'scripts/package_release.py', 'scripts/bundle_sources.py', 'scripts/fetch_runtime.py',
    'scripts/collect_licenses.py', 'scripts/gen_icons.py',
} | {f'docs/{name}.md' for name in ('DOWNLOADER', 'UPGRADES', 'IMAGE-ARCHIVES', 'NETWORK',
                                    'TERMINAL', 'FILES', 'MCP', 'DESIGN', 'CONTAINER-BACKUP',
                                    'DIAGNOSTICS', 'RESOURCE-USAGE', 'STABILITY', 'TODO-ROUND4',
                                    'AUTOMATION', 'MCP-ROUND4', 'ROUND12-REPORT', 'ROUND13-REPORT', 'ROUND14-REPORT',
                                    'ROUND15-REPORT')}

# The changelog and validation reports link to earlier releases in the source archive.
for previous in ('0.0.1-beta', '0.0.1', '0.0.2', '0.0.3'):
    BASE_FILES.update(f'docs/{kind}-{previous}.md' for kind in ('RELEASE', 'VALIDATION', 'NATIVE-VALIDATION'))
    BASE_FILES.add(f'docs/TEST-SUMMARY-{previous}.json')


def build_metadata():
    gradle = (APP / 'build.gradle.kts').read_text()
    version, = re.findall(r'\bversionName\s*=\s*"([^"]+)"', gradle)
    code, = re.findall(r'\bversionCode\s*=\s*([0-9]+)\b', gradle)
    number = r'(?:0|[1-9][0-9]*)'
    pre = rf'(?:{number}|[0-9]*[A-Za-z-][0-9A-Za-z-]*)'
    require(re.fullmatch(rf'{number}\.{number}\.{number}(?:-{pre}(?:\.{pre})*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?', version),
            f'Expected a semantic version, got {version}')
    return version, int(code)


def release_kind(version, ref):
    require(ref == f'refs/tags/v{version}', 'Tag must match the Gradle versionName')
    return 'true' if '-' in version.split('+', 1)[0] else 'false'


def test_results():
    expected = {p.stem for p in (APP / 'src/test/java').rglob('*Test.kt')}
    suites = {}
    for path in sorted((APP / 'build/test-results/testDebugUnitTest').glob('TEST-*.xml')):
        xml = ET.parse(path).getroot()
        name = xml.attrib['name']
        stats = {key: int(xml.attrib[key]) for key in ('tests', 'failures', 'errors', 'skipped')}
        require(name not in suites and stats['tests'] == len(xml.findall('testcase')) > 0,
                f'Empty, duplicate or incomplete test suite {name}')
        require(not any(stats[k] for k in ('failures', 'errors', 'skipped')), f'Failed or skipped tests in {name}')
        suites[name] = {'name': name, 'timestamp': xml.get('timestamp'), **stats}
    missing = expected - {name.split('.')[-1] for name in suites}
    require(expected and not missing, f'Missing default JVM test suites {sorted(missing)}')
    total = sum(suite['tests'] for suite in suites.values())
    require(total >= MIN_TESTS, f'Expected at least {MIN_TESTS} tests, got {total}')
    return list(suites.values())


def source_paths(version):
    summary = f'docs/TEST-SUMMARY-{version}.json'
    required = BASE_FILES | {summary} | {f'docs/{name}-{version}.md' for name in ('RELEASE', 'VALIDATION', 'NATIVE-VALIDATION')}
    required |= {f'android-app/app/src/main/jniLibs/{ABI}/{name}' for name in NATIVE}
    required |= {f'android-app/app/src/main/assets/licenses/{name}.txt' for name in (
        'LICENSE-ProotDesk', 'LICENSE-NanoHTTPD', 'THIRD_PARTY_NOTICES', 'LICENSE-lucide',
        'OFL-JetBrainsMono', 'COPYING-PRoot', 'LICENSE-talloc', 'LICENSE-libandroid-shmem',
        'LICENSE-Go', 'GPL-3.0', 'Apache-2.0', 'go-modules', 'android-runtime')}
    required |= {f'android-app/app/src/main/assets/terminal/{name}.txt' for name in (
        'LICENSE-addon-fit', 'LICENSE-xterm', 'THIRD-PARTY-NOTICES')}
    tracked = set(subprocess.check_output(['git', 'ls-files', '--cached', '-z'], cwd=ROOT).decode().split('\0'))
    missing = required - tracked
    require(not missing, f'Required files missing from the Git index {sorted(missing)}')
    # Only source directories are traversed. Reject untracked inputs even if a
    # local ignore rule would hide them from Git, or a parent is a symlink.
    selected = set(required)
    for folder in ('android-app/app/src', 'core-go', 'third_party'):
        selected.update(name for name in tracked if name.startswith(folder + '/'))
        for path in (ROOT / folder).rglob('*'):
            rel = path.relative_to(ROOT).as_posix()
            require(not path.is_symlink(), f'Unexpected source symlink {rel}')
            if path.is_dir():
                continue
            if folder == 'core-go' and path.name in ('core', 'core.test') and rel not in tracked:
                continue
            require(rel in tracked, f'Review and stage source input {rel} before packaging')
            if folder == 'core-go':
                require(path.suffix in ('.go', '.mod', '.sum'), f'Unexpected Go file {rel}')
            if folder == 'android-app/app/src':
                require(path.suffix in ('.kt', '.java', '.xml', '.ttf', '.txt', '.js', '.cjs', '.html', '.css')
                        or rel in required, f'Unexpected Android file {rel}')
    files = []
    for rel in sorted(selected):
        path = ROOT / rel
        require(path.is_file() and path.resolve() == path, f'Missing or linked source file {rel}')
        require(not re.search(r'(?i)(?:^|/)(?:\.(?!github/|gitignore$)|local\.properties|key\.properties|signing\.properties|keystore\.properties)|\.(?:p12|pfx|keystore|jks|pem|key|apk|idsig|log|aab|pyc)$', rel), f'Unexpected local file {rel}')
        if rel in required:
            require(path.stat().st_size > 0, f'Empty release file {rel}')
        files.append(path)
    json.loads((ROOT / summary).read_text())
    return files


def apk_metadata(apk, version, code, expected_cert, unsigned=False):
    build_tools = Path(os.environ['ANDROID_HOME']) / 'build-tools/34.0.0'
    aapt = shutil.which('aapt2') or build_tools / 'aapt2'
    badge = [line.strip() for line in subprocess.check_output([aapt, 'dump', 'badging', apk], text=True).splitlines()]
    package = dict(re.findall(r"(\w+)='([^']*)'", badge[0]))
    require(package.get('name') == 'dev.prootdesk' and package.get('versionName') == version and
            package.get('versionCode') == str(code), 'APK package or version differs from the source build')
    require(f"native-code: '{ABI}'" in badge, 'Unexpected APK ABI list')
    if unsigned:
        require('application-debuggable' not in badge, 'Expected a non-debuggable release build')
        with zipfile.ZipFile(apk) as archive:
            require(not any(re.fullmatch(r'META-INF/[^/]+\.(SF|RSA|DSA|EC)', name, re.I)
                            for name in archive.namelist()), 'Unexpected JAR signatures')
            with apk.open('rb') as stream:
                stream.seek(archive.start_dir - 16)
                require(stream.read(16) != b'APK Sig Block 42', 'Unexpected APK signing block')
        cert, schemes = None, []
    else:
        verify = subprocess.check_output(['java', '-jar', build_tools / 'lib/apksigner.jar', 'verify',
                                          '--verbose', '--print-certs', apk], text=True)
        schemes = re.findall(r'^Verified using (v[\d.]+) scheme .*: true$', verify, re.M)
        certs = re.findall(r'^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$', verify, re.M)
        require('v2' in schemes and len(certs) == 1, 'Expected a verified v2 signature and one signer')
        cert = certs[0].lower()
        require(expected_cert is None or cert == expected_cert.lower(), 'Unexpected APK signing certificate')
    return {'package': package['name'], 'version': version, 'versionCode': code, 'abi': ABI,
            'debuggable': 'application-debuggable' in badge,
            'signing': {'certificateSHA256': cert, 'verifiedSchemes': schemes}}


def verify_payload(apk, files):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)) and archive.testzip() is None, 'Duplicate or corrupt APK entries')
        expected = {f'lib/{ABI}/{name}' for name in NATIVE}
        require({name for name in names if name.startswith('lib/')} == expected, 'Missing or extra native libraries')
        for name in NATIVE:
            content = archive.read(f'lib/{ABI}/{name}')
            verify_elf(name, content)
            require(content == (JNI / name).read_bytes(), f'Stale native file in APK {name}')
        for path in files:
            if path.is_relative_to(APP / 'src/main/assets') and path.suffix == '.txt':
                name = path.relative_to(APP / 'src/main').as_posix()
                require(archive.read(name) == path.read_bytes(), f'Stale APK notice {name}')


def write_release(apk, files, metadata):
    version = metadata['version']
    stem = f'ProotDesk-{version}'
    variant = 'unsigned' if not metadata['signing']['verifiedSchemes'] else ('debug' if metadata['debuggable'] else 'release')
    require(not DIST.is_symlink(), 'Refusing output directory symlink')
    DIST.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DIST) as tmp:
        dest = Path(tmp)
        apk_out = dest / f'{stem}-final-arm64-{variant}.apk'
        source = dest / f'{stem}-final-source.tar.gz'
        manifest = dest / f'{stem}-manifest.json'
        checksums = dest / 'SHA256SUMS'
        for path in (apk_out, source, manifest, checksums):
            require(not (DIST / path.name).exists(), f'Refusing to overwrite {path.name}')
        shutil.copyfile(apk, apk_out)
        require(sha(apk_out.read_bytes()) == metadata['apkSHA256'], 'APK changed during validation')
        with tarfile.open(source, 'w:gz') as archive:
            for path in files:
                info = archive.gettarinfo(str(path), arcname=f'{stem}/{path.relative_to(ROOT)}')
                require(info.isfile(), f'Unexpected non-file input {path}')
                info.uid = info.gid = 0
                info.uname = info.gname = ''
                info.mode = 0o755 if path.name == 'gradlew' or os.access(path, os.X_OK) else 0o644
                with path.open('rb') as stream:
                    archive.addfile(info, stream)
        metadata['files'] = [{'name': path.name, 'bytes': path.stat().st_size, 'sha256': sha(path.read_bytes())}
                             for path in (apk_out, source)]
        manifest.write_text(json.dumps(metadata, indent=2) + '\n')
        checksums.write_text(''.join(f'{sha(path.read_bytes())}  {path.name}\n' for path in (apk_out, source, manifest)))
        for path in (apk_out, source, manifest, checksums):
            os.link(path, DIST / path.name)
            print(DIST / path.name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, help='Override the Gradle APK path')
    parser.add_argument('--unsigned', action='store_true', help='Require an unsigned, non-debuggable release APK')
    parser.add_argument('--actions-build', action='store_true', help='Check the separate Actions artifact digest')
    parser.add_argument('--ci', action='store_true', help='Check a separate CI build without requiring the published digest')
    parser.add_argument('--expected-cert-sha256', help='Require a particular signing certificate digest (hex)')
    parser.add_argument('--check', action='store_true', help='Only verify inputs without writing any release files')
    args = parser.parse_args()
    if args.actions_build and (args.ci or args.check or args.unsigned or not args.expected_cert_sha256 or not args.apk):
        parser.error('--actions-build requires a signed --apk and --expected-cert-sha256')
    if args.ci and not args.check:
        parser.error('--ci is available only with --check')
    if args.unsigned and args.expected_cert_sha256:
        parser.error('Unsigned packages cannot have an expected certificate')
    if args.apk is None:
        args.apk = APP / 'build/outputs/apk/release/app-release-unsigned.apk' if args.unsigned else DEFAULT_APK
    version, code = build_metadata()
    if args.actions_build:
        prerelease = release_kind(version, os.environ['GITHUB_REF'])
    files = source_paths(version)
    check_runtime()
    check_sources()
    suites = test_results()
    digest = sha(args.apk.read_bytes())
    metadata = apk_metadata(args.apk, version, code, args.expected_cert_sha256, args.unsigned)
    verify_payload(args.apk, files)
    total = sum(suite['tests'] for suite in suites)
    summary = json.loads((ROOT / f'docs/TEST-SUMMARY-{version}.json').read_text())
    require((summary['version'], summary['versionCode']) == (version, code), 'Stale version in test summary')
    require(summary['jvm'] == dict(suites=len(suites), passed=total, skipped=0, failed=0), 'Stale JVM results')
    if args.actions_build:
        require(not metadata['debuggable'] and 'v3' in metadata['signing']['verifiedSchemes'],
                'Expected a non-debuggable APK with v2 and v3 signatures')
        summary['signing'] = metadata['signing']
        summary['githubActionsApkSha256'] = digest
        summary['githubActionsRun'] = int(os.environ['GITHUB_RUN_ID'])
        (ROOT / f'docs/TEST-SUMMARY-{version}.json').write_text(json.dumps(summary, indent=2) + '\n')
        with (ROOT / f'docs/VALIDATION-{version}.md').open('a') as report:
            report.write(f'\nGitHub Actions run {summary["githubActionsRun"]} · APK SHA-256 `{digest}`\n')
        metadata.update(githubActionsRun=summary['githubActionsRun'], commit=os.environ['GITHUB_SHA'])
    elif not args.ci:
        digest_field = 'localCandidateApkSha256' if args.unsigned else 'githubActionsApkSha256'
        require(summary.get(digest_field) == digest, 'Test summary belongs to another APK')
    metadata.update(apkSHA256=digest, coreSHA256=sha((JNI / 'libcore.so').read_bytes()),
                    sourceFileCount=len(files), kotlinSuites=suites, tests=total)
    print(f"Verified {version} ({code}), {len(files)} files, {total} tests, cert {metadata['signing']['certificateSHA256']}")
    if not args.check:
        write_release(args.apk, files, metadata)
        if args.actions_build:
            with open(os.environ['GITHUB_OUTPUT'], 'a') as outputs:
                outputs.write(f'version={version}\nprerelease={prerelease}\n')


if __name__ == '__main__':
    main()
