#!/usr/bin/env python3
import json
import sys
import time
import urllib.error
import urllib.request
import uuid


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = urllib.request.build_opener(NoRedirect())


def request(method: str, url: str, payload: dict | None = None, headers: dict | None = None):
    data = None
    req_headers = dict(headers or {})
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with OPENER.open(req, timeout=10) as resp:
            return resp.status, dict(resp.headers), resp.read().decode("utf-8")
    except urllib.error.HTTPError as err:
        return err.code, dict(err.headers), err.read().decode("utf-8")


def wait_for_health(base_url: str, timeout_sec: int = 30):
    deadline = time.time() + timeout_sec
    last_err = None
    while time.time() < deadline:
        try:
            code, _, body = request("GET", f"{base_url}/health")
            if code == 200 and '"status":"UP"' in body:
                print(f"[PASS] GET /health -> {code} {body}")
                return
        except Exception as exc:
            last_err = exc
        time.sleep(1)
    raise RuntimeError(f"Service did not become healthy in {timeout_sec}s: {last_err}")


def main() -> int:
    base_url = sys.argv[1].rstrip("/") if len(sys.argv) > 1 else "http://127.0.0.1:8080"
    wait_for_health(base_url)

    code, _, ui_html = request("GET", f"{base_url}/")
    assert code == 200 and "ShortLink TTL Engine" in ui_html, f"Unexpected UI response: {code}"
    print(f"[PASS] GET / (Web UI) -> {code}, length={len(ui_html)} bytes")

    user_uuid = str(uuid.uuid4())
    code, _, created_raw = request(
        "POST",
        f"{base_url}/api/links",
        {"url": "https://example.com/e2e-check", "maxClicks": 2, "userUuid": user_uuid},
    )
    assert code == 201, f"Expected 201 on create, got {code}: {created_raw}"
    created = json.loads(created_raw)
    short_code = created["code"]
    print(f"[PASS] POST /api/links -> {code}, shortUrl={created['shortUrl']}")

    code, _, list_raw = request("GET", f"{base_url}/api/links?userUuid={user_uuid}")
    assert code == 200 and short_code in list_raw, f"Expected link in list: {code} {list_raw}"
    print(f"[PASS] GET /api/links -> {code}, found code={short_code}")

    for attempt in (1, 2):
        code, hdrs, _ = request("GET", f"{base_url}/r/{short_code}")
        location = hdrs.get("Location") or hdrs.get("location")
        assert code == 302 and location == "https://example.com/e2e-check", (
            f"Attempt {attempt}: expected 302 redirect, got {code} {location}"
        )
        print(f"[PASS] GET /r/{short_code} (#{attempt}) -> 302 Location={location}")

    code, _, exhausted_raw = request("GET", f"{base_url}/r/{short_code}")
    assert code == 410, f"Expected 410 after limit exhausted, got {code}: {exhausted_raw}"
    print(f"[PASS] GET /r/{short_code} (#3 after limit) -> 410 Gone")

    code, _, notes_raw = request("GET", f"{base_url}/api/notifications?userUuid={user_uuid}")
    assert code == 200 and short_code in notes_raw, f"Expected notification: {code} {notes_raw}"
    print(f"[PASS] GET /api/notifications -> {code}, notification present")

    code, _, del_raw = request(
        "DELETE",
        f"{base_url}/api/links/{short_code}",
        headers={"X-User-Uuid": user_uuid},
    )
    assert code == 200 and '"deleted":true' in del_raw, f"Expected delete 200, got {code}: {del_raw}"
    print(f"[PASS] DELETE /api/links/{short_code} -> {code}")

    code, _, missing_raw = request("GET", f"{base_url}/r/{short_code}")
    assert code == 404, f"Expected 404 after delete, got {code}: {missing_raw}"
    print(f"[PASS] GET /r/{short_code} (after delete) -> 404 Not Found")

    print("ALL E2E SCENARIOS PASSED")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
