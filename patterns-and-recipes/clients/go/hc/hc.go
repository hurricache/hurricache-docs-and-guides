// Package hc provides the shared HurriCache connection and CAS helpers used by
// the recipe examples.
//
// One switch point between standalone and cluster deployments (env vars):
//
//	HURRICACHE_MODE=standalone|cluster        (default: standalone)
//	HURRICACHE_TARGET=host:port               (standalone, default 127.0.0.1:40000)
//	HURRICACHE_COORDINATORS=h1:p1,h2:p2       (cluster, comma-separated coordinator endpoints)
//
// Optional TLS/mTLS (used when the server has tls enabled):
//
//	HURRICACHE_TLS_CA=/path/ca.pem
//	HURRICACHE_TLS_CERT=/path/client-cert.pem  (mTLS client certificate)
//	HURRICACHE_TLS_KEY=/path/client-key.pem
//	HURRICACHE_TLS_SERVER_NAME=hurricache      (expected certificate name override)
//
// Examples connect through hc.Connect() and never hard-code a mode: the same
// example runs against a local standalone node and against a 3-node cluster
// unchanged — only the environment differs.
package hc

import (
	"crypto/tls"
	"os"
	"strings"
	"time"

	hurricache "github.com/hurricache/hurricache-go-client"
)

// Connect returns a standalone client or a cluster-routed smart client,
// depending on HURRICACHE_MODE.
func Connect() (*hurricache.Client, error) {
	tlsCfg, err := tlsConfig()
	if err != nil {
		return nil, err
	}
	if os.Getenv("HURRICACHE_MODE") == "cluster" {
		coordinators := strings.Split(getEnv("HURRICACHE_COORDINATORS", "127.0.0.1:51000"), ",")
		sc, err := hurricache.NewSmartClient(coordinators, hurricache.SmartConfig{
			Client: hurricache.Config{TLS: tlsCfg},
		})
		if err != nil {
			return nil, err
		}
		return sc.Client, nil
	}
	return hurricache.NewClient(getEnv("HURRICACHE_TARGET", "127.0.0.1:40000"),
		hurricache.Config{TLS: tlsCfg})
}

func tlsConfig() (*tls.Config, error) {
	ca := os.Getenv("HURRICACHE_TLS_CA")
	if ca == "" {
		return nil, nil
	}
	return hurricache.TLSConfig{
		CAFile:     ca,
		CertFile:   os.Getenv("HURRICACHE_TLS_CERT"),
		KeyFile:    os.Getenv("HURRICACHE_TLS_KEY"),
		ServerName: os.Getenv("HURRICACHE_TLS_SERVER_NAME"),
	}.Load()
}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

// CASRetry re-runs one full read-check-CAS step until it reports a terminal
// decision. step performs one round: read, validate, CAS; it returns done=true
// when the operation finished (success or a domain-level reject) and done=false
// only on a CAS conflict, which is retried with a small backoff.
// Returns ok=false when attempts are exhausted (contention too high).
func CASRetry(step func() (done bool, err error), maxAttempts int) (bool, error) {
	if maxAttempts <= 0 {
		maxAttempts = 100
	}
	for attempt := 0; attempt < maxAttempts; attempt++ {
		done, err := step()
		if err != nil {
			return false, err
		}
		if done {
			return true, nil
		}
		time.Sleep(time.Duration(1+attempt%8) * time.Millisecond)
	}
	return false, nil
}
