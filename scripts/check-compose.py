"""Read-only smoke check: python scripts/check-compose.py [http://127.0.0.1:8080]."""

import json
import re
import sys
from urllib.error import HTTPError
from urllib.request import Request, urlopen


BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8080").rstrip("/")


def get(path, expected_status, content_type, headers=None):
    request = Request(BASE + path, headers=headers or {})
    try:
        response = urlopen(request, timeout=10)
    except HTTPError as error:
        response = error
    with response:
        if response.status != expected_status:
            raise RuntimeError(f"{path}: expected {expected_status}, got {response.status}")
        if content_type not in response.headers.get("Content-Type", ""):
            raise RuntimeError(f"{path}: unexpected Content-Type {response.headers}")
        body = response.read()
    print(f"PASS {path}: {expected_status}")
    return body


index = get("/", 200, "text/html")
if b'id="root"' not in index:
    raise RuntimeError("React root missing from index")
if get("/bookings", 200, "text/html") != index:
    raise RuntimeError("SPA deep link did not return index.html")
asset = re.search(rb'src="(/assets/[^\"]+\.js)"', index)
if asset is None:
    raise RuntimeError("Built JavaScript asset missing from index")
get(asset[1].decode(), 200, "javascript")
get("/assets/seatwise-smoke-missing.js", 404, "text/html")
problem = json.loads(get("/api/v1/zones", 401, "application/problem+json"))
if problem["status"] != 401:
    raise RuntimeError("Unauthenticated API request did not return a 401 problem")
get("/api/v1/auth/me", 401, "application/problem+json", {"Authorization": "Bearer STUDENT:us_1001"})
get("/api/v1/seatwise-smoke-missing", 404, "application/problem+json")
print("Compose smoke checks passed")
