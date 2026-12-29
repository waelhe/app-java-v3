#!/usr/bin/env python3
"""Merge queue butler — the automatic merge-problem solver for this repository.

Authority chain (official GitHub docs only, no invented mechanisms):
- Auto-merge: "Automatically merging a pull request" — GitHub merges the PR
  itself once every required status check passes and required review-thread
  resolution is satisfied. The branch ruleset stays fully sovereign; the
  butler can never merge around it (GitHub rejects with 403).
- Update a pull request branch: PUT /repos/{owner}/{repo}/pulls/{n}/update-branch
  ("Update a pull request branch", REST API) — keeps stale heads current.
- Re-running failed jobs: POST /repos/{owner}/{repo}/actions/runs/{run_id}/rerun-failed
  and POST .../runs/{run_id}/rerun ("Re-run a workflow").
- workflow_dispatch: POST /repos/{owner}/{repo}/actions/workflows/{id}/dispatches
  (GITHUB_TOKEN CAN trigger workflow_dispatch — documented exception).
- CodeRabbit: on this OSS repository the vendor's auto-review is skipped
  (MEASURED 2026-12-28 on #863/#879 heads: "Review skipped: manual review
  required for this OSS repository") — the documented "@coderabbitai review"
  comment command is the trigger that actually lands a review round (the
  34-round history on #860 is the standing evidence). The butler posts it
  immediately after any branch update it performs, and for stale heads.

Queue discipline (protects the vendor's serial review quota):
- At most ONE review-consuming action (branch update / review re-request)
  per cycle, and only when no CodeRabbit review is in flight anywhere.
- Never while the target PR's own checks are still running.
- Draft PRs, conflict-dirty PRs, and configured holds are reported, not touched.

The butler NEVER: approves reviews, resolves threads, forges check-runs, or
merges a PR whose required checks/threads are not already green. The permanent
never_merge list is enforced by the trusted required CodeRabbit Gate and by
cancelling existing auto-merge requests; GitHub's ruleset remains authoritative.

Exit code: 0 always (a queue report, not a gate). Failures are logged per-item.
"""
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

from human_review_policy import (
    has_required_current_human_approval,
    summarize_current_head_human_reviews,
)

API = os.environ.get("GITHUB_API_URL", "https://api.github.com")
REPO_PATH = os.environ.get("GITHUB_REPOSITORY", "waelhe/app-java-v3")
GQL = "https://api.github.com/graphql"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # repo root

REQUIRED_CHECKS = [
    "Build & Test (JDK 25)",
    "Full Integration Test (JDK 25)",
    "CodeQL Analyze (Java 25)",
    "Container Image Scan (Docker)",
    "CodeRabbit",
    "CodeRabbit Gate",
]

# Identity note: BUTLER_TOKEN (a user-scoped PAT secret, when configured) makes the
# update-branch pushes fire the full natural event chain (pull_request CI +
# pull_request_target gate + CodeRabbit app review). With GITHUB_TOKEN only, the
# documented event suppression applies (docs.github.com/actions/using-workflows/
# triggering-a-workflow: GITHUB_TOKEN events do not create workflow runs except
# workflow_dispatch/repository_dispatch), so the butler dispatches the four CI
# workflows directly and reports the CodeRabbit-Gate gap for that head.
BUTLER_TOKEN = os.environ.get("BUTLER_TOKEN") or ""
TOKEN = BUTLER_TOKEN if BUTLER_TOKEN else os.environ.get("GITHUB_TOKEN", "")


def call(url, method="GET", payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={
        "Authorization": f"token {TOKEN}",
        "User-Agent": "merge-queue-butler",
        "Accept": "application/vnd.github+json",
        "Content-Type": "application/json"})
    with urllib.request.urlopen(req) as r:
        body = r.read()
        return json.loads(body) if body else {}


def gql(query, variables=None):
    req = urllib.request.Request(GQL,
        data=json.dumps({"query": query, "variables": variables or {}}).encode(),
        headers={"Authorization": f"bearer {TOKEN}",
                 "Content-Type": "application/json",
                 "User-Agent": "merge-queue-butler"})
    with urllib.request.urlopen(req) as r:
        return json.load(r)


def load_config():
    """The cycle's policy file — read strictly, never defaulted.

    CodeRabbit round on 90bdbe1c (the fail-closed finding): the previous
    except-arm returned {"hold": [], "never_merge": [], ...} on ANY read or
    parse failure — a corrupted or missing config silently DISABLED the
    hold list and the never-merge list (the protection that keeps the
    campaign shards and the commerce candidate out of the queue) and the
    butler would happily act on every PR. Policy files fail CLOSED: an
    unreadable or malformed config aborts the cycle loudly (a red run —
    the operator's visible signal), never a permissive default.
    """
    path = os.path.join(ROOT, ".ci", "merge_queue_butler.json")
    with open(path) as f:
        return json.load(f)


def unresolved_threads(number):
    """EVERY review-thread page (cursor-paginated); an incomplete read is
    UNKNOWN (None), never an empty list — the first 100 being resolved must
    not hide an unresolved thread on a later page (CodeRabbit review finding).
    """
    q = ("query($n:Int!,$after:String){repository(owner:\"waelhe\",name:\"app-java-v3\"){pullRequest(number:$n)"
         "{reviewThreads(first:100,after:$after){nodes{isResolved isOutdated}"
         "pageInfo{hasNextPage endCursor}}}}}")
    try:
        unresolved, after = [], None
        while True:
            result = gql(q, {"n": number, "after": after})
            rt = result["data"]["repository"]["pullRequest"]["reviewThreads"]
            unresolved.extend(t for t in rt["nodes"] if not t.get("isResolved"))
            if not rt["pageInfo"]["hasNextPage"]:
                return unresolved
            after = rt["pageInfo"]["endCursor"]
    except Exception:
        return None



def disable_auto_merge(node_id):
    """Remove an existing GitHub auto-merge request for a never-merge PR."""
    mutation = (
        "mutation($id:ID!){disablePullRequestAutoMerge(input:{pullRequestId:$id})"
        "{pullRequest{number}}}"
    )
    result = gql(mutation, {"id": node_id})
    if result.get("errors"):
        raise RuntimeError(f"GitHub could not disable auto-merge: {result['errors']}")
    pull = result.get("data", {}).get("disablePullRequestAutoMerge", {}).get("pullRequest")
    if not pull or not pull.get("number"):
        raise RuntimeError("GitHub did not confirm removal of the auto-merge request")
    return True



def all_pull_reviews(number):
    """Fetch every review page; never decide approval from a partial list."""
    out, page = [], 1
    while True:
        batch = call(f"{API}/repos/{REPO_PATH}/pulls/{number}/reviews?per_page=100&page={page}")
        out.extend(batch)
        if len(batch) < 100:
            return out
        page += 1


def human_approval_summary(number, head_sha, pull_author, cfg):
    reviews = all_pull_reviews(number)
    allowed = cfg.get("trusted_human_review_associations", ["OWNER", "MEMBER", "COLLABORATOR"])
    required = cfg.get("required_human_approvals", 1)
    summary = summarize_current_head_human_reviews(
        reviews,
        head_sha=head_sha,
        pull_author=pull_author,
        allowed_associations=allowed,
    )
    summary["required_approvals"] = required
    summary["approved"] = has_required_current_human_approval(
        summary, required_approvals=required
    )
    return summary


def latest_human_review_submitted_at(number, head_sha, pull_author, cfg):
    """The newest eligible human review's submitted_at on this exact head.

    The gate re-run decision (CodeRabbit round on 90bdbe1c) needs the ONE fact
    that can change a failed gate run's verdict: a trusted human review
    submitted AFTER the gate run completed. The shared policy summary does
    not carry timestamps, so this reads the same eligibility rules the
    policy itself applies (a human User, not the author, an allowed
    association, on this exact head) and answers the latest submitted_at —
    or None when no eligible human review exists on the head.
    """
    allowed = cfg.get("trusted_human_review_associations", ["OWNER", "MEMBER", "COLLABORATOR"])
    latest = None
    for review in all_pull_reviews(number):
        user = review.get("user") or {}
        login = str(user.get("login") or "")
        if (user.get("type") != "User" or login.lower().endswith("[bot]")
                or login == pull_author
                or str(review.get("author_association") or "").upper() not in allowed
                or review.get("commit_id") != head_sha):
            continue
        submitted_at = str(review.get("submitted_at") or "")
        if submitted_at and (latest is None or submitted_at > latest):
            latest = submitted_at
    return latest


def required_checks_green(row):
    required = row.get("required", {})
    return bool(REQUIRED_CHECKS) and all(
        (required.get(name) or {}).get("status") == "completed"
        and (required.get(name) or {}).get("conclusion") == "success"
        for name in REQUIRED_CHECKS
    )


def required_checks_inflight(row):
    return any(
        (row.get("required", {}).get(name) or {}).get("status") in ("queued", "in_progress")
        for name in REQUIRED_CHECKS
    )



def should_disable_auto_merge(row):
    """Tracking-only policy outranks draft/hold display state."""
    return bool(row.get("never_merge") and row.get("automerge"))

def should_disable_auto_merge_for_missing_human_approval(row):
    """Pure policy: a current-head human approval is missing.

    This predicate carries the invariant itself (auto-merge and direct merge
    both require a trusted non-author human approval on the exact current
    head); whether an auto-merge request currently exists is an operational
    detail checked by the caller before issuing the disable mutation.
    """
    return row.get("human_approved") is not True


def can_enable_auto_merge(row):
    return (
        not row.get("never_merge")
        and row.get("human_approved") is True
        and not row.get("draft")
        and not row.get("automerge")
        and row.get("state") in ("blocked", "has_hooks", "unknown")
    )


def should_direct_merge(row):
    return (
        not row.get("never_merge")
        and row.get("human_approved") is True
        and row.get("state") == "clean"
        and required_checks_green(row)
        and row.get("threads_unresolved") == 0
        and not required_checks_inflight(row)
    )

def enable_auto_merge(node_id):
    m = ("mutation($id:ID!){enablePullRequestAutoMerge(input:{pullRequestId:$id, mergeMethod:SQUASH})"
         "{pullRequest{number autoMergeRequest{enabledAt mergeMethod}}}}")
    return gql(m, {"id": node_id})


def summarize(text):
    target = os.environ.get("GITHUB_STEP_SUMMARY")
    if target:
        with open(target, "a") as f:
            f.write(text + "\n")


def run_id_from_check(check):
    url = check.get("details_url") or ""
    if "/actions/runs/" in url:
        return url.split("/actions/runs/")[1].split("/")[0]
    return None


def main():
    try:
        cfg = load_config()
    except (OSError, ValueError) as exc:
        print(f"FATAL — the merge-queue-butler policy config could not be read or parsed "
              f"({exc}); the cycle aborts CLOSED (no hold/never-merge policy is ever "
              f"defaulted to empty lists).", file=sys.stderr)
        raise SystemExit(1)
    hold = set(cfg.get("hold", []))
    never_merge = set(cfg.get("never_merge", []))
    order = cfg.get("order", "lifo")
    max_reruns = int(cfg.get("max_reruns", 3))
    required_human_approvals = int(cfg.get("required_human_approvals", 1))
    if required_human_approvals < 1:
        raise ValueError("required_human_approvals must be at least one")

    opens = []
    page = 1
    while True:  # every open-PR page — the 101st PR must be counted too
        batch = call(f"{API}/repos/{REPO_PATH}/pulls?state=open&per_page=100&page={page}")
        opens.extend(batch)
        if len(batch) < 100:
            break
        page += 1
    rows, node_ids, details = [], {}, {}
    coderabbit_inflight = False
    reviews_state_unknown = False  # any unreadable review/check state blocks new review actions

    for p in opens:
        n = p["number"]
        # Per-PR isolation (CodeRabbit review finding): one PR's read failure
        # must never abort the whole cycle — the known cancellations for the
        # other PRs still execute; only NEW review-consuming actions stay
        # blocked while any review state is unverifiable.
        try:
            # Never-merge and existing auto-merge states must be observed even on Draft PRs.
            d = call(f"{API}/repos/{REPO_PATH}/pulls/{n}")
            details[n] = d
            try:
                cmp = call(f"{API}/repos/{REPO_PATH}/compare/{d['base']['ref']}...{d['head']['ref']}")
                behind_by = cmp.get("behind_by", 0)
            except urllib.error.HTTPError:
                behind_by = None
            q = ("query($n:Int!){repository(owner:\"waelhe\",name:\"app-java-v3\"){pullRequest(number:$n)"
                 "{id autoMergeRequest{enabledAt}}}}")
            info = gql(q, {"n": n})["data"]["repository"]["pullRequest"]
            node_ids[n] = info["id"]
            threads = unresolved_threads(n)
            checks_unknown = False
            checks = {}
            run_list, cpage = [], 1
            while True:  # every check-run page before ANY in-flight decision
                batch = call(
                    f"{API}/repos/{REPO_PATH}/commits/{d['head']['sha']}/check-runs?per_page=100&page={cpage}"
                ).get("check_runs", [])
                run_list.extend(batch)
                if len(batch) < 100:
                    break
                cpage += 1
            checks = {c["name"]: c for c in run_list}
            cr = checks.get("CodeRabbit")
            if cr and cr.get("status") in ("queued", "in_progress"):
                coderabbit_inflight = True
            required = {c: checks.get(c) for c in REQUIRED_CHECKS}
            review_summary = human_approval_summary(
                n, d["head"]["sha"], d["user"]["login"], cfg
            )
            if threads is None:
                reviews_state_unknown = True
            rows.append({
                "n": n, "title": p["title"][:72],
                "state": "draft-skip" if p.get("draft") else d.get("mergeable_state"),
                "draft": bool(p.get("draft")),
                "held": n in hold, "never_merge": n in never_merge,
                "behind": behind_by, "head": d["head"]["sha"][:10],
                "ref": d["head"]["ref"],
                "threads_unresolved": len(threads) if threads is not None else "?",
                "automerge": bool(info.get("autoMergeRequest")), "required": required,
                "human_approved": review_summary["approved"],
                "human_approval_count": review_summary["approved_count"],
                "human_approval_required": review_summary["required_approvals"],
                "human_changes_requested": review_summary["changes_requested_reviewers"],
            })
        except Exception as exc:
            # A read failure on ONE PR must not stop the others (review finding):
            # record the error row and keep the cycle's safe actions running.
            reviews_state_unknown = True
            rows.append({"n": n, "title": p["title"][:72], "state": "read-error",
                         "error": str(exc)[:120]})
            continue

    def green(r):
        return required_checks_green(r)

    def inflight(r):
        return required_checks_inflight(r)

    actions = []
    # ---------------- free actions (no review quota consumed) ----------------
    for r in rows:
        n = r["n"]
        # A read-error row carries NO "required" map (CodeRabbit round on
        # 90bdbe1c): touching it here KeyErrors the whole cycle dead before
        # the other PRs' free actions run. Skip it — the report path below
        # still prints it with its error.
        if r.get("state") == "read-error":
            continue
        # Permanent no-merge policy takes precedence over draft/hold filtering:
        # a draft PR can still carry an already-enabled GitHub auto-merge request.
        if r.get("never_merge"):
            if should_disable_auto_merge(r):
                try:
                    disable_auto_merge(node_ids[n])
                    r["automerge"] = False
                    actions.append((n, "auto-merge-disabled:tracking-only"))
                except Exception as e:
                    actions.append((n, f"auto-merge-disable-failed:{str(e)[:100]}"))
            actions.append((n, "never-merge:tracking-only"))
            continue
        if r.get("automerge") and should_disable_auto_merge_for_missing_human_approval(r):
            try:
                disable_auto_merge(node_ids[n])
                r["automerge"] = False
                actions.append((n, "auto-merge-disabled:human-approval-missing"))
            except Exception as e:
                actions.append((n, f"auto-merge-disable-failed:human-approval:{str(e)[:100]}"))
        if r.get("state") == "draft-skip":
            continue
        if can_enable_auto_merge(r):
            # The enable path re-verifies the approval at EXECUTION time too
            # (CodeRabbit major — the withdrawn-approval window the merge path
            # already closes), and — round on 90bdbe1c — it re-reads the PR
            # FIRST and verifies the approval on the head GitHub will
            # actually arm the merge on (auto-merge has no sha pin; a push
            # between the cycle-start snapshot and this action would arm a
            # merge whose approval was verified on the OLD head). One PR's
            # failure never kills the cycle: the whole block is isolated.
            try:
                current = call(f"{API}/repos/{REPO_PATH}/pulls/{n}")
                fresh = human_approval_summary(
                    n, current["head"]["sha"], current["user"]["login"], cfg
                )
                if fresh["approved"] is not True:
                    actions.append((n, "auto-merge-skipped:human-approval-withdrawn"))
                    r["human_approved"] = False
                else:
                    out = enable_auto_merge(node_ids[n])
                    ok = bool(out.get("data", {}).get("enablePullRequestAutoMerge"))
                    actions.append((n, "auto-merge-enable" if ok else
                                    f"auto-merge-fail:{str(out.get('errors'))[:60]}"))
                    r["automerge"] = ok
            except Exception as e:
                actions.append((n, f"auto-merge-enable-failed:{str(e)[:100]}"))
        if should_direct_merge(r):
            try:
                # The merge path itself re-verifies the approval at EXECUTION
                # time (CodeRabbit architecture finding): the row's summary was
                # read at cycle start; an approval withdrawn since must stop
                # the merge, not ride the stale snapshot.
                fresh = human_approval_summary(
                    n, details[n]["head"]["sha"], details[n]["user"]["login"], cfg
                )
                if fresh["approved"] is not True:
                    actions.append((n, "merge-skipped:human-approval-withdrawn"))
                    r["human_approved"] = False
                else:
                    call(f"{API}/repos/{REPO_PATH}/pulls/{n}/merge", "PUT",
                         {"merge_method": "squash", "sha": details[n]["head"]["sha"]})
                    actions.append((n, "merged-clean"))
            except urllib.error.HTTPError as e:
                actions.append((n, f"merge-rejected:{e.code}"))
        for name in REQUIRED_CHECKS:
            chk = r["required"].get(name)
            if chk and chk.get("conclusion") == "failure" and chk.get("status") == "completed":
                rid = run_id_from_check(chk)
                if not rid:
                    continue
                try:
                    runinfo = call(f"{API}/repos/{REPO_PATH}/actions/runs/{rid}")
                    # CodeRabbit Gate is EXCLUDED from the generic loop
                    # (CodeRabbit round on 90bdbe1c): its failure usually
                    # means "no human approval on this head yet" — re-running
                    # it burns max_reruns on an approval WAIT, leaving the
                    # gate permanently red when the approval finally lands.
                    # The dedicated gate path below re-runs it only when a
                    # fresh human review exists.
                    if (runinfo.get("run_attempt", 1) <= max_reruns
                            and name not in ("CodeRabbit", "CodeRabbit Gate")):
                        call(f"{API}/repos/{REPO_PATH}/actions/runs/{rid}/rerun-failed", "POST")
                        actions.append((n, f"rerun-failed:{name}"))
                except urllib.error.HTTPError:
                    pass

    # ------------- tokenless note: NO CI dispatch -------------
    # (CodeRabbit review finding): a workflow_dispatch run of the CI workflows
    # can create the required check-run NAMES on a moved head without the PR
    # context — e.g. Dependency Review only reviews PR dependency diffs — so a
    # dispatched run is NOT equivalent evidence for the merge gate. The butler
    # therefore never fakes those names in GITHUB_TOKEN mode: only the
    # PAT-driven natural event chain (or the owner's own push) produces the
    # real pull_request runs. The cycle report carries the gap instead.
    # ---------------- one review-consuming action per cycle ----------------
    acted = None
    if not coderabbit_inflight and not reviews_state_unknown:
        candidates = [r for r in rows
                      if r.get("state") not in ("draft-skip", "dirty", "read-error")
                      and not r.get("held") and not r.get("never_merge")
                      and r.get("threads_unresolved") == 0 and not inflight(r)
                      and not green(r)]
        candidates.sort(key=lambda r: -r["n"] if order == "lifo" else r["n"])
        for r in candidates:
            cr = r["required"].get("CodeRabbit")
            cr_ok = bool(cr) and cr.get("conclusion") == "success"
            gate = r["required"].get("CodeRabbit Gate")
            if r.get("behind") and r.get("state") != "dirty" and not cr_ok:
                old_head = details[r["n"]]["head"]["sha"]
                try:
                    call(f"{API}/repos/{REPO_PATH}/pulls/{r['n']}/update-branch", "PUT", {})
                    actions.append((r["n"], "update-branch"))
                    # update-branch is ASYNC (202 Accepted): wait for the new
                    # head to actually appear before doing anything else with
                    # the branch name — dispatching or requesting a review on
                    # the pre-update SHA reviews the WRONG head (review finding).
                    new_head = None
                    deadline = time.time() + 180
                    while time.time() < deadline:
                        d_now = call(f"{API}/repos/{REPO_PATH}/pulls/{r['n']}")
                        if d_now["head"]["sha"] != old_head:
                            new_head = d_now["head"]["sha"]
                            break
                        time.sleep(15)
                    if new_head is None:
                        actions.append((r["n"], "update-branch: head did not move within 180s — no review requested"))
                        acted = r["n"]
                        break
                    if not BUTLER_TOKEN:
                        actions.append((r["n"], "tokenless mode: head updated; PR-gate runs need the PAT natural chain or an owner push — no dispatch (non-equivalent names)"))
                    # The review round must be requested explicitly (measured OSS
                    # skip); the serial vendor quota serializes the queued rounds.
                    if cfg.get("comment_reviews", True):
                        call(f"{API}/repos/{REPO_PATH}/issues/{r['n']}/comments", "POST",
                             {"body": "@coderabbitai review"})
                        actions.append((r["n"], "request-code-rabbit-review"))
                except urllib.error.HTTPError as e:
                    actions.append((r["n"], f"update-branch-fail:{e.code}"))
                acted = r["n"]
                break
            if not cr_ok and cfg.get("comment_reviews", True):
                call(f"{API}/repos/{REPO_PATH}/issues/{r['n']}/comments", "POST",
                     {"body": "@coderabbitai review"})
                actions.append((r["n"], "request-code-rabbit-review"))
                acted = r["n"]
                break
            if cr_ok and gate and gate.get("status") == "completed" and gate.get("conclusion") != "success":
                rid = run_id_from_check(gate)
                if rid:
                    try:
                        runinfo = call(f"{API}/repos/{REPO_PATH}/actions/runs/{rid}")
                        # The gate re-runs ONLY when a fresh human review
                        # exists on this head (CodeRabbit round on 90bdbe1c):
                        # a review submitted AFTER the gate run completed is
                        # the one fact that can change the gate's verdict —
                        # anything earlier failed for a cause a re-run
                        # cannot fix, and burning max_reruns on the wait
                        # leaves the gate red when the approval lands.
                        latest_human = latest_human_review_submitted_at(
                            r["n"], details[r["n"]]["head"]["sha"],
                            details[r["n"]]["user"]["login"], cfg)
                        gate_completed = gate.get("completed_at") or ""
                        fresh_human_verdict = (
                                latest_human is not None
                                and bool(gate_completed)
                                and latest_human > gate_completed)
                        if (runinfo.get("head_sha", "").startswith(r["head"])
                                and runinfo.get("run_attempt", 1) <= max_reruns
                                and fresh_human_verdict):
                            call(f"{API}/repos/{REPO_PATH}/actions/runs/{rid}/rerun", "POST")
                            actions.append((r["n"], "rerun-gate-run (same head, fresh human verdict)"))
                            acted = r["n"]
                            break
                    except urllib.error.HTTPError:
                        pass

    # ---------------- report ----------------
    lines = ["# Merge Queue Butler — cycle report", "",
             f"open PRs: {len(opens)} | identity: "
             f"{'PAT (full chain)' if BUTLER_TOKEN else 'GITHUB_TOKEN (report-only for moved heads)'} | "
             f"CodeRabbit in-flight: {coderabbit_inflight} | "
             f"reviews state unknown: {reviews_state_unknown} | action this cycle: {acted}",
             "", "| # | state | behind | human approval | threads | auto-merge | 6 required checks | note |",
             "|---|---|---|---|---|---|---|---|" ]
    for r in sorted(rows, key=lambda r: -r.get("n", 0)):
        if r.get("state") == "draft-skip":
            lines.append(f"| {r['n']} | draft | - | - | - | - | - | skipped |")
            continue
        if r.get("state") == "read-error":
            lines.append(f"| {r['n']} | read-error | - | - | - | - | - | {r.get('error', '')} — review actions blocked |")
            continue
        cells = ", ".join(
            ("✔" if (r["required"].get(c) or {}).get("conclusion") == "success" else
             ("…" if (r["required"].get(c) or {}).get("status") in ("queued", "in_progress") else
              ("✖" if (r["required"].get(c) or {}).get("conclusion") == "failure" else "–")))
            for c in REQUIRED_CHECKS)
        note = "never merge (tracking-only)" if r.get("never_merge") else ("held (review quota)" if r.get("held") else "")
        if isinstance(r.get("threads_unresolved"), int) and r["threads_unresolved"] > 0:
            note += f" needs agent: {r['threads_unresolved']} unresolved threads"
        if r.get("state") == "dirty":
            note += " needs rebase (conflicts)"
        if r.get("human_approved") is not True:
            note += f" needs human approval {r.get('human_approval_count', 0)}/{r.get('human_approval_required', 1)}"
        approval = f"{r.get('human_approval_count', 0)}/{r.get('human_approval_required', 1)}"
        lines.append(f"| {r['n']} | {r.get('state')} | {r.get('behind')} | {approval} | "
                     f"{r.get('threads_unresolved')} | {'✔' if r.get('automerge') else '–'} "
                     f"| {cells} | {note} |")
    for (n, a) in actions:
        lines.append(f"- action #{n}: {a}")
    summarize("\n".join(lines))
    print(json.dumps({"cycle": {"actions": actions, "coderabbit_inflight": coderabbit_inflight,
                                "identity": "pat" if BUTLER_TOKEN else "github_token"}},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
