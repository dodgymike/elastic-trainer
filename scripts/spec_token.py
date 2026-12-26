#!/usr/bin/env python3
"""Print a Spec Keeper (api.spec.elasticninja.com) access token for this workspace.

Reads the enrolled credential from .spec-keeper/<slug>.json (owner-only, gitignored),
mints a Cognito access token (refresh token first, then username/password), and
caches it in .spec-keeper/token.json until shortly before it expires.

    TOKEN=$(python3 scripts/spec_token.py)
    curl -s -H "Authorization: Bearer $TOKEN" -A "elastic-trainer-agent/1.0" \
         https://api.spec.elasticninja.com/api/v1/projects/elastic-trainer

Never prints anything but the access token. Errors go to stderr.
"""

import glob
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SK = os.path.join(ROOT, ".spec-keeper")
CACHE = os.path.join(SK, "token.json")
UA = "elastic-trainer-agent/1.0"


def credential():
    files = [f for f in glob.glob(os.path.join(SK, "*.json")) if not f.endswith("token.json")]
    if not files:
        sys.exit("no .spec-keeper/<slug>.json credential; enrol this workspace first")
    with open(files[0]) as f:
        return json.load(f)


def cognito_params(cred):
    text = json.dumps(cred.get("recipe", {}))
    client = cred.get("client_id") or re.search(r'"ClientId":\s*\\?"([a-z0-9]+)', text) \
        or re.search(r"POOL_CLIENT_ID=([a-z0-9]+)", text)
    region = cred.get("region") or re.search(r"REGION=([a-z0-9-]+)", text)
    client = client if isinstance(client, str) else client.group(1)
    region = region if isinstance(region, str) else region.group(1)
    return client, region


def initiate_auth(region, client, flow, params):
    req = urllib.request.Request(
        f"https://cognito-idp.{region}.amazonaws.com/",
        data=json.dumps({"AuthFlow": flow, "ClientId": client, "AuthParameters": params}).encode(),
        headers={"Content-Type": "application/x-amz-json-1.1", "User-Agent": UA,
                 "X-Amz-Target": "AWSCognitoIdentityProviderService.InitiateAuth"})
    try:
        return json.load(urllib.request.urlopen(req, timeout=30))["AuthenticationResult"]
    except urllib.error.HTTPError as e:
        try:
            msg = json.loads(e.read()).get("__type", e.code)
        except ValueError:
            msg = e.code
        raise RuntimeError(f"Cognito {flow} failed: {msg}") from None


def save(obj):
    fd = os.open(CACHE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(obj, f)


def main():
    cache = {}
    if os.path.exists(CACHE):
        try:
            with open(CACHE) as f:
                cache = json.load(f)
        except (ValueError, OSError):  # corrupt cache: drop it and mint afresh
            os.remove(CACHE)
            cache = {}
        if cache.get("access_token") and cache.get("expires_at", 0) > time.time() + 120:
            print(cache["access_token"])
            return
    cred = credential()
    client, region = cognito_params(cred)
    result = None
    refresh = cache.get("refresh_token") or cred.get("refresh_token")
    if refresh:
        try:
            result = initiate_auth(region, client, "REFRESH_TOKEN_AUTH", {"REFRESH_TOKEN": refresh})
            result.setdefault("RefreshToken", refresh)
        except RuntimeError:
            result = None
    if result is None:
        result = initiate_auth(region, client, "USER_PASSWORD_AUTH",
                               {"USERNAME": cred["username"], "PASSWORD": cred["password"]})
    save({"access_token": result["AccessToken"],
          "refresh_token": result.get("RefreshToken", refresh),
          "expires_at": time.time() + int(result.get("ExpiresIn", 3600))})
    print(result["AccessToken"])


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as e:
        sys.exit(str(e))
