#!/usr/bin/env python3
"""Log the bootstrap admin in for the DAST scan and print the session cookie value.

First login on an empty database: sign in, change the password, enrol TOTP. What comes out is a
fully stepped-up admin session, which the workflow hands to ZAP as a Cookie header. Standard
library only. Usage: login.py <base-url> <username> <bootstrap-password> <new-password>
"""
import base64, hashlib, hmac, http.cookiejar, re, struct, sys, time, urllib.parse, urllib.request

base, username, password, new_password = sys.argv[1:5]
jar = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))


def get(path):
    with opener.open(base + path) as r:
        return r.geturl(), r.read().decode()


def post(path, page, fields):
    token = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
    if not token:
        sys.exit(f"no CSRF token on the page that posts to {path}")
    body = urllib.parse.urlencode({**fields, "_csrf": token.group(1)}).encode()
    with opener.open(base + path, data=body) as r:
        return r.geturl(), r.read().decode()


def totp(secret):
    key = base64.b32decode(secret + "=" * (-len(secret) % 8))
    digest = hmac.new(key, struct.pack(">Q", int(time.time()) // 30), hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    return f"{(struct.unpack('>I', digest[offset:offset + 4])[0] & 0x7FFFFFFF) % 1000000:06d}"


_, page = get("/login")
url, page = post("/login", page, {"username": username, "password": password})
if "/change-password" not in url:
    sys.exit(f"expected the forced password change after login, landed on {url}")
url, page = post("/change-password", page, {
    "currentPassword": password, "newPassword": new_password, "confirmPassword": new_password})
if "/mfa/enroll" not in url:
    sys.exit(f"expected MFA enrolment after the password change, landed on {url}")
secret = re.search(r"<code[^>]*>([A-Z2-7]+)</code>", page)
if not secret:
    sys.exit("no TOTP secret on the enrolment page")
url, page = post("/mfa/enroll", page, {"code": totp(secret.group(1))})
url, page = get("/admin")
if not url.rstrip("/").endswith("/admin") or 'data-testid="logo"' not in page:
    sys.exit(f"not on the dashboard after enrolment, landed on {url}")
session = [c.value for c in jar if c.name == "JSESSIONID"]
if len(session) != 1:
    sys.exit(f"expected one JSESSIONID cookie, found {len(session)}")
print(session[0])
