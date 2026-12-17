"""Switches on the capabilities the app's App IDs need, through the App Store
Connect API, so the App Store profiles Xcode makes carry their entitlements.
Safe to run every build: one already on is left as it is.

    python3 capabilities.py KEY_PATH KEY_ID ISSUER_ID
"""
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

import jwt  # pyjwt[crypto]

NEEDS = {
    "com.falcongreenresources.scalephone": ["NETWORK_EXTENSIONS"],
    "com.falcongreenresources.scalephone.push": ["NETWORK_EXTENSIONS"],
}
API = "https://api.appstoreconnect.apple.com/v1"


def token(key_path, key_id, issuer):
    now = int(time.time())
    claims = {"iss": issuer, "iat": now, "exp": now + 600, "aud": "appstoreconnect-v1"}
    return jwt.encode(claims, open(key_path).read(), algorithm="ES256", headers={"kid": key_id, "typ": "JWT"})


def call(auth, method, path, body=None):
    request = urllib.request.Request(API + path, method=method, data=json.dumps(body).encode() if body else None)
    request.add_header("Authorization", f"Bearer {auth}")
    request.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(request) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def main():
    auth = token(*sys.argv[1:4])
    for identifier, capabilities in NEEDS.items():
        status, found = call(auth, "GET", "/bundleIds?" + urllib.parse.urlencode({"filter[identifier]": identifier, "include": "bundleIdCapabilities"}))
        ids = [d for d in found.get("data", []) if d["attributes"]["identifier"] == identifier]
        if not ids:
            print(f"{identifier}: not registered yet (the archive step registers it)")
            continue
        bundle = ids[0]
        have = {c["attributes"]["capabilityType"] for c in found.get("included", []) if c["type"] == "bundleIdCapabilities"}
        for capability in capabilities:
            if capability in have:
                print(f"{identifier}: {capability} already on")
                continue
            status, reply = call(auth, "POST", "/bundleIdCapabilities", {"data": {
                "type": "bundleIdCapabilities",
                "attributes": {"capabilityType": capability},
                "relationships": {"bundleId": {"data": {"type": "bundleIds", "id": bundle["id"]}}},
            }})
            print(f"{identifier}: {capability} -> {status}")
            if status >= 400 and status != 409:
                print(json.dumps(reply, indent=1))
                sys.exit(1)
        # Profiles made before the change no longer match: Xcode makes new ones.
        status, profiles = call(auth, "GET", f"/bundleIds/{bundle['id']}/profiles")
        for p in profiles.get("data", []):
            if p["attributes"].get("profileType") == "IOS_APP_STORE":
                s, _ = call(auth, "DELETE", f"/profiles/{p['id']}")
                print(f"{identifier}: old App Store profile {p['attributes']['name']} removed ({s})")


main()
