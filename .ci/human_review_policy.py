"""Fail-closed policy for independent human approval of current PR heads."""
from __future__ import annotations

from collections.abc import Iterable, Mapping
from typing import Any


DEFAULT_TRUSTED_ASSOCIATIONS = frozenset({"OWNER", "MEMBER", "COLLABORATOR"})


def summarize_current_head_human_reviews(
    reviews: Iterable[Mapping[str, Any]],
    *,
    head_sha: str,
    pull_author: str,
    allowed_associations: Iterable[str] = DEFAULT_TRUSTED_ASSOCIATIONS,
) -> dict[str, Any]:
    """Summarize the latest eligible human review per reviewer on one exact head.

    A review counts only when it is:
    - tied to the exact current head SHA;
    - submitted by a human GitHub User, not the PR author or a bot;
    - from an owner/member/collaborator association (or an explicit policy list).

    The most recent review per eligible reviewer decides. COMMENTED, DISMISSED,
    PENDING and CHANGES_REQUESTED are not approvals.
    """
    allowed = {str(value).upper() for value in allowed_associations}
    latest_by_reviewer: dict[str, Mapping[str, Any]] = {}

    for review in reviews:
        user = review.get("user") or {}
        login = str(user.get("login") or "")
        if not login or login.lower() == str(pull_author).lower():
            continue
        if user.get("type") != "User" or login.lower().endswith("[bot]"):
            continue
        if str(review.get("author_association") or "").upper() not in allowed:
            continue
        if review.get("commit_id") != head_sha:
            continue
        submitted_at = str(review.get("submitted_at") or "")
        review_id = int(review.get("id") or 0)
        previous = latest_by_reviewer.get(login)
        if previous is None:
            latest_by_reviewer[login] = review
            continue
        previous_key = (
            str(previous.get("submitted_at") or ""),
            int(previous.get("id") or 0),
        )
        if (submitted_at, review_id) > previous_key:
            latest_by_reviewer[login] = review

    approvals = sorted(
        login for login, review in latest_by_reviewer.items()
        if review.get("state") == "APPROVED"
    )
    changes_requested = sorted(
        login for login, review in latest_by_reviewer.items()
        if review.get("state") == "CHANGES_REQUESTED"
    )
    latest_states = {
        login: str(review.get("state") or "")
        for login, review in sorted(latest_by_reviewer.items())
    }
    return {
        "approved_count": len(approvals),
        "approved_reviewers": approvals,
        "changes_requested_reviewers": changes_requested,
        "latest_states": latest_states,
        "current_head_human_review_count": len(latest_by_reviewer),
    }


def has_required_current_human_approval(
    summary: Mapping[str, Any],
    *,
    required_approvals: int = 1,
) -> bool:
    """True only when the configured non-zero approval threshold is met."""
    if not isinstance(required_approvals, int) or isinstance(required_approvals, bool) or required_approvals < 1:
        return False
    if summary.get("changes_requested_reviewers"):
        return False
    return int(summary.get("approved_count") or 0) >= required_approvals
