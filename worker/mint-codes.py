"""Mint nawal activation codes. Writes SQL to stdout; nothing is sent anywhere."""
import secrets, hashlib, sys, datetime

ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"   # no 0/O/1/I
count = int(sys.argv[1]) if len(sys.argv) > 1 else 1
units = int(sys.argv[2]) if len(sys.argv) > 2 else 1000
days = int(sys.argv[3]) if len(sys.argv) > 3 else 30
now = datetime.datetime.now(datetime.timezone.utc).isoformat()

print("-- plaintext codes (hand these to people, once):", file=sys.stderr)
for _ in range(count):
    code = "".join(secrets.choice(ALPHABET) for _ in range(8))
    h = hashlib.sha256(("nawal:" + code).encode()).hexdigest()
    print(code, file=sys.stderr)
    print(
        "INSERT INTO codes (code_hash, units_per_day, days, created_at, note) "
        f"VALUES ('{h}', {units}, {days}, '{now}', 'minted');"
    )
