import importlib.util
import sys
import unittest
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1] / "check_coderabbit_review_coverage.py"
SPEC = importlib.util.spec_from_file_location("coverage_gate_zero_findings", MODULE)
gate = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = gate
SPEC.loader.exec_module(gate)


class CodeRabbitZeroFindingsTests(unittest.TestCase):
    def test_empty_approval_is_clean(self):
        gate.require_zero_findings("", "test review")

    def test_file_declaration_and_analysis_without_findings_is_clean(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>"
            "<ul><li>src/A.java</li><li>src/B.java</li></ul></details>"
            "<details><summary>Analysis chain</summary>Read-only checks completed.</details>"
        )
        gate.require_zero_findings(body, "test review")

    def test_actionable_findings_layout_blocks(self):
        body = (
            "<!-- coderabbit-ai-generated:v1 -->"
            "<!-- actionable-findings-layout:v1 -->"
            "## Review comments"
        )
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_architecture_finding_blocks(self):
        body = (
            "#### Architecture Findings"
            "<!-- actionable-architecture-row:start -->"
            "<!-- severity:major -->"
            "A major architecture finding."
        )
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_inline_review_finding_blocks(self):
        body = (
            "<!-- cr-comment:v1:abcdef -->"
            "<img alt=\"Nitpick\" src=\"badge.svg\">"
        )
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_failed_pre_merge_check_blocks(self):
        body = "Pre-merge checks: 1 failed. Description check did not pass."
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_unresolved_inline_finding_blocks(self):
        threads = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai[bot]"},
                "body": "<!-- cr-comment:v1:123 --> Major finding",
            }],
        }]
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings_in_unresolved_threads(
                threads, "test PR")

    def test_resolved_inline_finding_does_not_block(self):
        threads = [{
            "id": "thread-1",
            "isResolved": True,
            "comments": [{
                "author": {"login": "coderabbitai[bot]"},
                "body": "<!-- cr-comment:v1:123 --> Major finding",
            }],
        }]
        gate.require_zero_findings_in_unresolved_threads(
            threads, "test PR")

    def test_unresolved_human_thread_does_not_masquerade_as_coderabbit(self):
        threads = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{
                "author": {"login": "waelhe"},
                "body": "Human discussion, not a CodeRabbit finding",
            }],
        }]
        gate.require_zero_findings_in_unresolved_threads(
            threads, "test PR")


    def test_unresolved_graphql_bot_login_without_suffix_blocks(self):
        # GitHub's GraphQL API returns a GitHub App bot login WITHOUT the
        # "[bot]" suffix: REST reports "coderabbitai[bot]" while GraphQL
        # reports "coderabbitai" for the same account. Threads are read
        # through GraphQL, so the check must recognize both spellings.
        threads = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai"},
                "body": "Major finding",
            }],
        }]
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings_in_unresolved_threads(
                threads, "test PR")

    def test_unresolved_other_bot_thread_is_not_mistaken_for_coderabbit(self):
        threads = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{
                "author": {"login": "dependabot[bot]"},
                "body": "Dependency bot comment",
            }],
        }]
        gate.require_zero_findings_in_unresolved_threads(
            threads, "test PR")

    def test_thread_without_an_author_login_does_not_block(self):
        threads = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{"author": None, "body": "ghost comment"}],
        }]
        gate.require_zero_findings_in_unresolved_threads(
            threads, "test PR")


    def test_standalone_actionable_count_line_blocks(self):
        # Real provider shape (measured: #822 review 5860914051, #841 review
        # 5916782542, #821/#826/#816): a bold standalone count line with no
        # other marker anywhere in the body — the review's findings are all
        # inline, and the body itself carries only this count.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "**Actionable comments posted: 1**\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_zero_actionable_count_line_stays_clean(self):
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "**Actionable comments posted: 0**\n")
        gate.require_zero_findings(body, "test review")

    def test_count_line_commented_findings_then_empty_approval_on_same_head_still_blocks(self):
        # The exact live hole: a COMMENTED review whose only finding signal
        # is the standalone count line, followed by an empty-bodied approval
        # on the same head — the pair must not read as a clean pass.
        reviews = [
            {"id": 1, "user": {"login": "coderabbitai[bot]"},
             "commit_id": "current-head", "state": "COMMENTED",
             "body": ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                      "**Actionable comments posted: 1**\n")},
            {"id": 2, "user": {"login": "coderabbitai[bot]"},
             "commit_id": "current-head", "state": "APPROVED", "body": ""},
        ]
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings_on_reviews(
                reviews, "current-head", "coderabbitai[bot]", "test PR")


    def test_consecutive_blank_lines_scan_stays_fast_and_still_blocks(self):
        # Round 5 (measured pathology): with line-crossing \s* classes every
        # line-start attempt rescanned all following blank lines — 1.71s at
        # 1000 blank lines, 13.61s at 2000. The horizontal-only classes keep
        # each attempt inside one line; the bound below separates the fixed
        # scan (milliseconds) from a regressed one by an order of magnitude.
        import time
        body = "\r\n" * 3000 + "**Actionable comments posted: 1**\r\n"
        start = time.perf_counter()
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")
        self.assertLess(time.perf_counter() - start, 5.0)

    def test_crlf_count_line_is_detected(self):
        body = ("<!-- coderabbit-ai-generated:v1 -->\r\n\r\n"
                "**Actionable comments posted: 2**\r\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")


    def test_findings_then_empty_approval_on_same_head_still_blocks(self):
        reviews = [
            {"id": 1, "user": {"login": "coderabbitai[bot]"},
             "commit_id": "current-head", "state": "COMMENTED",
             "body": (
                 "<!-- actionable-findings-layout:v1 -->\n"
                 "## Review comments\n"
                 "Pre-merge checks: 1 failed. Description check did not pass."
             )},
            {"id": 2, "user": {"login": "coderabbitai[bot]"},
             "commit_id": "current-head", "state": "APPROVED", "body": ""},
        ]
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings_on_reviews(
                reviews, "current-head", "coderabbitai[bot]", "test PR")

    def test_scan_is_bound_to_the_exact_head(self):
        reviews = [
            {"id": 1, "user": {"login": "coderabbitai[bot]"},
             "commit_id": "old-head", "state": "COMMENTED",
             "body": "<!-- actionable-findings-layout:v1 -->"},
            {"id": 2, "user": {"login": "coderabbitai[bot]"},
             "commit_id": "current-head", "state": "APPROVED", "body": ""},
        ]
        gate.require_zero_findings_on_reviews(
            reviews, "current-head", "coderabbitai[bot]", "test PR")


if __name__ == "__main__":
    unittest.main()
