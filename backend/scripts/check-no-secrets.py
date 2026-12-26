#!/usr/bin/env python3
"""Fail if staged changes, or a commit range, contain secrets or private identifiers. The repo is public.

    backend/scripts/check-no-secrets.py              staged changes
    backend/scripts/check-no-secrets.py A..B         every commit in a range, with messages (run before a hand-over)

Prints the rule, file and line only, never the match. Exit 0 clean, 1 found, 2 error.
It cannot recognise everything: read the diff as well.
"""
import re
import subprocess
import sys

RULES = {
    "AWS access key id": r"\b(?:AKIA|ASIA)[A-Z0-9]{16}\b",
    "AWS account id": r"(?<![\w.-])\d{12}(?![\w.-])|arn:aws[\w-]*:[^\s\"']*:\d{12}:|-\d{12}-",
    "private key": r"-----BEGIN [A-Z ]*PRIVATE KEY",
    "JWT": r"\beyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]{10,}",
    "GitHub token": r"\bgh[pousr]_\w{30,}|\bgithub_pat_\w{20,}",
    "Google key or client secret": r"\bAIza[\w-]{35}|\bGOCSPX-[\w-]+",
    "Cloudflare token or zone id": r"\bcf(?:at|ut|k)_\w{10,}|(?i:zone_?id|account_?id)\W{1,8}[0-9a-f]{32}\b",
    "enrolment link": r"enroll#token=[\w-]{8,}",
    "assigned secret": r"(?i:password|passwd|secret|token|api_?key)[\"']?\s*[:=]+\s*[\"'][^\"'\s$<{]{12,}[\"']",
    "bearer token": r"(?i:bearer)\s+[\w.-]{20,}",
    "API Gateway address": r"\b[a-z0-9]{10}\.execute-api\.",
    "private address": r"\b(?:192\.168|172\.(?:1[6-9]|2\d|3[01])|10\.(?!0\.2\.2\b)\d+)\.\d+(?:\.\d+)?\b",
    "email address": r"[\w.+-]+@(?!example\.|[\w-]+\.example\b|anthropic\.com|github\.com)[\w-]+\.[a-z]{2,}",
    "local path": r"/home/\w+|/Users/\w+|/mnt/\w+",
}
RULES = {k: re.compile(v) for k, v in RULES.items()}
FORBIDDEN = re.compile(r"(?i)\.(tfstate|tfplan|tfvars|tfbackend|pem|p8|key|p12|jks|keystore)(\.|$)|(^|/)\.env(\.|$)|client_secret")


def main():
    if len(sys.argv) > 2 or (len(sys.argv) == 2 and sys.argv[1].startswith("-")):
        print(__doc__)
        return 2
    base = ["-c", "core.quotepath=off"]
    if len(sys.argv) == 2:
        cmd = ["git", *base, "log", "-p", "-m", "--text", "--no-color", "--no-ext-diff", "--format=%x01%h%n%B", sys.argv[1], "--"]
    else:
        cmd = ["git", *base, "diff", "--cached", "--text", "--no-color", "--no-ext-diff"]
    run = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
    if run.returncode:
        print("error: git failed:", run.stderr.strip(), file=sys.stderr)
        return 2
    commit, name, line, in_diff, hits, seen = "staged", "(message)", 0, False, [], 0
    for text in run.stdout.splitlines():
        if text.startswith("\x01"):
            commit, name, line, in_diff = text[1:], "(message)", 0, False
            seen += 1
            continue
        if text.startswith("diff --git "):
            in_diff, name = False, text.rsplit(" b/", 1)[-1]
            continue
        if text.startswith("+++ ") and not in_diff:
            if FORBIDDEN.search(name) and not name.endswith(".example") and not text.endswith("/dev/null"):
                hits.append((commit, name, 0, "forbidden file type"))
            continue
        hunk = re.match(r"@@ -\S+ \+(\d+)", text)
        if hunk:
            in_diff, line = True, int(hunk[1]) - 1
            continue
        if name == "(message)":
            line += 1
        elif not in_diff or text[:1] == "-":
            continue
        else:
            line += 1
            if text[:1] != "+":
                continue
            text = text[1:]
        hits += [(commit, name, line, rule) for rule, rx in RULES.items() if rx.search(text)]
    for hit in hits:
        print("FOUND %s %s:%d  %s" % hit)
    scope = f"{seen} commits" if len(sys.argv) == 2 else "staged changes"
    print(f"{len(hits)} findings in {scope}, {len(RULES) + 1} rules")
    return 1 if hits else 0


if __name__ == "__main__":
    sys.exit(main())
