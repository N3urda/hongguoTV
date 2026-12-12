"""Verify unattended home pagination with short pages from fixture.py."""
import argparse
import base64
import json
import time
from pathlib import Path
from urllib.request import urlopen

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("--probe", default="http://127.0.0.1:54219")
p.add_argument("--fixture", default="http://127.0.0.1:54212")
p.add_argument("--limit", type=int)
p.add_argument("--output", type=Path, required=True)
a = p.parse_args()
a.output.parent.mkdir(parents=True, exist_ok=True)

def get(url):
    with urlopen(url, timeout=4) as r:
        return json.load(r)

def snapshot():
    return get(a.probe + "/state?features=true")

def wait(condition):
    end = time.monotonic() + 15
    while time.monotonic() < end:
        try:
            s = snapshot()
            if condition(s):
                return s
        except (OSError, ValueError):
            pass
        time.sleep(.08)
    raise AssertionError("Home did not settle: " + repr(s.get("featureState") if "s" in locals() else None))

def offsets():
    log = get(a.fixture + "/__test/state")["data"]["request_log"]
    return [int(r["query"].get("offset", 0)) for r in log if r["path"] == "/api/v1/lists/recommend"]

# No focus or key probe is issued prior to the initial assertion.
if a.limit:
    s = wait(lambda s: s["itemCount"] == a.limit and not s["featureState"]["homeHasMore"])
else:
    s = wait(lambda s: s["itemCount"] >= s["featureState"]["homeFillTarget"] > 3)
time.sleep(.45)
pages = offsets()
assert s["section"] == "home" and s["focusedId"] == "side-home", s["focusedId"]
assert pages == list(range(0, 3 * len(pages), 3)), pages
n = s["itemCount"]
assert len(pages) > 1
if not a.limit:
    assert s["featureState"]["homeFillTarget"] <= n < s["featureState"]["homeFillTarget"] + 3
    get(a.probe + f"/action?name=focus&value=home-card-{n-1}")
    later = wait(lambda s: s["itemCount"] > n)
    assert later["focusedId"] == f"home-card-{n-1}", later["focusedId"]
else:
    assert pages[-1] < a.limit and snapshot()["itemCount"] == n
result = {"initial_cards": n, "target": s["featureState"]["homeFillTarget"], "first_pages": pages,
          "focus_before_scroll": s["focusedId"], "final_cards": snapshot()["itemCount"], "final_pages": offsets()}
a.output.write_text(json.dumps(result, indent=2))
a.output.with_suffix(".png").write_bytes(base64.b64decode(get(a.probe + "/screenshot")["png"]))
print(result)
