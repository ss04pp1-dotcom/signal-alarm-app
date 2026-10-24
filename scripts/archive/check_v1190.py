#!/usr/bin/env python3
"""v1.19.0 syntax scanner — brace/paren balance + cross-reference checks.

Checks every Kotlin file changed in this release:
  1. Brace/paren/bracket balance (string- and comment-aware, apostrophe-safe).
  2. Symbol presence: the new account_link pieces actually exist.
  3. Reference integrity: functions called across files are defined.
"""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/model/SignalType.kt",
    "app/src/main/java/com/signal/receiver/model/Signal.kt",
    "app/src/main/java/com/signal/receiver/model/DeviceInfo.kt",
    "app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirebaseAuthGate.kt",
    "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt",
    "app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt",
    "app/src/main/java/com/signal/receiver/ui/account/AccountScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
]

REQUIRED = {
    "app/src/main/java/com/signal/receiver/model/SignalType.kt": [
        "account_link",
    ],
    "app/src/main/java/com/signal/receiver/model/DeviceInfo.kt": [
        "val accountLinked: Boolean? = null",
        "val linkPublicKey: String? = null",
    ],
    "app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt": [
        "object AccountLinker",
        "fun publicKeyForRegistration",
        "fun encryptForDevice",
        "fun handleLinkSignal",
        "OAEPParameterSpec",
        "MGF1ParameterSpec.SHA256",
        "RSAPrivateCrtKey",
    ],
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt": [
        "fun sendAccountLinkSignal",
        "fun getSignalPayload",
        "fun deleteSignal",
        "fun clearSignalPayload",
        "fun markDeviceLinked",
        "data[\"linkPublicKey\"]",
        "data[\"accountLinked\"]",
        "accountLinked = doc.getBoolean(\"accountLinked\")",
    ],
    "app/src/main/java/com/signal/receiver/firebase/FirebaseAuthGate.kt": [
        "fun signInAccountFromLink",
        "fun verifyPassword",
        "EmailAuthProvider.getCredential",
    ],
    "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt": [
        "SignalType.account_link ->",
        "skipDelivered",
        "AccountLinker",
        "handleLinkSignal",
        "if (!failed && !skipDelivered)",
    ],
    "app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt": [
        "needsAccount && !AppMode.KID",
    ],
    "app/src/main/java/com/signal/receiver/ui/account/AccountScreen.kt": [
        "Sign in ONCE on THIS (owner) phone",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt": [
        "fun linkAccount(",
        "fun dismissLinkMessage",
        "val linkBusy: Boolean = false",
        "authGate.verifyPassword",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt": [
        "linkTarget",
        "PasswordVisualTransformation",
        "fun accountLinkLine",
        "viewModel.linkAccount(device, linkPassword)",
    ],
    "app/src/main/java/com/signal/receiver/model/Signal.kt": [
        "SignalType.account_link -> \"Account link\"",
    ],
}


def strip_kotlin(src: str) -> str:
    """Remove strings/char literals/comments, keep code structure only."""
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        # line comment
        if c == "/" and nxt == "/":
            while i < n and src[i] != "\n":
                i += 1
            continue
        # block comment
        if c == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (src[i] == "*" and src[i + 1] == "/"):
                i += 1
            i += 2
            continue
        # triple-quoted string
        if src.startswith('"""', i):
            i += 3
            while i + 2 < n and not src.startswith('"""', i):
                i += 1
            i += 3
            out.append('""')
            continue
        # normal string (with backslash escapes; $ { } inside strings ignored)
        if c == '"':
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\":
                    i += 1
                i += 1
            i += 1
            out.append('"')
            continue
        # char literal (apostrophe) — only when it looks like one ('x', '\n')
        if c == "'":
            j = i + 1
            if j < n and src[j] == "\\":
                j += 2
            elif j < n:
                j += 1
            if j < n and src[j] == "'":
                out.append("'c'")
                i = j + 1
                continue
            # otherwise it's an apostrophe in a comment-less identifier
            # (already stripped above) — keep scanning.
        out.append(c)
        i += 1
    return "".join(out)


def balance(name: str, code: str) -> bool:
    stack = []
    pairs = {")": "(", "}": "{", "]": "["}
    for idx, ch in enumerate(code):
        if ch in "({[":
            stack.append(ch)
        elif ch in ")}]":
            if not stack or stack[-1] != pairs[ch]:
                line = code[:idx].count("\n") + 1
                print(f"  FAIL {name}: unbalanced '{ch}' near stripped-line {line}")
                return False
            stack.pop()
    if stack:
        print(f"  FAIL {name}: {len(stack)} unclosed '{stack[-1]}'")
        return False
    return True


def main() -> int:
    ok = True
    for path in FILES:
        try:
            src = open(path, encoding="utf-8").read()
        except OSError as e:
            print(f"  FAIL {path}: {e}")
            ok = False
            continue
        code = strip_kotlin(src)
        bal = balance(path.split("/")[-1], code)
        syms = REQUIRED.get(path, [])
        missing = [s for s in syms if s not in src]
        if missing:
            print(f"  FAIL {path}: missing symbols: {missing}")
            ok = False
        elif bal:
            print(f"  OK   {path}")
        else:
            ok = False
    print("ALL PASS" if ok else "FAILURES PRESENT")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
