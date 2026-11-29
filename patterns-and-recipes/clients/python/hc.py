"""Shared HurriCache connection and CAS helpers for the recipes.

One switch point between standalone and cluster deployments (env vars):

    HURRICACHE_MODE=standalone|cluster        (default: standalone)
    HURRICACHE_TARGET=host:port               (standalone, default 127.0.0.1:40000)
    HURRICACHE_COORDINATORS=h1:p1,h2:p2       (cluster, comma-separated coordinator endpoints)

Optional TLS/mTLS (used when the server has tls enabled):

    HURRICACHE_TLS_CA=/path/ca.pem
    HURRICACHE_TLS_CERT=/path/client-cert.pem  (mTLS client certificate)
    HURRICACHE_TLS_KEY=/path/client-key.pem
    HURRICACHE_TLS_SERVER_NAME=hurricache      (expected certificate name override)

Examples connect through `hc.connect()` and never hard-code a mode: the same
example runs against a local standalone node and against a 3-node cluster
unchanged — only the environment differs.
"""

from __future__ import annotations

import os
import time
from collections.abc import Callable

import grpc
from hurricache import HurriCacheClient, HurriCacheSmartClient, TlsConfig
from hurricache.grpc.models import CasResult


def tls_config() -> TlsConfig | None:
    ca = os.environ.get("HURRICACHE_TLS_CA")
    if not ca:
        return None
    return TlsConfig(
        ca_file=ca,
        cert_file=os.environ.get("HURRICACHE_TLS_CERT") or None,
        key_file=os.environ.get("HURRICACHE_TLS_KEY") or None,
        server_name=os.environ.get("HURRICACHE_TLS_SERVER_NAME") or None,
    )


def connect():
    """Standalone client or cluster smart client, depending on HURRICACHE_MODE."""
    tls = tls_config()
    if os.environ.get("HURRICACHE_MODE", "standalone") == "cluster":
        coordinators = os.environ.get("HURRICACHE_COORDINATORS", "127.0.0.1:51000").split(",")
        return HurriCacheSmartClient(coordinators, tls=tls)
    target = os.environ.get("HURRICACHE_TARGET", "127.0.0.1:40000")
    host, _, port = target.rpartition(":")
    return HurriCacheClient(host, int(port), tls=tls)


def cas_retry(step: Callable[[], bool], *, max_attempts: int = 100, backoff_s: float = 0.002) -> bool:
    """Retry a read-check-CAS step until it returns True (won or intentionally finished).

    `step` performs one full round: read, validate, CAS. It returns True when the
    operation reached a terminal decision (success or a domain-level reject) and
    False only on a CAS conflict, which is retried with a small backoff.
    Returns False when attempts are exhausted (contention too high).
    """
    for attempt in range(max_attempts):
        if step():
            return True
        time.sleep(backoff_s * (1 + attempt % 8))
    return False
