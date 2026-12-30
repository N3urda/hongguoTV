"""Exercise the home compositor against fixture.py (alternating landscape/portrait)."""
import argparse
import base64
import json
from pathlib import Path
import time
from urllib.parse import urlencode
from urllib.request import urlopen

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("--probe", default="http://127.0.0.1:54219")
p.add_argument("--fixture", default="http://127.0.0.1:54212")
p.add_argument("--output", required=True, type=Path)
a = p.parse_args()
a.output.mkdir(parents=True, exist_ok=True)
samples = []

def call(path):
    with urlopen(a.probe + "/" + path, timeout=6) as reply:
        return json.load(reply)

def action(name, value):
    call("action?" + urlencode(dict(name=name, value=str(value))))

def capture(name):
    (a.output / (name + ".png")).write_bytes(base64.b64decode(call("screenshot")["png"]))

def control(**kwargs):
    with urlopen(a.fixture + "/__test/control", data=json.dumps(kwargs).encode(), timeout=6) as reply:
        json.load(reply)

def state():
    s = call("state?features=true")
    f = s["featureState"]
    row = {k: f[k] for k in ("previewSelection", "previewBackdrop", "previewDecoded",
                              "previewBackdropMix", "previewOpacity", "previewPending", "previewJoint",
                              "previewWarmHits", "previewWarmReady", "previewHeld", "previewHoldOpacity")}
    row.update({k: s[k] for k in ("portrait", "decodedFrames", "mediaError", "focusedId", "opened")})
    samples.append(row)
    if row["previewBackdropMix"] and row["previewOpacity"] > .002:
        assert row["previewJoint"] and row["previewDecoded"] == row["previewPending"], row
    elif not row["previewBackdropMix"] and row["previewOpacity"] >= .999:
        assert row["previewDecoded"] == row["previewBackdrop"], row
    return row

def wait(condition):
    end = time.monotonic() + 15
    while time.monotonic() < end:
        row = state()
        if condition(row):
            return row
        time.sleep(.025)
    raise AssertionError(samples[-8:])

def focus(index):
    action("focus", "home-card-" + str(index))

def settled(index, portrait):
    ident = str(8100000000000000000 + index)
    return wait(lambda s: s["previewSelection"] == ident and s["previewBackdrop"] == ident
                and s["previewDecoded"] == ident and s["previewOpacity"] >= .999 and s["portrait"] == portrait)

try:
    action("animations", "true")
    control(play_delay=.4)
    focus(0)
    settled(0, False)
    capture("landscape")
    starting = wait(lambda s: s["previewWarmReady"])
    focus(1)
    warmStart = time.monotonic()
    warmHit = wait(lambda s: s["previewDecoded"].endswith("0001"))
    warmSeconds = time.monotonic() - warmStart
    assert warmHit["previewWarmHits"] == starting["previewWarmHits"] + 1, warmHit
    settled(1, True)
    assert any(s["previewJoint"] and s["previewOpacity"] > .002 for s in samples), samples[-8:]
    capture("portrait")
    focus(3)  # Non-adjacent, but uses the same portrait clip as the warm card.
    coldStart = time.monotonic()
    coldHit = wait(lambda s: s["previewDecoded"].endswith("0003"))
    coldSeconds = time.monotonic() - coldStart
    assert coldHit["previewWarmHits"] == warmHit["previewWarmHits"], coldHit
    settled(3, True)
    control(play_delay=1.7)
    focus(5)
    def old_scene_held(s):
        return s["previewSelection"].endswith("0005") and not s["previewDecoded"].endswith("0005") and s["previewHeld"]
    wait(old_scene_held)
    time.sleep(.85)
    held = state()
    assert old_scene_held(held), held
    assert held["previewBackdrop"].endswith("0003") and held["previewHoldOpacity"] == 1, held
    capture("slow-source-held")
    settled(5, True)
    control(play_delay=0)
    focus(2)
    time.sleep(.06)
    focus(3)
    time.sleep(.07)
    focus(4)
    settled(4, False)
    control(fail_play=True)
    focus(9)
    wait(lambda s: s["previewBackdrop"] == "8100000000000000009"
         and s["previewOpacity"] < .002 and s["mediaError"])
    capture("failed-source")
    control(fail_play=False, play_delay=0)
    focus(6)
    settled(6, False)
    action("animations", "false")
    focus(7)
    settled(7, True)
    action("key", 16777220)
    wait(lambda s: s["opened"] and s["decodedFrames"] > 5)
    print("Fixture first frame:", round(warmSeconds * 1000), "ms warm;",
          round(coldSeconds * 1000), "ms cold.",
          "Atomic crossfade, slow-source hold, rapid focus, failure and no-animation passed.", len(samples), "samples")
finally:
    (a.output / "states.json").write_text(json.dumps(samples, ensure_ascii=False, indent=2))
    action("animations", "true")
    control(fail_play=False, play_delay=0)
