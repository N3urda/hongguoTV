"""Exercise downloads and autoplay in the running Qt app against its local media fixture.
The restart hook must relaunch the same app data with the fixture unreachable.
"""
import argparse
import json
import subprocess
import time
from pathlib import Path
from urllib.parse import urlencode, urlsplit
from urllib.request import build_opener, ProxyHandler

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("--url", default="http://127.0.0.1:54213")
p.add_argument("--restart", required=True, type=Path)
p.add_argument("--output", required=True, type=Path)
args = p.parse_args()
assert urlsplit(args.url).hostname == "127.0.0.1"
args.output.mkdir(parents=True, exist_ok=True)
http = build_opener(ProxyHandler({}))
checks = []

def get(path="state?features=true"):
    with http.open(args.url + "/" + path, timeout=5) as response:
        return json.load(response)

def action(name, value):
    return get("action?" + urlencode({"name": name, "value": value}))

def wait(predicate, timeout=18):
    deadline = time.monotonic() + timeout
    state = {}
    while time.monotonic() < deadline:
        try:
            state = get()
        except (OSError, ValueError):
            time.sleep(.15)
            continue
        if args.url.endswith(":54213") and state.get("ready") and state.get("window_active") is False:
            action("activate", "")
        if predicate(state):
            return state
        time.sleep(.11)
    raise AssertionError({key: state.get(key) for key in
        ("section", "ready", "focusedId", "modalTitle", "opened", "episode", "mediaError",
         "decodedFrames", "videoPosition", "controlsVisible", "toastMessage", "window_active", "featureState")})

def check(label, predicate, timeout=18):
    state = wait(predicate, timeout)
    checks.append({"case": label, **{k: state.get(k) for k in
                   ("episode", "decodedFrames", "videoPosition", "controlsVisible", "focusedId")}})
    print("PASS", label, flush=True)
    return state

def click(focus):
    wait(lambda s: any(n["id"] == focus for n in s["focusTargets"]))
    action("focus", focus)
    # Inactive desktop window is not a valid playback test.
    assert get()["focusedId"] == focus
    action("key", 16777221)

def back():
    action("key", 16777216)
    time.sleep(.25)

def active():
    state = wait(lambda s: s["ready"])
    if not state.get("window_active"):
        action("activate", "")
        wait(lambda s: s["window_active"])

def download():
    previous = get()["featureState"]["offlineCount"]
    wait(lambda s: s["modalDepth"] == 0 and not s["mediaLoading"])
    click("player-interactions")
    wait(lambda s: s["modalDepth"] == 1)
    click("modal-1-option-0")
    check("download completed (fixture MP4)",
          lambda s: s["modalDepth"] == 0 and s["featureState"]["offlineCount"] == previous + 1, 26)

try:
    active()
    old = get()["featureState"]["offlineSeries"]
    if old:
        assert all(str(value).startswith("810000000000000") for value in old), "Refusing a non-fixture offline library"
        original_animations = get()["animations"]
        action("animations", "false")
        try:
            action("section", "downloads")
            for remaining in range(len(old), 0, -1):
                click("download-remove-0")
                wait(lambda s: s["modalTitle"] == "删除已下载的剧集？")
                click("modal-1-option-1")
                wait(lambda s: s["featureState"]["offlineCount"] == remaining - 1 and not s["modalDepth"])
        finally:
            action("animations", str(original_animations).lower())
    action("section", "home")
    wait(lambda s: s["itemCount"] > 0 and not s["loading"])
    action("focus", "home-card-0")
    wait(lambda s: str(s["playingId"]).startswith("810000000000000"))
    click("home-card-0")
    check("plays source media", lambda s: s["opened"] and s["decodedFrames"] > 8 and not s["mediaLoading"])
    download()
    click("player-next")
    check("manual next wakes controls", lambda s: s["episode"] == 2 and s["decodedFrames"] > 8 and s["controlsVisible"])
    download()
    click("player-previous")
    wait(lambda s: s["episode"] == 1 and s["decodedFrames"] > 8)
    if get()["controlsVisible"]:
        back()
    wait(lambda s: not s["controlsVisible"] and s["opened"])
    action("seek", 119500)
    check("online automatic next does not wake controls",
          lambda s: s["episode"] == 2 and s["decodedFrames"] > 5 and not s["controlsVisible"])
    action("section", "downloads")
    wait(lambda s: not s["opened"] and s["progress"] == 0)
    wait(lambda s: any(n["id"] == "download-play-1" for n in s["focusTargets"]))
    click("download-play-0")
    check("plays downloaded episode", lambda s: s["opened"] and s["episode"] == 1 and s["decodedFrames"] > 5)
    action("seek", 30000)
    wait(lambda s: s["videoPosition"] >= 29900)
    time.sleep(.45)
    if get()["controlsVisible"]:
        back()
    back()
    wait(lambda s: not s["opened"])
    subprocess.run([str(args.restart.resolve())], check=True)
    active()
    action("section", "downloads")
    click("download-play-0")
    check("without fixture after restart, resumes local video and position",
          lambda s: s["opened"] and s["decodedFrames"] > 5 and 29500 <= s["videoPosition"] < 40000)
    if get()["controlsVisible"]:
        back()
    action("seek", 119500)
    check("offline automatic next does not wake controls",
          lambda s: s["episode"] == 2 and s["decodedFrames"] > 5 and not s["controlsVisible"])
    action("section", "downloads")
    wait(lambda s: not s["opened"] and s["progress"] == 0)
    click("download-remove-0")
    wait(lambda s: s["modalTitle"] == "删除已下载的剧集？")
    click("modal-1-option-1")
    check("download removed and remaining row focus restored",
          lambda s: s["modalDepth"] == 0 and s["focusedId"] == "download-play-0"
          and not any(n["id"] == "download-play-1" for n in s["focusTargets"]))
finally:
    (args.output / "results.json").write_text(json.dumps(checks, ensure_ascii=False, indent=2) + "\n")
