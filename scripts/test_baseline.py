import contextlib
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import baseline as b


class BaselineTests(unittest.TestCase):
    def test_plan_dependencies_and_retry(self):
        profiles = b.plan()
        checks = profiles["all"]
        names = [c.name for c in checks]
        self.assertEqual(len(names), len(set(names)))
        self.assertEqual(profiles["full"] + profiles["android"], checks)
        for check in checks:
            for dep in check.needs:
                self.assertLess(names.index(dep), names.index(check.name))
        self.assertEqual([c.name for c in b.select(checks, "wasm-tests")], ["wasm-build", "wasm-tests"])
        self.assertEqual(
            [c.name for c in b.select(checks, "apk-audio")], ["android-true", "android-false", "apk-audio"]
        )

    def run_plan(self, checks):
        with tempfile.TemporaryDirectory() as temp, contextlib.redirect_stdout(io.StringIO()):
            path = Path(temp)
            ok = b.run(checks, path, {})
            report = json.loads((path / "report.json").read_text())
            self.assertEqual(ok, report["status"] == "passed")
            return report["results"]

    def test_failure_blocks_dependents_but_preserves_other_evidence(self):
        checks = [
            b.Check("build", ("python3", "-c", "raise SystemExit(7)")),
            b.Check("dependent", ("never-run",), needs=("build",)),
            b.Check("other", ("python3", "-c", "print('ok')")),
        ]
        rows = self.run_plan(checks)
        self.assertEqual([r["status"] for r in rows], ["failed", "blocked", "passed"])
        self.assertEqual(rows[0]["exit_code"], 7)
        self.assertNotIn("log", rows[1])

    def test_filter_matching_nothing_fails_even_on_exit_zero(self):
        (row,) = self.run_plan(
            [b.Check("empty", ("python3", "-c", "print('test result: ok. 0 passed')"), minimum=1)]
        )
        self.assertEqual(row["status"], "failed")
        self.assertEqual(row["exit_code"], 0)

    def test_missing_tool_and_timeout(self):
        with patch.object(
            b, "execute", side_effect=[FileNotFoundError("cargo"), subprocess.TimeoutExpired("node", 1)]
        ):
            rows = self.run_plan([b.Check("a", ("cargo",)), b.Check("b", ("node",))])
        self.assertEqual([r["status"] for r in rows], ["failed", "failed"])
        self.assertIn("timeout", rows[1]["reason"])

    def test_summary_formats(self):
        for output in [
            "test result: ok. 3 passed; 0 failed\ntest result: ok. 0 passed",
            "# pass 3",
            "ℹ pass 3",
            "Ran 3 tests in 0.001s",
        ]:
            self.assertEqual(b.test_count(output), 3)

    def test_counts_cannot_hide_a_removed_regression(self):
        with tempfile.TemporaryDirectory() as temp:
            log = Path(temp) / "cargo.log"
            log.write_text("test unrelated ... ok\ntest result: ok. 1 passed\n")
            with self.assertRaisesRegex(ValueError, "missing regression"):
                b.evidence(b.Check("core-tests", ("cargo",), minimum=1), log)

    def test_android_requires_nonempty_successful_reports(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            with self.assertRaises(ValueError):
                b.junit_count(path)
            xml = path / "TEST-account.xml"
            xml.write_text('<testsuite tests="3" skipped="1" errors="0" failures="0"/>')
            self.assertEqual(b.junit_count(path), 2)
            xml.write_text('<testsuite tests="3" skipped="0" errors="0" failures="1"/>')
            with self.assertRaises(ValueError):
                b.junit_count(path)

    def test_instrumentation_needs_markers_and_success_code(self):
        from test_tv_emulator import verify

        verify("PASS: Rust JNI\nINSTRUMENTATION_CODE: -1\n", ["PASS: Rust JNI"])
        for output in (
            "PASS: Rust JNI",
            "PASS: Rust JNI\nINSTRUMENTATION_CODE: 0",
            "INSTRUMENTATION_CODE: -1",
        ):
            with self.assertRaises(RuntimeError):
                verify(output, ["PASS: Rust JNI"])
