#!/usr/bin/env python3
"""Reproducible local and CI checks for the Rust branch. Python 3.10+."""

import argparse
import json
import os
import re
import shlex
import signal
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPORTS = ROOT / "outputs" / "baseline"


# Keep the concrete regression names visible when a suite is renamed or disabled.
REQUIRED = {
    "core-tests": (
        "provider::tests::manual_rollback_survives_restart_without_accepting_replays_or_losing_leases",
        "provider::tests::hot_activation_pins_live_calls_and_rolls_back_without_accepting_a_replay",
        "social::seasons::tests::opens_only_a_unique_published_next_season_with_matching_metadata",
        "range::tests::parses_single_client_ranges_for_player_seek",
    ),
    "desktop-tests": (
        "account::tests::unverified_storage_never_activates_a_session",
        "account::tests::remembered_login_restores_and_logout_requires_verified_deletion",
        "backup::tests::transfers_tv_series_and_progress_without_losing_existing_progress",
        "server::health::tests::failed_catalog_does_not_claim_stream_success_or_leak_upstream_details",
    ),
}


@dataclass(frozen=True)
class Check:
    name: str
    command: tuple[str, ...]
    needs: tuple[str, ...] = ()
    minimum: int = 0
    stdin: str | None = None
    timeout: int = 900


def plan():
    quick = [
        Check(
            "runner",
            ("python3", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_baseline.py"),
            minimum=1,
        )
    ]
    for crate in ("provider", "core", "desktop"):
        flags = ("--no-default-features",) if crate == "desktop" else ("--all-features",)
        manifest = ("--manifest-path", f"rust-{crate}/Cargo.toml")
        quick.extend(
            [
                Check(f"{crate}-fmt", ("cargo", "fmt", *manifest, "--check")),
                Check(f"{crate}-tests", ("cargo", "test", *manifest, "--locked", *flags), minimum=1),
            ]
        )
    ui = sorted((ROOT / "rust-desktop/ui").glob("*.js"))
    for path in ui:
        quick.append(
            Check(
                "syntax-" + path.stem,
                ("node", "--input-type=module", "--check"),
                stdin=path.relative_to(ROOT).as_posix(),
            )
        )
    tests = sorted((ROOT / "rust-desktop/tests").glob("*.test.mjs"))
    if not tests or not ui:
        raise ValueError("Missing desktop UI or Node tests")
    quick.append(
        Check(
            "ui-tests",
            ("node", "--test", "--test-reporter=tap", *(p.relative_to(ROOT).as_posix() for p in tests)),
            minimum=2,
        )
    )
    core = ("cargo", "test", "--manifest-path", "rust-core/Cargo.toml", "--locked")
    full = quick + [
        Check(
            "wasm-build",
            (
                "cargo",
                "build",
                "--manifest-path",
                "rust-provider/Cargo.toml",
                "--locked",
                "--release",
                "--target",
                "wasm32-unknown-unknown",
                "--target-dir",
                "rust-provider/target",
                "--features",
                "guest",
            ),
        ),
        Check(
            "wasm-tests",
            (*core, "--all-features", "compiled_wasm", "--", "--ignored"),
            needs=("wasm-build",),
            minimum=3,
        ),
    ]
    for crate in ("provider", "core", "desktop"):
        flags = ("--no-default-features",) if crate == "desktop" else ("--all-features",)
        full.append(
            Check(
                f"{crate}-clippy",
                (
                    "cargo",
                    "clippy",
                    "--manifest-path",
                    f"rust-{crate}/Cargo.toml",
                    "--locked",
                    "--all-targets",
                    *flags,
                    "--",
                    "-D",
                    "warnings",
                ),
            )
        )
    for feature in ("models", "web", "android-jni"):
        full.append(Check("core-" + feature, (*core, "--features", feature), minimum=1))
    android = [
        Check(
            "release-contract",
            ("python3", "-m", "unittest", "discover", "-s", "kotlin-tv/tools", "-p", "test_*.py"),
            minimum=1,
        )
    ]
    gradle = "kotlin-tv/gradlew.bat" if os.name == "nt" else "./kotlin-tv/gradlew"
    for legacy in ("true", "false"):
        android.append(
            Check(
                "android-" + legacy,
                (
                    gradle,
                    "-p",
                    "kotlin-tv",
                    ":core:test",
                    ":app:testDebugUnitTest",
                    ":app:lintDebug",
                    ":app:assembleDebug",
                    "--project-cache-dir",
                    f"kotlin-tv/.gradle/legacy-{legacy}",
                    f"-PlegacyAudio={legacy}",
                    "--console=plain",
                ),
                timeout=2400,
            )
        )
    android.append(
        Check(
            "apk-audio",
            ("python3", "kotlin-tv/tools/verify_audio_packages.py", "debug"),
            needs=("android-true", "android-false"),
        )
    )
    tv = [
        Check(
            "tv-build",
            (
                gradle,
                "-p",
                "kotlin-tv",
                ":app:assembleDebug",
                ":app:assembleDebugAndroidTest",
                "-PlegacyAudio=true",
                "--project-cache-dir",
                "kotlin-tv/.gradle/legacy-true",
                "--console=plain",
            ),
            timeout=2400,
        ),
        Check("tv-smoke", ("python3", "scripts/test_tv_emulator.py"), needs=("tv-build",)),
    ]
    return {"quick": quick, "full": full, "android": android, "all": full + android, "tv": tv}


def select(checks, name):
    index = {c.name: c for c in checks}
    if name not in index:
        raise ValueError(name)
    selected = {name}
    for check in reversed(checks):
        if check.name in selected:
            selected.update(check.needs)
    return [c for c in checks if c.name in selected]


def test_count(output):
    return sum(
        map(int, re.findall(r"(?:test result: ok\. |^# pass |^ℹ pass |^Ran )(\d+)", output, re.MULTILINE))
    )


def junit_count(directory):
    total = 0
    for path in directory.glob("TEST-*.xml"):
        suite = ET.parse(path).getroot()
        if int(suite.attrib["errors"]) or int(suite.attrib["failures"]):
            raise ValueError(f"failed suite: {path.name}")
        total += int(suite.attrib["tests"]) - int(suite.attrib["skipped"])
    if total <= 0:
        raise ValueError(f"no passing tests in {directory}")
    return total


def evidence(check, log):
    if check.name in ("android-true", "android-false"):
        build = ROOT / "kotlin-tv/app/build"
        if check.name == "android-false":
            build /= "platform"
        counts = {
            "core": junit_count(ROOT / "kotlin-tv/core/build/test-results/test"),
            "app": junit_count(build / "test-results/testDebugUnitTest"),
        }
        return {"suites": counts, "tests_passed": sum(counts.values())}
    if not check.minimum:
        return {}
    output = log.read_text(encoding="utf-8", errors="replace")
    count = test_count(output)
    if count < check.minimum:
        raise ValueError(f"expected >= {check.minimum} passing tests, got {count}")
    passed = set(re.findall(r"^test (\S+) \.\.\. ok$", output, re.MULTILINE))
    missing = sorted(set(REQUIRED.get(check.name, ())) - passed)
    if missing:
        raise ValueError("missing regression: " + ", ".join(missing))
    return {"tests_passed": count}


def execute(check, log):
    with log.open("wb") as out:
        data = (ROOT / check.stdin).read_bytes() if check.stdin else None
        command = list(check.command)
        if command[0] == "python3":
            command[0] = sys.executable
        proc = subprocess.Popen(
            command,
            cwd=ROOT,
            stdout=out,
            stderr=subprocess.STDOUT,
            stdin=subprocess.PIPE if data is not None else subprocess.DEVNULL,
            start_new_session=os.name != "nt",
        )
        try:
            proc.communicate(data, timeout=check.timeout)
        except (subprocess.TimeoutExpired, KeyboardInterrupt):
            if os.name == "nt":
                subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], check=False)
            else:
                os.killpg(proc.pid, signal.SIGKILL)
            proc.wait()
            raise
        return proc.returncode


def run(checks, directory, report):
    results = report["results"] = []
    passed = set()
    for check in checks:
        print(f"[{len(results) + 1}/{len(checks)}] {check.name}", flush=True)
        start = time.monotonic()
        log = directory / (check.name + ".log")
        row = {
            "name": check.name,
            "command": list(check.command),
            "stdin": check.stdin,
            "retry": f"python3 scripts/baseline.py --only {check.name}",
            "status": "failed",
        }
        missing = sorted(set(check.needs) - passed)
        if missing:
            row.update(status="blocked", reason="requires " + ", ".join(missing))
        else:
            row["log"] = log.name
            try:
                code = execute(check, log)
                row["exit_code"] = code
                if code:
                    row["reason"] = f"exit {code}"
                else:
                    row.update(evidence(check, log))
                    row["status"] = "passed"
                    passed.add(check.name)
            except subprocess.TimeoutExpired:
                row["reason"] = f"timeout after {check.timeout}s"
            except (OSError, ValueError, KeyError, ET.ParseError) as error:
                row["reason"] = str(error)
        row["seconds"] = round(time.monotonic() - start, 2)
        results.append(row)
        print(" ", row["status"], row.get("reason", ""), f"{row['seconds']}s", flush=True)
        if row["status"] != "passed":
            print(" ", row["retry"], log if not missing else "", flush=True)
        report["status"] = (
            "failed"
            if len(passed) != len(results)
            else "passed"
            if len(results) == len(checks)
            else "running"
        )
        (directory / "report.json").write_text(
            json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
    return report["status"] == "passed"


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def configure_android():
    local = ROOT / ".env.baseline"
    if local.is_file():
        for line in local.read_text(encoding="utf-8").splitlines():
            key, _, value = line.partition("=")
            if key in {"JAVA_HOME", "ANDROID_HOME"} and value:
                os.environ.setdefault(key, value)
    if "JAVA_HOME" in os.environ:
        os.environ["PATH"] = str(Path(os.environ["JAVA_HOME"]) / "bin") + os.pathsep + os.environ["PATH"]


def summary(report):
    lines = [
        f"## {report['profile']} · {report['status']}",
        "",
        f"Commit `{report['commit']}` · {report['platform']} · dirty={report['dirty']}",
        "",
        "| Check | Status | Tests passed | Seconds | Log |",
        "| --- | --- | ---: | ---: | --- |",
    ]
    for row in report["results"]:
        log = row.get("log")
        link = f"[log]({log})" if log else "—"
        lines.append(
            f"| {row['name']} | {row['status']} | {row.get('tests_passed', '—')} "
            f"| {row['seconds']} | {link} |"
        )
    for row in report["results"]:
        if row["status"] != "passed":
            lines.append(f"\n- {row['name']} · `{row['retry']}`")
    return "\n".join(lines) + "\n"


def main():
    profiles = plan()
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", nargs="?", choices=profiles)
    available = profiles["all"] + profiles["tv"]
    parser.add_argument("--only", choices=[c.name for c in available])
    parser.add_argument("--list", action="store_true")
    args = parser.parse_args()
    if args.only and args.profile:
        parser.error("choose a profile or --only")
    checks = select(available, args.only) if args.only else profiles[args.profile or "quick"]
    if args.list:
        for c in checks:
            print(c.name, shlex.join(c.command), "< " + c.stdin if c.stdin else "")
        return 0
    if any(c.name.startswith(("android-", "tv-")) for c in checks):
        configure_android()
    now = datetime.now(timezone.utc)
    directory = REPORTS / now.strftime("%Y%m%dT%H%M%S.%fZ")
    directory.mkdir(parents=True)
    print("Report:", directory / "report.json", flush=True)
    report = {
        "schema": 1,
        "started": now.isoformat(),
        "profile": args.profile or args.only or "quick",
        "commit": git("rev-parse", "HEAD"),
        "dirty": bool(git("status", "--porcelain")),
        "platform": sys.platform,
        "planned": [c.name for c in checks],
    }
    report["versions"] = {"python": sys.version.split()[0]}
    tools = ["rustc", "cargo", "node"]
    if any(c.name.startswith(("android-", "tv-")) for c in checks):
        tools.append("java")
    for tool in tools:
        try:
            reply = subprocess.run(
                [tool, "-version" if tool == "java" else "--version"],
                check=False,
                capture_output=True,
                text=True,
                timeout=10,
            )
            report["versions"][tool] = (reply.stdout or reply.stderr).splitlines()[0]
        except (OSError, IndexError, subprocess.TimeoutExpired):
            report["versions"][tool] = "unavailable"
    ok = run(checks, directory, report)
    markdown = summary(report)
    (directory / "summary.md").write_text(markdown, encoding="utf-8")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
            stream.write(re.sub(r"\[log\]\(([^)]+)\)", r"`\1`", markdown))
    print(report["status"], directory / "report.json")
    return int(not ok)


if __name__ == "__main__":
    sys.exit(main())
