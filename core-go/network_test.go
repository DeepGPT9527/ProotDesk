package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"testing"
)

func TestRegistryNetworkPolicyDefaultsAndValidation(t *testing.T) {
	// Tests operate on explicit env values; the empty value is intentionally not
	// an implicit default, because only absent / 0 / 1 are meaningful.
	t.Setenv("PROOTDESK_IPV4", "1")
	t.Setenv("PROOTDESK_IPV6", "0")
	if e := os.Unsetenv("PROOTDESK_IPV4"); e != nil {
		t.Fatal(e)
	}
	if e := os.Unsetenv("PROOTDESK_IPV6"); e != nil {
		t.Fatal(e)
	}
	p, e := registryNetworkPolicy()
	if e != nil || !p.ipv4 || p.ipv6 {
		t.Fatal(p, e)
	}
	if n, e := p.network("tcp"); e != nil || n != "tcp4" {
		t.Fatal(n, e)
	}
	for _, both := range [][2]string{{"1", "1"}, {"0", "1"}, {"1", "0"}} {
		t.Setenv("PROOTDESK_IPV4", both[0])
		t.Setenv("PROOTDESK_IPV6", both[1])
		if _, e = registryHTTPTransport(); e != nil {
			t.Fatal(e)
		}
	}
	for _, bad := range [][2]string{{"0", "0"}, {"", "1"}, {"true", "0"}, {"1", "2"}} {
		t.Setenv("PROOTDESK_IPV4", bad[0])
		t.Setenv("PROOTDESK_IPV6", bad[1])
		if _, e = registryHTTPTransport(); e == nil {
			t.Fatal("bad policy accepted", bad)
		}
	}
	if _, e = (networkPolicy{ipv4: true}).network("tcp6"); e == nil {
		t.Fatal("disabled explicit tcp6 accepted")
	}
}
func ipv6HTTPServer(t *testing.T, handler http.Handler) *httptest.Server {
	t.Helper()
	listener, e := net.Listen("tcp6", "[::1]:0")
	if e != nil {
		t.Skipf("IPv6 loopback unavailable: %v", e)
	}
	srv := httptest.NewUnstartedServer(handler)
	srv.Listener = listener
	srv.Start()
	t.Cleanup(srv.Close)
	return srv
}
func TestRegistryFamilyHTTPAndRedirect(t *testing.T) {
	var hits atomic.Int32
	v6 := ipv6HTTPServer(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { hits.Add(1); io.WriteString(w, "ipv6") }))
	redirect := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, v6.URL, http.StatusTemporaryRedirect)
	}))
	defer redirect.Close()
	t.Setenv("PROOTDESK_IPV4", "1")
	t.Setenv("PROOTDESK_IPV6", "0")
	base, e := registryHTTPTransport()
	if e != nil {
		t.Fatal(e)
	}
	defer base.CloseIdleConnections()
	if base.Proxy == nil {
		t.Fatal("standard proxy compatibility was removed")
	}
	if resp, e := (&http.Client{Transport: base}).Get(redirect.URL); e == nil {
		resp.Body.Close()
		t.Fatal("IPv4-only redirect reached IPv6 literal")
	}
	if hits.Load() != 0 {
		t.Fatal("disabled IPv6 endpoint received request")
	}
	t.Setenv("PROOTDESK_IPV6", "1")
	dual, e := registryHTTPTransport()
	if e != nil {
		t.Fatal(e)
	}
	defer dual.CloseIdleConnections()
	resp, e := (&http.Client{Transport: dual}).Get(redirect.URL)
	if e != nil {
		t.Fatal(e)
	}
	b, e := io.ReadAll(resp.Body)
	resp.Body.Close()
	if e != nil || string(b) != "ipv6" {
		t.Fatal(string(b), e)
	}
	t.Setenv("PROOTDESK_IPV4", "0")
	only6, e := registryHTTPTransport()
	if e != nil {
		t.Fatal(e)
	}
	defer only6.CloseIdleConnections()
	if resp, e := (&http.Client{Transport: only6}).Get(redirect.URL); e == nil {
		resp.Body.Close()
		t.Fatal("IPv6-only dial reached IPv4 literal")
	}
}
func TestRegistryFamilyPolicyControlsProxySocket(t *testing.T) {
	var requests atomic.Int32
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { requests.Add(1); io.WriteString(w, "via-ipv4-proxy") }))
	defer proxy.Close()
	proxyURL, e := url.Parse(proxy.URL)
	if e != nil {
		t.Fatal(e)
	}
	t.Setenv("PROOTDESK_IPV4", "1")
	t.Setenv("PROOTDESK_IPV6", "0")
	base, e := registryHTTPTransport()
	if e != nil {
		t.Fatal(e)
	}
	defer base.CloseIdleConnections()
	base.Proxy = func(*http.Request) (*url.URL, error) { return proxyURL, nil }
	response, e := (&http.Client{Transport: base}).Get("http://generated-fixture.invalid/blobs/example")
	if e != nil {
		t.Fatal(e)
	}
	b, e := io.ReadAll(response.Body)
	response.Body.Close()
	if e != nil || string(b) != "via-ipv4-proxy" {
		t.Fatal(string(b), e)
	}
	t.Setenv("PROOTDESK_IPV4", "0")
	t.Setenv("PROOTDESK_IPV6", "1")
	v6, e := registryHTTPTransport()
	if e != nil {
		t.Fatal(e)
	}
	defer v6.CloseIdleConnections()
	v6.Proxy = base.Proxy
	if response, e := (&http.Client{Transport: v6}).Get("http://generated-fixture.invalid/blobs/example"); e == nil {
		response.Body.Close()
		t.Fatal("IPv6-only used IPv4 proxy TCP socket")
	}
	if requests.Load() != 1 {
		t.Fatal("disabled proxy family received a request", requests.Load())
	}
}

func TestRegistryPullAllRequestsUseIPv6Policy(t *testing.T) {
	srv := ipv6HTTPServer(t, quietRegistry())
	img := metadataImage(t, false)
	tag := pushFixture(t, srv, img)
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_MIRRORS", "")
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	t.Setenv("PROOTDESK_IPV4", "0")
	t.Setenv("PROOTDESK_IPV6", "1")
	if _, e := pullSources(context.Background(), tag.Name(), ""); e != nil {
		t.Fatal("IPv6 manifest/config/blob pull failed", e)
	}
	t.Setenv("PROOTDESK_IPV4", "1")
	t.Setenv("PROOTDESK_IPV6", "0")
	if _, e := pullSources(context.Background(), tag.Name(), ""); e == nil {
		t.Fatal("IPv4-only registry pull used IPv6")
	}
}
func TestRegistryBothFamiliesOffMakesNoRequest(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { requests.Add(1); w.WriteHeader(500) }))
	defer srv.Close()
	t.Setenv("PROOTDESK_IPV4", "0")
	t.Setenv("PROOTDESK_IPV6", "0")
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_MIRRORS", "")
	if _, e := pullSources(context.Background(), strings.TrimPrefix(srv.URL, "http://")+"/demo:latest", ""); e == nil {
		t.Fatal("disabled network accepted")
	}
	if requests.Load() != 0 {
		t.Fatal("disabled policy made HTTP request", requests.Load())
	}
}
