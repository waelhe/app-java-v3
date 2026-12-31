import importlib.util
import io
import json
import sys
import unittest
import urllib.error
import urllib.parse
from pathlib import Path
from unittest.mock import patch

MODULE = Path(__file__).resolve().parents[1] / "check_coderabbit_review_coverage.py"
SPEC = importlib.util.spec_from_file_location("coverage_gate", MODULE)
gate = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = gate
SPEC.loader.exec_module(gate)
BT = chr(96)


class FakeClient:
    def __init__(self, checks=None, workflow=None):
        self._checks = checks or []
        self._workflow = workflow or {
            "path": ".github/workflows/ci.yml",
            "event": "pull_request",
            "head_sha": "head-A"
        }
        self._base_workflow_sha = "trusted-workflow-blob"
        self._head_workflow_sha = "trusted-workflow-blob"
        self.check_calls = []

    def checks(self, sha, source_repo=None):
        self.check_calls.append((sha, source_repo))
        return self._checks

    def workflow_run(self, details_url):
        self.last_details_url = details_url
        return self._workflow

    def tree(self, sha, source_repo=None):
        blob = self._base_workflow_sha if sha == "base-A" else self._head_workflow_sha
        return {".github/workflows/ci.yml": (blob, "100644", "blob")}


class ParserTests(unittest.TestCase):
    def test_parses_explicit_processed_file_list(self):
        body = ("<details><summary><strong>Files selected for processing: 2</strong></summary>\n"
                "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n* " + BT + "file-b.java" + BT +
                "\n</dd></dl></details>")
        self.assertEqual(gate.processed_files(body), ["file-a.py", "file-b.java"])

    def test_rejects_missing_processed_file_list(self):
        with self.assertRaisesRegex(gate.GateError, "omitted"):
            gate.processed_files("Review completed successfully")

    def test_rejects_mismatched_declared_count(self):
        body = "<summary>Files selected for processing: 2</summary>\n* " + BT + "a.java" + BT
        with self.assertRaisesRegex(gate.GateError, "declared 2 files but listed 1"):
            gate.processed_files(body)

    def test_rejects_duplicate_files(self):
        body = "<summary>Files selected for processing: 2</summary>\n* " + BT + "a.java" + BT
        body += "\n* " + BT + "a.java" + BT
        with self.assertRaisesRegex(gate.GateError, "duplicate paths"):
            gate.processed_files(body)




    def test_returns_skipped_paths_separately_for_rename_safety(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "old.java" + BT + "\n"
            "* " + BT + "new.java" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* old.java\n</dd></dl></details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            (["new.java"], {"old.java"}),
        )

    def test_expand_reviewed_paths_does_not_restore_skipped_rename_predecessor(self):
        _, _, by_name = gate.fileset([
            {"filename": "new.java", "previous_filename": "old.java"}
        ])
        self.assertEqual(
            gate.expand_reviewed_paths(["new.java"], {"old.java"}, by_name),
            {"new.java"},
        )
        self.assertEqual(
            gate.expand_reviewed_paths(["new.java"], set(), by_name),
            {"new.java", "old.java"},
        )

    def test_reviewed_path_insertion_rejects_overlap_atomically(self):
        reviewed = {}
        gate.add_reviewed_paths(reviewed, {"src/A.java"}, "candidate review")
        with self.assertRaisesRegex(gate.GateError, "overlapping CodeRabbit review evidence"):
            gate.add_reviewed_paths(
                reviewed, {"src/A.java", "src/B.java"}, "shard review")
        self.assertEqual(reviewed, {"src/A.java": "candidate review"})

    def test_excludes_file_explicitly_skipped_as_similar_from_review_coverage(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.json" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1</summary>\n"
            "<dl><dd>\n* file-b.json\n</dd></dl></details>"
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_ignores_skipped_file_example_inside_a_closed_fenced_code_block(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            + BT * 3 + "html\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>\n"
            + BT * 3 + "\n"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            (["file-a.py"], set()),
        )

    def test_unclosed_fence_does_not_hide_a_following_real_skipped_declaration(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            + BT * 3 + "html\n"
            "An unfinished example follows.\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_first_unclosed_fence_keeps_later_fence_examples_visible(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            + BT * 3 + "python\n"
            "An unclosed first fence owns the rest of the comment.\n"
            "~~~html\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>\n"
            "~~~\n"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_rejects_selected_header_without_colon_even_when_another_valid_section_exists(self):
        body = (
            "<details><summary>Files selected for processing 0</summary>\n"
            "<dl><dd>\n</dd></dl></details>\n"
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "exactly one processed-file section"):
            gate.processed_files(body)

    def test_rejects_selected_count_with_trailing_text(self):
        body = (
            "<details><summary>Files selected for processing: 1 unknown</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "unparseable count"):
            gate.processed_files(body)

    def test_rejects_more_than_one_selected_file_summary(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-b.py" + BT + "\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "exactly one processed-file section"):
            gate.processed_files(body)

    def test_inline_code_html_examples_do_not_create_fake_sections(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.py" + BT + "\n</dd></dl></details>\n\n"
            "The parser accepts " + BT + "<summary>Files selected for processing: 1</summary>" + BT + ".\n"
            + BT + "<details><summary>Fake skipped section: 1</summary>" + BT + "\n\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-b.py\n</dd></dl></details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            (["file-a.py"], {"file-b.py"}),
        )

    def test_unmatched_inline_backtick_cannot_hide_skipped_section_in_later_block(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "\nAn unmatched " + BT + " delimiter.\n"
            "\n<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_inline_backticks_on_html_block_opening_line_do_not_hide_skipped_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details> " + BT + "<summary>Files skipped from review: 1</summary>" + BT + "\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_inline_backticks_on_html_block_continuation_do_not_hide_skipped_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details>\n<dl><dd>\nraw HTML continuation " + BT + "\n"
            "<summary>Files skipped from review: 1</summary>\n"
            "raw HTML continuation " + BT + "\n* file-a.py\n</dd></dl>\n</details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_unicode_line_separator_uses_markdown_line_index_boundaries(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "Note\u2028text"
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_list_fence_does_not_close_after_its_container_ends(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- " + BT * 3 + "text\n"
            "  example\n\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "* file-a.py\n"
            "</details>\n\n"
            + BT * 3 + "\n"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_ten_item_ordered_list_fence_closes_at_its_content_indent(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "10. " + BT * 3 + "html\n"
            "    <details><summary>Files skipped from review: 1</summary>\n"
            "    * file-a.py\n"
            "    </details>\n"
            "    " + BT * 3 + "\n"
        )
        self.assertEqual(
            gate.processed_files(body),
            ["file-a.py"],
        )

    def test_inline_code_comment_markers_do_not_hide_real_skipped_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "The marker " + BT + "<!--" + BT + " is literal inline code.\n\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>\n\n"
            "The marker " + BT + "-->" + BT + " is literal inline code."
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_backticks_inside_html_comment_do_not_mask_following_skipped_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "Note <!-- " + BT + " --> " + BT + "\n\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>\n"
            "<!-- tail -->"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_raw_html_keeps_list_context_only_when_indented_under_item(self):
        nested = (
            "- outer\n"
            "  <div>x</div>\n\n"
            "    - nested item\n"
        )
        index = gate.MarkdownLineIndex(nested, len(nested))
        nested_line = index.line_number(nested.index("- nested item"))
        self.assertTrue(index.list_context[nested_line])

        outdented = (
            "- outer\n"
            "<div>x</div>\n\n"
            "    - not-in-list\n"
        )
        index = gate.MarkdownLineIndex(outdented, len(outdented))
        outdented_line = index.line_number(outdented.index("- not-in-list"))
        self.assertFalse(index.list_context[outdented_line])

    def test_nested_list_sibling_is_an_inline_code_boundary(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- outer\n"
            "    - unmatched " + BT + "\n"
            "    - <details><summary>Files skipped from review: 1</summary>" + BT + "\n"
            "      * file-a.py\n"
            "      </details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_fence_looking_backticks_inside_raw_html_are_not_markdown_fences(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details>\n"
            + BT * 3 + "html\n"
            "<summary>Files skipped from review: 1</summary>\n"
            "* file-a.py\n"
            + BT * 3 + "\n"
            "</details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_literal_fence_inside_raw_html_does_not_limit_inline_code_scan(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "<details>\n"
            + BT * 3 + "text\n"
            "literal\n"
            + BT * 3 + "\n"
            "</details>\n\n"
            "Example " + BT
            + "<summary>Files selected for processing: 0</summary>" + BT + "."
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_details_html_block_continues_past_matching_close_until_blank_line(self):
        # A CommonMark type-6 block does not stop at </details>; the apparent
        # skipped heading remains literal HTML text and must still be parsed.
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            + BT + "<details><summary>Files skipped from review: 1</summary>" + BT + "\n"
            "* file-a.py\n"
            "</details>\n"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_html_started_after_list_marker_is_raw_html_not_inline_code(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- <details>\n"
            "  " + BT + "<summary>Files skipped from review: 1</summary>" + BT + "\n"
            "  * file-a.py\n"
            "  </details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_raw_html_block_ends_when_it_outdents_from_list_item(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- <details>note</details>\n"
            "Example " + BT + "<summary>Files selected for processing: 0</summary>" + BT + "."
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])
        self.assertNotIn("<summary>Files selected for processing: 0</summary>",
                         gate.mask_inline_code_spans(body))

    def test_raw_html_block_uses_enclosing_list_content_column(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- note\n"
            "   <details>\n"
            "  " + BT + "<summary>Files skipped from review: 1</summary>" + BT + "\n"
            "  * file-a.py\n"
            "  </details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_raw_html_block_expands_tab_indentation_from_list_content_column(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- <details>\n"
            "\t" + BT + "<summary>Files skipped from review: 1</summary>" + BT + "\n"
            "\t* file-a.py\n"
            "\t</details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_raw_html_block_keeps_indented_list_continuation_inside_html(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- <details>note</details>\n"
            "  Example " + BT + "<summary>Files selected for processing: 0</summary>" + BT + "."
        )
        self.assertIn("<summary>Files selected for processing: 0</summary>",
                      gate.mask_inline_code_spans(body))

    def test_type7_html_block_does_not_mask_skipped_declaration(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "<a>\n"
            + BT + "<details><summary>Files skipped from review: 1</summary>" + BT + "\n"
            "* file-a.py\n"
            "</details>\n"
            "</a>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_type7_html_tag_does_not_interrupt_an_open_paragraph(self):
        body = (
            "A paragraph is already open.\n"
            "<a>\n"
            + BT + "<summary>Files skipped from review: 1</summary>" + BT + "\n"
            "* file-a.py"
        )
        self.assertNotIn("<summary>", gate.mask_inline_code_spans(body))

    def test_escaped_backtick_cannot_open_an_inline_code_span(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "Escaped \\" + BT
            + "<details><summary>Files skipped from review: 1</summary>" + BT + "\n"
            "* file-a.py\n"
            "</details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_inline_code_in_normal_paragraph_is_still_masked(self):
        body = (
            "A paragraph with " + BT
            + "<summary>Files skipped from review: 1</summary>" + BT + " remains prose."
        )
        self.assertNotIn("<summary>", gate.mask_inline_code_spans(body))

    def test_ordered_list_starting_at_two_does_not_end_inline_code_block(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "Example " + BT + "<summary>Files selected for processing: 0</summary>\n"
            "2. end" + BT + "."
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_inline_code_block_end_is_computed_once_per_markdown_block(self):
        body = " ".join((BT + "x" + BT) for _ in range(200))
        with patch.object(
            gate, "markdown_block_end", wraps=gate.markdown_block_end
        ) as block_end:
            gate.mask_inline_code_spans(body)
        self.assertEqual(block_end.call_count, 1)

    def test_list_prefixed_fence_does_not_hide_later_skipped_declaration(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "- " + BT * 3 + "html\n"
            "  <summary>Files skipped from review: 1</summary>\n"
            "  * file-a.py\n"
            "  " + BT * 3 + "\n"
            "<details><summary>Files skipped from review: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>\n"
            "  " + BT * 3 + "\n"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_closed_html_comment_summary_is_not_counted_as_a_declaration(self):
        body = (
            "<!-- <summary>Files selected for processing: 0</summary> -->\n"
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_unclosed_html_comment_remains_visible_to_fail_closed_parser(self):
        body = "<!-- <summary>Files skipped from review: 1</summary>"
        self.assertEqual(gate.mask_closed_html_comments(body), body)

    def test_closed_html_comment_does_not_make_following_paragraph_raw_html(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "<!-- note -->\n"
            "Example " + BT + "<summary>Files selected for processing: 0</summary>" + BT + "."
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_multiline_html_comment_ends_at_its_closing_delimiter(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "<!-- note\ncontinued comment -->\n"
            "Example " + BT + "<summary>Files selected for processing: 0</summary>" + BT + "."
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_inline_code_does_not_cross_sibling_ordered_list_items(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n\n"
            "1. unmatched " + BT + "\n"
            "2. <details><summary>Files skipped from review: 1</summary>" + BT + "\n"
            "   <dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            ([], {"file-a.py"}),
        )

    def test_markdown_line_index_is_built_once_for_many_list_items(self):
        body = "\n".join(
            "* " + BT + f"file-{index}.py" + BT
            for index in range(200)
        )
        with patch.object(
            gate, "MarkdownLineIndex", wraps=gate.MarkdownLineIndex
        ) as line_index:
            with patch.object(
                gate, "markdown_block_end", wraps=gate.markdown_block_end
            ) as block_end:
                gate.mask_inline_code_spans(body)
        self.assertEqual(line_index.call_count, 1)
        self.assertEqual(block_end.call_count, 200)

    def test_declares_processed_files_ignores_inline_code_only_heading(self):
        body = (
            "The parser accepts " + BT
            + "<summary>Files selected for processing: 1</summary>" + BT + "."
        )
        self.assertFalse(gate.declares_processed_files(body))

    def test_declares_processed_files_detects_malformed_heading_without_colon(self):
        malformed = (
            "<details><summary>Files selected for processing 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
        )
        self.assertTrue(gate.declares_processed_files(malformed))
        with self.assertRaisesRegex(gate.GateError, "unparseable count"):
            gate.processed_files(malformed)

    def test_declaring_review_does_not_fall_back_after_malformed_heading_without_colon(self):
        older = {
            "id": 10, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-12-12T10:00:00Z",
            "body": (
                "<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
            ),
        }
        malformed = {
            "id": 11, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-12-12T10:01:00Z",
            "body": (
                "<details><summary>Files selected for processing 1</summary>\n"
                "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>"
            ),
        }
        with self.assertRaisesRegex(gate.GateError, "unparseable count"):
            gate.declaring_review([older, malformed], "head-A", gate.BOT, {"COMMENTED"})

    def test_declares_processed_files_ignores_closed_fenced_examples(self):
        body = (
            "Review summary follows.\n"
            + BT * 3 + "html\n"
            "<details><summary>Files selected for processing: 1</summary>\n"
            + BT * 3 + "\n"
        )
        self.assertFalse(gate.declares_processed_files(body))

    def test_rejects_skipped_file_count_that_does_not_match_the_declared_count(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 2</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "declared 2 skipped files but listed 1"):
            gate.processed_files(body)

    def test_rejects_skipped_paths_not_in_the_selected_file_list(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1</summary>\n"
            "<dl><dd>\n* file-b.json\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "absent from the selected-file list"):
            gate.processed_files(body)

    def test_rejects_duplicate_skipped_paths(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 2</summary>\n"
            "<dl><dd>\n* file-a.py\n* file-a.py\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "skipped-file list contains duplicate paths"):
            gate.processed_files(body)

    def test_rejects_a_present_skipped_section_whose_declared_count_is_not_a_number(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.json" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: several</summary>\n"
            "<dl><dd>\n* file-b.json\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "skipped-file section is present but malformed"):
            gate.processed_files(body)

    def test_rejects_a_present_skipped_section_whose_count_is_digits_then_garbage(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.json" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 0unknown</summary>\n"
            "<dl><dd>\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "skipped-file section is present but malformed"):
            gate.processed_files(body)

    def test_accepts_an_explicit_empty_skipped_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 0</summary>\n"
            "<dl><dd>\n</dd></dl></details>"
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_accepts_mixed_case_details_and_summary_tags(self):
        body = (
            "<DETAILS><SUMMARY>Files selected for processing: 2</SUMMARY>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.py" + BT + "\n</dd></dl></DETAILS>\n"
            "<DETAILS><SUMMARY>Files skipped from review: 1</SUMMARY>\n"
            "<dl><dd>\n* file-b.py\n</dd></dl></DETAILS>"
        )
        self.assertEqual(
            gate.processed_files(body, with_skipped=True),
            (["file-a.py"], {"file-b.py"}),
        )

    def test_keeps_the_plain_selected_list_when_no_skipped_section_exists(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.json" + BT + "\n</dd></dl></details>"
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py", "file-b.json"])



    def test_malformed_skipped_header_cannot_consume_text_after_summary(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.json" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes 1</summary>\n"
            "<dl><dd>\nA later note: 1\n</dd></dl></details>\n"
            "<details><summary>Follow-up: 1</summary>\n</details>"
        )
        with self.assertRaisesRegex(gate.GateError, "skipped-file section is present but malformed"):
            gate.processed_files(body)

    def test_plain_prose_mention_of_skipped_phrase_is_not_a_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<p>The parser validates Files skipped from review declarations when present.</p>"
        )
        self.assertEqual(gate.processed_files(body), ["file-a.py"])

    def test_rejects_multiple_skipped_sections_even_when_first_is_empty(self):
        body = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n"
            "* " + BT + "file-b.json" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 0</summary>\n"
            "<dl><dd>\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1</summary>\n"
            "<dl><dd>\n* file-b.json\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "appears more than once"):
            gate.processed_files(body)

    def test_rejects_unterminated_skipped_summary(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "unterminated summary"):
            gate.processed_files(body)


    def test_rejects_unterminated_skipped_summary_after_valid_empty_skipped_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 0</summary>\n"
            "<dl><dd>\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "unterminated summary"):
            gate.processed_files(body)

    def test_unterminated_skipped_summary_cannot_swallow_a_later_closed_skip_section(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 0</summary>\n"
            "<dl><dd>\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "unterminated summary"):
            gate.processed_files(body)

    def test_unclosed_notes_summary_does_not_swallow_following_skipped_sections(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 0</summary>\n"
            "<dl><dd>\n</dd></dl></details>\n"
            "<details><summary>Notes</details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(gate.GateError, "appears more than once"):
            gate.processed_files(body)

    def test_all_selected_files_skipped_returns_empty_direct_coverage(self):
        body = (
            "<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BT + "file-a.py" + BT + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review as they are similar to previous changes: 1</summary>\n"
            "<dl><dd>\n* file-a.py\n</dd></dl></details>"
        )
        self.assertEqual(gate.processed_files(body), [])


class ReviewTests(unittest.TestCase):
    def setUp(self):
        self.review = {"id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
                       "state": "COMMENTED", "submitted_at": "2026-10-31T17:00:00Z"}

    def test_accepts_exact_head(self):
        self.assertEqual(gate.exact_review([self.review], 9, "head-A", gate.BOT, gate.GOOD_STATES)["id"], 9)

    def test_rejects_stale_head(self):
        with self.assertRaisesRegex(gate.GateError, "is stale"):
            gate.exact_review([self.review], 9, "head-B", gate.BOT, gate.GOOD_STATES)

    def test_rejects_wrong_author(self):
        with self.assertRaisesRegex(gate.GateError, "wrong author"):
            gate.exact_review([self.review], 9, "head-A", "reviewer", gate.GOOD_STATES)

    def test_rejects_changes_requested(self):
        review = dict(self.review, state="CHANGES_REQUESTED")
        with self.assertRaisesRegex(gate.GateError, "unacceptable state"):
            gate.exact_review([review], 9, "head-A", gate.BOT, gate.GOOD_STATES)

    def test_rejects_missing_review_id(self):
        with self.assertRaisesRegex(gate.GateError, "not found exactly once"):
            gate.exact_review([self.review], 10, "head-A", gate.BOT, gate.GOOD_STATES)


class HeadPushLookupTests(unittest.TestCase):
    def candidate(self):
        return {
            "head": {
                "sha": "a" * 40,
                "ref": "review-candidate",
                "repo": {"full_name": "example/repo"},
            }
        }

    def test_activity_api_errors_are_not_collapsed_into_missing_declaration(self):
        class Client:
            def review_threads(self, number):
                return []
            def branch_push_time(self, branch, head_sha, source_repo=None):
                raise gate.GitHubAPIError(
                    "/activity?ref=refs/heads/review-candidate",
                    403,
                    "Resource not accessible by integration",
                    '{"message":"Resource not accessible by integration"}',
                )

        with self.assertRaisesRegex(
                gate.GitHubAPIError,
                r"HTTP 403: .*Resource not accessible by integration"):
            gate._head_pushed_at(Client(), "a" * 40, self.candidate())

    def test_activity_lookup_must_return_a_server_timestamp(self):
        class Client:
            def review_threads(self, number):
                return []
            def branch_push_time(self, branch, head_sha, source_repo=None):
                return None

        with self.assertRaisesRegex(
                gate.GateError,
                "no server timestamp for exact candidate branch"):
            gate._head_pushed_at(Client(), "a" * 40, self.candidate())


class ManifestTests(unittest.TestCase):
    def valid(self):
        return {"schemaVersion": 1, "maxFilesPerReview": 100,
                "reviewShards": [{"prNumber": 51, "reviewId": 9, "role": "review"}],
                "alternativeCoverage": []}

    def valid_alternative_config(self):
        return {"schemaVersion": 1, "checks": {
            "Dependency Review (PR dependency changes)": {
                "appSlugs": ["github-actions"],
                "pathPatterns": ["package-lock.json", "**/package-lock.json"],
            "workflowPath": ".github/workflows/ci.yml",
            "events": ["pull_request"]
            }
        }}

    def test_accepts_independent_review_shard_manifest(self):
        gate.validate_manifest(self.valid())

    def test_rejects_limit_above_100(self):
        manifest = self.valid()
        manifest["maxFilesPerReview"] = 101
        with self.assertRaisesRegex(gate.GateError, "must be 100"):
            gate.validate_manifest(manifest)

    def test_rejects_candidate_role_in_review_shards(self):
        manifest = self.valid()
        manifest["reviewShards"][0]["role"] = "candidate"
        with self.assertRaisesRegex(gate.GateError, "independent review PRs only"):
            gate.validate_manifest(manifest)

    def test_rejects_duplicate_shard_pr(self):
        manifest = self.valid()
        manifest["reviewShards"].append({"prNumber": 51, "reviewId": 10, "role": "review"})
        with self.assertRaisesRegex(gate.GateError, "appears more than once"):
            gate.validate_manifest(manifest)

    def test_rejects_unsupported_review_shard_role(self):
        manifest = self.valid()
        manifest["reviewShards"][0]["role"] = "alternative"
        with self.assertRaisesRegex(gate.GateError, "independent review PRs only"):
            gate.validate_manifest(manifest)

    def test_rejects_duplicate_alternative_paths(self):
        manifest = self.valid()
        manifest["alternativeCoverage"] = [{
            "paths": ["pom.xml", "pom.xml"], "kind": "check",
            "reason": "dependency review", "evidenceUrl": "https://example.invalid",
            "checkName": "Dependency Review (PR dependency changes)"
        }]
        with self.assertRaisesRegex(gate.GateError, "duplicate paths"):
            gate.validate_manifest(manifest)

    def test_rejects_unsupported_evidence_kind(self):
        manifest = self.valid()
        manifest["alternativeCoverage"] = [{"paths": ["generated.graphqls"], "kind": "summary-only",
                                             "reason": "unsupported", "evidenceUrl": "https://example.invalid"}]
        with self.assertRaisesRegex(gate.GateError, "unsupported alternative"):
            gate.validate_manifest(manifest)

    def test_rejects_incomplete_alternative(self):
        manifest = self.valid()
        manifest["alternativeCoverage"] = [{"paths": ["generated.graphqls"], "kind": "check", "checkName": "Schema"}]
        with self.assertRaisesRegex(gate.GateError, "reason and evidenceUrl"):
            gate.validate_manifest(manifest)

    def test_accepts_trusted_alternative_config(self):
        gate.validate_alternative_config(self.valid_alternative_config())

    def test_rejects_empty_trusted_path_allowlist(self):
        config = self.valid_alternative_config()
        config["checks"]["Dependency Review (PR dependency changes)"]["pathPatterns"] = []
        with self.assertRaisesRegex(gate.GateError, "requires pathPatterns"):
            gate.validate_alternative_config(config)


class AlternativeEvidenceTests(ManifestTests):
    def setUp(self):
        self.candidate = {"base": {"sha": "base-A"},
                          "head": {"sha": "head-A", "ref": "review-candidate",
                     "repo": {"full_name": "example/repo"}},
                          "user": {"login": "pull-author"},
                          "html_url": "https://github.com/example/repo/pull/50"}
        self.review = {"id": 91, "user": {"login": "independent-reviewer"},
                       "commit_id": "head-A", "state": "APPROVED",
                       "submitted_at": "2026-10-31T17:00:00Z",
                       "author_association": "COLLABORATOR",
                       "html_url": "https://github.com/example/repo/pull/50#pullrequestreview-91"}
        self.config = self.valid_alternative_config()
        self.check = {"name": "Dependency Review (PR dependency changes)",
                      "head_sha": "head-A", "status": "completed", "conclusion": "success",
                      "completed_at": "2026-10-31T17:00:00Z",
                      "html_url": "https://github.com/example/repo/actions/runs/100",
                      "details_url": "https://github.com/example/repo/actions/runs/100/job/900",
                      "app": {"slug": "github-actions"}}
        self.client = FakeClient([self.check])

    def test_accepts_independent_latest_manual_review_url(self):
        item = {"kind": "manual-review", "paths": ["generated.graphqls"],
                "reason": "independent contract review", "evidenceUrl": self.review["html_url"],
                "reviewerLogin": "independent-reviewer", "reviewId": 91}
        self.assertEqual(gate.verify_alternative(item, self.candidate, [self.review],
                                                 self.client, self.config), {"generated.graphqls"})

    def test_rejects_manual_reviewer_without_repository_access(self):
        item = {"kind": "manual-review", "paths": ["generated.graphqls"],
                "reason": "untrusted reviewer", "evidenceUrl": self.review["html_url"],
                "reviewerLogin": "independent-reviewer", "reviewId": 91}
        review = dict(self.review, author_association="NONE")
        with self.assertRaisesRegex(gate.GateError, "repository owner, member, or collaborator"):
            gate.verify_alternative(item, self.candidate, [review], self.client, self.config)

    def test_rejects_pr_author_as_manual_reviewer(self):
        item = {"kind": "manual-review", "paths": ["generated.graphqls"],
                "reason": "self review", "evidenceUrl": self.review["html_url"],
                "reviewerLogin": "pull-author", "reviewId": 91}
        review = dict(self.review, user={"login": "pull-author"})
        with self.assertRaisesRegex(gate.GateError, "must be independent"):
            gate.verify_alternative(item, self.candidate, [review], self.client, self.config)

    def test_rejects_non_latest_manual_review(self):
        later = dict(self.review, id=92, submitted_at="2026-10-31T18:00:00Z")
        item = {"kind": "manual-review", "paths": ["generated.graphqls"],
                "reason": "old review", "evidenceUrl": self.review["html_url"],
                "reviewerLogin": "independent-reviewer", "reviewId": 91}
        with self.assertRaisesRegex(gate.GateError, "not latest"):
            gate.verify_alternative(item, self.candidate, [self.review, later], self.client, self.config)

    def test_rejects_candidate_url_as_manual_evidence(self):
        item = {"kind": "manual-review", "paths": ["generated.graphqls"],
                "reason": "candidate URL is not a review URL", "evidenceUrl": self.candidate["html_url"],
                "reviewerLogin": "independent-reviewer", "reviewId": 91}
        with self.assertRaisesRegex(gate.GateError, "does not identify the recorded review"):
            gate.verify_alternative(item, self.candidate, [self.review], self.client, self.config)

    def test_accepts_trusted_dependency_check_for_allowed_path(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        self.assertEqual(gate.verify_alternative(item, self.candidate, [], self.client, self.config), {"package-lock.json"})
        self.assertEqual(self.client.check_calls, [("head-A", None)])
        self.assertEqual(self.client.last_details_url, self.check["details_url"])

    def test_redundant_alternative_check_skips_live_evidence_revalidation(self):
        item = {"kind": "check", "paths": ["package-lock.json"],
                "reason": "the candidate's direct review already covers this path",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        reviewed = {"package-lock.json": "candidate direct review"}
        evidence_paths = gate.alternative_paths_requiring_evidence(
            item["paths"], reviewed)
        self.assertEqual(evidence_paths, set())
        client = FakeClient([])
        self.assertEqual(
            gate.verify_alternative(
                item, self.candidate, [], client, self.config,
                verify_evidence=False),
            {"package-lock.json"},
        )
        self.assertEqual(client.check_calls, [])

    def test_alternative_revalidation_is_limited_to_paths_not_directly_reviewed(self):
        reviewed = {
            "src/Direct.java": "candidate direct review",
            "package-lock.json": "candidate direct review",
            "generated.graphqls": "PR #51 review 91",
        }
        self.assertEqual(
            gate.alternative_paths_requiring_evidence(
                {"package-lock.json", "pom.xml"}, reviewed),
            {"pom.xml"},
        )

    def test_newer_in_progress_check_supersedes_older_success(self):
        item = {
            "kind": "check", "paths": ["package-lock.json"],
            "reason": "dependency manifest verification",
            "evidenceUrl": self.check["html_url"],
            "checkName": self.check["name"],
        }
        older_success = dict(
            self.check,
            id=100,
            started_at="2026-10-31T16:00:00Z",
            completed_at="2026-10-31T16:05:00Z",
        )
        newer_pending = dict(
            self.check,
            id=101,
            status="in_progress",
            conclusion=None,
            started_at="2026-10-31T17:00:00Z",
            completed_at=None,
        )
        client = FakeClient([older_success, newer_pending])
        with self.assertRaisesRegex(gate.GateError, "latest trusted .* run is not successful"):
            gate.verify_alternative(item, self.candidate, [], client, self.config)
        self.assertEqual(client.check_calls, [("head-A", None)])

    def test_rejects_check_from_untrusted_github_app(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        untrusted = dict(self.check, app={"slug": "candidate-controlled-app"})
        with self.assertRaisesRegex(gate.GateError, "trusted GitHub App"):
            gate.verify_alternative(item, self.candidate, [], FakeClient([untrusted]), self.config)

    def test_rejects_check_for_path_outside_trusted_patterns(self):
        item = {"kind": "check", "paths": ["src/main/java/Resolver.java"],
                "reason": "not a dependency manifest", "evidenceUrl": self.check["html_url"],
                "checkName": self.check["name"]}
        with self.assertRaisesRegex(gate.GateError, "outside trusted path patterns"):
            gate.verify_alternative(item, self.candidate, [], self.client, self.config)

    def test_rejects_check_from_untrusted_workflow_path(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        fake = FakeClient([self.check], workflow={
            "path": ".github/workflows/attacker.yml", "event": "pull_request", "head_sha": "head-A"
        })
        with self.assertRaisesRegex(gate.GateError, "trusted workflow"):
            gate.verify_alternative(item, self.candidate, [], fake, self.config)

    def test_rejects_check_from_unexpected_event(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        fake = FakeClient([self.check], workflow={
            "path": ".github/workflows/ci.yml", "event": "workflow_dispatch", "head_sha": "head-A"
        })
        with self.assertRaisesRegex(gate.GateError, "unexpected workflow event"):
            gate.verify_alternative(item, self.candidate, [], fake, self.config)

    def test_rejects_candidate_modified_trusted_workflow(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        fake = FakeClient([self.check])
        fake._head_workflow_sha = "attacker-workflow-blob"
        with self.assertRaisesRegex(gate.GateError, "changed the trusted workflow"):
            gate.verify_alternative(item, self.candidate, [], fake, self.config)

    def test_rejects_failed_check(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": self.check["html_url"], "checkName": self.check["name"]}
        failed = dict(self.check, conclusion="failure")
        with self.assertRaisesRegex(gate.GateError, "not successful"):
            gate.verify_alternative(item, self.candidate, [], FakeClient([failed]), self.config)

    def test_rejects_wrong_check_evidence_url(self):
        item = {"kind": "check", "paths": ["package-lock.json"], "reason": "dependency manifest verification",
                "evidenceUrl": "https://github.com/example/repo/actions/runs/999",
                "checkName": self.check["name"]}
        with self.assertRaisesRegex(gate.GateError, "not the latest trusted run"):
            gate.verify_alternative(item, self.candidate, [], self.client, self.config)


class TreeTests(unittest.TestCase):
    def test_full_tree_diff_includes_add_modify_delete(self):
        before = {"same": ("a", "100644", "blob"), "change": ("b", "100644", "blob"),
                  "deleted": ("c", "100644", "blob")}
        after = {"same": ("a", "100644", "blob"), "change": ("d", "100644", "blob"),
                 "added": ("e", "100644", "blob")}
        self.assertEqual(set(gate.tree_changes(before, after)), {"change", "deleted", "added"})

    def test_rejects_missing_changed_file_evidence(self):
        changed = {"a.java": (None, ("a", "100644", "blob")),
                   "b.java": (None, ("b", "100644", "blob"))}
        with self.assertRaisesRegex(gate.GateError, "no review evidence"):
            gate.ensure_exact_coverage(changed, {"a.java": "review-1"}, set())

    def test_rejects_file_changed_after_shard_review(self):
        changed = {"a.java": (("base", "100644", "blob"), ("candidate", "100644", "blob"))}
        with self.assertRaisesRegex(gate.GateError, "head content changed after review"):
            gate.verify_path_content("a.java", changed,
                                     {"a.java": ("base", "100644", "blob")},
                                     {"a.java": ("old-reviewed", "100644", "blob")},
                                     {"a.java": ("base", "100644", "blob")},
                                     {"a.java": ("candidate", "100644", "blob")})

    def test_rejects_base_changed_after_shard_review(self):
        changed = {"a.java": (("new-base", "100644", "blob"), ("head", "100644", "blob"))}
        with self.assertRaisesRegex(gate.GateError, "base content changed after review"):
            gate.verify_path_content("a.java", changed,
                                     {"a.java": ("old-base", "100644", "blob")},
                                     {"a.java": ("head", "100644", "blob")},
                                     {"a.java": ("new-base", "100644", "blob")},
                                     {"a.java": ("head", "100644", "blob")})

    def test_rejects_duplicate_review_and_alternative_coverage(self):
        changed = {"a.java": (None, ("a", "100644", "blob"))}
        with self.assertRaisesRegex(gate.GateError, "both CodeRabbit and alternative"):
            gate.ensure_exact_coverage(changed, {"a.java": "review-1"}, {"a.java"})

    def test_rejects_evidence_for_path_outside_candidate(self):
        changed = {"a.java": (None, ("a", "100644", "blob"))}
        with self.assertRaisesRegex(gate.GateError, "outside candidate"):
            gate.ensure_exact_coverage(changed, {"other.java": "review-1"}, set())

    def test_rename_requires_both_path_names(self):
        _, paths, _ = gate.fileset([{"filename": "new.java", "previous_filename": "old.java"}])
        self.assertEqual(paths, {"new.java", "old.java"})

    def test_unlisted_unsupported_path_is_detected(self):
        changed = {"generated.graphqls": (None, ("generated", "100644", "blob")),
                   "Resolver.java": (None, ("resolver", "100644", "blob"))}
        with self.assertRaisesRegex(gate.GateError, "no review evidence"):
            gate.ensure_exact_coverage(changed, {"Resolver.java": "review-1"}, set())



class AlternativeCoverageAccumulatorTests(unittest.TestCase):
    def test_deduplicates_alternative_path_already_covered_by_direct_review(self):
        reviewed = {"src/A.java": "candidate direct review"}
        alternatives = set()
        alternative_claims = set()

        gate.add_alternative_paths(
            reviewed, alternatives, alternative_claims, {"src/A.java", "src/B.java"})

        self.assertEqual(alternatives, {"src/B.java"})
        self.assertEqual(alternative_claims, {"src/A.java", "src/B.java"})

    def test_rejects_alternative_overlap_with_shard_review(self):
        reviewed = {"src/B.java": "PR #51 review 9"}
        with self.assertRaisesRegex(gate.GateError, "overlaps CodeRabbit shard coverage"):
            gate.add_alternative_paths(reviewed, set(), set(), {"src/B.java"})

    def test_rejects_duplicate_alternative_claims(self):
        claims = {"src/A.java"}
        with self.assertRaisesRegex(gate.GateError, "overlapping alternative evidence"):
            gate.add_alternative_paths(
                {"src/A.java": "candidate direct review"}, set(), claims, {"src/A.java"})


class CoverageObligationTests(unittest.TestCase):
    def test_manifest_path_is_excluded_explicitly(self):
        changes = {"a.java", "docs/governance/campaign/release/coderabbit-review-coverage.json"}
        obligation, excluded = gate.coverage_obligation(
            changes, "docs/governance/campaign/release/coderabbit-review-coverage.json")
        self.assertEqual(obligation, {"a.java"})
        self.assertEqual(excluded, ["docs/governance/campaign/release/coderabbit-review-coverage.json"])

    def test_no_manifest_path_means_no_exclusion(self):
        obligation, excluded = gate.coverage_obligation({"a.java", "b.java"}, "other.json")
        self.assertEqual(obligation, {"a.java", "b.java"})
        self.assertEqual(excluded, [])


class MissingReviewCommitTests(unittest.TestCase):
    def setUp(self):
        self.client = gate.GitHub("example/repo", "token")
        self.sha = "a" * 40

    def test_only_exact_no_commit_for_sha_422_is_skippable(self):
        def missing(root, path):
            self.assertEqual(path, f"/commits/{self.sha}")
            raise gate.GitHubAPIError(
                path, 422, f"No commit found for SHA: {self.sha}",
                json.dumps({"message": f"No commit found for SHA: {self.sha}"}))

        self.client.get_from = missing
        self.assertFalse(self.client.commit_is_resolvable(self.sha))

    def test_generic_404_is_not_treated_as_an_unresolvable_review_head(self):
        self.client.get_from = lambda root, path: (_ for _ in ()).throw(
            gate.GitHubAPIError(path, 404, "Not Found",
                                json.dumps({"message": "Not Found"})))
        with self.assertRaisesRegex(gate.GitHubAPIError, "HTTP 404"):
            self.client.commit_is_resolvable(self.sha)

    def test_unrelated_422_is_not_treated_as_an_unresolvable_review_head(self):
        self.client.get_from = lambda root, path: (_ for _ in ()).throw(
            gate.GitHubAPIError(path, 422, "Validation Failed",
                                json.dumps({"message": "Validation Failed"})))
        with self.assertRaisesRegex(gate.GitHubAPIError, "HTTP 422"):
            self.client.commit_is_resolvable(self.sha)

    def test_permission_failure_is_not_treated_as_an_unresolvable_review_head(self):
        self.client.get_from = lambda root, path: (_ for _ in ()).throw(
            gate.GitHubAPIError(path, 403, "Resource not accessible by integration",
                                json.dumps({"message": "Resource not accessible by integration"})))
        with self.assertRaisesRegex(gate.GitHubAPIError, "HTTP 403"):
            self.client.commit_is_resolvable(self.sha)

    def test_exact_commit_response_must_match_requested_sha(self):
        self.client.get_from = lambda root, path: {"sha": "b" * 40}
        with self.assertRaisesRegex(gate.GateError, "did not return the exact review head"):
            self.client.commit_is_resolvable(self.sha)

    def test_real_http_error_body_is_preserved_for_exact_classification(self):
        payload = json.dumps({
            "large_context": "x" * 900,
            "message": f"No commit found for SHA: {self.sha}",
        }).encode("utf-8")
        error = urllib.error.HTTPError(
            "https://api.github.com/repos/example/repo/commits/" + self.sha,
            422, "Unprocessable Entity", {}, io.BytesIO(payload))
        with patch("urllib.request.urlopen", side_effect=error):
            self.assertFalse(self.client.commit_is_resolvable(self.sha))


class MergeBaseTests(unittest.TestCase):
    def test_uses_compare_endpoint_and_returns_merge_base(self):
        client = gate.GitHub("example/repo", "token")
        calls = []

        def fake_get_from(root, path):
            calls.append((root, path))
            return {"merge_base_commit": {"sha": "a" * 40}}

        client.get_from = fake_get_from
        self.assertEqual(client.merge_base("b" * 40, "c" * 40), "a" * 40)
        self.assertEqual(calls, [("https://api.github.com/repos/example/repo",
                                  "/compare/" + "b" * 40 + "..." + "c" * 40)])

    def test_rejects_compare_without_merge_base(self):
        client = gate.GitHub("example/repo", "token")
        client.get_from = lambda root, path: {}
        with self.assertRaisesRegex(gate.GateError, "merge-base"):
            client.merge_base("b" * 40, "c" * 40)

    def test_rejects_legacy_merge_base_sha_field(self):
        # The Compare API has no top-level merge_base_sha field (verified live
        # 2026-10-31): a payload carrying only that legacy key must fail
        # closed, never silently return a missing merge base.
        client = gate.GitHub("example/repo", "token")
        client.get_from = lambda root, path: {"merge_base_sha": "a" * 40}
        with self.assertRaisesRegex(gate.GateError, "merge-base"):
            client.merge_base("b" * 40, "c" * 40)


class BranchPushActivityTests(unittest.TestCase):
    def setUp(self):
        self.client = gate.GitHub("example/repo", "token")

    def test_requires_activity_for_exact_branch_and_current_head_sha(self):
        head = "a" * 40
        expected_ref = "refs/heads/review-candidate"
        calls = []

        def fake_get_from(root, path, api_version="2022-11-28"):
            parsed = urllib.parse.urlsplit(path)
            query = urllib.parse.parse_qs(parsed.query)
            calls.append((root, query, api_version))
            if query.get("activity_type") == ["push"]:
                return [
                    {"ref": expected_ref, "after": "b" * 40,
                     "timestamp": "2026-12-12T17:00:00Z"},
                    {"ref": "refs/heads/main", "after": head,
                     "timestamp": "2026-12-12T18:00:00Z"},
                    {"ref": expected_ref, "after": head,
                     "pushed_at": "2026-12-12T17:24:53Z"},
                ]
            if query.get("activity_type") == ["force_push"]:
                return [
                    {"ref": expected_ref, "after": head,
                     "timestamp": "2026-12-12T17:25:00Z"},
                ]
            if query.get("activity_type") in (["branch_creation"], ["pr_merge"]):
                return []
            self.fail("unexpected repository activity type")

        self.client.get_from = fake_get_from
        self.assertEqual(self.client.branch_push_time("review-candidate", head),
                         "2026-12-12T17:25:00Z")
        self.assertEqual(len(calls), 4)
        self.assertTrue(all(call[2] == "2026-03-10" for call in calls))
        self.assertTrue(all(call[1]["ref"] == [expected_ref] for call in calls))

    def test_missing_exact_branch_and_head_activity_fails_closed(self):
        head = "a" * 40
        self.client.get_from = lambda root, path, api_version="2022-11-28": [
            {"ref": "refs/heads/another-branch", "after": head,
             "timestamp": "2026-12-12T17:24:53Z"},
            {"ref": "refs/heads/review-candidate", "after": "b" * 40,
             "timestamp": "2026-12-12T17:24:53Z"},
        ]
        with self.assertRaisesRegex(gate.GateError, "latest GitHub activity"):
            self.client.branch_push_time("review-candidate", head)

    def test_accepts_short_branch_name_starting_with_refs(self):
        head = "a" * 40
        expected_ref = "refs/heads/refs/topic"
        calls = []

        def fake_get_from(root, path, api_version="2022-11-28"):
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)
            calls.append(query)
            if query.get("activity_type") == ["push"]:
                return [{
                    "ref": expected_ref,
                    "after": head,
                    "timestamp": "2026-12-13T07:05:00Z",
                }]
            return []

        self.client.get_from = fake_get_from
        self.assertEqual(
            self.client.branch_push_time("refs/topic", head),
            "2026-12-13T07:05:00Z",
        )
        self.assertEqual(len(calls), 4)
        self.assertTrue(all(call["ref"] == [expected_ref] for call in calls))

    def test_latest_activity_for_branch_must_still_point_to_candidate_head(self):
        head = "a" * 40
        moved_head = "b" * 40
        expected_ref = "refs/heads/review-candidate"

        def fake_get_from(root, path, api_version="2022-11-28"):
            activity_type = urllib.parse.parse_qs(
                urllib.parse.urlsplit(path).query).get("activity_type", [None])[0]
            if activity_type == "push":
                return [{
                    "ref": expected_ref,
                    "after": head,
                    "timestamp": "2026-12-13T07:05:00Z",
                }]
            if activity_type == "force_push":
                return [{
                    "ref": expected_ref,
                    "after": moved_head,
                    "timestamp": "2026-12-13T07:06:00Z",
                }]
            return []

        self.client.get_from = fake_get_from
        with self.assertRaisesRegex(gate.GateError, "latest GitHub activity"):
            self.client.branch_push_time("review-candidate", head)

    def test_pr_merge_activity_can_bind_the_exact_branch_head(self):
        head = "a" * 40
        expected_ref = "refs/heads/review-candidate"
        calls = []

        def fake_get_from(root, path, api_version="2022-11-28"):
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)
            activity_type = query.get("activity_type", [None])[0]
            calls.append(activity_type)
            if activity_type == "pr_merge":
                return [{
                    "ref": expected_ref,
                    "after": head,
                    "pushed_at": "2026-12-13T07:05:00Z",
                }]
            return []

        self.client.get_from = fake_get_from
        self.assertEqual(
            self.client.branch_push_time("review-candidate", head),
            "2026-12-13T07:05:00Z",
        )
        self.assertEqual(
            calls, ["push", "force_push", "branch_creation", "pr_merge"])

    def test_later_pr_merge_activity_invalidates_an_older_candidate_head(self):
        head = "a" * 40
        moved_head = "b" * 40
        expected_ref = "refs/heads/review-candidate"

        def fake_get_from(root, path, api_version="2022-11-28"):
            activity_type = urllib.parse.parse_qs(
                urllib.parse.urlsplit(path).query).get("activity_type", [None])[0]
            if activity_type == "push":
                return [{
                    "ref": expected_ref,
                    "after": head,
                    "timestamp": "2026-12-13T07:05:00Z",
                }]
            if activity_type == "pr_merge":
                return [{
                    "ref": expected_ref,
                    "after": moved_head,
                    "timestamp": "2026-12-13T07:06:00Z",
                }]
            return []

        self.client.get_from = fake_get_from
        with self.assertRaisesRegex(gate.GateError, "latest GitHub activity"):
            self.client.branch_push_time("review-candidate", head)

    def test_missing_or_malformed_push_timestamp_fails_closed(self):
        head = "a" * 40
        self.client.get_from = lambda root, path, api_version="2022-11-28": [
            {"ref": "refs/heads/review-candidate", "after": head,
             "timestamp": "not-a-timestamp"},
        ]
        with self.assertRaisesRegex(gate.GateError, "no push/force-push/branch-creation/PR-merge record"):
            self.client.branch_push_time("review-candidate", head)

    def test_missing_push_timestamp_fails_closed(self):
        head = "a" * 40
        self.client.get_from = lambda root, path, api_version="2022-11-28": [
            {"ref": "refs/heads/review-candidate", "after": head},
        ]
        with self.assertRaisesRegex(gate.GateError, "no push/force-push/branch-creation/PR-merge record"):
            self.client.branch_push_time("review-candidate", head)

    def test_malformed_pushed_at_fails_closed(self):
        head = "a" * 40
        self.client.get_from = lambda root, path, api_version="2022-11-28": [
            {"ref": "refs/heads/review-candidate", "after": head,
             "pushed_at": "not-a-timestamp"},
        ]
        with self.assertRaisesRegex(gate.GateError, "no push/force-push/branch-creation/PR-merge record"):
            self.client.branch_push_time("review-candidate", head)

    def test_branch_creation_alone_binds_the_final_head(self):
        head = "a" * 40
        expected_ref = "refs/heads/review-candidate"
        calls = []

        def fake_get_from(root, path, api_version="2022-11-28"):
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)
            activity_type = query.get("activity_type", [None])[0]
            calls.append(activity_type)
            if activity_type == "branch_creation":
                return [{
                    "ref": expected_ref,
                    "after": head,
                    "pushed_at": "2026-12-13T07:05:00Z",
                }]
            return []

        self.client.get_from = fake_get_from
        self.assertEqual(
            self.client.branch_push_time("review-candidate", head),
            "2026-12-13T07:05:00Z",
        )
        self.assertEqual(calls, ["push", "force_push", "branch_creation", "pr_merge"])


class ExpectedReviewRangeStartTests(unittest.TestCase):
    class Client:
        def review_threads(self, number):
            return []
        def __init__(self, merge_bases, missing_commits=None):
            self.merge_bases = merge_bases
            self.missing_commits = set(missing_commits or ())
            self.calls = []
            self.resolution_calls = []

        def commit_is_resolvable(self, sha, source_repo=None):
            self.resolution_calls.append((sha, source_repo))
            return sha not in self.missing_commits

        def merge_base(self, base_sha, head_sha, source_repo=None):
            self.calls.append((base_sha, head_sha, source_repo))
            return self.merge_bases[(base_sha, head_sha)]

    def setUp(self):
        self.previous_head = "a" * 40
        self.older_head = "b" * 40
        self.current_head = "c" * 40
        self.merge_base = "d" * 40
        self.current_approval = {
            "id": 3, "user": {"login": gate.BOT},
            "commit_id": self.current_head, "state": "APPROVED",
            "submitted_at": "2026-12-13T10:00:00Z",
        }

    def test_uses_latest_ancestor_blocking_review_as_incremental_baseline(self):
        older = {
            "id": 1, "user": {"login": gate.BOT}, "commit_id": self.older_head,
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T10:00:00Z",
        }
        latest = {
            "id": 2, "user": {"login": gate.BOT}, "commit_id": self.previous_head,
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T12:00:00Z",
        }
        client = self.Client({
            (self.previous_head, self.current_head): self.previous_head,
        })
        self.assertEqual(
            gate.expected_review_range_start(
                client, [older, latest, self.current_approval],
                self.current_head, gate.BOT, self.merge_base),
            self.previous_head,
        )

    def test_uses_pr_merge_base_when_prior_blocker_is_not_an_ancestor(self):
        prior = {
            "id": 2, "user": {"login": gate.BOT}, "commit_id": self.previous_head,
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T12:00:00Z",
        }
        client = self.Client({
            (self.previous_head, self.current_head): self.older_head,
        })
        self.assertEqual(
            gate.expected_review_range_start(
                client, [prior, self.current_approval],
                self.current_head, gate.BOT, self.merge_base),
            self.merge_base,
        )

    def test_unresolvable_newest_blocker_falls_back_to_older_review_or_merge_base(self):
        older = {
            "id": 1, "user": {"login": gate.BOT}, "commit_id": self.older_head,
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T10:00:00Z",
        }
        newest_but_missing = {
            "id": 2, "user": {"login": gate.BOT}, "commit_id": self.previous_head,
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T12:00:00Z",
        }
        client = self.Client(
            {(self.older_head, self.current_head): self.older_head},
            missing_commits={self.previous_head},
        )
        self.assertEqual(
            gate.expected_review_range_start(
                client, [older, newest_but_missing, self.current_approval],
                self.current_head, gate.BOT, self.merge_base),
            self.older_head,
        )
        self.assertEqual(
            client.resolution_calls,
            [(self.previous_head, None), (self.older_head, None)],
        )
        self.assertEqual(
            client.calls, [(self.older_head, self.current_head, None)])

    def test_same_head_blocking_review_requires_full_pr_range(self):
        same_head_blocker = {
            "id": 2, "user": {"login": gate.BOT}, "commit_id": self.current_head,
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-13T09:00:00Z",
        }
        client = self.Client({})
        self.assertEqual(
            gate.expected_review_range_start(
                client, [same_head_blocker, self.current_approval],
                self.current_head, gate.BOT, self.merge_base),
            self.merge_base,
        )

    def test_equal_timestamp_blocker_before_current_head_review_is_prior(self):
        blocker = {
            "id": 2, "user": {"login": gate.BOT}, "commit_id": self.previous_head,
            "state": "CHANGES_REQUESTED",
            "submitted_at": self.current_approval["submitted_at"],
        }
        client = self.Client({
            (self.previous_head, self.current_head): self.previous_head,
        })
        self.assertEqual(
            gate.expected_review_range_start(
                client, [blocker, self.current_approval],
                self.current_head, gate.BOT, self.merge_base),
            self.previous_head,
        )
        self.assertEqual(
            client.calls, [(self.previous_head, self.current_head, None)])

    def test_equal_timestamp_blocker_after_current_head_review_is_not_prior(self):
        blocker = {
            "id": 2, "user": {"login": gate.BOT}, "commit_id": self.previous_head,
            "state": "CHANGES_REQUESTED",
            "submitted_at": self.current_approval["submitted_at"],
        }
        client = self.Client({})
        expected_start = gate.expected_review_range_start(
            client, [self.current_approval, blocker],
            self.current_head, gate.BOT, self.merge_base)
        self.assertEqual(expected_start, self.merge_base)
        self.assertEqual(client.calls, [])

        # The correctly-derived merge-base remains the acceptable start of
        # the current-head declaration; a later same-second blocker cannot
        # make an otherwise valid, push-bound declaration fail closed.
        body = (
            "Reviewing files that changed from the base of the PR and between "
            + self.merge_base + " and " + self.current_head + ".\n"
            + shard_review_body(["src/A.java"])
        )
        self.assertEqual(
            gate.processed_files_for_head(body, self.current_head, expected_start),
            ["src/A.java"],
        )


class AppCommentHeadBindingTests(unittest.TestCase):
    def test_selects_latest_file_list_for_exact_head_in_reused_comment(self):
        old = (
            "Reviewing files that changed from the base of the PR and between base-1 and head-OLD.\\n"
            + shard_review_body(["src/old.java"])
        )
        current_first = (
            "Reviewing files that changed from the base of the PR and between base-2 and head-A.\\n"
            + shard_review_body(["src/first.java"])
        )
        current_latest = (
            "Reviewing files that changed from the base of the PR and between base-3 and head-A.\\n"
            + shard_review_body(["src/current.java"])
        )
        self.assertEqual(
            gate.processed_files_for_head(
                old + current_first + current_latest, "head-A", "base-3"),
            ["src/current.java"],
        )

    def test_current_head_range_with_wrong_start_fails_closed(self):
        body = (
            "Reviewing files that changed from the base of the PR and between base-OLD and head-A.\\n"
            + shard_review_body(["src/A.java"])
        )
        with self.assertRaisesRegex(gate.GateError, "expected the trusted review baseline"):
            gate.processed_files_for_head(body, "head-A", "base-EXPECTED")

    def test_old_head_range_does_not_bind_to_current_head(self):
        old = (
            "Reviewing files that changed from the base of the PR and between base-1 and head-OLD.\\n"
            + shard_review_body(["src/A.java"])
        )
        self.assertIsNone(gate.processed_files_for_head(old, "head-A"))

    def test_head_range_inside_closed_fence_does_not_bind_to_current_head(self):
        fake = (
            BT * 3 + "markdown\n"
            + "Reviewing files that changed from the base of the PR and between fake-base and head-A.\n"
            + BT * 3 + "\n"
        )
        real = (
            "Reviewing files that changed from the base of the PR and between real-base and head-A.\n"
            + shard_review_body(["src/A.java"])
        )
        block = gate.head_bound_block(fake + real, "head-A")
        self.assertIsNotNone(block)
        self.assertEqual(block[0].group(1), "real-base")

    def test_head_range_only_inside_closed_fence_is_not_found(self):
        body = (
            BT * 3 + "markdown\n"
            + "Reviewing files that changed from the base of the PR and between fake-base and head-A.\n"
            + BT * 3 + "\n"
        )
        self.assertIsNone(gate.head_bound_block(body, "head-A"))

    def test_malformed_current_head_declaration_fails_closed(self):
        body = (
            "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\\n"
            + "<details><summary>Files selected for processing: 2</summary>\n"
            + "* " + BT2 + "src/A.java" + BT2 + "\n</details>"
        )
        with self.assertRaisesRegex(gate.GateError, "declared 2 files but listed 1"):
            gate.processed_files_for_head(body, "head-A")


class ReviewThreadsLookupTests(unittest.TestCase):
    """Direct coverage for the production GitHub.review_threads reader.

    Round 1 on #884: the reopen/ordering tests exercise read ORDER through
    fake clients, but nothing exercised the real GraphQL method itself — a
    regression that made it return an empty list, or dropped page two,
    would pass the whole suite. These tests drive the production method by
    patching urlopen.
    """

    class Response:
        def __init__(self, value):
            self.value = value

        def __enter__(self):
            return self

        def __exit__(self, exc_type, exc, traceback):
            return False

        def read(self):
            return json.dumps(self.value).encode("utf-8")

    @staticmethod
    def page(threads, has_next=False, end_cursor=None):
        return {
            "data": {"repository": {"pullRequest": {"reviewThreads": {
                "nodes": threads,
                "pageInfo": {"hasNextPage": has_next,
                             "endCursor": end_cursor},
            }}}},
        }

    @staticmethod
    def thread(tid, *, resolved, login="waelhe", outdated=False):
        return {
            "id": tid, "isResolved": resolved, "isOutdated": outdated,
            "comments": {"nodes": [{
                "id": tid + "-c1", "body": "thread comment",
                # GraphQL reports a GitHub App bot login WITHOUT the
                # "[bot]" suffix; REST reports it with one.
                "author": {"login": login},
                "commit": {"oid": "a" * 40},
            }], "pageInfo": {"hasNextPage": False}},
        }

    def setUp(self):
        self.client = gate.GitHub("example/repo", "token")

    def test_follows_thread_pagination_and_page_two_reaches_the_thread_checker(self):
        page_one = self.page(
            [self.thread("PRRT-page-one", resolved=True)],
            has_next=True, end_cursor="cursor-1")
        page_two = self.page(
            [self.thread("PRRT-page-two", resolved=False, login="coderabbitai")])
        with patch("urllib.request.urlopen",
                   side_effect=[self.Response(page_one), self.Response(page_two)]) as opened:
            threads = self.client.review_threads(50)
        self.assertEqual(len(threads), 2)
        # The followed cursor proves page two was requested, not assumed away.
        cursors = [json.loads(call.args[0].data.decode("utf-8"))["variables"]["after"]
                   for call in opened.call_args_list]
        self.assertEqual(cursors, [None, "cursor-1"])
        # A CodeRabbit thread that only exists on page two must still fail
        # the zero-findings check.
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings_in_unresolved_threads(threads, "test PR")

    def test_graphql_errors_fail_closed_even_when_partial_data_is_present(self):
        response = dict(self.page([self.thread("PRRT-1", resolved=True)]))
        response["errors"] = [{"message": "Something went wrong while executing your query"}]
        with patch("urllib.request.urlopen",
                   return_value=self.Response(response)):
            with self.assertRaisesRegex(gate.GateError, "returned errors"):
                self.client.review_threads(50)

    def test_incomplete_comment_pagination_fails_closed(self):
        thread = self.thread("PRRT-1", resolved=True)
        thread["comments"]["pageInfo"]["hasNextPage"] = True
        with patch("urllib.request.urlopen",
                   return_value=self.Response(self.page([thread]))):
            with self.assertRaisesRegex(gate.GateError, "more than 100 comments"):
                self.client.review_threads(50)


class CommentEditorGraphQLTests(unittest.TestCase):
    class Response:
        def __init__(self, value):
            self.value = value

        def __enter__(self):
            return self

        def __exit__(self, exc_type, exc, traceback):
            return False

        def read(self):
            return json.dumps(self.value).encode("utf-8")

    def setUp(self):
        self.client = gate.GitHub("example/repo", "token")

    def test_reads_editor_and_last_edited_at_for_issue_comment(self):
        node_id = "IC_test_comment"
        response = {
            "data": {
                "nodes": [{
                    "__typename": "IssueComment",
                    "id": node_id,
                    "body": "snapshot body",
                    "updatedAt": "2026-12-13T07:10:00Z",
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "lastEditedAt": "2026-12-13T07:10:00Z",
                }]
            }
        }
        comment = {
            "node_id": node_id,
            "body": "snapshot body",
            "updated_at": "2026-12-13T07:10:00Z",
        }
        with patch("urllib.request.urlopen", return_value=self.Response(response)) as opened:
            result = self.client.comment_editors([comment])
        self.assertEqual(result[node_id]["editor"]["__typename"], "Bot")
        self.assertEqual(result[node_id]["editor"]["login"], "coderabbitai")
        self.assertEqual(result[node_id]["last_edited_at"], "2026-12-13T07:10:00Z")
        self.assertEqual(result[node_id]["body"], "snapshot body")
        self.assertEqual(result[node_id]["updated_at"], "2026-12-13T07:10:00Z")
        request = opened.call_args.args[0]
        self.assertEqual(request.full_url, "https://api.github.com/graphql")
        self.assertEqual(request.get_method(), "POST")
        payload = json.loads(request.data.decode("utf-8"))
        self.assertEqual(payload["variables"]["ids"], [node_id])
        self.assertIn("lastEditedAt", payload["query"])
        self.assertIn("editor", payload["query"])
        self.assertIn("body", payload["query"])
        self.assertIn("updatedAt", payload["query"])

    def test_graphql_errors_fail_closed(self):
        response = {"errors": [{"message": "Resource not accessible by integration"}]}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            with self.assertRaisesRegex(gate.GateError, "returned errors"):
                self.client.comment_editors([{"node_id": "IC_test_comment"}])

    def test_missing_issue_comment_node_is_preserved_as_unreadable(self):
        response = {"data": {"nodes": [None]}}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            result = self.client.comment_editors([{"node_id": "IC_test_comment"}])
        self.assertEqual(result, {"IC_test_comment": None})

    def test_missing_node_does_not_discard_a_valid_sibling_snapshot(self):
        good_id = "IC_good_comment"
        response = {"data": {"nodes": [
            None,
            {
                "__typename": "IssueComment",
                "id": good_id,
                "body": "good snapshot",
                "updatedAt": "2026-12-13T07:10:00Z",
                "editor": None,
                "lastEditedAt": None,
            },
        ]}}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            result = self.client.comment_editors([
                {"node_id": "IC_missing_comment"},
                {"node_id": good_id},
            ])
        self.assertIsNone(result["IC_missing_comment"])
        self.assertEqual(result[good_id]["body"], "good snapshot")
        self.assertEqual(result[good_id]["updated_at"], "2026-12-13T07:10:00Z")

    def test_non_issue_comment_graphql_node_fails_closed(self):
        response = {"data": {"nodes": [{
            "__typename": "PullRequest",
            "id": "IC_test_comment",
            "body": "unexpected node",
            "updatedAt": "2026-12-13T07:10:00Z",
            "editor": None,
            "lastEditedAt": None,
        }]}}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            with self.assertRaisesRegex(gate.GateError, "expected IssueComment"):
                self.client.comment_editors([{"node_id": "IC_test_comment"}])

    def test_non_object_graphql_response_fails_closed(self):
        with patch("urllib.request.urlopen", return_value=self.Response(["not", "an", "object"])):
            with self.assertRaisesRegex(gate.GateError, "non-object response"):
                self.client.comment_editors([{"node_id": "IC_test_comment"}])

    def test_non_object_graphql_data_fails_closed(self):
        response = {"data": []}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            with self.assertRaisesRegex(gate.GateError, "non-object data payload"):
                self.client.comment_editors([{"node_id": "IC_test_comment"}])

    def test_graphql_must_include_nullable_editor_fields(self):
        response = {"data": {"nodes": [{
            "__typename": "IssueComment",
            "id": "IC_test_comment",
            "body": "snapshot body",
            "updatedAt": "2026-12-13T07:10:00Z",
        }]}}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            with self.assertRaisesRegex(gate.GateError, "omitted nullable editor fields"):
                self.client.comment_editors([{"node_id": "IC_test_comment"}])

    def test_explicit_null_graphql_editor_fields_are_valid(self):
        response = {"data": {"nodes": [{
            "__typename": "IssueComment",
            "id": "IC_test_comment",
            "body": "snapshot body",
            "updatedAt": "2026-12-13T07:10:00Z",
            "editor": None,
            "lastEditedAt": None,
        }]}}
        with patch("urllib.request.urlopen", return_value=self.Response(response)):
            result = self.client.comment_editors([{"node_id": "IC_test_comment"}])
        self.assertIsNone(result["IC_test_comment"]["editor"])
        self.assertIsNone(result["IC_test_comment"]["last_edited_at"])


class DeclaringBotCommentRoundScanTests(unittest.TestCase):
    """Round 1 on #885: the App-comment findings scan covers the round's
    FULL content — the preamble BEFORE the range line included — while the
    content of rounds bound to previous heads stays excluded."""

    BTK = chr(96)

    RANGE = ("Reviewing files that changed from the base of the PR and "
             "between base-A and head-A.")
    OLD_RANGE = ("Reviewing files that changed from the base of the PR and "
                 "between base-A and old-head.")
    DECL = ("<details><summary>Files selected for processing: 1</summary>\n"
            "<dl><dd>\n* " + BTK + "src/A.java" + BTK + "\n</dd></dl></details>")
    OLD_DECL = ("<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* " + BTK + "src/A.java" + BTK + "\n</dd></dl></details>")

    def comment(self, body):
        return {
            "id": 901, "node_id": "IC_round_scan",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": body,
            "created_at": "2026-12-12T10:01:00Z",
            "updated_at": "2026-12-12T10:01:00Z",
        }

    def head_reviews(self):
        return [{"id": 92, "user": {"login": gate.BOT}, "commit_id": "head-A",
                 "state": "APPROVED", "submitted_at": "2026-12-12T10:02:00Z",
                 "body": ""}]

    def client(self, comment):
        class Client:
            def comment_editors(self, comments):
                return {comment["node_id"]: {
                    "editor": None, "last_edited_at": None,
                    "body": comment["body"],
                    "updated_at": comment["updated_at"],
                }}
        return Client()

    def declare(self, comment):
        return gate.declaring_bot_comment(
            self.client(comment), [comment], self.head_reviews(), "head-A",
            gate.BOT, head_pushed_at="2026-12-12T10:00:00Z",
            expected_range_start_sha="base-A", with_skipped=True)

    def test_pre_merge_failure_before_the_range_line_rejects(self):
        # The measured #884 App-comment shape (8208318197): the pre-merge
        # checks table sits BEFORE the range line. A failing row in that
        # preamble must fail the zero-findings policy.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "<details><summary>Pre-merge checks: 1</summary>\n"
                "<dl><dd>\nPre-merge checks: 1 failed. Description check did not pass.\n"
                "</dd></dl></details>\n\n" + self.RANGE + "\n\n" + self.DECL)
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.declare(self.comment(body))

    def test_clean_preamble_still_declares(self):
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "<details><summary>Run configuration</summary>\n"
                "<dl><dd>Repository: example/repo</dd></dl></details>\n\n"
                + self.RANGE + "\n\n" + self.DECL)
        comment, declaration = self.declare(self.comment(body))
        self.assertIsNotNone(comment)
        selected, skipped = declaration
        self.assertEqual(set(selected), {"src/A.java"})
        self.assertEqual(set(skipped), set())

    def test_previous_head_round_content_stays_excluded(self):
        # The measured reuse model (comment 8164973713 on #883) PREPENDS the
        # newest round; older rounds trail after their own range lines. A
        # failing pre-merge table inside the OLDER round's entry — after the
        # current round's section end — must not block the current round.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                + self.RANGE + "\n\n" + self.DECL + "\n\n"
                + self.OLD_RANGE + "\n\n"
                "<details><summary>Pre-merge checks: 1</summary>\n"
                "<dl><dd>\nPre-merge checks: 1 failed. Description check did not pass.\n"
                "</dd></dl></details>\n\n" + self.OLD_DECL)
        comment, declaration = self.declare(self.comment(body))
        self.assertIsNotNone(comment)
        selected, skipped = declaration
        self.assertEqual(set(selected), {"src/A.java"})

    def test_a_range_quoted_inside_backticks_does_not_shadow_the_preamble_scan(self):
        # Round 2 on #885: a "Reviewing files..." line quoted inside inline
        # backticks is not a selectable block (head_bound_block masks inline
        # code before matching), so it must not count as an earlier round
        # either — the preamble before the REAL range line stays inside the
        # zero-findings scan.
        bt = self.BTK
        quoted = ("`Reviewing files that changed from the base of the PR and "
                  "between " + "b" * 40 + " and " + "o" * 40 + ".`")
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                + quoted + "\n\n"
                "<details><summary>Pre-merge checks: 1</summary>\n"
                "<dl><dd>\nPre-merge checks: 1 failed. Description check did not pass.\n"
                "</dd></dl></details>\n\n"
                + self.RANGE + "\n\n" + self.DECL)
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.declare(self.comment(body))

    def test_older_round_preamble_failure_reports_ambiguous_boundaries(self):
        # Round 1 on #886: the current head's range, then its CLEAN
        # declaration, then an OLDER round's preamble (before its own range
        # line) carrying a pre-merge failure. The window cannot tie the
        # failure to either round — the rejection stands, and the error
        # names the ambiguity instead of attributing the finding to the
        # current head.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                + self.RANGE + "\n\n" + self.DECL + "\n\n"
                "<details><summary>Pre-merge checks: 1</summary>\n"
                "<dl><dd>\nPre-merge checks: 1 failed. Description check did not pass.\n"
                "</dd></dl></details>\n\n"
                + self.OLD_RANGE + "\n\n" + self.OLD_DECL)
        with self.assertRaisesRegex(gate.GateError, "round boundaries are ambiguous"):
            self.declare(self.comment(body))

    def test_current_round_fence_example_in_preamble_does_not_hide_the_range(self):
        # Round 1 on #892 (masked window): an UNCLOSED fence example in the
        # current round's own preamble leaves the rest of the masked text
        # visible by design — the range line stays selectable and a REAL
        # count line after the preamble still blocks. (A closed example is
        # hidden; an unclosed one never hides what follows it.)
        quoted_range = ("Reviewing files that changed from the base of the PR and "
                        "between " + "b" * 40 + " and " + "o" * 40 + ".")
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "```markdown\n"
                + quoted_range + "\n"
                "``` \n\n"
                + self.RANGE + "\n\n"
                "**Actionable comments posted: 1**\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.declare(self.comment(body))

    def test_fenced_count_example_in_preamble_stays_clean(self):
        # Round 1 on #892: a CLOSED fenced example in the current round's
        # preamble showing the count line does not reject the round — the
        # window is sliced from the fully masked comment before scanning.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "~~~markdown\n"
                "**Actionable comments posted: 1**\n"
                "~~~\n\n"
                + self.RANGE + "\n\n" + self.DECL)
        comment, declaration = self.declare(self.comment(body))
        self.assertIsNotNone(comment)
        selected, skipped = declaration
        self.assertEqual(set(selected), {"src/A.java"})

    def test_real_html_markers_inside_the_round_window_still_reject(self):
        # Round 1 on #893: the real finding markers ARE HTML comments; the
        # round-window basis keeps HTML comments visible (comment masking
        # would hide them — measured) and only masks fences/inline spans
        # and blanks declared lists. A real marker pair inside the round
        # window must reject the round.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                + self.RANGE + "\n\n"
                "<!-- cr-comment:v1:abc123 -->\n"
                "<!-- severity:major -->\n"
                "A major finding.\n\n"
                + self.DECL)
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.declare(self.comment(body))

    def test_summary_heading_inside_an_ordinary_html_comment_is_not_a_declaration(self):
        # Round 1 on #897: declaration ranges are discovered on a
        # comment-masked view — a <summary> heading quoted inside an
        # ordinary HTML comment is not a declaration. The decisive shape
        # (measured): the comment-quoted declaration carries NO closing
        # </details> inside the comment, so a raw-text discovery would
        # extend the blanking span past the comment's end and swallow a
        # REAL badge that follows; the masked discovery blanks nothing
        # and the real badge stays visible.
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "<!-- quoted example:\n"
                "<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* `src/QUOTED.java`\n"
                "-->\n\n"
                "<img alt=\"major\" src=\"x.svg\">\n"
                + self.RANGE + "\n\n"
                + self.DECL)
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.declare(self.comment(body))

    def test_severity_marker_after_a_fence_closer_inside_the_window_is_detected(self):
        # Round 1 on #894: a fence that opened BEFORE the window and closes
        # INSIDE it — re-deriving fence context from the window slice read
        # the CLOSER as a fresh opener and masked the rest of the window,
        # hiding a real <!-- severity:major --> marker (measured). The
        # pre-masked window path detects markers without any re-masking.
        fence_close = "```\n"
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                + self.OLD_RANGE + "\n\n"
                "<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* `src/B.java`\n</dd></dl></details>\n"
                + fence_close
                + self.RANGE + "\n"
                "<!-- severity:major -->\n"
                "A major finding.\n\n"
                + self.DECL)
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.declare(self.comment(body))


class FinalCandidateStateTests(unittest.TestCase):
    def candidate(self):
        return {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "head-A", "ref": "feature",
                     "repo": {"full_name": "example/repo"}},
            "user": {"login": "pull-author"},
        }

    def bot_review(self):
        return {"id": 92, "user": {"login": gate.BOT}, "commit_id": "head-A",
                "state": "APPROVED", "submitted_at": "2026-12-12T18:20:00Z",
                "body": ""}

    def manual_review(self, state="APPROVED"):
        return {"id": 91, "user": {"login": "independent-reviewer"},
                "commit_id": "head-A", "state": state,
                "submitted_at": "2026-12-12T18:00:00Z",
                "author_association": "COLLABORATOR",
                "html_url": "https://github.com/example/repo/pull/50#pullrequestreview-91"}

    def manual_item(self):
        return {"kind": "manual-review", "paths": ["generated.graphqls"],
                "reason": "independent contract review",
                "evidenceUrl": self.manual_review()["html_url"],
                "reviewerLogin": "independent-reviewer", "reviewId": 91}

    def test_dismissed_manual_approval_is_rejected_from_final_review_snapshot(self):
        candidate = self.candidate()
        initial = [self.bot_review(), self.manual_review("APPROVED")]
        final = [self.bot_review(), self.manual_review("DISMISSED")]

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                return candidate

            def reviews(self, number):
                return final

        with self.assertRaises(gate.GateError):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, initial, True,
                manual_review_items=[self.manual_item()])

    def test_candidate_head_is_rechecked_after_final_review_history(self):
        candidate = self.candidate()
        moved = dict(
            candidate,
            head=dict(candidate["head"], sha="head-B"),
        )
        calls = []
        self_review = self.bot_review()

        class Client:
            def review_threads(self, number):
                return []
            def issue_comments(self, number):
                return []

            def pull(self, number):
                calls.append(("pull", number))
                return candidate if calls.count(("pull", number)) == 1 else moved

            def reviews(self, number):
                calls.append(("reviews", number))
                return [self_review]

        with self.assertRaisesRegex(
                gate.GateError,
                "candidate PR head changed after the final review-history read"):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [self_review], True)
        self.assertEqual(calls, [("pull", 50), ("reviews", 50), ("pull", 50)])

    def test_manifest_revalidates_every_shard_review_before_final_candidate_verdict(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        shard_review = {
            "id": 17, "user": {"login": gate.BOT}, "commit_id": "shard-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T17:50:00Z",
            "body": shard_review_body(["src/A.java"]),
        }
        shard_pull = {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "shard-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
        }
        item = {
            "pr_number": 51, "head_sha": "shard-A", "head_ref": "review-shard",
            "head_repo": "example/repo", "base_sha": "base-A", "base_ref": "main",
            "review_id": 17,
            "review_snapshot": gate.candidate_review_snapshot(
                [shard_review], "shard-A", gate.BOT),
            "selected_files": ["src/A.java"],
        }
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def issue_comments(self, number):
                return []

            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [bot_review]

        gate.verify_final_candidate_state(
            Client(), 50, candidate, [bot_review], True, shard_review_items=[item])
        self.assertEqual(calls, [
            ("pull", 51), ("reviews", 51), ("pull", 50), ("reviews", 50),
            ("pull", 50)])

    def test_shard_thread_reopened_during_final_verification_is_rejected(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        shard_review = {
            "id": 17, "user": {"login": gate.BOT}, "commit_id": "shard-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T17:50:00Z",
            "body": shard_review_body(["src/A.java"]),
        }
        shard_pull = {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "shard-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
        }
        item = {
            "pr_number": 51, "head_sha": "shard-A", "head_ref": "review-shard",
            "head_repo": "example/repo", "base_sha": "base-A", "base_ref": "main",
            "review_id": 17,
            "review_snapshot": gate.candidate_review_snapshot(
                [shard_review], "shard-A", gate.BOT),
            "selected_files": ["src/A.java"],
        }
        reopened_thread = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai"},
                "body": "Reopened during the late verification requests",
            }],
        }]
        thread_reads = []

        class Client:
            def review_threads(self, number):
                thread_reads.append(number)
                # The first read (before the shard's review-history reads)
                # observes a clean store; the re-read after them observes a
                # CodeRabbit thread reopened during those requests.
                return reopened_thread if len(thread_reads) > 1 else []

            def issue_comments(self, number):
                return []

            def pull(self, number):
                return shard_pull if number == 51 else candidate

            def reviews(self, number):
                return [shard_review] if number == 51 else [bot_review]

        with self.assertRaisesRegex(
                gate.GateError,
                "unresolved CodeRabbit inline comment in final review shard PR #51"):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [bot_review], True,
                shard_review_items=[item])
        self.assertEqual(thread_reads, [51, 51])

    def test_candidate_thread_reopened_during_final_verification_is_rejected(self):
        candidate = self.candidate()
        self_review = self.bot_review()
        reopened_thread = [{
            "id": "thread-1",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai"},
                "body": "Reopened during the late verification requests",
            }],
        }]
        thread_reads = []

        class Client:
            def review_threads(self, number):
                thread_reads.append(number)
                # The first read (before the final review-history reads)
                # observes a clean store; the re-read after them observes a
                # CodeRabbit thread reopened during those requests.
                return reopened_thread if len(thread_reads) > 1 else []

            def issue_comments(self, number):
                return []

            def pull(self, number):
                return candidate

            def reviews(self, number):
                return [self_review]

        with self.assertRaisesRegex(
                gate.GateError,
                "unresolved CodeRabbit inline comment in final candidate PR #50"):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [self_review], True)
        self.assertEqual(thread_reads, [50, 50])

    def test_app_shard_thread_reopened_during_the_final_service_check_is_rejected(self):
        # Round 4 (the loop-2 coverage gap): an App-declaration shard
        # re-reads its thread store at the end of the SECOND verification
        # loop — the one whose last requests are the late CodeRabbit
        # service check and the review-history read after it. A thread
        # reopened while that late service check is in flight must fail
        # the gate; the first loop's earlier re-read runs before the
        # service check and cannot see it.
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        checks_reads = 0
        reopened_thread = [{
            "id": "thread-late",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai"},
                "body": "Reopened during the final service-check read",
            }],
        }]

        class Client:
            def review_threads(self, number):
                # Reopen only once the SECOND service-check request is in
                # flight; every earlier read observes a clean store.
                return reopened_thread if checks_reads >= 2 and number == 51 else []

            def pull(self, number):
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                return [comment]

            def checks(self, head_sha, source_repo=None):
                nonlocal checks_reads
                checks_reads += 1
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "unresolved CodeRabbit inline comment in final review shard PR #51"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])
        self.assertGreaterEqual(checks_reads, 2)

    def test_shard_declaration_and_newest_approval_may_be_different_reviews(self):
        # Round 1 on #890 (separation): the measured request_changes_workflow
        # shape — a substantive COMMENTED declaration followed by an
        # empty-bodied APPROVED on the same shard head — must be accepted:
        # the newest review must be an approval, but the coverage
        # declaration review does not have to BE that newest review.
        candidate = self.candidate()
        bot_review = self.bot_review()
        declaration_review = {
            "id": 17, "user": {"login": gate.BOT}, "commit_id": "shard-A",
            "state": "COMMENTED", "submitted_at": "2026-12-12T17:50:00Z",
            "body": shard_review_body(["src/A.java"]),
        }
        later_approval = dict(
            declaration_review, id=18, state="APPROVED",
            submitted_at="2026-12-12T18:10:00Z", body="")
        shard_pull = {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "shard-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
        }
        item = {
            "pr_number": 51, "head_sha": "shard-A", "head_ref": "review-shard",
            "head_repo": "example/repo", "base_sha": "base-A", "base_ref": "main",
            "review_id": 17,
            "review_snapshot": gate.candidate_review_snapshot(
                [declaration_review, later_approval], "shard-A", gate.BOT),
            "selected_files": ["src/A.java"],
        }
        reviews_by_pr = {51: [declaration_review, later_approval], 50: [bot_review]}

        class Client:
            def review_threads(self, number):
                return []
            def issue_comments(self, number):
                return []

            def pull(self, number):
                return shard_pull if number == 51 else candidate

            def reviews(self, number):
                return reviews_by_pr[number]

        # verify_final_candidate_state must not raise: the newest shard
        # review is APPROVED even though the declaration is the older
        # COMMENTED one.
        gate.verify_final_candidate_state(
            Client(), 50, candidate, [bot_review], True, shard_review_items=[item])

    def test_shard_body_declaration_invalidated_by_a_later_blocking_review_is_rejected(self):
        # Round 1 on #891 (eligibility): a recorded shard review whose
        # BODY carried the declaration is rejected when a LATER blocking
        # review on the same head invalidated it — declaring_review's own
        # freshness rule, applied to shards. (Round 1 on #884's test now
        # reaches this same check; this one pins it directly through the
        # separation scenario inverted.)
        candidate = self.candidate()
        bot_review = self.bot_review()
        declaration_review = {
            "id": 17, "user": {"login": gate.BOT}, "commit_id": "shard-A",
            "state": "COMMENTED", "submitted_at": "2026-12-12T17:50:00Z",
            "body": shard_review_body(["src/A.java"]),
        }
        later_blocker = dict(
            declaration_review, id=19, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T18:30:00Z", body="later blocking review")
        shard_pull = {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "shard-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
        }
        item = {
            "pr_number": 51, "head_sha": "shard-A", "head_ref": "review-shard",
            "head_repo": "example/repo", "base_sha": "base-A", "base_ref": "main",
            "review_id": 17,
            "review_snapshot": gate.candidate_review_snapshot(
                [declaration_review, later_blocker], "shard-A", gate.BOT),
            "selected_files": ["src/A.java"],
        }
        reviews_by_pr = {51: [declaration_review, later_blocker], 50: [bot_review]}

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                return shard_pull if number == 51 else candidate

            def reviews(self, number):
                return reviews_by_pr[number]

        with self.assertRaisesRegex(
                gate.GateError,
                "no longer the eligible coverage declaration"):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [bot_review], True, shard_review_items=[item])

    def test_manifest_rejects_a_shard_review_changed_after_coverage_read(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        # Round 1 on #884 + #891: the starting shard review must be APPROVED
        # (a COMMENTED start failed on its own), and the later blocker now
        # trips the ELIGIBILITY check first — the declaration it
        # invalidates is no longer the live eligible one — which is the
        # precise reason this test exists.
        shard_review = {
            "id": 17, "user": {"login": gate.BOT}, "commit_id": "shard-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T17:50:00Z",
            "body": shard_review_body(["src/A.java"]),
        }
        later_blocker = dict(
            shard_review, id=18, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T18:30:00Z", body="later blocking review")
        shard_pull = {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "shard-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
        }
        item = {
            "pr_number": 51, "head_sha": "shard-A", "head_ref": "review-shard",
            "head_repo": "example/repo", "base_sha": "base-A", "base_ref": "main",
            "review_id": 17,
            "review_snapshot": gate.candidate_review_snapshot(
                [shard_review], "shard-A", gate.BOT),
            "selected_files": ["src/A.java"],
        }

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                return shard_pull if number == 51 else candidate

            def reviews(self, number):
                return [shard_review, later_blocker] if number == 51 else [bot_review]

        with self.assertRaisesRegex(gate.GateError, "shard PR #51 recorded review 17 is no longer the eligible coverage declaration"):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [bot_review], True, shard_review_items=[item])

    def shard_app_state(self):
        candidate = self.candidate()
        candidate_review = self.bot_review()
        shard_review = {
            "id": 17, "user": {"login": gate.BOT}, "commit_id": "shard-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T17:50:00Z",
            "body": "",
        }
        shard_pull = {
            "state": "open",
            "base": {"ref": "main", "sha": "base-A"},
            "head": {"sha": "shard-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
        }
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
            "skipped": [],
        }
        comment = {"id": 77}
        shard_item = {
            "pr_number": 51,
            "head_sha": "shard-A",
            "head_ref": "review-shard",
            "head_repo": "example/repo",
            "base_sha": "base-A",
            "base_ref": "main",
            "review_id": 17,
            "review_snapshot": gate.candidate_review_snapshot(
                [shard_review], "shard-A", gate.BOT),
            "selected_files": ["src/A.java"],
            "skipped_files": [],
            "app_declaration": app_declaration,
        }
        return candidate, candidate_review, shard_review, shard_pull, app_declaration, comment, shard_item

    def test_manifest_rechecks_shard_branch_activity_after_app_declaration_read(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []
        push_reads = 0

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                nonlocal push_reads
                push_reads += 1
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return (app_declaration["head_pushed_at"] if push_reads == 1
                        else "2026-12-12T18:21:00Z")

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(gate.GateError, "branch activity changed after its CodeRabbit App declaration"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])
        declaration_read = calls.index(("app_declaration_read",))
        post_declaration_push_read = calls.index(
            ("branch_push_time", "review-shard", "shard-A", "example/repo"),
            declaration_read + 1,
        )
        self.assertLess(declaration_read, post_declaration_push_read)

    def test_manifest_rechecks_shard_branch_activity_after_final_review_history_read(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []
        push_reads = 0

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                nonlocal push_reads
                push_reads += 1
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return (app_declaration["head_pushed_at"] if push_reads <= 2
                        else "2026-12-12T18:41:00Z")

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "branch activity changed after final shard review-history read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

        final_shard_reviews = max(
            index for index, call in enumerate(calls) if call == ("reviews", 51))
        final_shard_pull = max(
            index for index, call in enumerate(calls) if call == ("pull", 51))
        final_activity_read = max(
            index for index, call in enumerate(calls) if call[0] == "branch_push_time")
        self.assertLess(final_shard_reviews, final_shard_pull)
        self.assertLess(final_shard_pull, final_activity_read)
        # A changed branch activity must fail before any later candidate read.
        self.assertEqual(calls[-1][0], "branch_push_time")

    def test_manifest_rechecks_shard_branch_activity_after_final_shard_verification(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []
        push_reads = 0

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                nonlocal push_reads
                push_reads += 1
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return (app_declaration["head_pushed_at"] if push_reads <= 4
                        else "2026-12-12T18:42:00Z")

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "branch activity changed during final shard review-history read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

        self.assertEqual(push_reads, 5)
        self.assertEqual(calls[-1][0], "branch_push_time")

    def test_shard_app_coverage_rechecks_verdict_after_final_service_check(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 21, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [candidate_review], True,
                shard_review_items=[shard_item])

        check_reads = [
            index for index, call in enumerate(calls)
            if call == ("checks", "shard-A", None)
        ]
        shard_review_reads = [
            index for index, call in enumerate(calls) if call == ("reviews", 51)
        ]
        declaration_reads = [
            index for index, call in enumerate(calls)
            if call == ("app_declaration_read",)
        ]
        self.assertEqual(len(check_reads), 2)
        self.assertEqual(len(shard_review_reads), 5)
        self.assertEqual(len(declaration_reads), 2)
        self.assertLess(declaration_reads[-1], check_reads[-1])
        self.assertLess(check_reads[-1], shard_review_reads[-1])
        self.assertLess(
            shard_review_reads[-1],
            max(index for index, call in enumerate(calls)
                if call[0] == "branch_push_time"),
        )

    def test_shard_blocking_review_arriving_during_second_service_check_is_rejected(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        blocker = dict(
            shard_review, id=95, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T19:01:00Z", body="late shard blocker")
        calls = []
        shard_check_reads = 0
        blocker_visible = False

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                nonlocal shard_check_reads, blocker_visible
                calls.append(("checks", head_sha, source_repo))
                if head_sha == "shard-A":
                    shard_check_reads += 1
                    if shard_check_reads == 2:
                        blocker_visible = True
                return [{
                    "id": 22, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                if number == 51:
                    return [shard_review, blocker] if blocker_visible else [shard_review]
                return [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "shard PR #51 review is no longer the latest accepted review after the final CodeRabbit service check"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

        self.assertEqual(shard_check_reads, 2)
        self.assertTrue(blocker_visible)
        late_shard_review_read = max(
            index for index, call in enumerate(calls)
            if call == ("reviews", 51)
        )
        candidate_pull_reads = [
            index for index, call in enumerate(calls)
            if call == ("pull", 50)
        ]
        self.assertTrue(candidate_pull_reads, "initial candidate identity must be checked")
        self.assertLess(
            max(candidate_pull_reads),
            late_shard_review_read,
            "a blocker observed after the second shard service check must prevent the final candidate read",
        )
        self.assertEqual(
            calls[-1],
            ("reviews", 51),
            "the blocking shard review snapshot must be the last request before rejecting coverage",
        )

    def test_candidate_blocking_review_arriving_during_final_shard_reads_is_rejected(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        blocker = dict(
            candidate_review, id=93, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T19:00:00Z", body="late blocker")

        class Client:
            def review_threads(self, number):
                return []
            candidate_review_reads = 0

            def pull(self, number):
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                return [comment]

            def checks(self, head_sha, source_repo=None):
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                if number == 51:
                    return [shard_review]
                self.candidate_review_reads += 1
                if self.candidate_review_reads == 1:
                    return [candidate_review]
                return [candidate_review, blocker]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "latest CodeRabbit review changed after the final App declaration read or final shard verification"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

    def test_candidate_blocking_review_arriving_during_final_branch_activity_is_rejected(self):
        candidate = self.candidate()
        candidate_review = self.bot_review()
        blocker = dict(
            candidate_review, id=93, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T19:00:00Z", body="late blocker")
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 55,
            "selected": ["src/C.java"],
            "skipped": [],
        }
        candidate_comment = {"id": 55}
        calls = []
        activity_read = False

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [candidate_comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [candidate_review, blocker] if activity_read else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                nonlocal activity_read
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                activity_read = True
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return candidate_comment, (["src/C.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(gate.GateError, "latest CodeRabbit review changed"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    app_declaration=app_declaration)

        branch_activity = max(
            index for index, call in enumerate(calls) if call[0] == "branch_push_time")
        final_review = max(
            index for index, call in enumerate(calls) if call == ("reviews", 50))
        self.assertLess(branch_activity, final_review)

    def test_candidate_blocking_review_arriving_during_final_app_declaration_read_is_rejected(self):
        candidate = self.candidate()
        candidate_review = self.bot_review()
        blocker = dict(
            candidate_review, id=93, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T19:00:00Z", body="late blocker")
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 55,
            "selected": ["src/C.java"],
            "skipped": [],
        }
        candidate_comment = {"id": 55}
        candidate_declaration_reads = 0
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [candidate_comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return ([candidate_review, blocker]
                        if candidate_declaration_reads >= 4 else [candidate_review])

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            nonlocal candidate_declaration_reads
            candidate_declaration_reads += 1
            calls.append(("app_declaration_read", candidate_declaration_reads))
            return candidate_comment, (["src/C.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "latest CodeRabbit review changed during the final App declaration read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    app_declaration=app_declaration)

        self.assertEqual(candidate_declaration_reads, 4)
        final_declaration_read = max(
            index for index, call in enumerate(calls) if call[0] == "app_declaration_read")
        final_review_read = max(
            index for index, call in enumerate(calls) if call == ("reviews", 50))
        self.assertLess(final_declaration_read, final_review_read)

    def test_candidate_branch_activity_is_rechecked_after_final_app_declaration_read(self):
        candidate = self.candidate()
        candidate_review = self.bot_review()
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 55,
            "selected": ["src/C.java"],
            "skipped": [],
        }
        candidate_comment = {"id": 55}
        declaration_reads = 0
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [candidate_comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return ("2026-12-12T18:41:00Z" if declaration_reads >= 4
                        else app_declaration["head_pushed_at"])

        def read_declaration(*args, **kwargs):
            nonlocal declaration_reads
            declaration_reads += 1
            calls.append(("app_declaration_read", declaration_reads))
            return candidate_comment, (["src/C.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "branch push activity changed after the final App declaration read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    app_declaration=app_declaration)

        self.assertEqual(declaration_reads, 4)
        final_declaration_read = max(
            index for index, call in enumerate(calls) if call[0] == "app_declaration_read")
        final_activity_read = max(
            index for index, call in enumerate(calls) if call[0] == "branch_push_time")
        self.assertLess(final_declaration_read, final_activity_read)

    def test_manifest_keeps_final_candidate_pr_read_after_shard_activity(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [candidate_review], True,
                shard_review_items=[shard_item])

        final_shard_reviews = max(
            index for index, call in enumerate(calls) if call == ("reviews", 51))
        first_shard_review = min(
            index for index, call in enumerate(calls) if call == ("reviews", 51))
        final_app_comment = max(
            index for index, call in enumerate(calls) if call == ("issue_comments", 51))
        final_shard_pull = max(
            index for index, call in enumerate(calls) if call == ("pull", 51))
        final_activity_read = max(
            index for index, call in enumerate(calls) if call[0] == "branch_push_time")
        final_candidate_reviews = max(
            index for index, call in enumerate(calls) if call == ("reviews", 50))
        final_candidate_pull = max(
            index for index, call in enumerate(calls) if call == ("pull", 50))
        # The final shard activity check follows its review snapshot. The
        # candidate review snapshot and live PR identity are then read after
        # all shard evidence; the candidate PR is the final request before PASS.
        self.assertLess(first_shard_review, final_app_comment)
        self.assertLess(final_app_comment, final_shard_pull)
        self.assertLess(final_shard_pull, final_shard_reviews)
        # Re-read the branch activity after the final review-history request,
        # not before it, to detect an away-and-back push during that request.
        self.assertLess(final_shard_reviews, final_activity_read)
        self.assertLess(final_activity_read, final_candidate_reviews)
        self.assertLess(final_candidate_reviews, final_candidate_pull)
        self.assertLess(calls.index(("checks", "shard-A", None)), final_shard_reviews)
        self.assertEqual(calls[-1], ("pull", 50))

    def test_candidate_app_declaration_is_revalidated_after_late_shard_reads(self):
        (candidate, candidate_review, shard_review, shard_pull,
         shard_declaration, shard_comment, shard_item) = self.shard_app_state()
        calls = []
        candidate_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 55,
            "selected": ["src/C.java"],
            "skipped": [],
        }
        candidate_comment = {"id": 55}
        candidate_reads = 0

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [shard_comment] if number == 51 else [candidate_comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return (shard_declaration["head_pushed_at"] if head_sha == "shard-A"
                        else candidate_declaration["head_pushed_at"])

        def read_declaration(_client, comments, *_args, **_kwargs):
            nonlocal candidate_reads
            comment = comments[0]
            if comment["id"] == 77:
                return shard_comment, (["src/A.java"], set())
            candidate_reads += 1
            if candidate_reads < 4:
                return candidate_comment, (["src/C.java"], set())
            return {"id": 56}, (["src/D.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "candidate App declaration changed after final review-history read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    app_declaration=candidate_declaration,
                    shard_review_items=[shard_item])

        self.assertEqual(candidate_reads, 4)
        final_shard_review = max(
            index for index, call in enumerate(calls) if call == ("reviews", 51))
        final_candidate_comment = max(
            index for index, call in enumerate(calls) if call == ("issue_comments", 50))
        self.assertLess(final_shard_review, final_candidate_comment)
        self.assertNotEqual(calls[-1], ("pull", 50))

    def test_manifest_rejects_failed_coderabbit_check_on_app_shard_head(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "failure",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "latest CodeRabbit check run on candidate head shard-A is not successful"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

        self.assertIn(("checks", "shard-A", None), calls)
        self.assertEqual(calls[-1], ("checks", "shard-A", None))
        self.assertEqual(
            len([call for call in calls if call == ("reviews", 51)]),
            1,
            "a failed shard CodeRabbit check must stop before final review-history read",
        )

    def test_manifest_rejects_app_declaration_changed_after_final_review_history_read(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []
        changed_comment = {"id": 78}
        declarations = iter([
            (comment, (["src/A.java"], set())),
            (changed_comment, (["src/B.java"], set())),
        ])

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [shard_review] if number == 51 else [candidate_review]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return next(declarations)

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "App declaration changed after final shard review-history read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

        final_reviews = max(
            index for index, call in enumerate(calls) if call == ("reviews", 51))
        final_app_read = max(
            index for index, call in enumerate(calls) if call[0] == "app_declaration_read")
        self.assertLess(final_reviews, final_app_read)
        self.assertEqual(calls[-1], ("app_declaration_read",))

    def test_manifest_rechecks_shard_review_verdict_after_app_declaration_read(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []
        blocker = dict(
            shard_review, id=18, state="DISMISSED",
            submitted_at="2026-12-12T18:30:00Z", body="")

        class Client:
            def review_threads(self, number):
                return []
            review_reads = 0

            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                if number == 51:
                    self.review_reads += 1
                    return [shard_review] if self.review_reads == 1 else [shard_review, blocker]
                return [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(gate.GateError, "review is no longer the latest accepted review after its CodeRabbit App declaration"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])
        self.assertLess(calls.index(("app_declaration_read",)),
                        calls.index(("reviews", 51), 2))

    def test_manifest_rechecks_shard_review_after_final_app_declaration_read(self):
        (candidate, candidate_review, shard_review, shard_pull,
         app_declaration, comment, shard_item) = self.shard_app_state()
        calls = []
        blocker = dict(
            shard_review, id=19, state="DISMISSED",
            submitted_at="2026-12-12T18:50:00Z", body="")

        class Client:
            def review_threads(self, number):
                return []
            review_reads = 0

            def pull(self, number):
                calls.append(("pull", number))
                return shard_pull if number == 51 else candidate

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def checks(self, head_sha, source_repo=None):
                calls.append(("checks", head_sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": head_sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

            def reviews(self, number):
                calls.append(("reviews", number))
                if number == 51:
                    self.review_reads += 1
                    # The review is dismissed while the final App comment and
                    # its GraphQL editor snapshot are being fetched.
                    return [shard_review] if self.review_reads <= 3 else [shard_review, blocker]
                return [candidate_review]

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

        def read_declaration(*args, **kwargs):
            calls.append(("app_declaration_read",))
            return comment, (["src/A.java"], set())

        with patch.object(gate, "declaring_bot_comment", side_effect=read_declaration):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "review is no longer the latest accepted review after final branch activity verification"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [candidate_review], True,
                    shard_review_items=[shard_item])

        final_app_read = max(
            index for index, call in enumerate(calls) if call == ("app_declaration_read",))
        final_activity_read = max(
            index for index, call in enumerate(calls) if call[0] == "branch_push_time")
        final_review_read = max(
            index for index, call in enumerate(calls) if call == ("reviews", 51))
        self.assertLess(final_app_read, final_activity_read)
        self.assertLess(final_activity_read, final_review_read)

    def test_manifest_rechecks_partial_app_declaration_after_shard_validation(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        calls = []
        comment = {"id": 77}
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [bot_review]

        with patch.object(gate, "declaring_bot_comment", return_value=(None, None)):
            with self.assertRaisesRegex(gate.GateError, "App declaration changed"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [bot_review], True,
                    app_declaration=app_declaration)
        self.assertEqual(calls, [
            ("pull", 50),
            ("branch_push_time", "feature", "head-A", "example/repo"),
            ("issue_comments", 50),
        ])

    def test_app_declaration_rejects_a_new_branch_push_round(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [{"id": 77}]

            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return "2026-12-12T18:21:00Z"

            def reviews(self, number):
                calls.append(("reviews", number))
                return [bot_review]

        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }
        with patch.object(
                gate, "declaring_bot_comment",
                return_value=({"id": 77}, ["src/A.java"])):
            with self.assertRaisesRegex(
                    gate.GateError, "branch push activity changed"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [bot_review], True,
                    app_declaration=app_declaration)
        self.assertEqual(calls, [
            ("pull", 50),
            ("branch_push_time", "feature", "head-A", "example/repo"),
        ])

    def test_pr_is_rechecked_before_app_comment_and_final_reviews(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        comment = {"id": 77}
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def pull(self, number):
                calls.append(("pull", number))
                return dict(candidate, state="closed")

            def reviews(self, number):
                calls.append(("reviews", number))
                return [bot_review]

        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }
        with patch.object(gate, "declaring_bot_comment", return_value=(comment, (["src/A.java"], set()))):
            with self.assertRaisesRegex(gate.GateError, "closed while verifying coverage"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [bot_review], True,
                    app_declaration=app_declaration)
        self.assertEqual(calls, [("pull", 50)])


    def test_app_declaration_rechecks_verdict_after_final_declaration_read(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        blocker = {
            "id": 93, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T18:31:00Z",
            "body": "blocking review arrived during final declaration read",
        }
        comment = {"id": 77}
        calls = []
        review_reads = 0
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                nonlocal review_reads
                review_reads += 1
                calls.append(("reviews", review_reads))
                if review_reads == 1:
                    return [bot_review]
                return [bot_review, blocker]

            def checks(self, sha, source_repo=None):
                calls.append(("checks", sha, source_repo))
                return [{
                    "id": 12, "name": "CodeRabbit", "head_sha": sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

        with patch.object(
                gate, "declaring_bot_comment",
                return_value=(comment, (["src/A.java"], set()))):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "latest CodeRabbit review changed after the final App declaration read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [bot_review], True,
                    app_declaration=app_declaration)

        self.assertEqual(review_reads, 2)
        comment_reads = [i for i, call in enumerate(calls) if call == ("issue_comments", 50)]
        self.assertEqual(len(comment_reads), 2)
        self.assertLess(
            comment_reads[-1],
            calls.index(("reviews", 2)),
            "the final CodeRabbit verdict must be fetched after the last App declaration read",
        )
        self.assertLess(
            calls.index(("checks", "head-A", None)),
            calls.index(("reviews", 2)),
            "the CodeRabbit check must be fetched before the post-evidence verdict snapshot",
        )
        self.assertNotIn(("pull", 50), calls[1:],
                         "PASS must not proceed to the final PR read after a late blocker")


    def test_app_declaration_rechecks_verdict_after_check_run_read(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        blocker = {
            "id": 94, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "DISMISSED", "submitted_at": "2026-12-12T18:32:00Z",
            "body": "review was cancelled while the service check was fetched",
        }
        comment = {"id": 77}
        calls = []
        review_reads = 0
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                nonlocal review_reads
                review_reads += 1
                calls.append(("reviews", review_reads))
                return [bot_review] if review_reads == 1 else [bot_review, blocker]

            def checks(self, sha, source_repo=None):
                calls.append(("checks", sha, source_repo))
                # Model a review being cancelled while this successful check
                # result is fetched. The next review-history read must see it.
                return [{
                    "id": 13, "name": "CodeRabbit", "head_sha": sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

        with patch.object(
                gate, "declaring_bot_comment",
                return_value=(comment, (["src/A.java"], set()))):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "latest CodeRabbit review changed after the final App declaration read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [bot_review], True,
                    app_declaration=app_declaration)

        self.assertEqual(review_reads, 2)
        self.assertLess(
            calls.index(("checks", "head-A", None)),
            calls.index(("reviews", 2)),
            "the post-evidence review read must occur after the CodeRabbit check read",
        )
        self.assertNotIn(("pull", 50), calls[1:],
                         "PASS must not proceed after a cancellation observed post-check")

    def test_app_declaration_rechecks_verdict_after_final_service_check_read(self):
        candidate = self.candidate()
        bot_review = self.bot_review()
        blocker = {
            "id": 95, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T18:33:00Z",
            "body": "blocking review arrived during the final service check",
        }
        comment = {"id": 77}
        calls = []
        review_reads = 0
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                nonlocal review_reads
                review_reads += 1
                calls.append(("reviews", review_reads))
                return [bot_review, blocker] if review_reads == 5 else [bot_review]

            def checks(self, sha, source_repo=None):
                calls.append(("checks", sha, source_repo))
                return [{
                    "id": 15, "name": "CodeRabbit", "head_sha": sha,
                    "status": "completed", "conclusion": "success",
                    "started_at": "2026-12-12T18:40:00Z",
                    "app": {"slug": "coderabbitai"},
                }]

        with patch.object(
                gate, "declaring_bot_comment",
                return_value=(comment, (["src/A.java"], set()))):
            with self.assertRaisesRegex(
                    gate.GateError,
                    "latest CodeRabbit review changed during the final service-check read"):
                gate.verify_final_candidate_state(
                    Client(), 50, candidate, [bot_review], True,
                    app_declaration=app_declaration)

        self.assertEqual(review_reads, 5)
        check_reads = [
            index for index, call in enumerate(calls)
            if call == ("checks", "head-A", None)
        ]
        self.assertEqual(len(check_reads), 2)
        self.assertLess(check_reads[-1], calls.index(("reviews", 5)))
        self.assertNotIn(("pull", 50), calls[1:],
                         "PASS must not proceed to the final PR read after a blocker arrives during the final check")

    def _verify_app_declaration_with_check_runs(self, check_runs):
        candidate = self.candidate()
        bot_review = self.bot_review()
        comment = {"id": 77}
        app_declaration = {
            "head_pushed_at": "2026-12-12T17:38:00Z",
            "expected_range_start_sha": "base-A",
            "comment_id": 77,
            "selected": ["src/A.java"],
        }
        calls = []

        class Client:
            def review_threads(self, number):
                return []
            def pull(self, number):
                calls.append(("pull", number))
                return candidate

            def branch_push_time(self, branch, head_sha, source_repo=None):
                calls.append(("branch_push_time", branch, head_sha, source_repo))
                return app_declaration["head_pushed_at"]

            def issue_comments(self, number):
                calls.append(("issue_comments", number))
                return [comment]

            def reviews(self, number):
                calls.append(("reviews", number))
                return [bot_review]

            def checks(self, sha, source_repo=None):
                calls.append(("checks", sha, source_repo))
                return check_runs

        with patch.object(
                gate, "declaring_bot_comment",
                return_value=(comment, (["src/A.java"], set()))):
            gate.verify_final_candidate_state(
                Client(), 50, candidate, [bot_review], True,
                app_declaration=app_declaration)
        return calls

    def test_app_comment_coverage_requires_successful_coderabbit_check_on_exact_head(self):
        checks = [{
            "id": 12,
            "name": "CodeRabbit",
            "head_sha": "head-A",
            "status": "completed",
            "conclusion": "success",
            "started_at": "2026-12-12T18:40:00Z",
            "app": {"slug": "coderabbitai"},
        }]
        calls = self._verify_app_declaration_with_check_runs(checks)
        self.assertIn(("checks", "head-A", None), calls)
        review_read_indices = [
            index for index, call in enumerate(calls) if call == ("reviews", 50)
        ]
        self.assertEqual(len(review_read_indices), 5)
        check_read_indices = [
            index for index, call in enumerate(calls)
            if call == ("checks", "head-A", None)
        ]
        self.assertEqual(len(check_read_indices), 2)
        self.assertLess(
            check_read_indices[-1],
            review_read_indices[-1],
            "the final formal verdict must be fetched after the final CodeRabbit service check",
        )
        self.assertEqual(calls[-1], ("pull", 50))

    def test_app_comment_coverage_rejects_a_check_run_from_another_head(self):
        checks = [{
            "id": 12,
            "name": "CodeRabbit",
            "head_sha": "head-B",
            "status": "completed",
            "conclusion": "success",
            "started_at": "2026-12-12T18:40:00Z",
            "app": {"slug": "coderabbitai"},
        }]
        with self.assertRaisesRegex(
                gate.GateError,
                "CodeRabbit check run is not bound to exact candidate head head-A"):
            self._verify_app_declaration_with_check_runs(checks)

    def test_app_comment_coverage_rejects_latest_failed_coderabbit_check(self):
        checks = [
            {
                "id": 12,
                "name": "CodeRabbit",
                "head_sha": "head-A",
                "status": "completed",
                "conclusion": "success",
                "started_at": "2026-12-12T18:40:00Z",
                "app": {"slug": "coderabbitai"},
            },
            {
                "id": 13,
                "name": "CodeRabbit",
                "head_sha": "head-A",
                "status": "completed",
                "conclusion": "failure",
                "started_at": "2026-12-12T18:41:00Z",
                "app": {"slug": "coderabbitai"},
            },
        ]
        with self.assertRaisesRegex(
                gate.GateError,
                "latest CodeRabbit check run on candidate head head-A is not successful"):
            self._verify_app_declaration_with_check_runs(checks)


class RunClient:
    """In-memory GitHub client for gate.run() integration tests."""

    def __init__(self, pulls=None, files=None, reviews=None, trees=None, manifests=None, merge_bases=None, comments=None, push_times=None, comment_editors=None, missing_commits=None, review_threads=None):
        self._pulls = pulls or {}
        self._files = files or {}
        self._reviews = reviews or {}
        self._trees = trees or {}
        self._manifests = manifests or {}
        self._merge_bases = merge_bases or {}
        self._comments = comments or {}
        self._push_times = push_times or {}
        self._comment_editors = comment_editors or {}
        self._missing_commits = set(missing_commits or ())
        # The zero-findings gate's GraphQL review-thread store, keyed by PR
        # number — the default (absent key) answers NO threads, matching the
        # pre-thread-check world the existing integration scenarios describe.
        self._review_threads = review_threads or {}
        self.calls = []

    def review_threads(self, number):
        self.calls.append(("review_threads", number))
        return self._review_threads.get(number, [])

    def pull(self, number):
        self.calls.append(("pull", number))
        return self._pulls[number]

    def files(self, number):
        return self._files[number]

    def reviews(self, number):
        self.calls.append(("reviews", number))
        return self._reviews[number]

    def issue_comments(self, number):
        self.calls.append(("issue_comments", number))
        return self._comments.get(number, [])

    def branch_push_time(self, branch, head_sha, source_repo=None):
        self.calls.append(("branch_push_time", branch, head_sha, source_repo))
        return self._push_times.get((branch, head_sha), "2026-12-12T10:00:00Z")

    def comment_editors(self, comments):
        node_ids = [item.get("node_id") for item in comments]
        self.calls.append(("comment_editors", tuple(node_ids)))
        gate.need(all(isinstance(node_id, str) and node_id for node_id in node_ids),
                  "test fixture comment is missing node_id")
        comments_by_node_id = {item["node_id"]: item for item in comments}
        result = {}
        for node_id in node_ids:
            editor_snapshot = self._comment_editors.get(
                node_id, {"editor": None, "last_edited_at": None})
            if editor_snapshot is None:
                result[node_id] = None
                continue
            result[node_id] = {
                "body": comments_by_node_id[node_id].get("body") or "",
                "updated_at": comments_by_node_id[node_id].get("updated_at") or "",
                **editor_snapshot,
            }
        return result

    def tree(self, sha, source_repo=None):
        self.calls.append(("tree", sha))
        return self._trees[sha]

    def checks(self, sha, source_repo=None):
        return [{
            "id": 1,
            "name": "CodeRabbit",
            "head_sha": sha,
            "status": "completed",
            "conclusion": "success",
            "started_at": "2026-12-12T18:40:00Z",
            "app": {"slug": "coderabbitai"},
        }]

    def file_json(self, path, ref, source_repo=None):
        self.calls.append(("file_json", path, ref))
        try:
            return self._manifests[(path, ref)]
        except KeyError:
            raise gate.GateError(f"manifest path is not a file: {path}")

    def commit_is_resolvable(self, sha, source_repo=None):
        self.calls.append(("commit_is_resolvable", sha, source_repo))
        return sha not in self._missing_commits

    def merge_base(self, base_sha, head_sha, source_repo=None):
        self.calls.append(("merge_base", base_sha, head_sha))
        return self._merge_bases[(base_sha, head_sha)]

    def workflow_run(self, details_url):
        raise AssertionError("not used in these tests")


MANIFEST_PATH = "docs/governance/campaign/release/coderabbit-review-coverage.json"
BT2 = chr(96)


def shard_review_body(paths, skipped=()):
    lines = "\n".join("* " + BT2 + p + BT2 for p in paths)
    selected = ("<details><summary><strong>Files selected for processing: "
                + str(len(paths)) + "</strong></summary>\n<dl><dd>\n"
                + lines + "\n</dd></dl></details>")
    if not skipped:
        return selected
    skipped_lines = "\n".join("* " + path for path in skipped)
    return (selected + "\n<details><summary>Files skipped from review: "
            + str(len(skipped)) + "</summary>\n<dl><dd>\n"
            + skipped_lines + "\n</dd></dl></details>")


class RunPathTests(ManifestTests):
    """Integration coverage for gate.run(): the oversized verdict path, the
    merge-base tree basis, and the manifest self-exclusion."""

    PRODUCT = [f"src/F{i:03d}.java" for i in range(100)]

    def setUp(self):
        self.config = self.valid_alternative_config()
        self.trusted_base = "main-tip"
        self.merge_bases = {
            (self.trusted_base, "head-A"): "mb-1",
            # each shard is cut from the current main tip, so its own merge
            # base with the recorded base is the main tip itself
            (self.trusted_base, "shard-head-A"): self.trusted_base,
        }
        self.base_tree = {path: (path + "-base", "100644", "blob") for path in self.PRODUCT}
        # main moved after the PR opened: the gate file exists on the main tip
        # but not at the merge base; it must never become a candidate change.
        self.main_tip_tree = dict(self.base_tree)
        self.main_tip_tree[".github/workflows/coderabbit-gate.yml"] = ("gate-blob", "100644", "blob")
        # 101 changed paths at the candidate head: 100 product paths + the
        # coverage manifest itself — over the 100-file per-review ceiling.
        self.head_tree = {path: (path + "-head", "100644", "blob") for path in self.PRODUCT}
        self.head_tree[MANIFEST_PATH] = ("manifest-blob", "100644", "blob")
        # the shard branch descends from the moved main tip: its tree carries
        # the main-only gate file, and its diff versus ITS OWN merge base (the
        # main tip) is exactly the 100 product files it restates.
        self.shard_tree = dict(self.main_tip_tree)
        self.shard_tree.update({path: (path + "-head", "100644", "blob") for path in self.PRODUCT})
        self.candidate_pull = {
            "state": "open",
            "base": {"sha": self.trusted_base, "ref": "main"},
            "head": {"sha": "head-A", "ref": "review-candidate",
                     "repo": {"full_name": "example/repo"}},
            "user": {"login": "pull-author"},
        }
        self.shard_pull = {
            "state": "open",
            "base": {"sha": self.trusted_base, "ref": "main"},
            "head": {"sha": "shard-head-A", "repo": {"full_name": "example/repo"}},
            "user": {"login": "review-branch-owner"},
        }
        self.shard_review = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "shard-head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:40:00Z",
            "body": shard_review_body(self.PRODUCT),
        }
        self.manifest = {
            "schemaVersion": 1, "maxFilesPerReview": 100,
            "reviewShards": [{"prNumber": 51, "reviewId": 9, "role": "review"}],
            "alternativeCoverage": [],
        }
        self.candidate_files = [{"filename": path} for path in self.PRODUCT] + [{"filename": MANIFEST_PATH}]
        self.shard_files = [{"filename": path} for path in self.PRODUCT]

    def client(self, **overrides):
        return RunClient(
            pulls=overrides.get("pulls", {50: self.candidate_pull, 51: self.shard_pull}),
            files=overrides.get("files", {50: self.candidate_files, 51: self.shard_files}),
            reviews=overrides.get("reviews", {50: [], 51: [self.shard_review]}),
            trees=overrides.get("trees", {
                "mb-1": self.base_tree, self.trusted_base: self.main_tip_tree,
                "head-A": self.head_tree, "shard-head-A": self.shard_tree,
            }),
            manifests=overrides.get("manifests", {(MANIFEST_PATH, "head-A"): self.manifest}),
            merge_bases=overrides.get("merge_bases", self.merge_bases),
            comments=overrides.get("comments", {}),
            push_times=overrides.get("push_times", {}),
            comment_editors=overrides.get("comment_editors", {}),
        )

    def run_gate(self, client):
        real_github = gate.GitHub
        gate.GitHub = lambda repo, token: client
        try:
            return gate.run("example/repo", 50, MANIFEST_PATH, self.config, self.trusted_base, "token")
        finally:
            gate.GitHub = real_github

    def _partial_direct_candidate_with_shard(
            self, shard_paths, *, app_comment=False, shard_skipped=(), unclosed_outer_fence=False):
        changed = ["src/A.java", "src/B.java"]
        candidate_base = {
            path: (path + "-base", "100644", "blob") for path in changed
        }
        candidate_head = {
            path: (path + "-head", "100644", "blob") for path in changed
        }
        candidate_head[MANIFEST_PATH] = ("manifest-blob", "100644", "blob")
        current_main = dict(candidate_base)
        current_main[".github/workflows/coderabbit-gate.yml"] = (
            "gate-blob", "100644", "blob")
        shard_head = dict(current_main)
        shard_head.update({
            path: (path + "-head", "100644", "blob") for path in shard_paths
        })
        candidate_pull = {
            "state": "open",
            "base": {"sha": self.trusted_base, "ref": "main"},
            "head": {"sha": "head-A", "ref": "review-candidate",
                     "repo": {"full_name": "example/repo"}},
            "user": {"login": "pull-author"},
        }
        shard_pull = {
            "state": "open",
            "base": {"sha": self.trusted_base, "ref": "main"},
            "head": {"sha": "shard-head-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
            "user": {"login": "review-branch-owner"},
        }
        direct_review = {
            "id": 90, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T11:00:00Z",
            "body": (
                "<details><summary>Files selected for processing: 2</summary>\n"
                "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n"
                "* " + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>\n"
                "<details><summary>Files skipped from review as they are similar to previous changes: 1</summary>\n"
                "<dl><dd>\n* src/B.java\n</dd></dl></details>"
            ),
        }
        shard_review = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "shard-head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T10:02:00Z",
            "body": "" if app_comment else shard_review_body(shard_paths, shard_skipped),
        }
        comments = {}
        if app_comment:
            declaration_body = shard_review_body(shard_paths, shard_skipped)
            if unclosed_outer_fence:
                skipped_marker = "\n<details><summary>Files skipped from review: "
                skipped_start = declaration_body.index(skipped_marker)
                declaration_body = (
                    declaration_body[:skipped_start]
                    + "\n~~~html\n"
                    + declaration_body[skipped_start + 1:]
                    + "\n~~~"
                )
            outer_fence = "```markdown\n" if unclosed_outer_fence else ""
            body = (
                "<!-- coderabbit-ai-generated:v1 -->\n\n"
                + outer_fence
                + "Reviewing files that changed from the base of the PR and between "
                + self.trusted_base + " and shard-head-A.\n\n"
                + declaration_body
            )
            comments = {51: [{
                "id": 901,
                "node_id": "IC_shard_review_declaration",
                "user": {"login": gate.BOT},
                "performed_via_github_app": {"slug": "coderabbitai"},
                "body": body,
                "created_at": "2026-12-12T10:01:00Z",
                "updated_at": "2026-12-12T10:01:00Z",
                "html_url": "https://github.com/example/repo/pull/51#issuecomment-901",
            }]}
        manifest = {
            "schemaVersion": 1, "maxFilesPerReview": 100,
            "reviewShards": [{"prNumber": 51, "reviewId": 9, "role": "review"}],
            "alternativeCoverage": [],
        }
        return self.client(
            pulls={50: candidate_pull, 51: shard_pull},
            files={
                50: [{"filename": path} for path in changed] + [{"filename": MANIFEST_PATH}],
                51: [{"filename": path} for path in shard_paths],
            },
            reviews={50: [direct_review], 51: [shard_review]},
            trees={
                "mb-small": candidate_base,
                self.trusted_base: current_main,
                "head-A": candidate_head,
                "shard-head-A": shard_head,
            },
            manifests={(MANIFEST_PATH, "head-A"): manifest},
            merge_bases={
                (self.trusted_base, "head-A"): "mb-small",
                (self.trusted_base, "shard-head-A"): self.trusted_base,
            },
            comments=comments,
        )

    def test_review_body_declaration_does_not_hide_app_comment_findings(self):
        # Round 1 on #898 (findings/coverage separation): a valid review-BODY
        # declaration must not hide a real marker published in the CURRENT
        # App comment for the same head — the App comment is looked up and
        # scanned on every run, not only as a declaration fallback. The
        # candidate's own review body fully declares the changed files, so
        # coverage comes from the body; the App comment adds a real marker.
        client = self._partial_direct_candidate_with_shard(
            ["src/B.java"], app_comment=True)
        # Make the candidate's own review-body declaration cover ALL changed
        # paths, so the body (not the comment) is the coverage source.
        changed_two = ["src/A.java", "src/B.java"]
        client._reviews[50][0]["body"] = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n"
            "* " + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>")
        # Rewrite the App comment: same head-bound range and file list
        # (so it qualifies as the current comment) plus a REAL marker.
        app_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                    "Reviewing files that changed from the base of the PR and between "
                    + self.trusted_base + " and head-A.\n\n"
                    "<!-- severity:major -->\n"
                    "A major finding in the App comment.\n\n"
                    "<details><summary>Files selected for processing: 2</summary>\n"
                    "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n"
                    "* " + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>")
        comment = client._comments[50][0] if 50 in client._comments else None
        # The helper posts the shard's declaration comment on PR 51; the
        # candidate comment is what the gate reads — install one for PR 50.
        client._comments.setdefault(50, []).append({
            "id": 810,
            "node_id": "IC_candidate_app",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": app_body,
            "created_at": "2026-12-12T11:30:00Z",
            "updated_at": "2026-12-12T11:30:00Z",
        })
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.run_gate(client)

    def test_partial_direct_coverage_combines_with_non_overlapping_shard_app_declaration(self):
        client = self._partial_direct_candidate_with_shard(
            ["src/B.java"], app_comment=True)
        self.assertIsNone(self.run_gate(client))
        self.assertIn(("issue_comments", 51), client.calls)
        self.assertIn(("comment_editors", ("IC_shard_review_declaration",)), client.calls)

    def test_shard_thread_reopened_after_the_final_alternative_checks_fails_closed(self):
        # Round 1 on #890 (late reopen, run tail): every counted shard's
        # thread store is re-read AFTER the final alternative-check reads,
        # so a CodeRabbit thread reopened on the shard during those
        # requests fails the gate instead of surviving a stale PASS.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        reopened_thread = [{
            "id": "thread-shard-late",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai"},
                "body": "A late shard finding reopened after the final checks",
            }],
        }]
        clean_threads = client.review_threads

        def reopening_threads(number):
            # The shard's thread reopens only after the gate has moved past
            # its final-state verification (more than two thread reads for
            # the shard mean the run-tail re-read is in flight).
            reads = [c for c in client.calls if c == ("review_threads", 51)]
            if number == 51 and len(reads) > 2:
                return reopened_thread
            return clean_threads(number)

        client.review_threads = reopening_threads
        with self.assertRaisesRegex(
                gate.GateError,
                "unresolved CodeRabbit inline comment in final review shard PR #51"):
            self.run_gate(client)

    def test_shard_app_comment_findings_scanned_independent_of_coverage_eligibility(self):
        # Round 1 on #899 (shard findings independence): a shard whose
        # review body declares coverage (so the App comment is NOT the
        # coverage source) still has its App comment scanned for findings
        # through the lightweight finder — a real marker there rejects.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        # Shard App comment: bound to the shard head, carries a marker.
        shard_app_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                          "Reviewing files that changed from the base of the PR and between "
                          + self.trusted_base + " and shard-head-A.\n\n"
                          "<!-- severity:major -->\n"
                          "A major finding in the shard App comment.\n\n"
                          "<details><summary>Files selected for processing: 1</summary>\n"
                          "<dl><dd>\n* `src/B.java`\n</dd></dl></details>")
        client._comments.setdefault(51, []).append({
            "id": 811, "node_id": "IC_shard_findings",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": shard_app_body,
            "created_at": "2026-12-12T12:00:00Z",
            "updated_at": "2026-12-12T12:00:00Z",
        })
        orig = client.comment_editors
        def ce(comments):
            result = orig(comments)
            for c in comments:
                if c.get("node_id") == "IC_shard_findings" and c["node_id"] not in result:
                    result[c["node_id"]] = {"editor": None, "last_edited_at": None,
                                            "body": c["body"], "updated_at": c["updated_at"]}
            return result
        client.comment_editors = ce
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.run_gate(client)

    def test_unreadable_branch_activity_does_not_reject_body_declared_candidate(self):
        # Round 1 on #902 (freshness data on demand): the range-baseline and
        # branch-push computations run only in the App-declaration branch —
        # a body-declaring candidate with APPROVED review passes even when
        # branch activity is unreadable.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])

        def raising_push_time(branch, head_sha, source_repo=None):
            raise gate.GateError("branch activity unreadable (test)")

        client.branch_push_time = raising_push_time
        self.assertIsNone(self.run_gate(client))

    def test_unreadable_branch_activity_does_not_reject_body_declared_shard(self):
        # Round 1 on #902 (shard mirror): same rule on the shard path — the
        # shard review body declares its coverage, so the shard's branch
        # activity is never consulted.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])

        def raising_push_time(branch, head_sha, source_repo=None):
            raise gate.GateError("branch activity unreadable (test)")

        client.branch_push_time = raising_push_time
        self.assertIsNone(self.run_gate(client))

    def test_candidate_app_comment_earlier_same_head_block_marker_is_scanned(self):
        # Round 1 on #901 (every same-head block): a reused App comment
        # carrying TWO review-range blocks ending at the current head —
        # the earlier block holds a marker, the later block is clean. The
        # newest block never erases the earlier round's finding.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        range_line = ("Reviewing files that changed from the base of the PR and between "
                     + self.trusted_base + " and head-A.\n\n")
        two_block_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                          + range_line
                          + "<!-- severity:major -->\n"
                          "A major finding in the earlier same-head block.\n\n"
                          + range_line
                          + "Clean re-review on the same head — no findings.\n")
        client._comments.setdefault(50, []).append({
            "id": 807, "node_id": "IC_candidate_two_blocks",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": two_block_body,
            "created_at": "2026-12-12T12:05:00Z",
            "updated_at": "2026-12-12T12:05:00Z",
        })
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.run_gate(client)

    def test_candidate_app_comment_marker_is_scanned_even_when_a_later_comment_is_clean(self):
        # Round 1 on #900 (scan all matching comments): creation order does
        # not pick a winner — a marker published in an EARLIER App comment
        # bound to the head is not erased by a LATER clean comment on the
        # same head; every matching comment is scanned.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        marker_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                       "Reviewing files that changed from the base of the PR and between "
                       + self.trusted_base + " and head-A.\n\n"
                       "<!-- severity:major -->\n"
                       "A major finding in the earlier candidate App comment.\n")
        clean_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                      "Reviewing files that changed from the base of the PR and between "
                      + self.trusted_base + " and head-A.\n\n"
                      "Clean summary — no findings published in this round.\n")
        client._comments.setdefault(50, []).append({
            "id": 801, "node_id": "IC_candidate_marker",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": marker_body,
            "created_at": "2026-12-12T12:10:00Z",
            "updated_at": "2026-12-12T12:10:00Z",
        })
        client._comments[50].append({
            "id": 802, "node_id": "IC_candidate_clean",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": clean_body,
            "created_at": "2026-12-12T12:20:00Z",
            "updated_at": "2026-12-12T12:20:00Z",
        })
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.run_gate(client)

    def test_invalid_candidate_app_declaration_is_not_parsed_when_body_declares(self):
        # Round 1 on #900 (declaration parsing on demand): the App comment
        # declares 2 files but lists 1 — declaring_bot_comment would reject
        # it — yet the review body already declared the coverage, so the
        # App declaration is never parsed and the gate passes. The findings
        # scan still reads the comment (clean of markers here).
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        bad_declaration_body = (
            "<!-- coderabbit-ai-generated:v1 -->\n\n"
            "Reviewing files that changed from the base of the PR and between "
            + self.trusted_base + " and head-A.\n\n"
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>")
        client._comments.setdefault(50, []).append({
            "id": 803, "node_id": "IC_candidate_bad_declaration",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": bad_declaration_body,
            "created_at": "2026-12-12T10:30:00Z",
            "updated_at": "2026-12-12T10:30:00Z",
        })
        self.assertIsNone(self.run_gate(client))

    def test_invalid_shard_app_declaration_is_not_parsed_when_body_declares(self):
        # Round 1 on #900 (shard mirror): the shard review body declares
        # its coverage, so the shard's App comment — which would fail the
        # declared-vs-listed consistency check — is never parsed.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        bad_declaration_body = (
            "<!-- coderabbit-ai-generated:v1 -->\n\n"
            "Reviewing files that changed from the base of the PR and between "
            + self.trusted_base + " and shard-head-A.\n\n"
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>")
        client._comments.setdefault(51, []).append({
            "id": 804, "node_id": "IC_shard_bad_declaration",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": bad_declaration_body,
            "created_at": "2026-12-12T10:01:00Z",
            "updated_at": "2026-12-12T10:01:00Z",
        })
        self.assertIsNone(self.run_gate(client))

    def test_late_candidate_app_comment_marker_is_rejected_after_final_reads(self):
        # Round 1 on #900 (final App-comment re-scan): the marker-bearing
        # App comment appears only after the final review-history reads —
        # the initial scan observes a clean store, so only the re-scan
        # after the final reads can catch it, with the coverage sourced
        # from the review body (app_declaration absent).
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        late_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                     "Reviewing files that changed from the base of the PR and between "
                     + self.trusted_base + " and head-A.\n\n"
                     "<!-- severity:major -->\n"
                     "A late finding published during the final reads.\n")
        late_comment = {
            "id": 805, "node_id": "IC_candidate_late_marker",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": late_body,
            "created_at": "2026-12-12T12:30:00Z",
            "updated_at": "2026-12-12T12:30:00Z",
        }
        orig = client.issue_comments

        def late_marker(number):
            if number == 50 and client.calls.count(("reviews", 50)) >= 2:
                client.calls.append(("issue_comments", number))
                return [late_comment]
            return orig(number)

        client.issue_comments = late_marker
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.run_gate(client)

    def test_late_shard_app_comment_marker_is_rejected_after_final_reads(self):
        # Round 1 on #900 (shard mirror of the final re-scan): the marker
        # appears on the shard PR only after the shard's final
        # review-history read inside the final verification loop.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        late_body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                     "Reviewing files that changed from the base of the PR and between "
                     + self.trusted_base + " and shard-head-A.\n\n"
                     "<!-- severity:major -->\n"
                     "A late shard finding published during the final reads.\n")
        late_comment = {
            "id": 806, "node_id": "IC_shard_late_marker",
            "user": {"login": gate.BOT},
            "performed_via_github_app": {"slug": "coderabbitai"},
            "body": late_body,
            "created_at": "2026-12-12T12:30:00Z",
            "updated_at": "2026-12-12T12:30:00Z",
        }
        orig = client.issue_comments

        def late_marker(number):
            if number == 51 and client.calls.count(("reviews", 51)) >= 2:
                client.calls.append(("issue_comments", number))
                return [late_comment]
            return orig(number)

        client.issue_comments = late_marker
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            self.run_gate(client)

    def test_candidate_thread_reopened_after_the_final_review_reads_fails_closed(self):
        # A CodeRabbit thread reopened while the gate is already reading the
        # candidate's final review-history snapshots must still fail the
        # gate: the thread store is re-read after the last review and
        # service-check reads, right before the final identity read.
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        reopened_thread = [{
            "id": "thread-9",
            "isResolved": False,
            "comments": [{
                "author": {"login": "coderabbitai"},
                "body": "A late finding reopened after the final review reads",
            }],
        }]
        clean_threads = client.review_threads

        def reopening_threads(number):
            # Reopen only after the candidate's review history has been read
            # for the last time (the run-tail snapshot): every earlier thread
            # read observes a clean store, so only the final re-read can
            # catch this.
            if number == 50 and client.calls.count(("reviews", 50)) >= 3:
                return reopened_thread
            return clean_threads(number)

        client.review_threads = reopening_threads
        with self.assertRaisesRegex(
                gate.GateError,
                "unresolved CodeRabbit inline comment in final candidate PR #50"):
            self.run_gate(client)

    def test_partial_direct_coverage_parses_app_shard_skip_inside_unclosed_outer_fence(self):
        # The head-bound range starts after an unclosed Markdown fence. A
        # later tilde pair surrounds the skipped section; parsing a sliced
        # body would incorrectly treat that pair as a new closed fence.
        client = self._partial_direct_candidate_with_shard(
            ["src/A.java", "src/B.java"],
            app_comment=True,
            shard_skipped=["src/A.java"],
            unclosed_outer_fence=True,
        )
        outcomes = []
        real_declaring = gate.declaring_bot_comment

        def spy(*args, **kwargs):
            outcome = real_declaring(*args, **kwargs)
            outcomes.append(outcome)
            return outcome

        with patch.object(gate, "declaring_bot_comment", side_effect=spy):
            self.assertIsNone(self.run_gate(client))
        self.assertIn(("issue_comments", 51), client.calls)
        self.assertIn(("comment_editors", ("IC_shard_review_declaration",)), client.calls)
        self.assertTrue(
            any(outcome[1] is not None and outcome[1][1] == {"src/A.java"}
                for outcome in outcomes),
            "the shard declaration must preserve src/A.java as explicitly skipped",
        )

    def test_partial_direct_coverage_deduplicates_redundant_shard_overlap(self):
        client = self._partial_direct_candidate_with_shard(
            ["src/A.java", "src/B.java"])
        self.assertIsNone(self.run_gate(client))
        # src/A.java is validated on both exact review heads but counted once.

    def test_candidate_skipped_path_must_belong_to_the_candidate_diff(self):
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        client._reviews[50][0]["body"] = (
            "<details><summary>Files selected for processing: 3</summary>\n"
            "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n"
            "* " + BT2 + "src/B.java" + BT2 + "\n"
            "* " + BT2 + "ghost.java" + BT2 + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review: 2</summary>\n"
            "<dl><dd>\n* src/B.java\n* ghost.java\n</dd></dl></details>"
        )
        with self.assertRaisesRegex(
                gate.GateError, "candidate CodeRabbit declaration lists paths outside its diff"):
            self.run_gate(client)

    def test_shard_skipped_path_must_belong_to_the_complete_shard_diff(self):
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        client._reviews[51][0]["body"] = shard_review_body(
            ["src/B.java", "ghost.java"], ["ghost.java"])
        with self.assertRaisesRegex(
                gate.GateError, "does not match the complete REST file list"):
            self.run_gate(client)

    def test_shard_skipped_file_can_be_covered_by_direct_review(self):
        # The candidate directly reviews A and skips B. The shard reviews B
        # and skips A. Only B is counted from the shard; A remains covered by
        # the direct review, with no false overlap.
        client = self._partial_direct_candidate_with_shard(
            ["src/A.java", "src/B.java"], shard_skipped=["src/A.java"])
        self.assertIsNone(self.run_gate(client))

    def test_all_candidate_files_skipped_directly_fall_back_to_exact_manifest_shard_coverage(self):
        changed = ["src/A.java", "src/B.java"]
        candidate_base = {
            path: (path + "-base", "100644", "blob") for path in changed
        }
        candidate_head = {
            path: (path + "-head", "100644", "blob") for path in changed
        }
        candidate_head[MANIFEST_PATH] = ("manifest-blob", "100644", "blob")
        current_main = dict(candidate_base)
        current_main[".github/workflows/coderabbit-gate.yml"] = ("gate-blob", "100644", "blob")
        shard_head = dict(current_main)
        shard_head.update({
            path: (path + "-head", "100644", "blob") for path in changed
        })

        candidate_pull = {
            "state": "open",
            "base": {"sha": self.trusted_base, "ref": "main"},
            "head": {"sha": "head-A", "ref": "review-candidate",
                     "repo": {"full_name": "example/repo"}},
            "user": {"login": "pull-author"},
        }
        shard_pull = {
            "state": "open",
            "base": {"sha": self.trusted_base, "ref": "main"},
            "head": {"sha": "shard-head-A", "ref": "review-shard",
                     "repo": {"full_name": "example/repo"}},
            "user": {"login": "review-branch-owner"},
        }
        direct_review = {
            "id": 90, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T19:00:00Z",
            "body": (
                "<details><summary>Files selected for processing: 2</summary>\n"
                "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n"
                "* " + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>\n"
                "<details><summary>Files skipped from review as they are similar to previous changes: 2</summary>\n"
                "<dl><dd>\n* src/A.java\n* src/B.java\n</dd></dl></details>"
            ),
        }
        shard_review = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "shard-head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T19:10:00Z",
            "body": shard_review_body(changed),
        }
        manifest = {
            "schemaVersion": 1, "maxFilesPerReview": 100,
            "reviewShards": [{"prNumber": 51, "reviewId": 9, "role": "review"}],
            "alternativeCoverage": [],
        }
        client = self.client(
            pulls={50: candidate_pull, 51: shard_pull},
            files={
                50: [{"filename": path} for path in changed] + [{"filename": MANIFEST_PATH}],
                51: [{"filename": path} for path in changed],
            },
            reviews={50: [direct_review], 51: [shard_review]},
            trees={
                "mb-small": candidate_base,
                self.trusted_base: current_main,
                "head-A": candidate_head,
                "shard-head-A": shard_head,
            },
            manifests={(MANIFEST_PATH, "head-A"): manifest},
            merge_bases={
                (self.trusted_base, "head-A"): "mb-small",
                (self.trusted_base, "shard-head-A"): self.trusted_base,
            },
        )

        self.assertIsNone(self.run_gate(client))
        self.assertIn(("file_json", MANIFEST_PATH, "head-A"), client.calls)

    def test_unreadable_newer_rest_timestamp_is_not_hidden_by_older_graphql_timestamp(self):
        small = ["src/A.java"]
        approval = {
            "id": 90, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z",
            "body": "",
        }
        verified = {
            "id": 81, "node_id": "IC_verified_81", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T18:05:00Z",
            "updated_at": "2026-12-12T18:05:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        drifting = {
            "id": 82, "node_id": "IC_drifting_82", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T18:06:00Z",
            "updated_at": "2026-12-12T18:06:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        candidate = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": candidate, "shard-head-A": candidate,
            },
            comments={50: [verified, drifting]},
            comment_editors={
                "IC_verified_81": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T18:05:00Z",
                },
                "IC_drifting_82": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T18:04:00Z",
                    "body": drifting["body"] + "\nGraphQL snapshot from an earlier version",
                    "updated_at": "2026-12-12T18:04:00Z",
                },
            },
        )
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        with self.assertRaisesRegex(
                gate.GateError,
                "at least one observed update time is not strictly older"):
            self.run_gate(client)

    def test_unreadable_snapshot_drift_is_skipped_when_both_times_are_older(self):
        small = ["src/A.java"]
        approval = {
            "id": 90, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z",
            "body": "",
        }
        verified = {
            "id": 81, "node_id": "IC_verified_81", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T18:05:00Z",
            "updated_at": "2026-12-12T18:05:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        old_drifting = {
            "id": 82, "node_id": "IC_old_drifting_82", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T18:04:00Z",
            "updated_at": "2026-12-12T18:04:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        candidate = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": candidate, "shard-head-A": candidate,
            },
            comments={50: [verified, old_drifting]},
            comment_editors={
                "IC_verified_81": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T18:05:00Z",
                },
                "IC_old_drifting_82": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T18:03:00Z",
                    "body": old_drifting["body"] + "\nGraphQL snapshot from an earlier version",
                    "updated_at": "2026-12-12T18:03:00Z",
                },
            },
        )
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        self.assertIsNone(self.run_gate(client))

    def test_manifest_path_rechecks_partial_app_declaration_through_run_gate(self):
        changed = ["src/A.java", "src/B.java"]
        base = {
            path: (path + "-base", "100644", "blob") for path in changed
        }
        main_tip = dict(base)
        main_tip[".github/workflows/coderabbit-gate.yml"] = ("gate-blob", "100644", "blob")
        candidate_tree = {
            path: (path + "-head", "100644", "blob") for path in changed
        }
        candidate_tree[MANIFEST_PATH] = ("manifest-blob", "100644", "blob")
        shard_tree = dict(main_tip)
        shard_tree["src/B.java"] = ("src/B.java-head", "100644", "blob")
        candidate_files = [{"filename": path} for path in changed] + [
            {"filename": MANIFEST_PATH}
        ]
        # Candidate App evidence directly covers A; the shard covers only B.
        shard_files = [{"filename": "src/B.java"}]
        approval = {
            "id": 90, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z",
            "body": "",
        }
        shard_review = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "shard-head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:00:00Z",
            "body": shard_review_body(["src/B.java"]),
        }
        comment = {
            "id": 77, "node_id": "IC_partial_manifest_77",
            "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:45:00Z",
            "updated_at": "2026-12-12T17:45:00Z",
            "body": self.app_declaration_body("mb-1", 1, ["src/A.java"]),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        manifest = {
            "schemaVersion": 1, "maxFilesPerReview": 100,
            "reviewShards": [{"prNumber": 51, "reviewId": 9, "role": "review"}],
            "alternativeCoverage": [],
        }
        pulls = {
            50: self.candidate_pull,
            51: {
                "state": "open",
                "base": {"sha": self.trusted_base, "ref": "main"},
                "head": {"sha": "shard-head-A", "ref": "review-shard",
                         "repo": {"full_name": "example/repo"}},
                "user": {"login": "review-branch-owner"},
            },
        }
        common = dict(
            pulls=pulls,
            files={50: candidate_files, 51: shard_files},
            reviews={50: [approval], 51: [shard_review]},
            trees={
                "mb-1": base,
                self.trusted_base: main_tip,
                "head-A": candidate_tree,
                "shard-head-A": shard_tree,
            },
            manifests={(MANIFEST_PATH, "head-A"): manifest},
            merge_bases={
                (self.trusted_base, "head-A"): "mb-1",
                (self.trusted_base, "shard-head-A"): self.trusted_base,
            },
            comments={50: [comment]},
            comment_editors={
                "IC_partial_manifest_77": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T17:45:00Z",
                }
            },
        )
        stable_client = self.client(**common)
        stable_client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        self.assertIsNone(self.run_gate(stable_client))
        self.assertEqual(
            [call for call in stable_client.calls if call == ("issue_comments", 50)],
            [("issue_comments", 50), ("issue_comments", 50),
             ("issue_comments", 50), ("issue_comments", 50),
             ("issue_comments", 50), ("issue_comments", 50),
             ("issue_comments", 50), ("issue_comments", 50),
             ("issue_comments", 50), ("issue_comments", 50)],
        )

        disappearing_client = self.client(**common)
        original_files = disappearing_client.files
        shard_read = False

        def files_that_mark_shard_read(number):
            nonlocal shard_read
            result = original_files(number)
            if number == 51:
                shard_read = True
            return result

        def comments_that_disappear(number):
            if number == 50 and shard_read:
                return []
            return [comment] if number == 50 else []

        disappearing_client.files = files_that_mark_shard_read
        disappearing_client.issue_comments = comments_that_disappear
        with self.assertRaisesRegex(
                gate.GateError,
                "CodeRabbit App declaration changed while verifying coverage"):
            self.run_gate(disappearing_client)

    def test_manifest_revalidates_trusted_check_evidence_before_final_review_read(self):
        workflow_path = ".github/workflows/ci.yml"
        dependency_path = "package-lock.json"
        workflow_blob = ( "ci-workflow-blob", "100644", "blob" )
        base_lock = ( "package-lock-base", "100644", "blob" )
        head_lock = ( "package-lock-head", "100644", "blob" )

        base_tree = dict(self.base_tree, **{
            dependency_path: base_lock,
            workflow_path: workflow_blob,
        })
        main_tip_tree = dict(self.main_tip_tree, **{
            dependency_path: base_lock,
            workflow_path: workflow_blob,
        })
        head_tree = dict(self.head_tree, **{
            dependency_path: head_lock,
            workflow_path: workflow_blob,
        })
        shard_tree = dict(self.shard_tree, **{
            dependency_path: base_lock,
            workflow_path: workflow_blob,
        })
        candidate_files = self.candidate_files + [{"filename": dependency_path}]
        shard_files = self.shard_files

        manifest = {
            "schemaVersion": 1,
            "maxFilesPerReview": 100,
            "reviewShards": [{"prNumber": 51, "reviewId": 9, "role": "review"}],
            "alternativeCoverage": [{
                "kind": "check",
                "paths": [dependency_path],
                "reason": "trusted dependency review",
                "evidenceUrl": "https://github.com/example/repo/actions/runs/100",
                "checkName": "Dependency Review (PR dependency changes)",
            }],
        }
        client = self.client(
            files={50: candidate_files, 51: shard_files},
            trees={
                "mb-1": base_tree,
                self.trusted_base: main_tip_tree,
                "head-A": head_tree,
                "shard-head-A": shard_tree,
            },
            manifests={(MANIFEST_PATH, "head-A"): manifest},
        )

        good_check = {
            "name": "Dependency Review (PR dependency changes)",
            "head_sha": "head-A",
            "status": "completed",
            "conclusion": "success",
            "started_at": "2026-12-12T18:00:00Z",
            "completed_at": "2026-12-12T18:01:00Z",
            "html_url": "https://github.com/example/repo/actions/runs/100",
            "details_url": "https://github.com/example/repo/actions/runs/100/job/900",
            "app": {"slug": "github-actions"},
        }
        failed_later_check = dict(
            good_check,
            status="completed",
            conclusion="failure",
            started_at="2026-12-12T18:05:00Z",
            completed_at="2026-12-12T18:06:00Z",
            html_url="https://github.com/example/repo/actions/runs/101",
            details_url="https://github.com/example/repo/actions/runs/101/job/901",
        )
        check_reads = []

        def checks_after_coverage(sha, source_repo=None):
            check_reads.append((sha, source_repo))
            client.calls.append(("checks", sha, source_repo))
            return [good_check] if len(check_reads) <= 2 else [failed_later_check]

        client.checks = checks_after_coverage
        client.workflow_run = lambda details_url: {
            "path": workflow_path,
            "event": "pull_request",
            "head_sha": "head-A",
        }

        with self.assertRaisesRegex(
                gate.GateError,
                "latest trusted Dependency Review .* is not successful"):
            self.run_gate(client)

        self.assertEqual(
            check_reads, [("head-A", None), ("head-A", None), ("head-A", None)])
        self.assertIn(("reviews", 51), client.calls)
        final_check_read = max(
            index for index, call in enumerate(client.calls) if call == ("checks", "head-A", None))
        final_shard_review_read = max(
            index for index, call in enumerate(client.calls) if call == ("reviews", 51))
        final_candidate_review_read = max(
            index for index, call in enumerate(client.calls) if call == ("reviews", 50))
        self.assertLess(final_shard_review_read, final_candidate_review_read)
        self.assertLess(final_candidate_review_read, final_check_read)
        self.assertEqual(
            [call for call in client.calls if call == ("pull", 50)],
            [("pull", 50)] * 3,
            "the helper must finish its final candidate-state reads before the final failed check",
        )
        self.assertEqual(client.calls[-1], ("checks", "head-A", None))

    def test_no_direct_coderabbit_paths_requires_a_review_shard_even_with_manual_alternative(self):
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        client._reviews[50][0]["body"] = (
            "<details><summary>Files selected for processing: 2</summary>\n"
            "<dl><dd>\n* " + BT2 + "src/A.java" + BT2 + "\n"
            "* " + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>\n"
            "<details><summary>Files skipped from review: 2</summary>\n"
            "<dl><dd>\n* src/A.java\n* src/B.java\n</dd></dl></details>"
        )
        manifest = dict(client._manifests[(MANIFEST_PATH, "head-A")])
        manifest["reviewShards"] = []
        manifest["alternativeCoverage"] = [{
            "kind": "manual-review",
            "paths": ["src/A.java", "src/B.java"],
            "reason": "independent reviewer inspected the complete candidate diff",
            "evidenceUrl": "https://github.com/example/repo/pull/50#pullrequestreview-91",
            "reviewerLogin": "independent-reviewer",
            "reviewId": 91,
        }]
        client._manifests[(MANIFEST_PATH, "head-A")] = manifest
        with self.assertRaisesRegex(
                gate.GateError,
                "no direct CodeRabbit-reviewed obligation paths requires at least one independent review shard"):
            self.run_gate(client)

    def test_manual_alternative_can_restate_a_direct_reviewed_path_once(self):
        client = self._partial_direct_candidate_with_shard(["src/B.java"])
        manual_review_url = "https://github.com/example/repo/pull/50#pullrequestreview-91"
        manual_review = {
            "id": 91,
            "user": {"login": "independent-reviewer"},
            "commit_id": "head-A",
            "state": "APPROVED",
            "submitted_at": "2026-12-12T12:00:00Z",
            "author_association": "COLLABORATOR",
            "html_url": manual_review_url,
        }
        client._reviews[50].append(manual_review)
        client._manifests[(MANIFEST_PATH, "head-A")] = {
            "schemaVersion": 1,
            "maxFilesPerReview": 100,
            "reviewShards": [],
            "alternativeCoverage": [{
                "kind": "manual-review",
                "paths": ["src/A.java", "src/B.java"],
                "reason": "independent collaborator review supplements the skipped direct path",
                "evidenceUrl": manual_review_url,
                "reviewerLogin": "independent-reviewer",
                "reviewId": 91,
            }],
        }

        self.assertIsNone(self.run_gate(client))
        self.assertIn(("reviews", 50), client.calls)

    def test_direct_review_and_dependency_check_can_cover_without_review_shards(self):
        source_path = "src/A.java"
        lock_path = "package-lock.json"
        workflow_path = ".github/workflows/ci.yml"
        base_tree = {
            source_path: ("source-base", "100644", "blob"),
            lock_path: ("lock-base", "100644", "blob"),
            workflow_path: ("trusted-ci-workflow", "100644", "blob"),
        }
        head_tree = {
            source_path: ("source-head", "100644", "blob"),
            lock_path: ("lock-head", "100644", "blob"),
            MANIFEST_PATH: ("manifest-blob", "100644", "blob"),
            workflow_path: ("trusted-ci-workflow", "100644", "blob"),
        }
        manifest = {
            "schemaVersion": 1,
            "maxFilesPerReview": 100,
            "reviewShards": [],
            "alternativeCoverage": [{
                "kind": "check",
                "paths": [lock_path],
                "reason": "Dependency Review covers the lockfile outside the direct source review",
                "evidenceUrl": "https://github.com/example/repo/actions/runs/100",
                "checkName": "Dependency Review (PR dependency changes)",
            }],
        }
        review = {
            "id": 90,
            "user": {"login": gate.BOT},
            "commit_id": "head-A",
            "state": "APPROVED",
            "submitted_at": "2026-12-12T19:00:00Z",
            "body": shard_review_body([source_path]),
        }
        client = self.client(
            pulls={50: self.candidate_pull},
            files={50: [{"filename": source_path}, {"filename": lock_path},
                        {"filename": MANIFEST_PATH}]},
            reviews={50: [review]},
            trees={"mb-1": base_tree, self.trusted_base: base_tree, "head-A": head_tree},
            manifests={(MANIFEST_PATH, "head-A"): manifest},
            merge_bases={(self.trusted_base, "head-A"): "mb-1"},
        )
        code_review_check = client.checks("head-A")[0]
        dependency_check = {
            "name": "Dependency Review (PR dependency changes)",
            "head_sha": "head-A",
            "status": "completed",
            "conclusion": "success",
            "started_at": "2026-12-12T18:00:00Z",
            "completed_at": "2026-12-12T18:01:00Z",
            "html_url": "https://github.com/example/repo/actions/runs/100",
            "details_url": "https://github.com/example/repo/actions/runs/100/job/900",
            "app": {"slug": "github-actions"},
        }
        client.checks = lambda sha, source_repo=None: [code_review_check, dependency_check]
        client.workflow_run = lambda details_url: {
            "path": workflow_path,
            "event": "pull_request",
            "head_sha": "head-A",
        }

        self.assertIsNone(self.run_gate(client))
        self.assertIn(("file_json", MANIFEST_PATH, "head-A"), client.calls)
        self.assertEqual(
            [call for call in client.calls if call[0] == "reviews"],
            [("reviews", 50), ("reviews", 50), ("reviews", 50)],
        )

    def test_oversized_passes_without_any_candidate_head_review(self):
        client = self.client()
        self.run_gate(client)
        self.assertIn(("merge_base", self.trusted_base, "head-A"), client.calls)
        self.assertIn(("tree", "mb-1"), client.calls)
        # the candidate base is the merge-base tree (mb-1), never the moved
        # main tip: tree("main-tip") is fetched only after the shard's own
        # merge base resolves, i.e. as the shard base
        self.assertIn(("merge_base", self.trusted_base, "shard-head-A"), client.calls)
        self.assertLess(client.calls.index(("merge_base", self.trusted_base, "shard-head-A")),
                        client.calls.index(("tree", self.trusted_base)))

    def test_oversized_candidate_requires_code_rabbit_shard_even_with_manual_review_alternative(self):
        manual_alternative = {
            "kind": "manual-review",
            "paths": list(self.PRODUCT),
            "reason": "independent reviewer inspected the complete oversized diff",
            "evidenceUrl": "https://github.com/example/repo/pull/50#pullrequestreview-91",
            "reviewerLogin": "independent-reviewer",
            "reviewId": 91,
        }
        no_shard_manifest = dict(
            self.manifest,
            reviewShards=[],
            alternativeCoverage=[manual_alternative],
        )
        client = self.client(
            manifests={(MANIFEST_PATH, "head-A"): no_shard_manifest})
        with self.assertRaisesRegex(
                gate.GateError,
                "oversized candidate requires at least one independent CodeRabbit review shard"):
            self.run_gate(client)

    def test_oversized_manifest_path_rechecks_late_blocking_review(self):
        client = self.client()
        original_reviews = client.reviews
        candidate_reads = 0
        blocking = {
            "id": 18, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T19:00:00Z",
            "body": "late blocking verdict",
        }

        def reviews_with_late_blocker(number):
            nonlocal candidate_reads
            if number == 50:
                candidate_reads += 1
                return [] if candidate_reads == 1 else [blocking]
            return original_reviews(number)

        client.reviews = reviews_with_late_blocker
        with self.assertRaisesRegex(
                gate.GateError,
                "blocking CodeRabbit verdict arrived while verifying candidate coverage"):
            self.run_gate(client)
        self.assertEqual(candidate_reads, 2)

    def test_oversized_without_manifest_fails_closed(self):
        client = self.client(manifests={})
        with self.assertRaisesRegex(gate.GateError, "manifest path is not a file"):
            self.run_gate(client)

    def test_oversized_with_uncovered_path_fails_closed(self):
        covered = self.PRODUCT[:99]
        partial = dict(self.shard_review)
        partial["body"] = shard_review_body(covered)
        client = self.client(
            reviews={50: [], 51: [partial]},
            files={50: self.candidate_files,
                   51: [{"filename": path} for path in covered]},
            trees={
                "mb-1": self.base_tree, self.trusted_base: self.main_tip_tree,
                "head-A": self.head_tree,
                # the uncovered path stays at its base blob on the shard branch
                # (unchanged there), so the shard's tree diff versus its own
                # merge base (the main tip) equals its 99 files; the main-only
                # gate file is present on both sides and never enters the diff
                "shard-head-A": {path: (path + "-head", "100644", "blob") for path in covered} | {
                    self.PRODUCT[99]: (self.PRODUCT[99] + "-base", "100644", "blob"),
                    ".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")},
            },
        )
        with self.assertRaisesRegex(gate.GateError, "no review evidence"):
            self.run_gate(client)

    def test_oversized_with_stale_shard_review_fails_closed(self):
        stale = dict(self.shard_review)
        stale["commit_id"] = "shard-head-OLD"
        newer = dict(self.shard_review, id=10, submitted_at="2026-10-31T20:40:00Z")
        client = self.client(reviews={50: [], 51: [stale, newer]})
        with self.assertRaisesRegex(gate.GateError, "is stale"):
            self.run_gate(client)

    def test_manifest_path_itself_is_never_a_coverage_obligation(self):
        # The manifest path exists in the candidate diff (it is committed on the
        # candidate head) but carries no shard; only the gate-metadata exclusion
        # lets the verdict pass, and the exclusion must not cover anything else.
        client = self.client()
        self.run_gate(client)
        self.assertIn(("file_json", MANIFEST_PATH, "head-A"), client.calls)

    def test_rename_heavy_candidate_stays_on_the_direct_path(self):
        # 60 renames: 60 REST files but 120 tree paths (old + new name). The
        # gate workflow counts REST files and takes the direct path; the
        # verifier must use the same basis — the manifest is never consulted.
        old_names = [f"src/O{i:03d}.java" for i in range(60)]
        new_names = [f"src/N{i:03d}.java" for i in range(60)]
        rename_records = [{"filename": new, "previous_filename": old}
                          for old, new in zip(old_names, new_names)]
        review = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(new_names),
        }
        client = self.client(
            reviews={50: [review], 51: [self.shard_review]},
            files={50: rename_records, 51: self.shard_files},
            trees={
                "mb-1": {path: (path + "-base", "100644", "blob") for path in old_names},
                self.trusted_base: dict(
                    {path: (path + "-base", "100644", "blob") for path in old_names},
                    **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": {path: (path + "-head", "100644", "blob") for path in new_names},
                "shard-head-A": self.shard_tree,
            },
            manifests={},
        )
        self.run_gate(client)
        self.assertNotIn(("file_json", MANIFEST_PATH, "head-A"), client.calls)

    def test_direct_path_still_requires_candidate_head_review(self):
        small = ["src/A.java", "src/B.java"]
        candidate_review = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [candidate_review], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
        )
        self.run_gate(client)

    def test_declaring_review_before_same_head_blocker_is_not_resurrected(self):
        declaring = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(["src/A.java"]),
        }
        blocker = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-10-31T19:00:07Z",
            "body": "blocking review",
        }
        empty_approval = {
            "id": 10, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:14Z",
            "body": "",
        }
        review, declaration = gate.declaring_review(
            [declaring, blocker, empty_approval], "head-A", gate.BOT,
            gate.GOOD_STATES, with_skipped=True)
        self.assertIsNone(review)
        self.assertIsNone(declaration)

    def test_declaring_review_wins_over_later_empty_approval(self):
        # measured live on PR #820/#819 (2026-11-12): the only pair on the
        # candidate head is the substantive COMMENTED review that declares the
        # processed files followed by an empty-bodied APPROVED review that
        # request_changes_workflow posts after the findings are resolved. The
        # declaration is the coverage evidence; the approval must not hide it.
        small = ["src/A.java", "src/B.java"]
        declaring = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:07Z", "body": "",
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [declaring, approval], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
        )
        self.run_gate(client)
        self.assertNotIn(("file_json", MANIFEST_PATH, "head-A"), client.calls)

    def test_empty_approval_alone_fails_closed(self):
        small = ["src/A.java", "src/B.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:07Z", "body": "",
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(client)

    def test_app_comment_declaration_with_empty_approval_passes(self):
        """The measured provider drift (2026-12-12, #867): the substantive
        declaration arrives as a coderabbitai-App issue comment and the review
        object is an empty-bodied APPROVED. The declaration must be accepted
        through declaring_bot_comment and full coverage verified."""
        small = ["src/A.java", "src/B.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        app_comment = {
            "id": 77, "node_id": "IC_app_comment_77", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:25:36Z",
            "updated_at": "2026-12-12T17:25:36Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"                     "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"

                     "<details><summary><strong>Files selected for processing: 2</strong></summary>\n"
                     "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n* " + BT2 + "src/B.java" + BT2 +
                     "\n</dd></dl></details>"),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        human_mimic = {
            "id": 78, "user": {"login": "waelhe"},
            "created_at": "2026-12-12T18:16:30Z",
            "body": "تحديث حالة يحاكي «Files selected for processing» من مستخدم — يجب ألا يُقبل",
            "performed_via_github_app": None,
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
            comments={50: [app_comment, human_mimic]},
        )
        result = self.run_gate(client)
        self.assertIsNone(result)
        self.assertIn(("issue_comments", 50), client.calls)
        self.assertIn(("branch_push_time", "review-candidate", "head-A", "example/repo"), client.calls)
        self.assertIn(("comment_editors", ("IC_app_comment_77",)), client.calls)

        bot_edited_comment = dict(
            app_comment,
            id=80,
            node_id="IC_bot_edited_comment",
            updated_at="2026-12-12T18:00:00Z",
        )
        bot_edited_client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [bot_edited_comment]},
            comment_editors={
                "IC_bot_edited_comment": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T18:00:00Z",
                }
            },
        )
        self.assertIsNone(self.run_gate(bot_edited_client))

        human_edited_comment = dict(
            app_comment,
            id=79,
            node_id="IC_human_edited_comment",
            created_at="2026-12-12T17:25:36Z",
            updated_at="2026-12-12T17:30:00Z",
        )
        edited_client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [human_edited_comment]},
            comment_editors={
                "IC_human_edited_comment": {
                    "editor": {"__typename": "User", "login": "waelhe"},
                    "last_edited_at": "2026-12-12T17:30:00Z",
                }
            },
        )
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(edited_client)

    def test_app_comment_path_rechecks_review_verdict_before_pass(self):
        """A blocking review arriving during App-comment verification must
        invalidate the earlier approval snapshot."""
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        blocking = {
            "id": 10, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T18:16:00Z",
            "body": "new blocking review",
        }
        comment = {
            "id": 77, "node_id": "IC_review_race_77", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:45:00Z",
            "updated_at": "2026-12-12T17:45:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
            comments={50: [comment]},
        )
        original_reviews = client.reviews
        candidate_review_reads = 0

        def reviews_with_late_blocker(number):
            nonlocal candidate_review_reads
            if number == 50:
                candidate_review_reads += 1
                return [approval] if candidate_review_reads == 1 else [approval, blocking]
            return original_reviews(number)

        client.reviews = reviews_with_late_blocker
        with self.assertRaisesRegex(
                gate.GateError,
                "latest CodeRabbit review changed or is no longer acceptable"):
            self.run_gate(client)
        self.assertEqual(candidate_review_reads, 2)


    def test_app_comment_declaration_is_rechecked_before_pass(self):
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        comment = {
            "id": 77, "node_id": "IC_comment_changes_77", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:45:00Z",
            "updated_at": "2026-12-12T17:45:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={}, comments={50: [comment]},
        )
        original_comments = client.issue_comments
        comment_reads = 0

        def comments_changed_after_first_read(number):
            nonlocal comment_reads
            comment_reads += 1
            if comment_reads == 1:
                return original_comments(number)
            changed = dict(
                comment,
                body=comment["body"].replace(
                    "Files selected for processing: 1",
                    "Files selected for processing: 2"),
            )
            return [changed]

        client.issue_comments = comments_changed_after_first_read
        with self.assertRaisesRegex(gate.GateError, "declared 2 files but listed 1"):
            self.run_gate(client)
        self.assertEqual(comment_reads, 3)

    def test_app_declaration_is_rechecked_after_final_review_history(self):
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        comment = {
            "id": 88, "node_id": "IC_app_edit_after_review_88",
            "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:45:00Z",
            "updated_at": "2026-12-12T17:45:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        candidate_head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": candidate_head, "shard-head-A": candidate_head,
            },
            manifests={}, comments={50: [comment]},
        )
        original_comments = client.issue_comments
        comment_reads = 0

        def comments_edited_after_final_review(number):
            nonlocal comment_reads
            comment_reads += 1
            if comment_reads < 4:
                return original_comments(number)
            client.calls.append(("issue_comments", number))
            changed = dict(
                comment,
                body=self.app_declaration_body("mb-1", 1, ["src/B.java"]),
                updated_at="2026-12-12T18:30:00Z",
            )
            client._comment_editors[comment["node_id"]] = {
                "editor": {"__typename": "Bot", "login": "coderabbitai"},
                "last_edited_at": "2026-12-12T18:30:00Z",
            }
            return [changed]

        client.issue_comments = comments_edited_after_final_review
        with self.assertRaisesRegex(
                gate.GateError,
                "CodeRabbit App declaration changed after final review-history read"):
            self.run_gate(client)
        self.assertEqual(comment_reads, 4)
        calls = client.calls
        final_review_index = max(
            i for i, call in enumerate(calls) if call == ("reviews", 50))
        final_comment_index = max(
            i for i, call in enumerate(calls) if call == ("issue_comments", 50))
        self.assertGreater(final_comment_index, final_review_index)


    def test_direct_app_declaration_rechecks_candidate_review_after_final_read(self):
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        blocker = dict(
            approval, id=10, state="CHANGES_REQUESTED",
            submitted_at="2026-12-12T18:30:00Z", body="late blocker")
        comment = {
            "id": 88, "node_id": "IC_final_app_review_race_88",
            "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:45:00Z",
            "updated_at": "2026-12-12T17:45:00Z",
            "body": self.app_declaration_body("mb-1", 1, small),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        candidate_head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: base,
                "head-A": candidate_head,
                "shard-head-A": candidate_head,
            },
            merge_bases={
                (self.trusted_base, "head-A"): "mb-1",
                (self.trusted_base, "shard-head-A"): self.trusted_base,
            },
            comments={50: [comment]},
            comment_editors={
                "IC_final_app_review_race_88": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T17:45:00Z",
                }
            },
        )
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        original_comments = client.issue_comments
        comment_reads = 0

        def stable_final_comment(number):
            nonlocal comment_reads
            result = original_comments(number)
            if number == 50:
                comment_reads += 1
            return result

        original_reviews = client.reviews

        def review_blocker_after_final_app_read(number):
            result = original_reviews(number)
            if number == 50 and comment_reads >= 6:
                return result + [blocker]
            return result

        client.issue_comments = stable_final_comment
        client.reviews = review_blocker_after_final_app_read

        with self.assertRaisesRegex(
                gate.GateError,
                "latest CodeRabbit review changed during the final App declaration read"):
            self.run_gate(client)

        self.assertGreaterEqual(comment_reads, 6)

    def test_app_comment_requires_consistent_rest_graphql_snapshot(self):
        """A REST body and GraphQL editor metadata must describe one version.

        GitHub's timestamps have one-second precision. An App edit between
        the REST and GraphQL reads can therefore change the body while leaving
        updated_at equal, or can produce two metadata snapshots whose
        timestamps differ. Neither mixed snapshot may be used for coverage.
        """
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        app_comment = {
            "id": 81, "node_id": "IC_snapshot_race_81", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:25:36Z",
            "updated_at": "2026-12-12T18:00:00Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                     "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                     + shard_review_body(small)),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        for label, snapshot in (
            ("same-second body edit", {
                "body": app_comment["body"] + "\nupdated after REST read",
                "updated_at": "2026-12-12T18:00:00Z",
            }),
            ("updatedAt mismatch", {
                "body": app_comment["body"],
                "updated_at": "2026-12-12T18:00:01Z",
            }),
        ):
            with self.subTest(label=label):
                client = self.client(
                    pulls={50: self.candidate_pull, 51: self.shard_pull},
                    reviews={50: [approval], 51: [self.shard_review]},
                    files={50: [{"filename": "src/A.java"}],
                           51: [{"filename": "src/A.java"}]},
                    trees={
                        "mb-1": base,
                        self.trusted_base: dict(
                            base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                        "head-A": head, "shard-head-A": head,
                    },
                    comments={50: [app_comment]},
                    comment_editors={"IC_snapshot_race_81": {
                        "editor": {"__typename": "Bot", "login": "coderabbitai"},
                        "last_edited_at": "2026-12-12T18:00:00Z",
                        **snapshot,
                    }},
                )
                # The drift race on the round's only (and therefore newest)
                # declaration stops the coverage decision with the specific
                # no-fallback message (CodeRabbit round on d1c7dfb0, Minor
                # finding) rather than the generic absent-declaration one.
                with self.assertRaisesRegex(
                        gate.GateError,
                        "drifted between the REST and GraphQL reads"):
                    self.run_gate(client)

    def test_unreadable_newest_declaration_blocks_older_fallback(self):
        """An unreadable NEWEST declaration must stop coverage, not fall back.

        REST can return two App declarations for one head: an older valid
        comment and the round's newer comment. When the newer comment's
        snapshot is unverifiable (GraphQL returns no metadata, or its
        body/updated_at drift from the REST read because the App edited the
        comment between the two calls), selecting the older declaration
        would pass coverage on stale evidence while the round's actual
        newest declaration — possibly the malformed one the drift hides —
        sits unread. The fail-closed rule stops the decision instead of
        falling back (CodeRabbit round on d1c7dfb0, Minor finding). Only an
        unreadable declaration OLDER than an already-verified candidate is
        safely skipped — it is superseded.
        """
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        older_valid = {
            "id": 81, "node_id": "IC_older_valid_81", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:25:36Z",
            "updated_at": "2026-12-12T17:25:36Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                     "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                     + shard_review_body(small)),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        newer_drifting = dict(
            older_valid,
            id=82, node_id="IC_newer_drift_82",
            created_at="2026-12-12T18:05:00Z",
            updated_at="2026-12-12T18:05:00Z",
        )
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        common = dict(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [older_valid, newer_drifting]},
        )
        for label, editors in (
            ("newest comment edited between the REST and GraphQL reads",
             {"IC_older_valid_81": {"editor": None, "last_edited_at": None},
              "IC_newer_drift_82": {
                  "editor": {"__typename": "Bot", "login": "coderabbitai"},
                  "last_edited_at": "2026-12-12T18:05:00Z",
                  "body": newer_drifting["body"] + "\nfixed after the REST read",
              }}),
        ):
            with self.subTest(label=label):
                client = self.client(comment_editors=editors, **common)
                with self.assertRaisesRegex(
                        gate.GateError,
                        r"drifted between the REST and GraphQL reads"):
                    self.run_gate(client)
        # GraphQL nodes(ids:) can return a null entry when one comment
        # disappears between the REST and GraphQL reads. The production client
        # now preserves that per-ID absence; the cases below and above exercise
        # fail-closed handling for a missing newest node and safe skipping of
        # a missing older node. Request errors, malformed arrays, and mismatched
        # non-null nodes remain fail-closed in the GraphQL client unit tests.

        # A null node for the newest declaration must block fallback because
        # no newer declaration has yet been verified.
        missing_newest = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [older_valid, newer_drifting]},
            comment_editors={
                "IC_older_valid_81": {"editor": None, "last_edited_at": None},
                "IC_newer_drift_82": None,
            },
        )
        with self.assertRaisesRegex(gate.GateError, "could not be read through GraphQL"):
            self.run_gate(missing_newest)

        # A vanished older declaration is safe to skip once the newer
        # declaration has been positively verified and strictly ordered later.
        missing_older = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [older_valid, newer_drifting]},
            comment_editors={
                "IC_older_valid_81": None,
                "IC_newer_drift_82": {"editor": None, "last_edited_at": None},
            },
        )
        self.assertIsNone(self.run_gate(missing_older))

        with self.subTest(label="GraphQL timestamp reveals a newer unseen update"):
            surviving_newer = dict(
                newer_drifting,
                id=83, node_id="IC_newer_valid_83",
            )
            unreadable_older = dict(older_valid)
            drift_client = self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [approval], 51: [self.shard_review]},
                files={50: [{"filename": "src/A.java"}],
                       51: [{"filename": "src/A.java"}]},
                trees={
                    "mb-1": base,
                    self.trusted_base: dict(
                        base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                    "head-A": head, "shard-head-A": head,
                },
                comments={50: [unreadable_older, surviving_newer]},
                comment_editors={
                    "IC_newer_valid_83": {"editor": None, "last_edited_at": None},
                    "IC_older_valid_81": {
                        "editor": {"__typename": "Bot", "login": "coderabbitai"},
                        "last_edited_at": "2026-12-12T18:06:00Z",
                        "updated_at": "2026-12-12T18:06:00Z",
                        "body": unreadable_older["body"] + "\nupdated after the REST read",
                    },
                },
            )
            with self.assertRaisesRegex(
                    gate.GateError,
                    "not strictly older"):
                self.run_gate(drift_client)

        # Control: with BOTH snapshots consistent the older valid
        # declaration still cannot pass — the newest comment verifies and
        # the total order selects it; its block parses to the same file, so
        # coverage passes only through the NEWEST evidence, never a
        # fallback below an unreadable one.
        both_valid_client = self.client(
            comment_editors={
                "IC_older_valid_81": {"editor": None, "last_edited_at": None},
                "IC_newer_drift_82": {"editor": None, "last_edited_at": None},
            },
            **common,
        )
        self.assertIsNone(self.run_gate(both_valid_client))

    def test_skipped_unreadable_declaration_cannot_hide_a_tie(self):
        """A skipped unreadable declaration must be provably older, never tied.

        When a declaration has already verified and survived, an unreadable
        entry OLDER in the total order is skipped as superseded — but only
        when its trusted REST updated_at is strictly older than the chosen
        candidate's effective second. A same-second unreadable entry could
        be the round's real newest declaration (the higher comment id inside
        that second), and the final tie-check never sees skipped entries, so
        the skip would hide the tie and let coverage pass on a possibly
        superseded declaration. The round is rejected instead (CodeRabbit
        round on 7a7493c8, Minor finding).
        """
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        def app_comment(cid, created, updated):
            return {
                "id": cid, "node_id": f"IC_tie_{cid}", "user": {"login": gate.BOT},
                "created_at": created, "updated_at": updated,
                "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                         "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                         + shard_review_body(small)),
                "performed_via_github_app": {"slug": "coderabbitai"},
            }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}

        def build(comments, editors):
            return self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [approval], 51: [self.shard_review]},
                files={50: [{"filename": "src/A.java"}],
                       51: [{"filename": "src/A.java"}]},
                trees={
                    "mb-1": base,
                    self.trusted_base: dict(
                        base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                    "head-A": head, "shard-head-A": head,
                },
                comments={50: comments},
                comment_editors=editors,
            )

        # Tie shape: the surviving candidate (id 81) and the unreadable
        # skipped entry (id 80) share the effective second 17:25:36 — the
        # skip cannot prove the unreadable one older, so the round fails.
        with self.subTest(label="unreadable skipped entry ties the chosen candidate's second"):
            surviving = app_comment(81, "2026-12-12T17:25:36Z", "2026-12-12T17:25:36Z")
            unreadable_tie = app_comment(80, "2026-12-12T17:25:36Z", "2026-12-12T17:25:36Z")
            client = build(
                [surviving, unreadable_tie],
                {
                    f"IC_tie_81": {"editor": None, "last_edited_at": None},
                    f"IC_tie_80": {
                        "editor": {"__typename": "Bot", "login": "coderabbitai"},
                        "last_edited_at": "2026-12-12T17:25:36Z",
                        "body": unreadable_tie["body"] + "\nfixed after the REST read",
                    },
                },
            )
            with self.assertRaisesRegex(
                    gate.GateError,
                    "not strictly older"):
                self.run_gate(client)

        # Provably-older shape: the surviving candidate is the newer comment
        # (18:05:00) and the unreadable skipped entry is strictly older
        # (17:25:36) on the trusted clock — the skip is safe and coverage
        # passes through the verified candidate.
        with self.subTest(label="unreadable skipped entry provably older than the candidate"):
            surviving_newer = app_comment(82, "2026-12-12T18:05:00Z", "2026-12-12T18:05:00Z")
            unreadable_older = app_comment(81, "2026-12-12T17:25:36Z", "2026-12-12T17:25:36Z")
            client = build(
                [surviving_newer, unreadable_older],
                {
                    f"IC_tie_82": {"editor": None, "last_edited_at": None},
                    f"IC_tie_81": {
                        "editor": {"__typename": "Bot", "login": "coderabbitai"},
                        "last_edited_at": "2026-12-12T17:25:36Z",
                        "body": unreadable_older["body"] + "\nfixed after the REST read",
                    },
                },
            )
            self.assertIsNone(self.run_gate(client))

    def test_app_comment_declaration_fails_closed_without_exact_push_activity(self):
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        app_comment = {
            "id": 77, "node_id": "IC_no_activity_77", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:25:36Z",
            "updated_at": "2026-12-12T17:25:36Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                     "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                     + shard_review_body(small)),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [app_comment]},
            push_times={("review-candidate", "head-A"): None},
        )
        with self.assertRaisesRegex(gate.GateError, "no server timestamp for exact candidate branch"):
            self.run_gate(client)

        # Control: the identical, current-head declaration is accepted when
        # GitHub supplies the exact branch-activity lower bound.
        valid_activity_client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            comments={50: [app_comment]},
            push_times={("review-candidate", "head-A"): "2026-12-12T10:00:00Z"},
        )
        self.assertIsNone(self.run_gate(valid_activity_client))

    def test_previous_head_declaration_comment_rejected(self):
        """CodeRabbit review on #868, adopted: a bot declaration comment from
        a PREVIOUS head must not count for the current head even if the file
        names match. GitHub push activity establishes the lower time bound,
        but the App review-range metadata must also end at the exact current
        head SHA; changing only updated_at cannot rebind an old review."""
        small = ["src/A.java", "src/B.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        stale_round_comment = {
            "id": 76, "node_id": "IC_stale_round_76", "user": {"login": gate.BOT},
            "created_at": "2026-12-11T09:00:00Z",
            "updated_at": "2026-12-11T09:00:30Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"                     "Reviewing files that changed from the base of the PR and between base-A and head-OLD.\n"

                     "<details><summary><strong>Files selected for processing: 2</strong></summary>\n"
                     "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n* " + BT2 + "src/B.java" + BT2 +
                     "\n</dd></dl></details>"),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        reused_and_updated_comment = {
            "id": 77, "node_id": "IC_reused_round_77", "user": {"login": gate.BOT},
            "created_at": "2026-12-11T09:00:00Z",
            "updated_at": "2026-12-12T17:30:00Z",
            "body": stale_round_comment["body"],
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        trees = {
            "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
            "head-A": head, "shard-head-A": head,
        }
        files = {50: [{"filename": path} for path in small],
                 51: [{"filename": path} for path in small]}
        # head-A pushed at 17:24:53Z (measured #867 shape)
        def make_client(comments, comment_editors=None):
            client = self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [approval], 51: [self.shard_review]},
                files=files, trees=trees, manifests={}, comments={50: comments},
                comment_editors=comment_editors or {})
            client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:24:53Z"
            return client
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client([stale_round_comment]))
        # Updating an old review summary does not rebind its old head metadata.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client([reused_and_updated_comment]))
        # A fresh comment created after the exact push still cannot bind a
        # declaration whose review-range end SHA names the previous head.
        fresh_old_head_comment = dict(
            reused_and_updated_comment,
            id=79,
            node_id="IC_fresh_old_head_79",
            created_at="2026-12-12T17:25:00Z",
            updated_at="2026-12-12T17:30:00Z",
            body=("<!-- coderabbit-ai-generated:v1 -->\\n"
                  "Reviewing files that changed from the base of the PR and between mb-1 and head-OLD.\\n"
                  + shard_review_body(small)),
        )
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(
                [fresh_old_head_comment],
                {"IC_fresh_old_head_79": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T17:30:00Z",
                }},
            ))
        # A genuinely new comment, created after the exact branch push, can
        # supply the current-head declaration after a subsequent bot edit.
        fresh_updated_comment = dict(
            reused_and_updated_comment,
            id=78,
            node_id="IC_fresh_round_78",
            created_at="2026-12-12T17:25:00Z",
            body=("<!-- coderabbit-ai-generated:v1 -->\\n"
                  "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\\n"
                  + shard_review_body(small)),
        )
        self.assertIsNone(self.run_gate(make_client(
            [fresh_updated_comment],
            {"IC_fresh_round_78": {
                "editor": {"__typename": "Bot", "login": "coderabbitai"},
                "last_edited_at": "2026-12-12T17:30:00Z",
            }},
        )))

    def test_comment_declaration_predating_changes_requested_rejected(self):
        """CodeRabbit round on #868, Minor finding, adopted: the comment
        declaration must not predate the newest CHANGES_REQUESTED/DISMISSED
        review on the head — the documented PR #842 decision extends to
        comment declarations. The full-review round on e4b29b24 (Major
        finding) tightened the same rule: an EDITED comment born before the
        blocking review cannot prove its same-head block is fresh (no
        GitHub field timestamps an individual block inside a reused body),
        so only a comment CREATED after the blocking review — or one whose
        whole comment timeline never crossed a blocking review — is this
        round's fresh declaration. One updated after the newest review
        describes a later, unfinished round and is rejected."""
        small = ["src/A.java"]
        blocking = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T17:40:00Z",
            "body": "changes",
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }
        decl = ("<details><summary><strong>Files selected for processing: 1</strong></summary>\n"
                "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>")
        def bot_comment(created, updated):
            return {"id": 77, "node_id": "IC_blocking_round_77",
                    "user": {"login": gate.BOT},
                    "created_at": created, "updated_at": updated,
                    "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                             + "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                             + decl),
                    "performed_via_github_app": {"slug": "coderabbitai"}}
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        trees = {"mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                 "head-A": head, "shard-head-A": head}
        files = {50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]}
        def make_client(comment):
            comment_editors = {}
            if comment.get("updated_at") != comment.get("created_at"):
                comment_editors["IC_blocking_round_77"] = {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": comment.get("updated_at"),
                }
            client = self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [blocking, approval], 51: [self.shard_review]},
                files=files, trees=trees, manifests={}, comments={50: [comment]},
                comment_editors=comment_editors)
            client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
            return client
        # A: comment predates the blocking review → rejected (PR-842 decision)
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(bot_comment("2026-12-12T17:39:00Z", "2026-12-12T17:39:00Z")))
        # B (Major e4b29b24 rule): comment BORN before the blocking review and
        # edited after it → the edit cannot prove the same-head block is fresh;
        # rejected fail-closed instead of resurrecting the pre-blocking block.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(bot_comment("2026-12-12T17:39:00Z", "2026-12-12T17:50:00Z")))
        # C: comment CREATED after the blocking review (edited or not) is this
        # round's fresh declaration → accepted.
        self.assertIsNone(self.run_gate(make_client(bot_comment("2026-12-12T17:41:00Z", "2026-12-12T17:50:00Z"))))
        # D: a bot edit after the latest formal review is an unreviewed
        # declaration mutation; without per-block edit history, fail closed.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(bot_comment(
                "2026-12-12T17:41:00Z", "2026-12-12T18:16:30Z")))

        # E: the edited declaration becomes eligible only after a new formal
        # review on this exact head follows the edit.
        reviewed_after_edit = make_client(bot_comment(
            "2026-12-12T17:41:00Z", "2026-12-12T18:16:30Z"))
        reviewed_after_edit._reviews[50].append({
            "id": 10, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:17:00Z", "body": "",
        })
        self.assertIsNone(self.run_gate(reviewed_after_edit))

        # F: the App edit and formal approval can share one timestamp second.
        # At second-level precision their order is unknowable, so equality
        # must be rejected just like an edit strictly after the review.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(bot_comment(
                "2026-12-12T17:41:00Z", "2026-12-12T18:15:00Z")))

    def test_stale_block_no_longer_aborts_before_valid_comment(self):
        """CodeRabbit full-review round on 21f7d85b, Major finding, adopted:
        an OLD same-head block whose start no longer matches the derived
        baseline used to raise from inside the pre-filter loop (via
        processed_files_for_head's need()) and abort the whole fallback
        before the NEWER valid comment was ever evaluated. The pre-filter
        must only select the head-bound block; the baseline check runs
        last, on the one newest surviving candidate."""
        small = ["src/A.java"]
        blocking = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T17:40:00Z",
            "body": "changes",
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }
        # OLD comment: created after the exact head push and blocking review, so it
        # survives chronology/editor filtering, but its range start is stale.
        old_comment = {
            "id": 76, "node_id": "IC_old_block_76", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:42:00Z", "updated_at": "2026-12-12T17:42:00Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                     "Reviewing files that changed from the base of the PR and between old-base and head-A.\n"
                     "<details><summary><strong>Files selected for processing: 1</strong></summary>\n"
                     "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>"),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        # NEW valid comment: same head, range starts at the CURRENT derived
        # baseline (mb-1 after the blocking review), and — per the Major
        # e4b29b24 rule — CREATED after the blocking review, so its
        # same-head block is fresh by construction.
        new_comment = {
            "id": 77, "node_id": "IC_new_block_77", "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:41:00Z", "updated_at": "2026-12-12T17:50:00Z",
            "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                     "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                     "<details><summary><strong>Files selected for processing: 1</strong></summary>\n"
                     "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>"),
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        trees = {"mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                 "head-A": head, "shard-head-A": head}
        files = {50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [blocking, approval], 51: [self.shard_review]},
            files=files, trees=trees, manifests={},
            comments={50: [old_comment, new_comment]},
            comment_editors={"IC_new_block_77": {
                "editor": {"__typename": "Bot", "login": "coderabbitai"},
                "last_edited_at": "2026-12-12T17:50:00Z",
            }})
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        # Before the fix: GateError("expected the trusted review baseline") was
        # raised from the pre-filter loop on the OLD comment. Now: PASS.
        self.assertIsNone(self.run_gate(client))
    def client_with_ordered_app_comment_rounds(self, older_body, newer_body):
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }

        def app_comment(comment_id, node_id, timestamp, body):
            return {
                "id": comment_id, "node_id": node_id, "user": {"login": gate.BOT},
                "created_at": timestamp, "updated_at": timestamp, "body": body,
                "performed_via_github_app": {"slug": "coderabbitai"},
            }

        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull},
            reviews={50: [approval]},
            files={50: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head,
            },
            manifests={},
            comments={50: [
                app_comment(76, "IC_old_valid_76", "2026-12-12T17:45:00Z", older_body),
                app_comment(77, "IC_new_candidate_77", "2026-12-12T17:50:00Z", newer_body),
            ]},
        )
        # Both declarations are after the exact head push and before the
        # latest APPROVED review, so both survive the freshness/editor filters.
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        return client

    def app_declaration_body(self, range_start, declared_count, paths):
        lines = "\n".join("* " + BT2 + path + BT2 for path in paths)
        return (
            "<!-- coderabbit-ai-generated:v1 -->\n"
            "Reviewing files that changed from the base of the PR and between "
            + range_start + " and head-A.\n"
            "<details><summary><strong>Files selected for processing: "
            + str(declared_count) + "</strong></summary>\n<dl><dd><br>\n"
            + lines + "\n</dd></dl></details>"
        )

    def test_newest_app_declaration_with_wrong_range_does_not_fall_back(self):
        older_valid = self.app_declaration_body("mb-1", 1, ["src/A.java"])
        newer_wrong_range = self.app_declaration_body("wrong-base", 1, ["src/A.java"])
        client = self.client_with_ordered_app_comment_rounds(older_valid, newer_wrong_range)

        with self.assertRaisesRegex(gate.GateError, "starts at .* expected the trusted review baseline"):
            self.run_gate(client)

    def test_newest_app_declaration_with_malformed_file_list_does_not_fall_back(self):
        older_valid = self.app_declaration_body("mb-1", 1, ["src/A.java"])
        newer_malformed = self.app_declaration_body("mb-1", 2, ["src/A.java"])
        client = self.client_with_ordered_app_comment_rounds(older_valid, newer_malformed)

        with self.assertRaisesRegex(gate.GateError, "declared 2 files but listed 1"):
            self.run_gate(client)

    def test_app_comment_created_in_newest_review_second_is_filtered_before_graphql(self):
        body = self.app_declaration_body("mb-1", 1, ["src/A.java"])
        client = self.client_with_ordered_app_comment_rounds(body, body)
        older, same_second = client._comments[50]
        same_second["created_at"] = "2026-12-12T18:15:00Z"
        same_second["updated_at"] = "2026-12-12T18:15:00Z"
        client._comment_editors["IC_new_candidate_77"] = {
            "editor": {"__typename": "Bot", "login": "coderabbitai"},
            "last_edited_at": "2026-12-12T18:15:00Z",
            "body": same_second["body"] + "\\nraced GraphQL snapshot",
            "updated_at": same_second["updated_at"],
        }

        self.assertIsNone(self.run_gate(client))
        self.assertIn(("comment_editors", ("IC_old_valid_76",)), client.calls)
        self.assertNotIn(("comment_editors", (
            "IC_old_valid_76", "IC_new_candidate_77")), client.calls)

    def test_declaration_tie_with_blocking_review_rejected(self):
        """CodeRabbit full-review round on 21f7d85b, Minor finding, adopted:
        a declaration whose effective timestamp EQUALS the newest blocking
        review's second carries no ordering evidence — the pre-blocking
        declaration can land in the same second. The comparison must be
        strictly greater; a genuinely later declaration (greater second)
        stays acceptable."""
        small = ["src/A.java"]
        blocking = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T17:40:00Z",
            "body": "changes",
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }
        decl = ("<details><summary><strong>Files selected for processing: 1</strong></summary>\n"
                "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>")
        def bot_comment(created, updated=None):
            updated = created if updated is None else updated
            return {"id": 77, "node_id": "IC_tie_77", "user": {"login": gate.BOT},
                    "created_at": created, "updated_at": updated,
                    "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                             "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                             + decl),
                    "performed_via_github_app": {"slug": "coderabbitai"}}
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        trees = {"mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                 "head-A": head, "shard-head-A": head}
        files = {50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]}
        def make_client(created, updated=None):
            comment = bot_comment(created, updated)
            editors = {}
            if comment["updated_at"] != comment["created_at"]:
                editors["IC_tie_77"] = {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": comment["updated_at"],
                }
            client = self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [blocking, approval], 51: [self.shard_review]},
                files=files, trees=trees, manifests={}, comments={50: [comment]},
                comment_editors=editors)
            client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
            return client
        # An untouched comment created in the exact blocking-review second
        # has no ordering evidence and must be rejected.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client("2026-12-12T17:40:00Z"))
        # An untouched comment created in the very next second is acceptable.
        self.assertIsNone(self.run_gate(make_client("2026-12-12T17:40:01Z")))


    def test_edited_comment_born_before_blocking_not_resurrected(self):
        """CodeRabbit full-review round on e4b29b24, Major finding, adopted:
        freshness is proven for the BLOCK, not the reused comment. An edited
        comment BORN before the newest blocking review cannot prove its
        same-head block is fresh — lastEditedAt timestamps the comment's
        latest edit, and no GitHub field timestamps an individual block
        inside a reused body. Fail closed in exactly that shape; a comment
        CREATED after the blocking review stays acceptable."""
        small = ["src/A.java"]
        blocking = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T17:40:00Z",
            "body": "changes",
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }
        decl = ("<details><summary><strong>Files selected for processing: 1</strong></summary>\n"
                "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>")
        def bot_comment(created):
            return {"id": 78, "node_id": "IC_major_78", "user": {"login": gate.BOT},
                    "created_at": created, "updated_at": "2026-12-12T17:50:00Z",
                    "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                             "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                             + decl),
                    "performed_via_github_app": {"slug": "coderabbitai"}}
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        trees = {"mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                 "head-A": head, "shard-head-A": head}
        files = {50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]}
        def make_client(comment):
            client = self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [blocking, approval], 51: [self.shard_review]},
                files=files, trees=trees, manifests={}, comments={50: [comment]},
                comment_editors={"IC_major_78": {
                    "editor": {"__typename": "Bot", "login": "coderabbitai"},
                    "last_edited_at": "2026-12-12T17:50:00Z",
                }})
            client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
            return client
        # The exploit shape: comment born BEFORE the blocking review, edited
        # after it, carrying a same-head block whose start matches the
        # merge-base the verifier itself demands after a same-head blocker
        # — accepted before the fix, must now fail closed.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(bot_comment("2026-12-12T17:39:00Z")))
        # Creation in the same timestamp second as the blocker is also
        # ambiguous. A later App edit cannot prove that the declaration block
        # itself was created after the blocker.
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(make_client(bot_comment("2026-12-12T17:40:00Z")))
        # The legitimate shape: comment CREATED after the blocking review
        # (edited only for formatting) — fresh by construction.
        self.assertIsNone(self.run_gate(make_client(bot_comment("2026-12-12T17:41:00Z"))))

    def test_pre_blocking_app_comment_is_filtered_before_editor_lookup(self):
        """An old App declaration that can never qualify must not poison the
        GraphQL lookup for the newer valid declaration if the old node vanished."""
        small = ["src/A.java"]
        blocking = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-12-12T17:40:00Z",
            "body": "changes",
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }
        def app_comment(cid, node, created, updated):
            return {
                "id": cid, "node_id": node, "user": {"login": gate.BOT},
                "created_at": created, "updated_at": updated,
                "body": self.app_declaration_body("mb-1", 1, small),
                "performed_via_github_app": {"slug": "coderabbitai"},
            }
        old = app_comment(
            76, "IC_pre_blocking", "2026-12-12T17:39:00Z",
            "2026-12-12T17:39:00Z")
        current = app_comment(
            77, "IC_current_after_blocking", "2026-12-12T17:41:00Z",
            "2026-12-12T17:50:00Z")
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [blocking, approval], 51: [self.shard_review]},
            files={50: [{"filename": "src/A.java"}],
                   51: [{"filename": "src/A.java"}]},
            trees={
                "mb-1": base,
                self.trusted_base: dict(
                    base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
            comments={50: [old, current]},
            comment_editors={"IC_current_after_blocking": {
                "editor": {"__typename": "Bot", "login": "coderabbitai"},
                "last_edited_at": "2026-12-12T17:50:00Z",
            }},
        )
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        self.assertIsNone(self.run_gate(client))
        self.assertIn(
            ("comment_editors", ("IC_current_after_blocking",)), client.calls)
        self.assertNotIn(
            ("comment_editors", ("IC_pre_blocking", "IC_current_after_blocking")),
            client.calls)


    def test_reused_app_comment_created_before_current_push_is_rejected_even_after_bot_edit(self):
        """A comment-wide edit timestamp cannot prove that its head-bound
        declaration block was rewritten, so a pre-push comment is ineligible."""
        body = self.app_declaration_body("mb-1", 1, ["src/A.java"])
        client = self.client_with_ordered_app_comment_rounds(body, body)
        old = client._comments[50][0]
        old["created_at"] = "2026-12-12T17:30:00Z"
        old["updated_at"] = "2026-12-12T17:50:00Z"
        client._comments[50] = [old]
        client._comment_editors["IC_old_valid_76"] = {
            "editor": {"__typename": "Bot", "login": "coderabbitai"},
            "last_edited_at": "2026-12-12T17:50:00Z",
        }
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(client)
        self.assertNotIn(("comment_editors", ("IC_old_valid_76",)), client.calls)

    def test_untouched_app_comment_created_before_current_push_is_still_rejected(self):
        body = self.app_declaration_body("mb-1", 1, ["src/A.java"])
        client = self.client_with_ordered_app_comment_rounds(body, body)
        old = client._comments[50][0]
        old["created_at"] = "2026-12-12T17:30:00Z"
        old["updated_at"] = "2026-12-12T17:30:00Z"
        client._comments[50] = [old]
        client._comment_editors["IC_old_valid_76"] = {
            "editor": None,
            "last_edited_at": None,
        }
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(client)
        self.assertNotIn(("comment_editors", ("IC_old_valid_76",)), client.calls)

    def test_newer_code_rabbit_comment_with_missing_last_edited_at_blocks_older_fallback(self):
        """A CodeRabbit editor with lastEditedAt=null is contradictory edit
        evidence when the comment is not demonstrably untouched. It must not
        silently fall back to an older declaration that happens to be valid."""
        body = self.app_declaration_body("mb-1", 1, ["src/A.java"])
        client = self.client_with_ordered_app_comment_rounds(body, body)
        client._comment_editors["IC_new_candidate_77"] = {
            "editor": {"__typename": "Bot", "login": "coderabbitai"},
            "last_edited_at": None,
        }
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        with self.assertRaisesRegex(gate.GateError, "cannot order"):
            self.run_gate(client)

    def test_effective_tie_between_candidates_fails_closed(self):
        """CodeRabbit full-review round on e4b29b24, Minor finding, adopted:
        an effective-second TIE between two surviving declaration candidates
        carries no ordering evidence — resolving it by comment id could
        select the older-typed candidate and skip parsing the actually-newer
        malformed one. The tie fails closed, mirroring the tie rule that
        governs blocking reviews."""
        small = ["src/A.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:00Z", "body": "",
        }
        decl = ("<details><summary><strong>Files selected for processing: 1</strong></summary>\n"
                "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n</dd></dl></details>")
        def bot_comment(cid, node):
            return {"id": cid, "node_id": node, "user": {"login": gate.BOT},
                    "created_at": "2026-12-12T17:45:00Z", "updated_at": "2026-12-12T17:45:00Z",
                    "body": ("<!-- coderabbit-ai-generated:v1 -->\n"
                             "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
                             + decl),
                    "performed_via_github_app": {"slug": "coderabbitai"}}
        base = {"src/A.java": ("src/A.java-base", "100644", "blob")}
        head = {"src/A.java": ("src/A.java-head", "100644", "blob")}
        trees = {"mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                 "head-A": head, "shard-head-A": head}
        files = {50: [{"filename": "src/A.java"}], 51: [{"filename": "src/A.java"}]}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [approval], 51: [self.shard_review]},
            files=files, trees=trees, manifests={},
            comments={50: [bot_comment(76, "IC_tie_a_76"), bot_comment(77, "IC_tie_b_77")]},
            comment_editors={})
        client._push_times[("review-candidate", "head-A")] = "2026-12-12T17:38:00Z"
        with self.assertRaisesRegex(gate.GateError, "share the same effective second"):
            self.run_gate(client)

    def test_human_comment_mimicking_declaration_still_fails(self):
        """The accepted App declaration is the positive control. Each negative
        case changes exactly one identity dimension, proving that a human
        author or a different publisher cannot borrow the valid file list."""
        small = ["src/A.java", "src/B.java"]
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-12-12T18:15:13Z", "body": "",
        }
        body = (
            "<!-- coderabbit-ai-generated:v1 -->\n"
            "Reviewing files that changed from the base of the PR and between mb-1 and head-A.\n"
            "<details><summary><strong>Files selected for processing: 2</strong></summary>\n"
            "<dl><dd><br>\n* " + BT2 + "src/A.java" + BT2 + "\n* "
            + BT2 + "src/B.java" + BT2 + "\n</dd></dl></details>"
        )
        valid_app_comment = {
            "id": 78, "node_id": "IC_valid_app_comment",
            "user": {"login": gate.BOT},
            "created_at": "2026-12-12T17:45:00Z",
            "updated_at": "2026-12-12T17:45:00Z",
            "body": body,
            "performed_via_github_app": {"slug": "coderabbitai"},
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}

        def client_for(comment):
            return self.client(
                pulls={50: self.candidate_pull, 51: self.shard_pull},
                reviews={50: [approval], 51: [self.shard_review]},
                files={50: [{"filename": path} for path in small],
                       51: [{"filename": path} for path in small]},
                trees={
                    "mb-1": base,
                    self.trusted_base: dict(
                        base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                    "head-A": head, "shard-head-A": head,
                },
                manifests={},
                comments={50: [comment]},
            )

        # A fully valid declaration must pass before identity is varied.
        self.assertIsNone(self.run_gate(client_for(valid_app_comment)))

        human_author = dict(
            valid_app_comment, id=79, node_id="IC_human_author",
            user={"login": "waelhe"})
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(client_for(human_author))

        other_publisher = dict(
            valid_app_comment, id=80, node_id="IC_other_publisher",
            performed_via_github_app={"slug": "another-app"})
        with self.assertRaisesRegex(gate.GateError, "declares its processed-file list"):
            self.run_gate(client_for(other_publisher))


    def test_declaration_on_another_head_is_not_evidence(self):
        small = ["src/A.java", "src/B.java"]
        stale = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-OLD",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [stale], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(gate.GateError, "no CodeRabbit review on current candidate head"):
            self.run_gate(client)

    def test_changes_requested_declaration_is_not_coverage_evidence(self):
        small = ["src/A.java", "src/B.java"]
        blocking = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [blocking], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        # rounds 10-11: the newest-state GOOD_STATES gate fires first with
        # its own message (the declaring_review selection would have
        # rejected this review too — the newest-state check names the
        # cause precisely).
        with self.assertRaisesRegex(gate.GateError, "the zero-findings policy requires an APPROVED verdict"):
            self.run_gate(client)

    def test_malformed_declaration_never_falls_back_to_an_older_review(self):
        small = ["src/A.java", "src/B.java"]
        older = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        # same head and an acceptable state, but the declared count disagrees
        # with the listed paths: this must raise instead of silently reusing
        # the older (complete) declaration.
        malformed = {
            "id": 10, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:05:00Z",
            "body": shard_review_body(small).replace("processing: 2", "processing: 3"),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [older, malformed], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(gate.GateError, "declared 3 files but listed 2"):
            self.run_gate(client)

    def test_unparseable_count_on_newest_review_never_falls_back(self):
        # the declaration header is detected WITHOUT requiring a numeric
        # count: a newest COMMENTED review whose header carries an
        # unparseable count (CodeRabbit once rendered "unknown") is a
        # malformed declaration — processed_files must fail closed on it
        # instead of the gate silently reusing an older valid declaration
        # on the same head.
        small = ["src/A.java", "src/B.java"]
        older = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        unparseable = {
            "id": 11, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:07:00Z",
            "body": shard_review_body(small).replace("processing: 2", "processing: unknown"),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [older, unparseable], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(gate.GateError, "omitted its explicit processed-file list"):
            self.run_gate(client)

    def test_newest_declaration_wins_over_an_older_declaration(self):
        small = ["src/A.java", "src/B.java"]
        older = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        # the newest declaration covers only one path: if the older (complete)
        # declaration were used, the gate would wrongly pass.
        newest = {
            "id": 10, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:05:00Z",
            "body": shard_review_body(small[:1]),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [older, newest], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        # an incomplete newest declaration routes the verdict to the manifest
        # path, which fails closed here: the older complete declaration was
        # never consulted.
        with self.assertRaisesRegex(gate.GateError, "manifest path is not a file"):
            self.run_gate(client)

    def test_newest_changes_requested_rejects_an_older_declaration(self):
        # CodeRabbit round 10 (2026-11-17, review 5939887782): a complete
        # older declaration followed by a NEWER CHANGES_REQUESTED review on
        # the same head is NOT coverage evidence — the newest review's state
        # gates the declaration before it is accepted. The declaring_review
        # selection alone would have accepted the older COMMENTED declaration
        # (a good state with a complete body); the newest state check is what
        # rejects the pair while changes are requested on the head.
        small = ["src/A.java", "src/B.java"]
        declaring = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        blocking = {
            "id": 12, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-10-31T19:05:00Z",
            "body": shard_review_body(small),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [declaring, blocking], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(
                gate.GateError,
                "the zero-findings policy requires an APPROVED verdict"):
            self.run_gate(client)

    def test_newest_dismissed_rejects_an_older_declaration(self):
        # CodeRabbit round 11 (the assertive full review, 2026-11-17T16:45Z):
        # the round-10 exclusion-only check (newest != CHANGES_REQUESTED)
        # left DISMISSED through — a newest DISMISSED review over an older
        # complete declaration would have passed, contradicting the gate
        # workflow's own verdict model (CHANGES_REQUESTED and DISMISSED
        # fail; APPROVED and COMMENTED pass). The GOOD_STATES membership
        # gate is the workflow model verbatim; this test pins the DISMISSED
        # member the exclusion-only check missed.
        small = ["src/A.java", "src/B.java"]
        declaring = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        dismissed = {
            "id": 13, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "DISMISSED", "submitted_at": "2026-10-31T19:06:00Z",
            "body": "",
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [declaring, dismissed], 51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(
                gate.GateError,
                "the zero-findings policy requires an APPROVED verdict"):
            self.run_gate(client)

    def test_submitted_at_tie_resolves_to_the_later_declaration(self):
        # CodeRabbit round 12 (2026-11-17T17:46Z, inline 4603504886): two
        # COMMENTED declaring reviews carrying the SAME submitted_at — an
        # older complete declaration followed by a newer malformed one
        # (declares 3, lists 2) — then a later empty approval. Python's
        # stable sort with reverse=True preserves the original order among
        # equal keys, so without the response-position tiebreaker the OLDER
        # complete declaration wins and the gate PASSes over the newer
        # malformed one. The later position in the response is the newer
        # submission: the malformed declaration must raise, while the
        # complete-declaration-then-empty-approval pair keeps passing.
        small = ["src/A.java", "src/B.java"]
        older_complete = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        newer_malformed = {
            "id": 14, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small).replace("processing: 2", "processing: 3"),
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:07Z", "body": "",
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [older_complete, newer_malformed, approval],
                     51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(gate.GateError, "declared 3 files but listed 2"):
            self.run_gate(client)

    def test_submitted_at_tie_in_verdict_selector_resolves_to_the_later_blocking_review(self):
        # CodeRabbit round 13 (2026-11-17, assertive full review on head
        # 445dc368): the VERDICT selector (latest_review) shared the same
        # submitted_at tie flaw declaring_review carried in round 12 —
        # max() is stable and returns the FIRST maximal element, so a tie
        # between an earlier APPROVED (position 1) and a later
        # CHANGES_REQUESTED (position 2) on the same head read the APPROVED
        # as "newest" and accepted coverage over the chronologically newer
        # blocking review. The later response position is the newer
        # submission: the blocking review must decide the verdict, while
        # the unchanged complete-declaration-then-EMPTY-approval pair keeps
        # passing (the declaring pair measured on #819/#820).
        small = ["src/A.java", "src/B.java"]
        declaring = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:07Z",
            "body": "",
        }
        blocking = {
            "id": 15, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "CHANGES_REQUESTED", "submitted_at": "2026-10-31T19:00:07Z",
            "body": shard_review_body(small),
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [declaring, approval, blocking],
                     51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(
                gate.GateError,
                "the zero-findings policy requires an APPROVED verdict"):
            self.run_gate(client)

    def test_submitted_at_tie_in_verdict_selector_dismissed_also_blocks(self):
        # Round 13's second requested pin: the same tie in the verdict
        # selector with a later DISMISSED review — the round-11 GOOD_STATES
        # membership gate must read the DISMISSED (later position), not the
        # earlier APPROVED, so the pair fails closed exactly as the
        # non-tied DISMISSED case does (test_newest_dismissed_rejects_an_
        # older_declaration).
        small = ["src/A.java", "src/B.java"]
        declaring = {
            "id": 8, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "COMMENTED", "submitted_at": "2026-10-31T19:00:00Z",
            "body": shard_review_body(small),
        }
        approval = {
            "id": 9, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "APPROVED", "submitted_at": "2026-10-31T19:00:07Z",
            "body": "",
        }
        dismissed = {
            "id": 16, "user": {"login": gate.BOT}, "commit_id": "head-A",
            "state": "DISMISSED", "submitted_at": "2026-10-31T19:00:07Z",
            "body": "",
        }
        base = {path: (path + "-base", "100644", "blob") for path in small}
        head = {path: (path + "-head", "100644", "blob") for path in small}
        client = self.client(
            pulls={50: self.candidate_pull, 51: self.shard_pull},
            reviews={50: [declaring, approval, dismissed],
                     51: [self.shard_review]},
            files={50: [{"filename": path} for path in small],
                   51: [{"filename": path} for path in small]},
            trees={
                "mb-1": base, self.trusted_base: dict(base, **{".github/workflows/coderabbit-gate.yml": ("gate-blob", "100644", "blob")}),
                "head-A": head, "shard-head-A": head,
            },
            manifests={},
        )
        with self.assertRaisesRegex(
                gate.GateError,
                "the zero-findings policy requires an APPROVED verdict"):
            self.run_gate(client)


class GateWorkflowTests(unittest.TestCase):
    def test_trusted_gate_breaks_equal_timestamps_by_later_api_position(self):
        workflow = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "coderabbit-gate.yml"
        source = workflow.read_text(encoding="utf-8")
        selector = 'latest = max(enumerate(reviews), key=lambda pair: (pair[1]["submitted_at"], pair[0]))[1] if reviews else None'
        self.assertIn(selector, source)
        self.assertNotIn('latest = max(reviews, key=lambda r: r["submitted_at"]) if reviews else None', source)

        earlier = {"id": 1, "state": "APPROVED", "submitted_at": "2026-11-18T10:00:00Z"}
        later = {"id": 2, "state": "CHANGES_REQUESTED", "submitted_at": "2026-11-18T10:00:00Z"}
        selected = max(enumerate([earlier, later]),
                       key=lambda pair: (pair[1]["submitted_at"], pair[0]))[1]
        self.assertIs(selected, later)


if __name__ == "__main__":
    unittest.main()
