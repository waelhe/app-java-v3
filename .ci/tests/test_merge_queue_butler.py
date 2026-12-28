import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / ".ci"))
import merge_queue_butler as butler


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


if __name__ == "__main__":
    unittest.main()
