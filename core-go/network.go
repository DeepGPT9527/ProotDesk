package main

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"os"
	"time"

	"github.com/google/go-containerregistry/pkg/v1/remote"
)

type networkPolicy struct{ ipv4, ipv6 bool }

func registryNetworkPolicy() (networkPolicy, error) {
	read := func(key string, defaultValue bool) (bool, error) {
		raw, ok := os.LookupEnv(key)
		if !ok {
			return defaultValue, nil
		}
		switch raw {
		case "0":
			return false, nil
		case "1":
			return true, nil
		default:
			return false, fmt.Errorf("%s must be 0 or 1", key)
		}
	}
	v4, err := read("PROOTDESK_IPV4", true)
	if err != nil {
		return networkPolicy{}, err
	}
	v6, err := read("PROOTDESK_IPV6", false)
	if err != nil {
		return networkPolicy{}, err
	}
	if !v4 && !v6 {
		return networkPolicy{}, fmt.Errorf("registry networking disabled: both IPv4 and IPv6 are off")
	}
	return networkPolicy{ipv4: v4, ipv6: v6}, nil
}
func (p networkPolicy) network(requested string) (string, error) {
	switch requested {
	case "tcp":
		if p.ipv4 && p.ipv6 {
			return "tcp", nil
		}
		if p.ipv4 {
			return "tcp4", nil
		}
		if p.ipv6 {
			return "tcp6", nil
		}
	case "tcp4":
		if p.ipv4 {
			return requested, nil
		}
	case "tcp6":
		if p.ipv6 {
			return requested, nil
		}
	}
	return "", fmt.Errorf("TCP family %s is disabled or unsupported", requested)
}
func (p networkPolicy) dialContext(ctx context.Context, network, address string) (net.Conn, error) {
	family, err := p.network(network)
	if err != nil {
		return nil, err
	}
	return (&net.Dialer{Timeout: 30 * time.Second, KeepAlive: 30 * time.Second}).DialContext(ctx, family, address)
}
func registryHTTPTransport() (*http.Transport, error) {
	p, err := registryNetworkPolicy()
	if err != nil {
		return nil, err
	}
	base := remote.DefaultTransport.(*http.Transport).Clone()
	base.DisableCompression = true
	base.ResponseHeaderTimeout = 30 * time.Second
	base.DialContext = p.dialContext
	// Keep the library's standard environment proxy support for compatibility.
	// The policy governs actual client TCP sockets: direct origin/CDN sockets or
	// client-to-proxy sockets. A proxy's upstream DNS/family is outside this
	// process and cannot be enforced here; do not claim container isolation.
	return base, nil
}
