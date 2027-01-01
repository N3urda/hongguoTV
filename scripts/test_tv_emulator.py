#!/usr/bin/env python3
"""Run only on a fresh API 34 TV AVD owned by this process."""

import os
import platform
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

COMPONENT = "com.hongguotv.nativeapp.debug.test/com.hongguotv.nativeapp.LivePlaybackInstrumentation"


def verify(output, markers):
    # adb may return zero after instrumentation crashes or a failed assertion.
    if "INSTRUMENTATION_CODE: -1" not in output.splitlines() or not all(m in output for m in markers):
        raise RuntimeError("Missing TV instrumentation evidence: " + ", ".join(markers))


def smoke(sdk, name, process):
    adb = sdk / "platform-tools/adb"
    target = [adb, "-s", "emulator-5584"]

    def query(*args):
        return subprocess.run(
            [*target, *args], text=True, timeout=15, check=False, capture_output=True
        ).stdout.strip()

    for _ in range(120):
        if process.poll() is not None:
            raise RuntimeError("TV emulator exited during startup")
        if query("shell", "getprop", "sys.boot_completed") == "1":
            break
        time.sleep(2)
    else:
        raise TimeoutError("TV emulator did not boot")

    def run(*args):
        if process.poll() is not None or name not in query("emu", "avd", "name").splitlines():
            raise RuntimeError("Refusing to use an emulator outside this test")
        output = subprocess.check_output([*target, *args], text=True, timeout=100)
        print(output, flush=True)
        return output

    apk = Path("kotlin-tv/app/build/outputs/apk")
    for path in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
        run("install", "-t", apk / path)
    for key, value, markers in [
        ("suite", "rust", ["PASS: Rust JNI", "PASS: MainActivity started on Android TV"]),
        ("accountStorage", "rsa", ["Account storage rsa OK"]),
        ("accountStorage", "read", ["Account storage read OK"]),
    ]:
        output = run("shell", "am", "instrument", "-w", "-r", "-e", key, value, COMPONENT)
        verify(output, markers)


def main():
    sdk = Path(os.environ["ANDROID_HOME"])
    abi = "arm64-v8a" if platform.machine().lower() in {"arm64", "aarch64"} else "x86_64"
    image = f"system-images;android-34;android-tv;{abi}"
    name = "baseline_" + uuid.uuid4().hex
    with tempfile.TemporaryDirectory(prefix="hongguo-tv-") as directory:
        env = dict(os.environ, ANDROID_AVD_HOME=directory)
        subprocess.run(
            [
                sdk / "cmdline-tools/latest/bin/avdmanager",
                "create",
                "avd",
                "-n",
                name,
                "-k",
                image,
                "-d",
                "tv_720p",
            ],
            input="no\n",
            text=True,
            check=True,
            env=env,
            timeout=90,
        )
        with subprocess.Popen(
            [
                sdk / "emulator/emulator",
                "-avd",
                name,
                "-port",
                "5584",
                "-no-window",
                "-no-snapshot",
                "-no-audio",
                "-gpu",
                "swiftshader_indirect",
            ],
            env=env,
        ) as emulator:
            try:
                smoke(sdk, name, emulator)
            finally:
                if emulator.poll() is None:
                    emulator.terminate()
                    try:
                        emulator.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        emulator.kill()


if __name__ == "__main__":
    main()
