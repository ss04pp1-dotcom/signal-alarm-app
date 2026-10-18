#!/usr/bin/env python3
"""Accurate Kotlin brace scanner (state machine: strings, chars, comments).
Reports the FIRST line where balance goes negative or ends non-zero."""
import sys

def scan(path):
    src = open(path, encoding="utf-8").read()
    i, n = 0, len(src)
    line = 1
    depth = {"{": 0, "(": 0}
    stack = []          # history of (line, char) for open braces
    state = "code"      # code | line_comment | block_comment | string | char_lit | raw_string
    while i < n:
        c = src[i]
        nxt = src[i+1] if i+1 < n else ""
        if c == "\n":
            line += 1
            if state == "line_comment":
                state = "code"
            i += 1
            continue
        if state == "code":
            if c == "/" and nxt == "/":
                state = "line_comment"; i += 2; continue
            if c == "/" and nxt == "*":
                state = "block_comment"; i += 2; continue
            if src.startswith('"""', i):
                state = "raw_string"; i += 3; continue
            if c == '"':
                state = "string"; i += 1; continue
            if c == "'":
                state = "char_lit"; i += 1; continue
            if c in depth:
                depth[c] += 1
                stack.append((line, c))
            elif c == "}":
                depth["{"] -= 1
                if stack: stack.pop()
                if depth["{"] < 0:
                    return f"EXTRA }} at line {line}"
            elif c == ")":
                depth["("] -= 1
                if stack: stack.pop()
                if depth["("] < 0:
                    return f"EXTRA ) at line {line}"
        elif state == "line_comment":
            pass  # handled at newline
        elif state == "block_comment":
            if c == "*" and nxt == "/":
                state = "code"; i += 2; continue
        elif state == "string":
            if c == "\\": i += 2; continue
            if c == '"': state = "code"
        elif state == "char_lit":
            if c == "\\": i += 2; continue
            if c == "'": state = "code"
        elif state == "raw_string":
            if src.startswith('"""', i):
                state = "code"; i += 3; continue
        i += 1
    if depth["{"] != 0 or depth["("] != 0:
        unclosed = [f"line {l}:{ch}" for l, ch in stack[-4:]]
        return f"UNCLOSED braces={depth['{']:+d} parens={depth['(']:+d} last open: {', '.join(unclosed)}"
    return "OK"

for p in sys.argv[1:]:
    print(scan(p), "<-", p)
