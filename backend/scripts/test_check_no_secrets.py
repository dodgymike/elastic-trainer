#!/usr/bin/env python3
"""Tests for check-no-secrets.py, run in throwaway repos. Every sample is invented and is assembled here from pieces,
so this file does not trip the check itself.   python3 backend/scripts/test_check_no_secrets.py"""
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

CHECK = pathlib.Path(__file__).with_name("check-no-secrets.py")
ACCOUNT = "1234" "5678" "9012"
KEY40 = "aB3/" * 10
CAUGHT = {
    "aws key id": "AK" + "IAABCDEFGHIJKLMNOP",
    "aws secret, unquoted": "aws_secret_" + "access_key = " + KEY40,
    "aws secret, env": "SECRET_" + "KEY=" + KEY40,
    "account after hyphen": "my-state-" + ACCOUNT,
    "account in bucket": "my-state-" + ACCOUNT + "-euw1",
    "account before dot": ACCOUNT + ".dkr.ecr.eu-west-1.amazonaws.com",
    "account in arn": "arn:aws:iam::" + ACCOUNT + ":role/x",
    "private key": "-----BEGIN RSA " + "PRIVATE KEY-----",
    "jwt": "ey" + "Jhbabcdefghijk.eyJhabcdefghijk.abcdefghijklm",
    "github token": "gh" + "p_" + "a" * 36,
    "google secret": "GOC" + "SPX-abcdef",
    "cloudflare prefixed": "cf" + "at_abcdefghijklmnop",
    "cloudflare unprefixed": "CLOUDFLARE_API_TOK" + "EN=" + "aB3_" * 10,
    "cloudflare global key": "cloudflare_key: " + "0a1b2" * 7 + "ff",
    "cloudflare zone": 'zone_id = "' + "ab" * 16 + '"',
    "enrolment link": "enroll#" + "token=abcdefghijk",
    "quoted password": 'passw' + 'ord = "hunter2hunter2"',
    "unquoted client secret": "client_sec" + "ret: abcd1234efgh5678",
    "prefixed keyword": "MY_TOK" + "EN_VALUE=abcd1234efgh5678",
    "password in a url": 'api_tok' + 'en = "https://user:hunter2hunter2@example.com"',
    "bearer": "Bearer " + "a" * 24,
    "api gateway address": "abcde12345." + "execute-api.eu-west-1.amazonaws.com",
    "private address": "192." + "168.1.5",
    "email": "someone@" + "gmail.com",
    "email, capitals": "Someone@" + "GMAIL.COM",
    "local path": "/ho" + "me/bob",
    "local path in a setting": "DIR=/mn" + "t/disk",
    "account after a short id": "0000-4000-8000-" + ACCOUNT,
}
CLEAN = [
    "http://10.0.2.2:8080", "app/ui/ho" + "me/HomeNav.kt", "00000000-0000-4000-8000-" + "0" * 11 + "1",
    "1767000000000", "me@example.com", "Co-Authored-By: C <noreply@anthropic.com>",
    'TOKEN_ISSUER = "https://api.example.com"',
    "the refresh token rotates", "accessToken := newToken(claims)", "secret := base64.RawURLEncoding.EncodeToString(b)",
    "token, err := parse(input)", 'name = "elastic-trainer-dev-api"', "h1:" + "aB3/" * 10 + "abc=",
    "commit d6d8fec" + ACCOUNT + "abcdef", "github.com/aws/aws-sdk-go-v2 v1.30.0",
]
BAD_NAMES = ["prod.tfvars", ".env", ".envrc", "a/.env.local", "x.tfstate", "x.tfstate.backup", "k.pem", "k.der", "k.pfx",
             "id_rsa", "id_ed25519.pub", ".aws/config", "credentials", ".terraformrc", "terraform.rc", "my-credentials.json",
             "client_secret_1.json"]
GOOD_NAMES = ["dev.tfvars.example", "dev.tfbackend.example", ".env.example", "credentials.go", "key.go", "main.tf"]


class Case(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = pathlib.Path(self.tmp.name)
        self.git("init", "-q", "-b", "main")
        self.commit({"base.txt": "base\n"})

    def git(self, *args):
        env = {**os.environ, "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_CONFIG_SYSTEM": "/dev/null"}
        ident = ["-c", "user.name=t", "-c", "user.email=t@example.com"]
        return subprocess.run(["git", *ident, *args], cwd=self.dir, env=env, check=True, capture_output=True, text=True).stdout

    def stage(self, files):
        for name, text in files.items():
            (self.dir / name).parent.mkdir(parents=True, exist_ok=True)
            (self.dir / name).write_text(text)
        self.git("add", "-A", "-f")

    def commit(self, files, message="m"):
        self.stage(files)
        self.git("commit", "-q", "--allow-empty", "-m", message)

    def check(self, *args):
        run = subprocess.run([sys.executable, "-I", str(CHECK), *args], cwd=self.dir, capture_output=True, text=True)
        self.assertEqual(run.stderr, "")
        return run.returncode, run.stdout

    def test_every_secret_shape_is_caught_without_being_printed(self):
        self.stage({f"s{i}.txt": text + "\n" for i, text in enumerate(CAUGHT.values())})
        code, out = self.check()
        missed = [k for i, k in enumerate(CAUGHT) if f" s{i}.txt:1 " not in out]
        self.assertEqual((code, missed), (1, []))
        self.assertEqual([k for k, v in CAUGHT.items() if v in out], [])

    def test_ordinary_text_passes(self):
        self.stage({f"c{i}.txt": text + "\n" for i, text in enumerate(CLEAN)})
        self.assertEqual(self.check()[0], 0, self.check()[1])

    def test_forbidden_names_even_when_empty(self):
        self.stage({n: "" for n in BAD_NAMES + GOOD_NAMES})
        out = self.check()[1]
        self.assertEqual([n for n in BAD_NAMES if f" {n}:0 " not in out], [])
        self.assertEqual([n for n in GOOD_NAMES if f" {n}:0 " in out], [])

    def test_pure_rename_to_a_forbidden_name(self):
        self.commit({"notes.txt": "same\n" * 20})
        self.git("mv", "notes.txt", "prod.tfvars")
        self.assertEqual(self.check()[0], 1)
        self.git("commit", "-q", "-m", "m")
        self.assertEqual(self.check("HEAD~1..HEAD")[0], 1)

    def test_range_sees_deleted_secrets_messages_and_merges(self):
        fake = CAUGHT["aws key id"]
        self.commit({"a.txt": fake + "\n"})
        self.git("rm", "-q", "a.txt")
        self.commit({})
        self.assertEqual(self.check("HEAD~2..HEAD")[0], 1)
        self.commit({}, "diff --git a/x b/x\n\n" + fake)
        self.assertEqual(self.check("HEAD~1..HEAD")[0], 1)
        self.git("switch", "-q", "-c", "side", "HEAD~1")
        self.commit({"side.txt": "ok\n"})
        self.git("switch", "-q", "main")
        self.git("merge", "-q", "--no-commit", "--no-ff", "side")
        self.commit({"merged.txt": fake + "\n"})
        self.assertIn("merged.txt", self.check("HEAD^1..HEAD")[1])

    def test_merge_reports_only_what_no_parent_has(self):
        fake = CAUGHT["aws key id"]
        self.commit({"both.txt": "top\n\n\n\n\n\nend\n"})
        self.git("switch", "-q", "-c", "mine")
        self.commit({"mine.txt": "ok\n"})
        self.git("switch", "-q", "main")
        self.commit({"published.txt": fake + "\n", "published.tfvars": ""})
        self.git("switch", "-q", "mine")
        self.git("merge", "-q", "--no-ff", "-m", "m", "main")
        self.assertEqual(self.check("main..HEAD")[0], 0, self.check("main..HEAD")[1])
        # The same content is still found when the branch it came from is part of the range.
        self.assertEqual(self.check("main~1..HEAD")[0], 1)
        # A secret or file added while merging is found, also in a file that both sides have.
        self.git("switch", "-q", "main")
        self.commit({"more.txt": "ok\n"})
        self.git("switch", "-q", "mine")
        self.git("merge", "-q", "--no-commit", "--no-ff", "main")
        self.commit({"both.txt": "top\n" + fake + "\nend\n", "new.tfvars": ""})
        out = self.check("main..HEAD")[1]
        self.assertTrue(" both.txt:2 " in out and " new.tfvars:0 " in out and "published" not in out, out)

    def test_textconv_and_binary_marking_cannot_hide_a_secret(self):
        self.commit({".gitattributes": "*.txt diff=hide\n*.dat binary\n"})
        self.git("config", "diff.hide.textconv", "true")
        self.stage({"a.txt": CAUGHT["aws key id"] + "\n", "b.dat": CAUGHT["aws key id"] + "\n"})
        out = self.check()[1]
        self.assertTrue(" a.txt:1 " in out and " b.dat:1 " in out, out)

    def test_bad_range_is_an_error(self):
        run = subprocess.run([sys.executable, "-I", str(CHECK), "nope..HEAD"], cwd=self.dir, capture_output=True, text=True)
        self.assertEqual(run.returncode, 2)


if __name__ == "__main__":
    unittest.main()
