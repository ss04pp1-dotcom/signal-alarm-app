#!/usr/bin/env python3
"""v1.23.60 signing check: locate the APK Signing Block, find the DER
X.509 certs inside it, compare SHA-256 with the C1-rotated key."""
import hashlib, re, struct, sys

EXPECT = "9cd0f9f50bb00511cfa1411013ef6d30c74a46f1458d99d5941118868f4bd620"
MAGIC = b"APK Sig Block 42"

def u32(b, o): return struct.unpack_from("<I", b, o)[0]
def u64(b, o): return struct.unpack_from("<Q", b, o)[0]

def find_eocd(data):
    for off in range(len(data) - 22, max(len(data) - 22 - 65536, -1), -1):
        if data[off:off+4] == b"\x50\x4b\x05\x06":
            return off
    return None

def certs_in_sig_block(path):
    data = open(path, "rb").read()
    eocd = find_eocd(data)
    cd = u32(data, eocd + 16)
    magic_at = cd - 16
    if data[magic_at:magic_at+16] != MAGIC:
        return []
    footer = u64(data, magic_at - 8)
    start = cd - 8 - footer
    block = data[start : magic_at + 16]
    # DER SEQUENCE certs inside the block: 30 82 xx xx followed by enough bytes
    found = []
    for m in re.finditer(rb"\x30\x82(.{2})", block, re.DOTALL):
        ln = struct.unpack(">H", m.group(1))[0] + 4
        cand = block[m.start() : m.start() + ln]
        if len(cand) == ln and ln > 700:  # a real X.509 RSA cert, not a fragment
            found.append(cand)
    # dedup, hash (length from the candidate itself, not the stale loop var)
    seen = []
    for c in found:
        h = hashlib.sha256(c).hexdigest()
        if h not in [x[0] for x in seen]:
            seen.append((h, len(c)))
    return seen

ok = True
for flavor in ("full", "kid"):
    path = f"/tmp/v12360/SignalAlarm-v1.23.60-{flavor}.apk"
    certs = certs_in_sig_block(path)
    match = any(h == EXPECT for h, _ in certs)
    print(f"{flavor}: {len(certs)} cert(s): " + ", ".join(f"{h[:16]}...({ln}B)" for h, ln in certs) + f" | C1-key match={match}")
    ok = ok and match
print("\nSIGNING:", "ALL MATCH (C1-rotated key 9cd0f9f5...)" if ok else "MISMATCH")
sys.exit(0 if ok else 1)
