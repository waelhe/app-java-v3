import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / ".ci"))
import merge_queue_butler as butler
from human_review_policy import (
    has_required_current_human_approval,
    summarize_current_head_human_reviews,
)


class MergeQueueButlerPolicyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.config = json.loads(
            (ROOT / ".ci" / "merge_queue_butler.json").read_text(encoding="utf-8")
        )

    def green_row(self, number, never_merge=False):
        return {
            "n": number,
            "state": "clean",
            "draft": False,
            "automerge": True,
            "never_merge": never_merge,
            "human_approved": True,
            "human_approval_count": 1,
            "threads_unresolved": 0,
            "required": {
                name: {"status": "completed", "conclusion": "success"}
                for name in butler.REQUIRED_CHECKS
            },
        }

    def test_all_tracking_shards_are_permanently_non_mergeable(self):
        expected = {806, 807, 808, 809, 810, 811}
        actual = set(self.config["never_merge"])
        self.assertEqual(actual, expected)
        for number in expected:
            row = self.green_row(number, never_merge=True)
            self.assertFalse(butler.can_enable_auto_merge(row), number)
            self.assertFalse(butler.should_direct_merge(row), number)

    def test_tracking_shard_draft_still_cancels_existing_auto_merge(self):
        row = self.green_row(806, never_merge=True)
        row["state"] = "draft-skip"
        row["draft"] = True
        row["automerge"] = True
        self.assertTrue(butler.should_disable_auto_merge(row))
        self.assertFalse(butler.can_enable_auto_merge(row))
        self.assertFalse(butler.should_direct_merge(row))

    def test_non_tracking_draft_does_not_cancel_auto_merge_as_policy_action(self):
        row = self.green_row(862)
        row["state"] = "draft-skip"
        row["draft"] = True
        row["automerge"] = True
        self.assertFalse(butler.should_disable_auto_merge(row))

    def test_release_candidate_is_not_confused_with_tracking_shards(self):
        row = self.green_row(787, never_merge=787 in self.config["never_merge"])
        self.assertFalse(row["never_merge"])
        self.assertTrue(butler.should_direct_merge(row))

    def test_auto_merge_and_direct_merge_require_current_human_approval(self):
        row = self.green_row(862)
        row["human_approved"] = False
        row["automerge"] = False
        self.assertFalse(butler.can_enable_auto_merge({**row, "state": "blocked"}))
        self.assertFalse(butler.should_direct_merge(row))
        self.assertTrue(butler.should_disable_auto_merge_for_missing_human_approval(row))

    def test_human_approval_keeps_candidate_eligible_but_never_bypasses_checks(self):
        row = self.green_row(787)
        self.assertTrue(butler.can_enable_auto_merge({
            **row, "automerge": False, "state": "blocked"
        }))
        row["required"]["CodeRabbit Gate"] = {
            "status": "completed", "conclusion": "failure"
        }
        self.assertFalse(butler.should_direct_merge(row))

    def test_hold_list_is_not_a_hidden_no_merge_list(self):
        self.assertIn(787, self.config["hold"])
        self.assertNotIn(787, self.config["never_merge"])
        self.assertIn(806, self.config["hold"])
        self.assertIn(806, self.config["never_merge"])

    def test_unresolved_threads_and_missing_checks_block_direct_merge(self):
        unresolved = self.green_row(862)
        unresolved["threads_unresolved"] = 1
        self.assertFalse(butler.should_direct_merge(unresolved))

        missing_check = self.green_row(863)
        missing_check["required"].pop("CodeRabbit Gate")
        self.assertFalse(butler.should_direct_merge(missing_check))

    def test_in_progress_required_check_blocks_direct_merge(self):
        row = self.green_row(862)
        row["required"]["Build & Test (JDK 25)"] = {
            "status": "in_progress", "conclusion": None
        }
        self.assertFalse(butler.should_direct_merge(row))

    def test_only_completed_success_is_green(self):
        row = self.green_row(862)
        row["required"]["CodeRabbit"] = {
            "status": "completed", "conclusion": "skipped"
        }
        self.assertFalse(butler.should_direct_merge(row))


class HumanReviewPolicyTests(unittest.TestCase):
    HEAD = "a" * 40

    def review(self, login, state, *, commit_id=None, association="COLLABORATOR", user_type="User", submitted_at="2026-12-28T12:00:00Z", review_id=1):
        return {
            "id": review_id,
            "user": {"login": login, "type": user_type},
            "author_association": association,
            "state": state,
            "commit_id": commit_id or self.HEAD,
            "submitted_at": submitted_at,
        }

    def summary(self, reviews):
        return summarize_current_head_human_reviews(
            reviews,
            head_sha=self.HEAD,
            pull_author="pr-author",
            allowed_associations={"OWNER", "MEMBER", "COLLABORATOR"},
        )

    def test_one_trusted_non_author_current_head_approval_is_accepted(self):
        summary = self.summary([self.review("maintainer", "APPROVED", association="OWNER")])
        self.assertTrue(has_required_current_human_approval(summary, required_approvals=1))

    def test_author_bot_stale_head_and_untrusted_association_do_not_count(self):
        reviews = [
            self.review("pr-author", "APPROVED", association="OWNER"),
            self.review("bot[bot]", "APPROVED", user_type="Bot", association="OWNER"),
            self.review("old-reviewer", "APPROVED", commit_id="b" * 40, association="OWNER"),
            self.review("outside-user", "APPROVED", association="CONTRIBUTOR"),
            self.review("commenter", "COMMENTED", association="MEMBER"),
        ]
        summary = self.summary(reviews)
        self.assertEqual(summary["approved_count"], 0)
        self.assertFalse(has_required_current_human_approval(summary, required_approvals=1))

    def test_latest_review_by_each_reviewer_decides(self):
        reviews = [
            self.review("maintainer", "APPROVED", association="OWNER", submitted_at="2026-12-28T10:00:00Z", review_id=1),
            self.review("maintainer", "CHANGES_REQUESTED", association="OWNER", submitted_at="2026-12-28T11:00:00Z", review_id=2),
            self.review("second", "APPROVED", association="MEMBER", submitted_at="2026-12-28T12:00:00Z", review_id=3),
        ]
        summary = self.summary(reviews)
        self.assertEqual(summary["approved_reviewers"], ["second"])
        self.assertEqual(summary["changes_requested_reviewers"], ["maintainer"])
        self.assertFalse(has_required_current_human_approval(summary, required_approvals=1))

    def test_comment_or_dismissed_review_is_not_approval(self):
        for state in ("COMMENTED", "DISMISSED", "PENDING"):
            summary = self.summary([self.review("maintainer", state, association="OWNER")])
            self.assertFalse(has_required_current_human_approval(summary, required_approvals=1))

    def test_invalid_zero_approval_threshold_fails_closed(self):
        summary = self.summary([self.review("maintainer", "APPROVED", association="OWNER")])
        self.assertFalse(has_required_current_human_approval(summary, required_approvals=0))


if __name__ == "__main__":
    unittest.main()
