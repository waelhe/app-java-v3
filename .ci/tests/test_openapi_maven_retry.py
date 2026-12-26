import os
import subprocess
import shutil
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

    def test_openapi_compat_uses_isolated_baseline_worktree(self):
        script = (Path(__file__).resolve().parents[1] / "check-openapi-compat.sh").read_text(
            encoding="utf-8")
        self.assertIn('git -C "$ROOT_DIR" worktree add --detach', script)
        self.assertIn('git -C "$ROOT_DIR" worktree remove --force', script)
        self.assertIn('git -C "$ROOT_DIR" worktree list --porcelain', script)
        self.assertIn('grep -Fx -- "worktree $BASELINE_WORKTREE" >/dev/null', script)
        self.assertNotIn('grep -Fqx', script)
        self.assertIn(
            'export MAVEN_CENTRAL_429_MAX_ATTEMPTS="${MAVEN_CENTRAL_429_MAX_ATTEMPTS:-5}"',
            script,
        )
        self.assertIn('BASELINE_WORKTREE="$(cd "$BASELINE_WORKTREE" && pwd -P)"', script)
        self.assertIn('generate_spec "$BASELINE_WORKTREE"', script)
        self.assertIn('WRAPPER_PROPERTIES=".mvn/wrapper/maven-wrapper.properties"', script)
        self.assertIn('git -C "$ROOT_DIR" show "$CURRENT_SHA:$WRAPPER_PROPERTIES"', script)
        self.assertIn('generate_spec "$ROOT_DIR" "current" "$WORK_DIR/current-openapi.json"', script)
        self.assertNotIn('git checkout -q "$LATEST_TAG"', script)
        self.assertNotIn('git restore --source="$CURRENT_SHA" --staged --worktree', script)

    def test_failed_post_checkout_worktree_add_is_cleaned_with_symlinked_tmpdir(self):
        entrypoint = Path(__file__).resolve().parents[1] / "check-openapi-compat.sh"
        source = entrypoint.read_text(encoding="utf-8")
        setup_start = source.index('BASELINE_WORKTREE="$(mktemp -d ')
        setup_end_marker = '\nrmdir "$BASELINE_WORKTREE"'
        setup_end = source.index(setup_end_marker, setup_start) + len(setup_end_marker)
        worktree_setup = source[setup_start:setup_end]
        start = source.index("cleanup_baseline_worktree_on_exit() {")
        end = source.index("\n}\ntrap cleanup_baseline_worktree_on_exit EXIT", start) + 2
        cleanup_function = source[start:end]

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo = root / "repo"
            repo.mkdir()
            physical_tmp = root / "physical-tmp"
            physical_tmp.mkdir()
            symlink_tmp = root / "tmp-link"
            symlink_tmp.symlink_to(physical_tmp, target_is_directory=True)

            caller_index = root / "caller.index"
            caller_index.write_text("caller index sentinel\\n", encoding="utf-8")
            inherited_env = os.environ.copy()
            inherited_env["GIT_INDEX_FILE"] = str(caller_index)
            # Git's repository-location variables override -C and can redirect
            # index/worktree writes into the caller's repository. Tests must
            # start from a clean Git environment before the first Git command.
            env = {
                name: value for name, value in inherited_env.items()
                if not name.startswith("GIT_")
            }
            self.assertFalse(any(name.startswith("GIT_") for name in env))

            real_git = shutil.which("git")
            self.assertIsNotNone(real_git)

            def git(*args):
                return subprocess.run(
                    [real_git, "-C", str(repo), *args],
                    check=True, capture_output=True, text=True, env=env,
                )

            subprocess.run([real_git, "init", "-q", str(repo)], check=True, env=env)
            git("config", "user.name", "OpenAPI cleanup test")
            git("config", "user.email", "openapi-cleanup@example.invalid")
            (repo / "README.md").write_text("baseline\n", encoding="utf-8")
            git("add", "README.md")
            git("commit", "-qm", "baseline")
            git("tag", "baseline")

            hook = repo / ".git" / "hooks" / "post-checkout"
            hook.write_text("#!/bin/sh\nexit 7\n", encoding="utf-8")
            hook.chmod(0o755)
            fake_bin = root / "fake-bin"
            fake_bin.mkdir()
            fake_git = fake_bin / "git"
            fake_git.write_text(
                "#!/usr/bin/env bash\n"
                "set -euo pipefail\n"
                "if [[ \"$*\" == *\"worktree list --porcelain\"* ]]; then\n"
                "  \"$REAL_GIT\" \"$@\"\n"
                "  python3 -c 'import sys; sys.stdout.write(\"padding\\n\" * 200000)'\n"
                "else\n"
                "  exec \"$REAL_GIT\" \"$@\"\n"
                "fi\n",
                encoding="utf-8",
            )
            fake_git.chmod(0o755)
            env.update({
                "TEST_ROOT_DIR": str(repo),
                "TEST_TMPDIR": str(symlink_tmp),
                "REAL_GIT": real_git,
                "PATH": f"{fake_bin}:{env.get('PATH', '')}",
            })
            script = (
                "set -euo pipefail\n"
                'ROOT_DIR="$TEST_ROOT_DIR"\n'
                'TMPDIR="$TEST_TMPDIR"\n'
                + worktree_setup + "\n"
                + 'printf "REGISTERED_WORKTREE=%s\\n" "$BASELINE_WORKTREE"\n'
                + cleanup_function + "\n"
                + "trap cleanup_baseline_worktree_on_exit EXIT\n"
                + 'git -C "$ROOT_DIR" worktree add --detach "$BASELINE_WORKTREE" baseline\n'
            )
            result = subprocess.run(
                ["bash", "-c", script], check=False, capture_output=True, text=True, env=env,
            )
            self.assertEqual(result.returncode, 7, result.stderr)
            worktree_lines = [
                line for line in result.stdout.splitlines()
                if line.startswith("REGISTERED_WORKTREE=")
            ]
            self.assertEqual(len(worktree_lines), 1, result.stdout)
            worktree = Path(worktree_lines[0].split("=", 1)[1])
            self.assertEqual(worktree.parent, physical_tmp)
            worktrees = git("worktree", "list", "--porcelain").stdout
            self.assertNotIn(f"worktree {worktree}", worktrees)
            self.assertFalse(worktree.exists())
            self.assertEqual(list(physical_tmp.iterdir()), [])
            self.assertEqual(
                caller_index.read_text(encoding="utf-8"),
                "caller index sentinel\\n",
                "Git commands must not write through an inherited GIT_INDEX_FILE",
            )

    def test_build_artifacts_are_uploaded_before_failsafe_prefetch(self):
        workflow = (ROOT / ".github" / "workflows" / "ci.yml").read_text(
            encoding="utf-8")
        sbom_upload = workflow.index("      - name: Upload aggregate CycloneDX SBOM")
        module_upload = workflow.index("      - name: Upload installed module artifacts")
        prefetch = workflow.index(
            "      - name: Pre-fetch Failsafe JUnit Platform provider")
        self.assertLess(sbom_upload, prefetch)
        self.assertLess(module_upload, prefetch)

    @staticmethod
    def active_run_lines(step):
        """Return uncommented shell commands from a workflow step's run block."""
        lines = step.splitlines()
        run_index = next(
            (index for index, line in enumerate(lines)
             if line.strip() == "run: |"),
            None,
        )
        if run_index is None:
            raise AssertionError("workflow step has no literal run block")
        return [
            line.strip()
            for line in lines[run_index + 1:]
            if line.strip() and not line.lstrip().startswith("#")
        ]

    def assert_active_run_command(self, step, command_prefix):
        commands = self.active_run_lines(step)
        self.assertTrue(
            any(command.startswith(command_prefix) for command in commands),
            f"expected active run command beginning with {command_prefix!r}; "
            f"found {commands!r}",
        )

    def test_ci_reactor_install_uses_the_shared_429_retry_helper(self):
        workflow = (ROOT / ".github" / "workflows" / "ci.yml").read_text(
            encoding="utf-8")
        start = workflow.index("      - name: Install reactor (compile once, tests skipped)")
        end = workflow.index("\n      - name:", start + 1)
        step = workflow[start:end]
        self.assert_active_run_command(step, ". ./maven-central-retry.sh")
        self.assert_active_run_command(
            step, "run_maven_with_central_429_retry /tmp/install-reactor.log")
        # -DskipITs joins -DskipTests since the Boot 4.2.1 platform wave: the
        # parent's maven-failsafe 3.6.1 no longer honors skipTests for the
        # *IntegrationTest goals (3.5.6 did), so a bare skipTests leaves a
        # partial jacoco .exec behind and fails the reactor's 0.70 coverage
        # gate in this no-test compile step.
        self.assert_active_run_command(
            step, "./mvnw install -DskipTests -DskipITs --batch-mode")

    def test_failsafe_prefetch_includes_junit_vintage_engine(self):
        workflow = (ROOT / ".github" / "workflows" / "ci.yml").read_text(
            encoding="utf-8")
        start = workflow.index(
            "      - name: Pre-fetch Failsafe JUnit Platform provider")
        end = workflow.index("\n      # Per-file existence gate", start)
        step = workflow[start:end]
        self.assert_active_run_command(step, ". ./maven-central-retry.sh")
        self.assert_active_run_command(
            step, "run_maven_with_central_429_retry /tmp/prefetch-junit-vintage-engine.log")
        self.assert_active_run_command(
            step, "-Dartifact=org.junit.vintage:junit-vintage-engine:6.1.3:jar")
        self.assert_active_run_command(step, "-Dtransitive=true --batch-mode")

    def test_ci_maven_test_phases_use_the_shared_429_retry_helper(self):
        workflow = (ROOT / ".github" / "workflows" / "ci.yml").read_text(
            encoding="utf-8")
        steps = [
            ("      - name: Run app integration shard",
             "      - name: Stage execution data for the coverage merge",
             '"/tmp/app-shard-${{ matrix.shard }}.log"', "./mvnw -UA verify -pl marketplace-app"),
            ("      - name: Run every non-app module's suite",
             "      # The app module's UNIT tests",
             "/tmp/non-app-modules-verify.log", "./mvnw -UA verify --batch-mode"),
            ("      - name: Run the app module's unit tests",
             "      - name: Stage execution data for the coverage merge",
             "/tmp/app-unit-tests.log", "./mvnw -UA test -pl marketplace-app"),
        ]
        for opening, closing, log_path, command in steps:
            with self.subTest(step=opening):
                start = workflow.index(opening)
                end = workflow.index(closing, start + 1)
                step = workflow[start:end]
                self.assert_active_run_command(step, ". ./maven-central-retry.sh")
                self.assert_active_run_command(
                    step, f"run_maven_with_central_429_retry {log_path}")
                self.assert_active_run_command(step, command)

    def test_dockerfile_uses_the_same_retry_helper(self):
        dockerfile = (ROOT / "Dockerfile").read_text(encoding="utf-8")
        dockerignore = (ROOT / ".dockerignore").read_text(encoding="utf-8")
        self.assertIn(". ./maven-central-retry.sh", dockerfile)
        self.assertIn("run_maven_with_central_429_retry", dockerfile)
        self.assertNotIn("maven-central-retry.sh", dockerignore)

    def run_helper(self, fake_maven, max_attempts="3", delay_seconds="0", shell="sh"):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        log_file = root / "maven.log"
        counter = root / "calls.txt"
        env = os.environ.copy()
        env.update({
            "CALL_COUNT_FILE": str(counter),
            "MAVEN_CENTRAL_429_MAX_ATTEMPTS": max_attempts,
            "MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS": delay_seconds,
        })
        result = subprocess.run(
            [
                shell, "-e", "-c",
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
            'if [[ "$count" -eq 1 ]]; then echo "Could not transfer artifact org.example:sample:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): HTTP Status: 429" >&2; exit 1; fi\n'
            'echo "build succeeded"\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 2)
        self.assertIn("retrying attempt 2/3", result.stderr)
        self.assertIn("build succeeded", result.stdout)

    def test_retries_status_code_429_phrase_form(self):
        """Retry only when Maven Resolver identifies Central as the failing repository."""
        script = self.fake_maven_script(
            'if [[ "$count" -eq 1 ]]; then\n'
            '  echo "Could not transfer artifact org.example:sample:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): status code: 429, reason phrase: Too Many Requests (429)" >&2; exit 1; fi\n'
            'echo "build succeeded"\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 2)
        self.assertIn("retrying attempt 2/3", result.stderr)
        self.assertIn("build succeeded", result.stdout)

    def test_retries_maven_wrapper_distribution_http_429_then_succeeds(self):
        wrapper_url = (
            "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/"
            "3.10.0/apache-maven-3.10.0-bin.zip"
        )
        script = self.fake_maven_script(
            'if [[ "$count" -eq 1 ]]; then '
            'echo "java.io.IOException: Server returned HTTP response code: 429 for URL: '
            + wrapper_url + '" >&2; exit 1; fi\n'
            'echo "wrapper download succeeded"\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 2)
        self.assertIn("retrying attempt 2/3", result.stderr)
        self.assertIn("wrapper download succeeded", result.stdout)

    def test_retries_failed_transfer_return_code_429(self):
        script = self.fake_maven_script(
            'if [[ "$count" -eq 1 ]]; then '
            'echo "Failed to transfer file: https://repo.maven.apache.org/maven2/org/example/sample/1.0/sample-1.0.pom. Return code is: 429" >&2; '
            'exit 1; fi\n'
            'echo "artifact download succeeded"\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 2)
        self.assertIn("retrying attempt 2/3", result.stderr)
        self.assertIn("artifact download succeeded", result.stdout)

    def test_does_not_retry_when_429_appears_only_in_artifact_version(self):
        script = self.fake_maven_script(
            'echo "Failed to transfer file: https://repo.maven.apache.org/maven2/org/example/sample/1.0.429/sample-1.0.429.pom. Return code is: 401" >&2\n'
            'exit 7\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 7)
        self.assertEqual(calls, 1)
        self.assertNotIn("retrying attempt", result.stderr)

    def test_does_not_retry_non_429_build_failure(self):
        script = self.fake_maven_script(
            'echo "COMPILATION FAILURE" >&2; exit 7\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 7)
        self.assertEqual(calls, 1)
        self.assertIn("COMPILATION FAILURE", result.stderr)

    def test_does_not_retry_application_status_429_after_failed_test(self):
        script = self.fake_maven_script(
            'echo "NeighborhoodPostRateLimitIntegrationTest > status() FAILED" >&2\n'
            'echo "Status = 429" >&2\n'
            'exit 7\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 7)
        self.assertEqual(calls, 1)
        self.assertNotIn("retrying attempt", result.stderr)

    def test_does_not_retry_non_central_repository_429(self):
        script = self.fake_maven_script(
            'echo "Could not transfer artifact org.example:sample:pom:1.0 from/to private (https://packages.example.test/maven2): status code: 429, reason phrase: Too Many Requests (429)" >&2\n'
            'exit 7\n'
        )
        result, calls = self.run_helper(script)
        self.assertEqual(result.returncode, 7)
        self.assertEqual(calls, 1)
        self.assertNotIn("retrying attempt", result.stderr)

    def test_stops_after_configured_retry_limit(self):
        script = self.fake_maven_script(
            'echo "Could not transfer artifact org.example:sample:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): status code: 429, reason phrase: Too Many Requests (429)" >&2; exit 9\n'
        )
        result, calls = self.run_helper(script, max_attempts="2")
        self.assertEqual(result.returncode, 9)
        self.assertEqual(calls, 2)
        self.assertIn("still returned HTTP 429 after 2 attempt(s)", result.stderr)

    def test_openapi_retry_budget_handles_four_consecutive_429_responses(self):
        script = self.fake_maven_script(
            'if [[ "$count" -lt 5 ]]; then echo "Could not transfer artifact org.example:sample:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): HTTP Status: 429" >&2; exit 1; fi\n'
            'echo "build succeeded on fifth attempt"\n'
        )
        result, calls = self.run_helper(
            script, max_attempts="5", delay_seconds="0"
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 5)
        self.assertIn("retrying attempt 5/5", result.stderr)
        self.assertIn("build succeeded on fifth attempt", result.stdout)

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
        """A decimal retry delay such as 08 must work in both POSIX sh and Bash."""
        for shell in ("sh", "bash"):
            with self.subTest(shell=shell):
                script = self.fake_maven_script(
                    'if [[ "$count" -eq 1 ]]; then echo "Could not transfer artifact org.example:sample:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): HTTP Status: 429" >&2; exit 1; fi\n'
                    'echo "build succeeded"\n'
                )
                result, calls = self.run_helper(
                    script, delay_seconds="08", shell=shell
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(calls, 2)
                self.assertIn("retrying attempt 2/3 after 8s", result.stderr)
                self.assertIn("build succeeded", result.stdout)

    def test_zero_delay_retries_under_set_e(self):
        """Zero and leading-zero zero delays remain valid under fail-fast shells."""
        for shell in ("sh", "bash"):
            for delay in ("0", "00", "000"):
                with self.subTest(shell=shell, delay=delay):
                    script = self.fake_maven_script(
                        'if [[ "$count" -eq 1 ]]; then echo "Could not transfer artifact org.example:sample:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): HTTP Status: 429" >&2; exit 1; fi\n'
                        'echo "build succeeded"\n'
                    )
                    result, calls = self.run_helper(
                        script, delay_seconds=delay, shell=shell
                    )
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(calls, 2)
                    self.assertIn("retrying attempt 2/3 after 0s", result.stderr)
                    self.assertIn("build succeeded", result.stdout)

    def test_rejects_retry_settings_beyond_shell_numeric_domain(self):
        """CodeRabbit full-review round on 21f7d85b, Minor finding, adopted:
        MAVEN_CENTRAL_429_MAX_ATTEMPTS=9223372036854775808 (2^63) parses as a
        digit string but [ -le ] and $((...)) treat it as unrepresentable —
        the while-loop condition fails on the first evaluation and the
        function's trailing `return 0` reported success with zero Maven
        invocations (measured on Bash 5.2.15 under sh -e and bash -e).
        Values of up to 18 decimal digits (< 2^63) stay valid; 19+ digits
        are rejected with exit 2 before any comparison runs."""
        for overflow in ("9223372036854775807", "9223372036854775808",
                          "99999999999999999999"):
            with self.subTest(max_attempts=overflow):
                script = self.fake_maven_script('echo "must not run"; exit 0\n')
                result, calls = self.run_helper(script, max_attempts=overflow)
                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertIn("numeric range", result.stderr)
                self.assertEqual(calls, 0, "Maven must not run for an out-of-range attempt count")
        # 18 digits (just under 2^63) stay representable and valid.
        script = self.fake_maven_script('echo "build succeeded"\n')
        result, calls = self.run_helper(script, max_attempts="999999999999999999")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(calls, 1)

    def test_rejects_multi_digit_zero_retry_configuration(self):
        """Every zero spelling must be rejected after decimal normalization,
        while positive leading-zero values such as 007 remain valid."""
        for zero in ("0", "00", "000", "0000", "0000000000"):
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
