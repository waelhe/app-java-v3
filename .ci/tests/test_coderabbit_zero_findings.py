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

    def test_warning_named_file_path_after_a_passing_pre_merge_section_stays_clean(self):
        # Round 1 on #886 (confinement): a reviewed file path like
        # src/warning/A.java is NOT a warning row. The free-text sweep after
        # the section header read the path's "warning" segment as a failed
        # pre-merge state and blocked a clean review; the detection is now
        # anchored to the section's own evidence (its status line and its
        # warning badge asset) — neither of which a file path can carry.
        body = ("<details><summary>Pre-merge checks: 4</summary>\n"
                "<dl><dd>\n"
                "| Check | Explanation |\n| :- | :- |\n"
                "| ![Passed](https://storage.googleapis.com/coderabbit_public_assets/"
                "pre-merge-checks-passed.svg) Title check | ok |\n"
                "</dd></dl></details>\n\n"
                "<details><summary>Files selected for processing: 1</summary>\n"
                "<ul><li><code>src/warning/A.java</code></li></ul></details>")
        gate.require_zero_findings(body, "test review")

    def test_pre_merge_warning_badge_still_blocks(self):
        # The measured warning-row shape (round 5 on #883, the description
        # check): the badge asset pre-merge-checks-warning.svg inside its
        # Markdown image reference is the row's failure state — the
        # structure-anchored detection keeps blocking it.
        body = ("<details><summary>Pre-merge checks: 1</summary>\n"
                "<dl><dd>\n"
                "| Check | Details |\n| :- | :- |\n"
                "| ![Warning](https://storage.googleapis.com/coderabbit_public_assets/"
                "pre-merge-checks-warning.svg) Description check | needs the template |\n"
                "</dd></dl></details>")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_pre_merge_warning_named_file_path_stays_clean(self):
        # Round 1 on #888 (badge structure): a reviewed file named
        # docs/pre-merge-checks-warning.md is not a warning badge — the
        # badge is matched by its emitted structure (an image reference or
        # an img source), which a listed file path never carries.
        body = ("<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* `docs/pre-merge-checks-warning.md`\n"
                "</dd></dl></details>")
        gate.require_zero_findings(body, "test review")

    def test_fenced_warning_badge_example_stays_clean(self):
        # Round 1 on #891: a fenced example showing the warning badge does
        # not reject a clean review — the badge check runs on the masked,
        # declaration-blanked basis like every other badge check.
        body = ("Some review prose.\n\n"
                "~~~markdown\n"
                "![Warning](https://storage.googleapis.com/coderabbit_public_assets/"
                "pre-merge-checks-warning.svg)\n"
                "~~~\n\n"
                "Checks passed.")
        gate.require_zero_findings(body, "test review")

    def test_multiline_inline_code_count_example_stays_clean(self):
        # Round 1 on #892: a multi-line INLINE code span (`` … ``) wrapping
        # the count line across lines hides the example — the span masking
        # is part of the count detector's basis.
        body = ("Some review prose.\n"
                "``\n"
                "**Actionable comments posted: 1**\n"
                "``\n"
                "Checks passed.")
        gate.require_zero_findings(body, "test review")

    def test_threadless_section_counts_still_block(self):
        # Round 1 on #895: findings published as plain review-body text in
        # the "Outside diff range comments" / "Nitpick comments" sections
        # create NO review threads — the thread checks cannot see them, so
        # the section's positive count line (quoted or bold) blocks here.
        body = ("## Outside diff range comments\n\n"
                "> [!NOTE]\n"
                "> Some note.\n\n"
                "**Actionable comments posted: 1**\n\n"
                "## Nitpick comments\n\n"
                "> **Actionable comments posted: 1**\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_heading_quoted_inside_ordinary_html_comment_stays_clean(self):
        # Round 1 on #899: a findings heading quoted inside an ordinary
        # HTML comment must not read as a section heading — the heading
        # check runs on the comment-masked basis.
        body = "<!--\n## Nitpick comments (1)\n-->\n"
        gate.require_zero_findings(body, "test review")

    def test_long_hidden_path_in_declaration_scans_without_slowness(self):
        # Round 1 on #899 (overlapping space groups): the heading regex
        # parses the line prefix once — a long single path accepted by the
        # declaration parser scans fast (measured ~22ms for a 2000-char
        # path, linear).
        import time
        bt = chr(96)
        long_path = "src/" + "a" * 2000 + "/deep/Nitpick comments (2).java"
        body = ("<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* " + bt + long_path + bt + "\n</dd></dl></details>")
        start = time.perf_counter()
        gate.require_zero_findings(body, "test review")
        self.assertLess(time.perf_counter() - start, 1.0)

    def test_long_quoted_prefix_scans_linearly(self):
        # Round 1 on #900 (linear quote prefix): the repeated quote group
        # ends at a quote mark and holds no trailing space class, so a
        # deeply quoted walkthrough line cannot split its spaces across
        # overlapping repetitions. Measured before the fix: "> " * 22 +
        # "Walkthrough" cost ~5.9s (exponential); after: milliseconds.
        import time
        body = "> " * 500 + "Walkthrough\n"
        start = time.perf_counter()
        gate.require_zero_findings(body, "test review")
        self.assertLess(time.perf_counter() - start, 1.0)

    def test_long_space_run_before_heading_scans_linearly(self):
        # Round 1 on #900: a long single run of spaces before a results
        # heading is consumed by one unbounded space class — no
        # per-position repetition split.
        import time
        body = " " * 4000 + "Nitpick comments (1)\n"
        start = time.perf_counter()
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")
        self.assertLess(time.perf_counter() - start, 1.0)

    def test_quoted_heading_with_count_still_detected(self):
        # Round 1 on #900 (regression guard for the linear prefix): quoted
        # results headings — singly, multiply, and with a details block —
        # still block.
        for body in (
            "> ## Nitpick comments (1)\n",
            "> > > ## Outside diff range comments (2)\n",
            "> <details><summary>Nitpick comments (3)</summary>\n",
        ):
            with self.assertRaisesRegex(gate.GateError, "zero-findings"):
                gate.require_zero_findings(body, "test review")

    def test_unclosed_declaration_does_not_mask_later_markers(self):
        # Round 1 on #901 (unclosed declaration): a declaration without
        # </details> blanks only its bullet name lines — a severity marker
        # published after the file list stays visible and rejects.
        bt = chr(96)
        body = ("<!-- coderabbit-ai-generated:v1 -->\n\n"
                "<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* " + bt + "src/A.java" + bt + "\n</dd></dl>\n\n"
                "<!-- severity:major -->\n"
                "A major finding after the unterminated declaration.\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_unclosed_declaration_still_masks_listed_names(self):
        # Round 1 on #901 (unclosed declaration, guard): the listed names
        # themselves stay masked — an unterminated skipped-file list with a
        # heading-shaped plain name must not read as a findings heading.
        body = ("<details><summary>Files skipped from review: 1</summary>\n"
                "<dl><dd>\n* src/Nitpick comments (2).java\n</dd></dl>\n"
                "\nClean summary after the unterminated list.\n")
        gate.require_zero_findings(body, "test review")

    def test_unclosed_plain_name_list_with_marker_still_rejects(self):
        # Round 1 on #901 (unclosed declaration): the plain-name form too —
        # names masked, the marker after the list visible.
        body = ("<details><summary>Files skipped from review: 1</summary>\n"
                "<dl><dd>\n* src/Nitpick comments (2).java\n</dd></dl>\n\n"
                "<!-- severity:major -->\n"
                "A major finding after the unterminated skipped list.\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_quoted_details_summary_heading_detected(self):
        # Round 1 on #902: a quoted <details> whose <summary> starts its own
        # quoted line — the quote prefix between the two tags was not
        # consumed before. The heading's own positive count blocks.
        body = ("**Actionable comments posted: 0**\n"
                "> <details>\n"
                "> <summary>⚠️ Outside diff range comments (2)</summary>\n"
                "> Finding text\n"
                "> </details>\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_quoted_details_summary_zero_count_stays_clean(self):
        # Round 1 on #902 (guard): the same quoted shape with a zero count
        # stays acceptable — zero never blocks.
        body = ("**Actionable comments posted: 0**\n"
                "> <details>\n"
                "> <summary>⚠️ Outside diff range comments (0)</summary>\n"
                "> Nothing found in the outside range.\n"
                "> </details>\n")
        gate.require_zero_findings(body, "test review")

    def test_quoted_blank_lines_between_details_and_summary_detected(self):
        # Round 1 on #902 (linearity + coverage): multiple quoted lines —
        # including blank quoted lines — between <details> and <summary>
        # are consumed linearly and the heading still blocks.
        body = ("> <details>\n"
                "> \n"
                "> \n"
                "> <summary>Nitpick comments (2)</summary>\n"
                "> Nit text\n"
                "> </details>\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_threadless_section_zero_counts_stay_clean(self):
        body = ("## Nitpick comments\n\n**Actionable comments posted: 0**\n"
                "## Outside diff range comments\n\n**Actionable comments posted: 0**\n")
        gate.require_zero_findings(body, "test review")

    def test_threadless_section_positive_heading_with_zero_count_line_blocks(self):
        # Round 1 on #896: a positive count in the section HEADING itself
        # blocks, even when the "Actionable comments posted" line says zero.
        body = "## Nitpick comments (1)\n\n**Actionable comments posted: 0**\n"
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_threadless_section_positive_heading_without_count_line_blocks(self):
        # Round 1 on #896: a positive count in the heading blocks with no
        # count line at all — the heading carries the finding signal.
        body = "**Outside diff range comments (2)**\n\n> [!NOTE]\n> note\n"
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_threadless_section_zero_heading_without_count_line_stays_clean(self):
        # Round 1 on #896: a zero heading with no count line stays clean.
        body = "## Nitpick comments\n\n> [!NOTE]\n> nothing posted\n"
        gate.require_zero_findings(body, "test review")

    def test_pre_masked_window_ordinary_html_comment_quoting_count_stays_clean(self):
        # Round 1 on #896: in the pre-masked round-window path, ORDINARY
        # HTML comments are hidden from the count/heading anchors — a
        # multi-line comment quoting the count line (its inner line
        # satisfies the ^...$ anchor) must not read as a count. The special
        # finding markers stay detected on the window basis itself.
        window = "Prose.\n<!--\n**Actionable comments posted: 1**\n-->\nEnd.\n"
        self.assertFalse(gate.has_actionable_findings_pre_masked(window))
        real = "<!-- cr-comment:v1:abc -->\n"
        self.assertTrue(gate.has_actionable_findings_pre_masked(real))
        count = "**Actionable comments posted: 1**\n"
        self.assertTrue(gate.has_actionable_findings_pre_masked(count))

    def test_summary_wrapped_section_heading_counts_block(self):
        # Round 1 on #897: the section heading may arrive inside a
        # <details><summary> wrapper, bold, quoted, or with an emoji — a
        # positive count in any of those heading forms blocks.
        shapes = [
            "<details><summary><strong>Outside diff range comments: 1</strong></summary>\nx</details>\n",
            "<details><summary>🔍 Nitpick comments (1)</summary>\ny</details>\n",
            "> ## Nitpick comments (1)\n",
        ]
        for body in shapes:
            with self.assertRaisesRegex(gate.GateError, "zero-findings"):
                gate.require_zero_findings(body, "test review")

    def test_summary_wrapped_zero_heading_stays_clean(self):
        body = "<details><summary>Nitpick comments</summary>\n</details>\n"
        gate.require_zero_findings(body, "test review")

    def test_long_blocked_count_line_stays_linear(self):
        # Round 1 on #895: the count pattern's optional-star groups split
        # ambiguous space runs quadratically on almost-matching lines
        # (measured 33ms → 131ms → 522ms per doubling). The star groups now
        # consume at least one star and the split cannot be empty —
        # measured 11ms → 22ms for the full detector (linear).
        import time
        body = "> **Actionable comments posted:" + " " * 8000 + "1" + " " * 8000 + "tail\n"
        start = time.perf_counter()
        gate.require_zero_findings(body, "test review")
        self.assertLess(time.perf_counter() - start, 1.0)

    def test_real_count_after_an_earlier_closed_fence_example_still_blocks(self):
        # Round 1 on #892: a REAL unquoted count line following an earlier
        # closed fenced example stays detected — the fence masks only the
        # example block, never the trailing real content.
        body = ("Some prose.\n\n"
                "~~~markdown\n"
                "example\n"
                "~~~\n\n"
                "**Actionable comments posted: 1**\n")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_literal_html_named_files_in_a_clean_declaration_do_not_read_as_badges(self):
        # Round 1 on #889: a listed file can be named literally
        # "docs/<img alt='minor'>.md" (raw angle brackets — the measured
        # report path goes through the Markdown list, where a name is
        # reproducible without HTML escaping). The badge checks run on
        # text with every processed-file declaration's listed names blanked
        # (offsets preserved), so a file NAME never impersonates badge
        # structure. The bare-path list form is the shape the masking tiers
        # above do NOT already cover — inline-code masking only hides
        # backticked names.
        body = ("<details><summary>Files selected for processing: 2</summary>\n"
                "<dl><dd>\n* docs/<img alt='minor'>.md\n"
                "* docs/badge.md\n</dd></dl></details>")
        gate.require_zero_findings(body, "test review")

    def test_real_md_badge_outside_any_declaration_still_blocks(self):
        # The measured emitted badge shape (the finding-badges asset family)
        # stays detectable when it appears as an actual image reference in
        # the review body, outside any processed-file declaration. Round 1
        # on #890: NO findings heading accompanies it — the badge path is
        # pinned independently of the heading detector.
        body = ("Some review prose.\n"
                "![Nitpick](https://storage.googleapis.com/coderabbit_public_assets/"
                "review-finding-badges-v1/nitpick.svg)\nsome nitpick")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_fenced_count_example_does_not_reject_a_clean_approval(self):
        # Round 1 on #890: a fenced example showing the count line must not
        # reject a clean APPROVED — the count, heading, and HTML-marker
        # checks run on fence-masked text. The fence sits at top level:
        # inside an HTML block (e.g. nested in <details>) fence-looking
        # text is literal HTML content by the parser's own rule and is
        # deliberately NOT masked there.
        body = ("Some review prose.\n\n"
                "~~~markdown\n"
                "**Actionable comments posted: 1**\n"
                "## Review comments\n"
                "~~~\n\n"
                "Read-only checks completed.")
        gate.require_zero_findings(body, "test review")

    def test_html_img_badge_without_heading_or_comment_markers_still_blocks(self):
        # Round 1 on #890: an HTML img badge ALONE — no findings heading, no
        # HTML comment marker — must still block; this pins the badge path
        # independently of every other detector.
        body = ("<dl><dd>Some prose.\n"
                "<img alt=\"minor\" src=\"https://x/y.svg\">\n"
                "</dd></dl>")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_strong_wrapped_heading_declaration_still_blanks_listed_names(self):
        # Round 1 on #890: the declaration blanking uses the parser's own
        # summary-title normalization — the strong-wrapped heading form is
        # recognized exactly like the plain one, for the same file name.
        body_strong = ("<details><summary><strong>Files selected for processing: 1"
                       "</strong></summary>\n"
                       "<dl><dd>\n* docs/<img alt='minor'>.md\n"
                       "</dd></dl></details>")
        gate.require_zero_findings(body_strong, "test review")
        body_plain = ("<details><summary>Files selected for processing: 1</summary>\n"
                      "<dl><dd>\n* docs/<img alt='minor'>.md\n"
                      "</dd></dl></details>")
        gate.require_zero_findings(body_plain, "test review")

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


    def test_marker_named_file_paths_in_a_clean_declaration_do_not_read_as_findings(self):
        # Round 1 on #887: the marker texts are matched only in the
        # structure the provider emits (an HTML comment), so reviewed file
        # paths that merely CONTAIN the marker text stay clean in an
        # otherwise clean approval.
        body = ("<details><summary>Files selected for processing: 2</summary>\n"
                "<dl><dd>\n* `docs/cr-comment:v1:examples.md`\n"
                "* `docs/severity:minor-guide.md`\n</dd></dl></details>")
        gate.require_zero_findings(body, "test review")

    def test_actual_marker_comment_still_blocks(self):
        # The actual emitted structure — an HTML comment carrying the
        # marker — keeps blocking: this is the shape real findings use.
        body = ("<details><summary>Files selected for processing: 1</summary>\n"
                "<dl><dd>\n* `src/A.java`\n</dd></dl></details>\n\n"
                "<!-- cr-comment:v1:a104f9e4b62bd86a187e4e9b -->")
        with self.assertRaisesRegex(gate.GateError, "zero-findings"):
            gate.require_zero_findings(body, "test review")

    def test_heading_scan_stays_fast_on_blank_lines_before_a_benign_heading(self):
        # Round 1 on #887: the heading skip is horizontal-only. With the
        # line-crossing \s* every blank-line start rescanned all following
        # blank lines whenever the trailing heading did NOT match the
        # findings alternation — the same measured pathology as the
        # count-line detector (measured with the old pattern: 87ms at 3000
        # blank lines, 3.96s at 20000, 15.46s at 40000 — quadratic). A
        # benign heading after thirty thousand blank lines must scan in
        # milliseconds and stay clean.
        import time
        body = "\r\n" * 30000 + "## Walkthrough\r\n"
        start = time.perf_counter()
        gate.require_zero_findings(body, "test review")
        self.assertLess(time.perf_counter() - start, 5.0)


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
