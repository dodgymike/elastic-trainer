#!/usr/bin/env python3
"""Fail if staged changes, or a commit range, contain secrets or private identifiers. The repo is public.

    backend/scripts/check-no-secrets.py              staged changes
    backend/scripts/check-no-secrets.py A..B         every commit in a range, with messages (run before a hand-over)

Prints the rule, file and line only, never the match. Exit 0 clean, 1 found, 2 error.
It cannot recognise everything: read the diff as well. Tests: backend/scripts/test_check_no_secrets.py
"""
import re
import subprocess
import sys

KEYWORD = r"(?i:password|passwd|secret|token|api_?key|access_?key)"
RULES = {
    "AWS access key id": r"\b(?:AKIA|ASIA)[A-Z0-9]{16}\b",
    "AWS secret key": r"(?i:secret_?access_?key|secret_?key)\W{0,12}[A-Za-z0-9/+=]{40}(?![A-Za-z0-9/+=])",
    # Hex neighbours are excluded so that commit ids and checksums don't match, and so is the end of a UUID.
    "AWS account id": r"(?<![0-9a-fA-F])(?<![0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-)\d{12}(?![0-9a-fA-F])",
    "private key": r"-----BEGIN [A-Z ]*PRIVATE KEY",
    "JWT": r"\beyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]{10,}",
    "GitHub token": r"\bgh[pousr]_\w{30,}|\bgithub_pat_\w{20,}",
    "Google key or client secret": r"\bAIza[\w-]{35}|\bGOCSPX-[\w-]+",
    "Cloudflare token or id": r"\bcf(?:at|ut|k)_\w{10,}|(?i:zone_?id|account_?id)\W{1,8}[0-9a-f]{32}\b"
                              r"|(?i:cloudflare|cf_api)[\w-]*\W{1,8}(?=[\w-]*\d)[\w-]{37,40}(?![\w-])",
    "enrolment link": r"enroll#token=[\w-]{8,}",
    "assigned secret": KEYWORD + r"[\w-]*[\"']?\s*[:=]+\s*(?:[\"'](?!https://[\w.-]+/?[\"'])[^\"'\s$<{]{12,}[\"']"
                                 r"|(?=[^\s\"']*\d)(?=[^\s\"']*[A-Za-z])[\w+/=-]{16,}(?![\w.(\[]))",
    "bearer token": r"(?i:bearer)\s+[\w.-]{20,}",
    "API Gateway address": r"\b[a-z0-9]{10}\.execute-api\.",
    "private address": r"\b(?:192\.168|172\.(?:1[6-9]|2\d|3[01])|10\.(?!0\.2\.2\b)\d+)\.\d+(?:\.\d+)?\b",
    "email address": r"(?i)[\w.+-]+@(?!example\.|[\w-]+\.example\b|anthropic\.com|github\.com)[\w-]+\.[a-z]{2,}",
    "local path": r"(?<!\w)/(?:home|Users|mnt)/\w+",
}
RULES = {k: re.compile(v) for k, v in RULES.items()}
FORBIDDEN = re.compile(
    r"(?i)\.(tfstate|tfplan|tfvars|tfbackend|pem|p8|key|der|p12|pfx|jks|keystore)(\.|$)"
    r"|(^|/)(\.env|\.envrc|\.terraformrc|terraform\.rc|id_rsa|id_ed25519|id_ecdsa)(\.|$)|(^|/)credentials$"
    r"|(^|/)\.aws/|client_secret|service-account[^/]*\.json$|credentials[^/]*\.json$")
# Show content exactly as stored: no rename pairing, and no filters that could run or hide something.
PLAIN = ["--text", "--no-color", "--no-ext-diff", "--no-textconv", "--no-renames"]


def git(*args):
    run = subprocess.run(["git", "-c", "core.quotepath=off", *args], capture_output=True, text=True, errors="replace")
    if run.returncode:
        print("error: git failed:", run.stderr.strip(), file=sys.stderr)
        sys.exit(2)
    return run.stdout


def scan_text(label, name, numbered):
    return [(label, name, n, rule) for n, text in numbered for rule, rx in RULES.items() if rx.search(text)]


def scan_diff(label, diff):
    hits, name, line, in_hunk, added = [], "?", 0, False, []
    for text in diff.split("\n"):
        hunk = re.match(r"@@ -\S+ \+(\d+)", text)
        if text.startswith("diff --git "):
            in_hunk = False
        elif hunk:
            in_hunk, line = True, int(hunk[1]) - 1
        elif not in_hunk:
            if text.startswith("+++ "):
                hits += scan_text(label, name, added)
                name, added = text[4:].removeprefix("b/").rstrip("\t"), []
        elif text[:1] in ("+", " "):
            line += 1
            if text[0] == "+":
                added.append((line, text[1:]))
    return hits + scan_text(label, name, added)


def scan_names(label, listing):
    hits = []
    for name in filter(None, listing.split("\0")):
        if FORBIDDEN.search(name) and not name.endswith(".example"):
            hits.append((label, name, 0, "forbidden file type"))
        hits += scan_text(label, name, [(0, name)])
    return hits


def scan_commit(c, names):
    parents = git("rev-list", "--parents", "-1", c).split()[1:]
    if not parents:
        return (scan_diff(c[:9], git("diff-tree", "--root", "-r", "-p", "--no-commit-id", *PLAIN, c))
                + scan_names(c[:9], git("diff-tree", "--root", "-r", "--no-commit-id", *names, c)))
    # In a merge, keep only what no parent has: each parent is in the range itself, or already published.
    found = [scan_diff(c[:9], git("diff-tree", "-r", "-p", *PLAIN, p, c))
             + scan_names(c[:9], git("diff-tree", "-r", *names, p, c)) for p in parents]
    return [hit for hit in found[0] if all(hit in other for other in found[1:])]


def main():
    args = sys.argv[1:]
    if len(args) > 1 or (args and args[0].startswith("-")):
        print(__doc__)
        return 2
    names = ["--name-only", "-z", "--diff-filter=ACMRT", "--no-renames"]
    if args:
        hits, commits = [], git("rev-list", args[0], "--").split()
        for c in commits:
            hits += scan_commit(c, names)
            hits += scan_text(c[:9], "(message)", enumerate(git("log", "-1", "--format=%B", c).split("\n"), 1))
        scope = f"{len(commits)} commits"
    else:
        hits = scan_diff("staged", git("diff", "--cached", *PLAIN)) + scan_names("staged", git("diff", "--cached", *names))
        scope = "staged changes"
    for hit in dict.fromkeys(hits):
        print("FOUND %s %s:%d  %s" % hit)
    print(f"{len(set(hits))} findings in {scope}, {len(RULES) + 1} rules")
    return 1 if hits else 0


if __name__ == "__main__":
    sys.exit(main())
