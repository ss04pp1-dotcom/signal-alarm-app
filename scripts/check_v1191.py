#!/usr/bin/env python3
"""v1.19.1 static scanner — brace/paren/quote balance + required symbols.

No Android SDK here, so this catches the classes of error that broke past
CI runs (unbalanced braces, wrong-import symbols, missing call sites)
before pushing.
"""
import sys

FILES = {
    "app/src/main/java/com/signal/receiver/firebase/FirebaseAuthGate.kt": [
        "fun signInOrCreate",
        "isTerminalSignInError",
        "isAccountCollision",
        "mapAuthConfigError",
        "fun anyIdToken",
        "createUserWithEmailAndPassword",
        "FirebaseAuthUserCollisionException",
        "Email/Password sign-in is not enabled",
    ],
    "app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt": [
        "fun handleLinkSignal",
        "fun applyLinkPayload",
        "decryptWithLocalKey",
        "signInAccountFromLink",
        "markDeviceLinked",
        "deleteSignal",
        "clearSignalPayload",
    ],
    "app/src/main/java/com/signal/receiver/firebase/PairLinkClient.kt": [
        "object PairLinkClient",
        "object PairLinkPoller",
        "fun registerViaRepo",
        "fun register(",
        "fun pollOnce",
        "buildRegistrationFields",
        "PAIR_REGISTER_URL",
        "PAIR_POLL_URL",
        "applyLinkPayload",
        "anyIdToken",
        "toWireValue",
        "postJson",
        "pollMutex",
        "ensureStarted",
        "POLL_MS",
        "REGISTER_EVERY_MS",
        "import java.io.OutputStreamWriter",
        "import java.net.HttpURLConnection",
        "import kotlinx.coroutines.sync.Mutex",
        "import com.google.firebase.Timestamp",
        "import com.signal.receiver.model.DeviceInfo",
    ],
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt": [
        "fun registerDevice",
        "fun buildRegistrationFields",
        "PairLinkClient.register",
        "WORKER PAIRING FALLBACK",
        "SetOptions.merge()",
        "permissionHealth()",
        "linkPublicKey",
        "accountLinked",
    ],
    "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt": [
        "SignalType.account_link ->",
        "PairLinkClient.pollOnce",
        "handleLinkSignal",
        "account_link_failed",
        "var ok",
    ],
    "app/src/main/java/com/signal/receiver/SignalApp.kt": [
        "PairLinkPoller.ensureStarted",
        "SignalsListener.ensureStarted",
    ],
    "app/src/main/java/com/signal/receiver/util/Constants.kt": [
        "PAIR_REGISTER_URL",
        "PAIR_POLL_URL",
        "/api/pair/register",
        "/api/pair/poll",
    ],
    "cloudflare-backend/src/worker.js": [
        "handlePairRegister",
        "handlePairPoll",
        "/api/pair/register",
        "/api/pair/poll",
        "pairAnonUid",
        "device_linked",
        "pair_not_registered",
        "fsRunQuery",
        "requireEmail",
        "PAIR_SERVE_MAX",
        "link_serve_limit",
        "account_link",
        "no_subject",
    ],
}

def strip_code(src: str) -> str:
    """Remove line comments, block comments and string literals (roughly —
    Kotlin triple-quoted strings are not used in these files)."""
    out = []
    i, n = 0, len(src)
    in_line = in_block = in_str = in_char = False
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line:
            if c == "\n":
                in_line = False
                out.append(c)
        elif in_block:
            if c == "*" and nxt == "/":
                in_block = False
                i += 1
        elif in_str:
            if c == "\\":
                i += 1
            elif c == '"':
                in_str = False
        elif in_char:
            if c == "\\":
                i += 1
            elif c == "'":
                in_char = False
        else:
            if c == "/" and nxt == "/":
                in_line = True
                i += 1
            elif c == "/" and nxt == "*":
                in_block = True
                i += 1
            elif c == '"':
                in_str = True
            elif c == "'":
                in_char = True
            else:
                out.append(c)
        i += 1
    return "".join(out)

errors = 0
for path, symbols in FILES.items():
    try:
        src = open(path, encoding="utf-8").read()
    except OSError as e:
        print(f"FAIL {path}: {e}")
        errors += 1
        continue
    code = strip_code(src)
    for sym in symbols:
        if sym not in src:
            print(f"FAIL {path}: missing symbol {sym!r}")
            errors += 1
    if path.endswith(".js"):
        # node --check is the authoritative JS gate (run separately) — the
        # naive scanner mis-parses regex literals like /\//g as comments.
        print(f"ok   {path} (js — syntax via node --check)")
        continue
    ob, cb = code.count("{"), code.count("}")
    op, cp = code.count("("), code.count(")")
    if ob != cb:
        print(f"FAIL {path}: unbalanced braces {ob} vs {cb}")
        errors += 1
    if op != cp:
        print(f"FAIL {path}: unbalanced parens {op} vs {cp}")
        errors += 1
    print(f"ok   {path} (braces {ob}/{cb}, parens {op}/{cp})")

# extra: worker.js must pass node --check separately (done in CI/locally)
print("DONE", "PASS" if errors == 0 else f"FAIL ({errors})")
sys.exit(0 if errors == 0 else 1)
