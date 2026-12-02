import argparse
import time

from redis import Redis


BANNER = "migration:banner"
SESSION = "migration:session"
PROFILE = "migration:profile"
EXPIRED = "migration:expired"
SAMPLE_KEYS = (BANNER, SESSION, PROFILE, EXPIRED)
SESSION_TTL_MS = 300_000
TTL_TOLERANCE_MS = 1_000


def connect(host):
    return Redis(host=host, decode_responses=True, protocol=2, socket_timeout=5)


def seed(source):
    source.set(BANNER, "Welcome")
    source.set(SESSION, "active", px=SESSION_TTL_MS)
    source.hset(PROFILE, mapping={"name": "Ada", "plan": "basic"})
    source.set(EXPIRED, "old-session", pxat=1)
    print("Seeded three live keys and one already-expired key in Redis.")


def read_value(client, key):
    kind = client.type(key)
    if kind == "string":
        value = client.get(key)
        if value is not None:
            return kind, value
    elif kind == "hash":
        return kind, client.hgetall(key)
    elif kind != "none":
        raise SystemExit(f"{key}: unsupported type {kind}")
    return "none", None


def copy(source, target):
    for key in SAMPLE_KEYS:
        if target.exists(key):
            raise SystemExit(f"{key}: destination already contains a sample key. Reset the demo before copying.")

    for key in SAMPLE_KEYS:
        deadline = source.pexpiretime(key)
        kind, value = read_value(source, key)
        expired = deadline > 0 and deadline <= time.time_ns() // 1_000_000
        if kind == "none" or deadline == -2 or expired:
            if key in (BANNER, PROFILE):
                raise SystemExit(f"{key}: required source key is missing. Run seed first.")
            print(f"Skipped {key}: absent or expired")
            continue

        if kind == "hash":
            if deadline != -1:
                raise SystemExit(f"{key}: this example expects the hash to be persistent.")
            target.hset(key, mapping=value)
        elif deadline == -1:
            target.set(key, value)
        else:
            # Use the source deadline so the transfer does not extend the session.
            target.set(key, value, pxat=deadline)
        print(f"Copied {key} ({kind})")


def verify(source, target):
    for key in SAMPLE_KEYS:
        source_record = read_value(source, key)
        target_record = read_value(target, key)
        if source_record != target_record:
            raise SystemExit(f"{key}: type or value mismatch")
        kind, _ = source_record
        if kind == "none" and key in (BANNER, PROFILE):
            raise SystemExit(f"{key}: required sample key is missing")

        source_ttl = source.pttl(key)
        target_ttl = target.pttl(key)
        if source_ttl < 0 or target_ttl < 0:
            ttl_matches = source_ttl == target_ttl
        else:
            ttl_matches = abs(source_ttl - target_ttl) <= TTL_TOLERANCE_MS
        if not ttl_matches:
            raise SystemExit(f"{key}: TTL mismatch ({source_ttl} ms on Redis, {target_ttl} ms on HurriCache)")
        print(f"Matched {key}: {kind}, Redis PTTL={source_ttl}, HurriCache PTTL={target_ttl}")
    print("Verification passed.")


def show(host):
    client = connect(host)
    print(f"Reading from {host}:6379")
    for key in SAMPLE_KEYS:
        kind, value = read_value(client, key)
        if kind == "hash":
            value = dict(sorted(value.items()))
        print(f"{key}: {kind} {value!r} (PTTL={client.pttl(key)})")


def main():
    parser = argparse.ArgumentParser(description="Rehearse a small Redis migration on disposable containers.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("seed")
    commands.add_parser("copy")
    commands.add_parser("verify")
    reader = commands.add_parser("read")
    reader.add_argument("host", choices=("redis", "cache"))
    args = parser.parse_args()

    match args.command:
        case "seed":
            seed(connect("redis"))
        case "copy":
            copy(connect("redis"), connect("cache"))
        case "verify":
            verify(connect("redis"), connect("cache"))
        case "read":
            show(args.host)


if __name__ == "__main__":
    main()
