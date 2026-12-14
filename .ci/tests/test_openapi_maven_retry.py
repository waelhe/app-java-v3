import os
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
HELPER = ROOT / "maven-central-retry.sh"


class MavenCentralRetryTests(unittest.TestCase):
    def test_openapi_compat_entrypoint_remains_executable(self):
        entrypoint = Path(__file__).resolve().parents[1] / "check-openapi-compat.sh"
        self.assertTrue(
            entrypoint.stat().st_mode & 0o111,
            "check-openapi-compat.sh must retain its executable Git mode",
        )

    def test_dockerfile_uses_the_same_retry_helper(self):
        dockerfile = (ROOT / "Dockerfile").read_text(encoding="utf-8")
        dockerignore = (ROOT / ".dockerignore").read_text(encoding="utf-8")
        self.assertIn(". ./maven-central-retry.sh", dockerfile)
        self.assertIn("run_maven_with_central_429_retry", dockerfile)
        self.assertNotIn("maven-central-retry.sh", dockerignore)

    def run_helper(self, fake_maven, max_attempts="3"):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        log_file = root / "maven.log"
        counter = root / "calls.txt"
        env = os.environ.copy()
        env.update({
            "CALL_COUNT_FILE": str(counter),
            "MAVEN_CENTRAL_429_MAX_ATTEMPTS": max_attempts,
            "MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS": "0",
        })
        result = subprocess.run(
            [
                "sh", "-c",
                '. "$1"; shift; run_maven_with_central_429_retry "$1" "$2"',
                "maven-retry-test", str(HELPER), str(log_file), str(fake_maven),
            ],
            check=False,
            capture_output=True,
            text=True,
            env=env,
        )
        calls = int(counter.read_text(encoding="utf-8")) if counter.exists() else 0
        return result, calls

    @staticmethod
    def fake_maven_script(body):
        root = Path(tempfile.mkdtemp(prefix="maven-fake-"))
        script = root / "mvnw"
        script.write_text(
            "#!/usr/bin/env bash\n"
            'count=0; [[ -f "$CALL_COUNT_FILE" ]] && count="$(cat "$CALL_COUNT_FILE")"\n'
            'count=$((count + 1)); printf "%s" "$count" > "$CALL_COUNT_FILE"\n'
            + body,
            encoding="utf-8",
        )
        script.chmod(0o755)
        return script

    def test_retries_http_429_then_succeeds(self):
        script = self.fake_maven_script(
            'if [[ "$count" -eq 1 ]]; then echo "HTTP Status: 429" >&2; exit 1; fi\n'
            'echo "build succeeded"\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 2)
        self.assertIn("retrying attempt 2/3", result.stderr)
        self.assertIn("build succeeded", result.stdout)

    def test_does_not_retry_non_429_build_failure(self):
        script = self.fake_maven_script(
            'echo "COMPILATION FAILURE" >&2; exit 7\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 7)
        self.assertEqual(calls, 1)
        self.assertIn("COMPILATION FAILURE", result.stderr)

    def test_stops_after_configured_retry_limit(self):
        script = self.fake_maven_script(
            'echo "HTTP Status: 429" >&2; exit 9\n'
        )
        result, calls = self.run_helper(script, max_attempts="2")
        self.assertEqual(result.returncode, 9)
        self.assertEqual(calls, 2)
        self.assertIn("still returned HTTP 429 after 2 attempt(s)", result.stderr)

    def test_rejects_invalid_retry_configuration(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        env = os.environ.copy()
        env["MAVEN_CENTRAL_429_MAX_ATTEMPTS"] = "0"
        result = subprocess.run(
            ["sh", "-c",
             '. "$1"; run_maven_with_central_429_retry "$2" true',
             "maven-retry-config-test", str(HELPER), str(Path(temp.name) / "maven.log")],
            check=False, capture_output=True, text=True, env=env,
        )
        self.assertEqual(result.returncode, 2)
        self.assertIn("positive integer", result.stderr)

    def test_leading_zero_delay_survives_set_e(self):
        """CodeRabbit round on 07da7e9c3e: a developer setting
        MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS=08 passes the digit guard, but
        shells that read leading zeros as octal abort the sleep/backoff
        arithmetic under set -e before the second attempt. The helper must
        normalize leading-zero values to plain decimal first, so the retry
        cycle still completes and succeeds."""
        script = self.fake_maven_script(
            'if [[ "$count" -eq 1 ]]; then echo "HTTP Status: 429" >&2; exit 1; fi\n'
            'echo "build succeeded"\n'
        )
        result, calls = self.run_helper(script, max_attempts="3")
        # the helper function itself must not crash on the arithmetic:
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 2)
        # and with the leading-zero delay form of the same value:
        env_delay = os.environ.copy()
        env_delay["MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS"] = "08"
        counter = None
        import subprocess as sp, tempfile as tf
        with tf.TemporaryDirectory() as temp:
            log = Path(temp) / "maven.log"
            env_delay["CALL_COUNT_FILE"] = str(Path(temp) / "calls.txt")
            res = sp.run(
                ["sh", "-c",
                 '. "$1"; shift; run_maven_with_central_429_retry "$1" "$2"',
                 "maven-retry-octal-test", str(HELPER), str(log), str(script)],
                check=False, capture_output=True, text=True, env=env_delay,
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("retrying attempt 2/3 after 8s", res.stderr)

    def test_rejects_multi_digit_zero_retry_configuration(self):
        """CodeRabbit round on c332abae: MAVEN_CENTRAL_429_MAX_ATTEMPTS="00"
        passes the plain '0' pattern, the while-loop condition then fails
        before the command runs, and the function's trailing `return 0`
        reports success without Maven ever running. Every zero
        representation — 0, 00, 000 — must be rejected with exit 2 before
        the loop, while positive values (including leading-zero positives
        like 007) stay valid."""
        for zero in ("0", "00", "000"):
            with self.subTest(max_attempts=zero):
                script = self.fake_maven_script('echo "must not run"; exit 0\n')
                result, calls = self.run_helper(script, max_attempts=zero)
                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertIn("positive integer", result.stderr)
                self.assertEqual(calls, 0, "Maven must not run for a zero attempt count")
        # A leading-zero POSITIVE value stays valid (shell arithmetic reads it).
        script = self.fake_maven_script('echo "build succeeded"\n')
        result, calls = self.run_helper(script, max_attempts="007")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 1)


if __name__ == "__main__":
    unittest.main()
