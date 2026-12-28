#!/usr/bin/env python3
"""Runs the CloudFront Functions in Node. Skipped without Node.   python3 backend/scripts/test_edge_functions.py"""
import json
import pathlib
import shutil
import subprocess
import unittest

FUNCTIONS = pathlib.Path(__file__).parents[1] / "infra/modules/edge/functions"
SITE = "trainer.example.com"
CSP = ("default-src 'self'; script-src 'self' https://accounts.google.com/gsi/client; "
       "style-src 'self' https://accounts.google.com/gsi/style; frame-src https://accounts.google.com/gsi/; "
       "connect-src 'self' https://accounts.google.com/gsi/; img-src 'self' data:; font-src 'self'; "
       "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'")


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class Functions(unittest.TestCase):
    def call(self, name, event):
        code = (FUNCTIONS / name).read_text().replace("${site_hostname}", SITE)
        self.assertNotIn("${", code)
        script = f"{code}\nconsole.log(JSON.stringify(handler({json.dumps(event)})));"
        done = subprocess.run(["node", "-"], input=script, capture_output=True, text=True, timeout=30)
        self.assertEqual(done.returncode, 0, done.stderr)
        return json.loads(done.stdout)

    def test_the_site_gets_its_files(self):
        for host in (SITE, SITE.upper()):
            request = {"method": "GET", "uri": "/a.js", "headers": {"host": {"value": host}}}
            self.assertEqual(self.call("request.js.tftpl", {"request": request}), request)

    def test_no_other_host_does(self):
        hosts = ["api.trainer-dev.example.com", "dfixture.cloudfront.net", SITE + ".evil.test", "x" + SITE, ""]
        for headers in [{"host": {"value": host}} for host in hosts] + [{}]:
            for uri in ("/", "/index.html", "/v1", "/V1/health"):
                with self.subTest(headers=headers, uri=uri):
                    reply = self.call("request.js.tftpl", {"request": {"method": "GET", "uri": uri, "headers": headers}})
                    self.assertEqual(reply["statusCode"], 404)
                    self.assertEqual(json.loads(reply["body"]["data"]),
                                     {"error": "not_found", "message": "no such resource"})
                    self.assertEqual(reply["headers"]["cache-control"], {"value": "no-store"})

    def test_the_sites_headers(self):
        response = {"statusCode": 200, "headers": {"etag": {"value": "x"}, "referrer-policy": {"value": "origin"}}}
        reply = self.call("response.js", {"response": response})
        self.assertEqual(reply["statusCode"], 200)
        self.assertEqual({k: v["value"] for k, v in reply["headers"].items()}, {
            "etag": "x", "strict-transport-security": "max-age=31536000", "x-content-type-options": "nosniff",
            "referrer-policy": "no-referrer", "content-security-policy": CSP})


if __name__ == "__main__":
    unittest.main()
