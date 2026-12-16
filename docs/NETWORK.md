# Registry HTTP connection families (0.3)

## Interface and defaults

```sh
PROOTDESK_IPV4=1 PROOTDESK_IPV6=0 core pull nginx:alpine <newImageDir>
PROOTDESK_IPV4=0 PROOTDESK_IPV6=1 core pull <reference> <newImageDir>
PROOTDESK_IPV4=1 PROOTDESK_IPV6=1 core metadata-refresh <imageDir>
```

Only absent variables or the strings `0` / `1` are valid. Empty strings, `true`,
`false`, `2`, etc. are rejected; a missing variable uses its default.

| IPv4 | IPv6 | TCP behavior |
|---|---|---|
| absent / 1 | absent / 0 | default: `tcp4` |
| 0 | 1 | `tcp6` |
| 1 | 1 | `tcp`, Go dual-stack/fallback behavior |
| 0 | 0 | reject registry networking before an HTTP request |

Explicit attempts to use a disabled tcp4/tcp6 family are rejected too. There is no
silent IPv4 fallback in IPv6-only mode, or IPv6 fallback in IPv4-only mode.
An IPv4 literal is not reachable through a tcp6-only direct dial and vice versa.

The policy is built into the one HTTP transport used by go-containerregistry auth,
manifest/config reads, compressed blob downloads and CDN redirects. It applies to
`pull` and `metadata-refresh`. Registry requests share DialContext, timeouts and
standard proxy handling. It does not alter the downloader's Range/digest/cache rules.

`image-import`, `image-export`, `copy-path`, `mount-init`, `clone` and `volume-init`
are local operations and do not need either registry family enabled.

## What the setting actually controls

This controls **TCP sockets opened by this Go process**, not registry hosting,
Android-wide network configuration, container namespaces, routing, firewall rules,
UDP DNS socket families, or the networking of already running containers.

- Direct HTTP(S): the selected family applies to client → registry/auth/CDN TCP
  connections, including connections following redirects.
- Environment proxy: keep the existing library support for HTTP_PROXY / HTTPS_PROXY
  / NO_PROXY. The selected family applies to **client → proxy** TCP connections.
  The proxy performs its own origin DNS/upstream connection. This process cannot
  force or infer that upstream family, and does not pretend otherwise.
- Standard NO_PROXY behavior still bypasses the proxy for applicable targets.
  A caller who specifically needs direct origin-family semantics must explicitly
  choose a direct environment / appropriate NO_PROXY, with a working direct route.

This is not a new proxy-management feature or a security/network isolation boundary.
App launches which clear proxy env operate directly; cloud CLI environments may
require their preconfigured proxy to reach public registries.

## DNS semantics

`tcp4` asks the dialer for an IPv4-compatible address; `tcp6` needs IPv6-compatible
addresses. Both enabled permits Go's normal address ordering and dual-stack fallback.
A/AAAA availability does not create an IPv4/IPv6 route: DNS success can still be
followed by `network unreachable`, timeout, or connection refused.

Existing PROOTDESK_DNS remains a Go resolver override using UDP port 53. Supply a
DNS server **IP literal**, not a hostname or URL. Give an IPv6 literal without
surrounding brackets; JoinHostPort adds
needed brackets. That resolver's UDP server connection family is chosen from its
server address, independently of the registry TCP family setting. IPv6-only registry
TCP can use an IPv4 DNS server which returns AAAA records, and vice versa. No router,
Android Private DNS setting, VPN, global IPv6 enablement or container DNS isolation
is installed by this code.

With a proxy, only DNS needed for this process's proxy TCP connection is necessarily
local; a CONNECT/HTTP proxy can resolve origin names upstream. Do not label a proxy
result as proof of direct registry AAAA resolution or direct IPv6 reachability.

## Tests and real observations

mtime-corrected full Go suite: **103 PASS / 0 FAIL / 2 default SKIP**, race 8.017s;
forced no-hardlink-fixture full suite 5.126s; vet and stripped linux/arm64 CGO=0 builds
pass. IPv6 loopback tests were not skipped on box main. The previous real ARM
androidfix run reached 101 PASS / 1 FAIL / 2 SKIP, with only rename-updated root
directory mtime failing. That is corrected in the new package and awaits ARM rerun,
not re-labelled as a passed real ARM run.

Network tests cover:

- absent defaults and all 0/1 combinations; malformed settings and both-off refusal;
- actual IPv4-only client refusing an IPv6 loopback redirect; dual-stack reaching it;
- actual IPv6-only registry pull loading manifest, small config blob and all layers;
- IPv4-only refusing that IPv6 registry; both-off making zero HTTP requests;
- an explicit local IPv4 proxy accepting tcp4 but receiving no request from a
  tcp6-only client. No upstream/public service is started for this proxy fixture.

A deliberate initial direct-only implementation was rejected during validation:
box main direct IPv4 to DockerHub had `connect: network is unreachable`. Disabling
the existing ambient proxy would have regressed previously working public pulls.
The final code therefore keeps standard proxy compatibility rather than concealing
that environment limitation.

After that correction, default IPv4 / IPv6 off with the cloud environment proxy
performed a fresh public `nginx:alpine` linux/arm64 pull successfully (8 layers,
62,687,857 rootfsBytes, 1.681s), selecting platform manifest
`sha256:d9c353d322c3c8bf7247f2c432e5dedc82792bd6c361589cf6b4b9aef5eae29c`.
This proves the final client/proxy compatibility, not direct public IPv6 routing.

Evidence is remote `/tmp/prootdesk-core-go-tests/03-net-final-race.jsonl` and
`03-public-ipv4-proxy-pull.jsonl`; the failed direct-only probe is retained as
`03-public-ipv4-pull.jsonl` rather than reported as a successful test. No phone's
running containers or network settings were changed during development.

Final integration artifacts (older direct-only/net/androidfix packages are retained
for SHA/failure traceability, not recommended for publishing):

```text
/workspace/prootdocker/dist/core-03-mtimefix-arm64
sha256 cff4022d8ea7ee2d27248ea0a15c0e2b0ed58c915baee4634062a83102929012
7340194 bytes

/workspace/prootdocker/dist/core-03-mtimefix-arm64.test.gz
sha256 3698885ae4790f5ec6d38d8cddef075b191eb5e31d4c46b5fb7ddf2ce3ddbfae
3680781 bytes (raw ARM64 test executable 9175202 bytes)
```

Both are verified ELF e_machine=183; the new real ARM execution and APK integration
are the parent agent's next validation, not claimed here.
