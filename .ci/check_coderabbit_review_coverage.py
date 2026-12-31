#!/usr/bin/env python3
"""Fail-closed verifier for CodeRabbit reviews split into <=100-file shards.

The final candidate is compared using complete Git trees. Each shard must have
a current CodeRabbit review, an explicit processed-file list, the exact same
base SHA, and identical before/after blobs for every covered path. Any uncovered
path needs a named, independently verifiable alternative check or review.
"""
from __future__ import annotations
from html import unescape
from html.parser import HTMLParser
import argparse
import base64
import fnmatch
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

API = "https://api.github.com"
BOT = "coderabbitai[bot]"
GOOD_STATES = {"APPROVED", "COMMENTED"}
MAX_FILES = 100


class GateError(RuntimeError):
    pass


class GitHubAPIError(GateError):
    """Structured REST error; callers may classify only exact documented failures."""

    def __init__(self, path, status_code, api_message, detail):
        self.path = path
        self.status_code = status_code
        self.api_message = api_message
        self.detail = detail
        super().__init__(f"GitHub API {path}: HTTP {status_code}: {detail}")


def need(condition, message):
    if not condition:
        raise GateError(message)


class GitHub:
    def __init__(self, repo, token):
        need(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo) is not None, "invalid repository")
        need(bool(token), "GITHUB_TOKEN is required")
        self.root = f"{API}/repos/{repo}"
        self.token = token

    def get(self, path):
        return self.get_from(self.root, path)

    def workflow_run(self, details_url):
        parsed = urllib.parse.urlparse(details_url or "")
        repository = self.root.removeprefix(f"{API}/repos/")
        prefix = f"/{repository}/actions/runs/"
        match = re.fullmatch(re.escape(prefix) + r"(\d+)(?:/job/\d+)?/?", parsed.path)
        need(parsed.scheme == "https" and parsed.netloc == "github.com" and match is not None,
             "check details_url does not identify a workflow run in the base repository")
        return self.get(f"/actions/runs/{match.group(1)}")

    def file_json(self, path, ref, source_repo=None, max_bytes=250_000):
        safe_path = path.strip("/")
        need(safe_path and not path.startswith("/") and "\\" not in safe_path
             and all(part not in {"", ".", ".."} for part in safe_path.split("/")),
             "manifest path must be a safe repository-relative path")
        need(re.fullmatch(r"[0-9a-f]{40}", ref) is not None, "manifest ref must be a full commit SHA")
        encoded_path = urllib.parse.quote(safe_path, safe="/")
        encoded_ref = urllib.parse.quote(ref, safe="")
        root = self.repo_root(source_repo)
        response = self.get_from(root, f"/contents/{encoded_path}?ref={encoded_ref}")
        need(response.get("type") == "file", f"manifest path is not a file: {safe_path}")
        need(response.get("encoding") == "base64", "GitHub did not return the manifest as base64")
        need(isinstance(response.get("size"), int) and response["size"] <= max_bytes,
             f"manifest exceeds {max_bytes} bytes")
        payload = "".join((response.get("content") or "").split())
        try:
            raw = base64.b64decode(payload, validate=True)
            need(len(raw) <= max_bytes, f"manifest exceeds {max_bytes} bytes")
            return json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise GateError(f"candidate manifest is not valid UTF-8 JSON: {exc}") from exc

    def get_from(self, root, path, api_version="2022-11-28"):
        request = urllib.request.Request(
            root + path,
            headers={"Accept": "application/vnd.github+json",
                     "Authorization": f"Bearer {self.token}",
                     "X-GitHub-Api-Version": api_version,
                     "User-Agent": "saleor-review-coverage-gate"},
        )
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.loads(response.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            raw_detail = exc.read().decode("utf-8", "replace")
            try:
                payload = json.loads(raw_detail)
            except (TypeError, ValueError):
                payload = {}
            api_message = payload.get("message") if isinstance(payload, dict) else None
            raise GitHubAPIError(path, exc.code, api_message, raw_detail[:800]) from exc
        except (urllib.error.URLError, TimeoutError) as exc:
            raise GateError(f"GitHub API {path}: {exc}") from exc


    def comment_editors(self, comments):
        """Read the last editor of each issue comment from GitHub GraphQL.

        REST preserves the original author and app attribution after an edit.
        GraphQL IssueComment.editor and lastEditedAt expose who performed the
        most recent edit. A null node can mean that one comment disappeared
        between the REST and GraphQL reads; preserve that per-node absence so
        the caller can order it against other declarations. Request errors,
        partial node arrays, and mismatched non-null nodes still fail closed.
        """
        need(isinstance(comments, list), "issue comments must be a list")
        node_ids = [item.get("node_id") for item in comments]
        need(all(isinstance(node_id, str) and node_id for node_id in node_ids),
             "CodeRabbit issue comment is missing its GraphQL node_id")
        need(len(node_ids) == len(set(node_ids)),
             "duplicate GraphQL node_id in CodeRabbit issue comments")
        query = """
        query CodeRabbitCommentEditors($ids: [ID!]!) {
          nodes(ids: $ids) {
            __typename
            ... on IssueComment {
              id
              body
              updatedAt
              editor {
                __typename
                login
              }
              lastEditedAt
            }
          }
        }
        """
        result = {}
        for offset in range(0, len(node_ids), 50):
            batch = node_ids[offset:offset + 50]
            payload = json.dumps({
                "query": query,
                "variables": {"ids": batch},
            }).encode("utf-8")
            request = urllib.request.Request(
                "https://api.github.com/graphql",
                data=payload,
                headers={
                    "Accept": "application/vnd.github+json",
                    "Authorization": f"Bearer {self.token}",
                    "Content-Type": "application/json",
                    "X-GitHub-Api-Version": "2022-11-28",
                    "User-Agent": "saleor-review-coverage-gate",
                },
                method="POST",
            )
            try:
                with urllib.request.urlopen(request, timeout=30) as response:
                    document = json.loads(response.read().decode("utf-8"))
            except urllib.error.HTTPError as exc:
                detail = exc.read().decode("utf-8", "replace")[:800]
                raise GateError(f"GitHub GraphQL comment-editor lookup: HTTP {exc.code}: {detail}") from exc
            except (urllib.error.URLError, TimeoutError) as exc:
                raise GateError(f"GitHub GraphQL comment-editor lookup: {exc}") from exc
            need(isinstance(document, dict),
                 "GitHub GraphQL comment-editor lookup returned a non-object response")
            need(not document.get("errors"),
                 f"GitHub GraphQL comment-editor lookup returned errors: {document.get('errors')}")
            data = document.get("data")
            need(isinstance(data, dict),
                 "GitHub GraphQL comment-editor lookup returned a non-object data payload")
            nodes = data.get("nodes")
            need(isinstance(nodes, list) and len(nodes) == len(batch),
                 "GitHub GraphQL comment-editor lookup returned an incomplete nodes list")
            for expected_id, node in zip(batch, nodes):
                if node is None:
                    # GraphQL nodes(ids:) preserves input order and represents
                    # an object deleted between reads as null. Keep the missing
                    # snapshot local to this ID so a verified newer declaration
                    # can supersede an older vanished comment safely.
                    result[expected_id] = None
                    continue
                need(isinstance(node, dict)
                     and node.get("__typename") == "IssueComment"
                     and node.get("id") == expected_id,
                     f"GitHub GraphQL did not return the expected IssueComment node {expected_id}")
                need("editor" in node and "lastEditedAt" in node,
                     f"GitHub GraphQL omitted nullable editor fields for {expected_id}")
                body = node.get("body")
                updated_at = node.get("updatedAt")
                need(isinstance(body, str) and isinstance(updated_at, str),
                     f"GitHub GraphQL returned an incomplete comment snapshot for {expected_id}")
                editor = node.get("editor")
                need(editor is None or (
                    isinstance(editor, dict)
                    and isinstance(editor.get("__typename"), str)
                    and isinstance(editor.get("login"), str)
                ), f"GitHub GraphQL returned malformed editor data for {expected_id}")
                last_edited_at = node.get("lastEditedAt")
                need(last_edited_at is None or isinstance(last_edited_at, str),
                     f"GitHub GraphQL returned malformed lastEditedAt for {expected_id}")
                result[expected_id] = {
                    "body": body,
                    "updated_at": updated_at,
                    "editor": editor,
                    "last_edited_at": last_edited_at,
                }
        need(set(result) == set(node_ids),
             "GitHub GraphQL comment-editor lookup did not resolve every comment")
        return result

    def pages(self, path):
        result, page = [], 1
        while True:
            separator = "&" if "?" in path else "?"
            batch = self.get(f"{path}{separator}per_page=100&page={page}")
            need(isinstance(batch, list), f"invalid paginated response for {path}")
            result.extend(batch)
            if len(batch) < 100:
                return result
            page += 1
            need(page <= 100, f"pagination limit reached for {path}")

    def repo_root(self, repository=None):
        if repository is None:
            return self.root
        need(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository) is not None,
             "invalid GitHub repository selector")
        return f"{API}/repos/{repository}"

    def pull(self, number):
        return self.get(f"/pulls/{number}")

    def branch_push_time(self, branch, head_sha, source_repo=None):
        """Return the server-recorded push time for this exact branch head.

        Commit author/committer timestamps are Git metadata and are not push
        timestamps. Use GitHub's repository-activity API and require the latest
        server-recorded activity for this exact ref to identify the candidate
        head SHA. Normal pushes, force pushes, and branch creation are queried
        separately; missing or ambiguous evidence fails closed rather than
        falling back to commit metadata.
        """
        need(isinstance(branch, str) and branch,
             "candidate head branch name is unavailable")
        need(re.fullmatch(r"[0-9a-f]{40}", head_sha) is not None,
             "candidate head SHA is invalid")
        root = self.repo_root(source_repo)
        # GitHub's PR head.ref is already the short branch name. A short name
        # may itself begin with "refs/" (for example "refs/topic"); prepend
        # refs/heads/ exactly once rather than rejecting that valid name.
        ref = f"refs/heads/{branch}"
        branch_events = []
        for activity_type in ("push", "force_push", "branch_creation", "pr_merge"):
            query = urllib.parse.urlencode({
                "direction": "desc",
                "per_page": 100,
                "ref": ref,
                "activity_type": activity_type,
            })
            events = self.get_from(root, f"/activity?{query}", api_version="2026-03-10")
            need(isinstance(events, list),
                 f"invalid GitHub repository-activity response for {ref}")
            for event in events:
                if event.get("ref") != ref:
                    continue
                # The current REST example documents pushed_at; a live provider
                # response also used timestamp. Only GitHub server activity time
                # and the resulting after-SHA can establish branch chronology.
                activity_timestamp = event.get("timestamp") or event.get("pushed_at")
                need(isinstance(activity_timestamp, str)
                     and re.fullmatch(
                         r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z",
                         activity_timestamp,
                     ),
                     f"GitHub activity has no push/force-push/branch-creation/PR-merge record with a valid server timestamp for {ref}")
                after = event.get("after")
                need(isinstance(after, str)
                     and re.fullmatch(r"[0-9a-f]{40}", after) is not None,
                     f"GitHub activity has no push/force-push/branch-creation/PR-merge record with a valid resulting commit SHA for {ref}")
                branch_events.append((activity_timestamp, after))
        need(branch_events,
             f"GitHub activity has no push/force-push/branch-creation/PR-merge record for {ref}")
        latest_timestamp = max(timestamp for timestamp, _ in branch_events)
        latest_heads = {
            after for timestamp, after in branch_events
            if timestamp == latest_timestamp
        }
        need(latest_heads == {head_sha},
             f"latest GitHub activity for {ref} does not identify candidate head {head_sha}")
        return latest_timestamp

    def files(self, number):
        return self.pages(f"/pulls/{number}/files")

    def reviews(self, number):
        return self.pages(f"/pulls/{number}/reviews")

    def issue_comments(self, number):
        return self.pages(f"/issues/{number}/comments")

    def review_threads(self, number):
        """Read every PR review thread and its comments through GraphQL.

        The REST review-body API does not expose whether inline findings remain
        unresolved. The merge policy therefore reads the authoritative thread
        state and fails closed on incomplete pagination or query errors.
        """
        repository = self.root.removeprefix(f"{API}/repos/")
        owner, name = repository.split("/", 1)
        query = """
        query ZeroFindingsReviewThreads($owner: String!, $name: String!,
                                        $number: Int!, $after: String) {
          repository(owner: $owner, name: $name) {
            pullRequest(number: $number) {
              reviewThreads(first: 100, after: $after) {
                nodes {
                  id
                  isResolved
                  isOutdated
                  comments(first: 100) {
                    nodes {
                      id
                      body
                      author { login }
                      commit { oid }
                    }
                    pageInfo { hasNextPage }
                  }
                }
                pageInfo { hasNextPage endCursor }
              }
            }
          }
        }
        """
        result = []
        cursor = None
        while True:
            payload = json.dumps({
                "query": query,
                "variables": {
                    "owner": owner,
                    "name": name,
                    "number": number,
                    "after": cursor,
                },
            }).encode("utf-8")
            request = urllib.request.Request(
                "https://api.github.com/graphql",
                data=payload,
                headers={
                    "Accept": "application/vnd.github+json",
                    "Authorization": f"Bearer {self.token}",
                    "Content-Type": "application/json",
                    "X-GitHub-Api-Version": "2022-11-28",
                    "User-Agent": "saleor-review-coverage-gate",
                },
                method="POST",
            )
            try:
                with urllib.request.urlopen(request, timeout=30) as response:
                    document = json.loads(response.read().decode("utf-8"))
            except urllib.error.HTTPError as exc:
                detail = exc.read().decode("utf-8", "replace")[:800]
                raise GateError(
                    f"GitHub GraphQL review-thread lookup: HTTP {exc.code}: {detail}") from exc
            except (urllib.error.URLError, TimeoutError) as exc:
                raise GateError(f"GitHub GraphQL review-thread lookup: {exc}") from exc
            need(isinstance(document, dict),
                 "GitHub GraphQL review-thread lookup returned a non-object response")
            need(not document.get("errors"),
                 f"GitHub GraphQL review-thread lookup returned errors: {document.get('errors')}")
            data = document.get("data") or {}
            repository_data = data.get("repository") or {}
            pull = repository_data.get("pullRequest")
            need(isinstance(pull, dict),
                 f"GitHub GraphQL could not read review threads for PR #{number}")
            connection = pull.get("reviewThreads") or {}
            nodes = connection.get("nodes")
            page = connection.get("pageInfo") or {}
            need(isinstance(nodes, list) and isinstance(page.get("hasNextPage"), bool),
                 "GitHub GraphQL returned an incomplete review-thread page")
            for thread in nodes:
                need(isinstance(thread, dict)
                     and isinstance(thread.get("isResolved"), bool),
                     "GitHub GraphQL returned an incomplete review thread")
                comments = thread.get("comments") or {}
                comment_nodes = comments.get("nodes")
                comment_page = comments.get("pageInfo") or {}
                need(isinstance(comment_nodes, list)
                     and isinstance(comment_page.get("hasNextPage"), bool),
                     "GitHub GraphQL returned an incomplete review-thread comment list")
                need(not comment_page["hasNextPage"],
                     f"review thread {thread.get('id')} has more than 100 comments; zero-findings check cannot complete")
                thread["comments"] = comment_nodes
                result.append(thread)
            if not page["hasNextPage"]:
                return result
            cursor = page.get("endCursor")
            need(isinstance(cursor, str) and cursor,
                 "GitHub GraphQL omitted the next review-thread cursor")

    def tree(self, sha, source_repo=None):
        root = self.repo_root(source_repo)
        response = self.get_from(root, f"/git/trees/{sha}?recursive=1")
        need(not response.get("truncated"), f"Git tree truncated for {sha}")
        return {
            item["path"]: (item["sha"], item["mode"], item["type"])
            for item in response.get("tree", [])
            if item.get("type") in {"blob", "commit"}
        }

    def merge_base(self, base_sha, head_sha, source_repo=None):
        """The merge-base of the live main tip and the candidate head.

        The coverage obligation is defined by the three-dot diff — the same
        basis as the REST files endpoint — so a main tip that moved after the
        PR was opened (an unrelated PR merged first, for example) can neither
        add nor remove candidate paths. The compare runs in the repository
        that holds both refs; a head unknown there fails closed.
        """
        root = self.repo_root(source_repo)
        response = self.get_from(root, f"/compare/{base_sha}...{head_sha}")
        # The Compare API returns the merge base as an object:
        # merge_base_commit.sha (verified live 2026-10-31; there is no
        # top-level merge_base_sha field).
        value = (response.get("merge_base_commit") or {}).get("sha")
        need(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value) is not None,
             "compare did not return a usable merge-base SHA")
        return value

    def commit_is_resolvable(self, sha, source_repo=None):
        """Return False only for GitHub's exact missing-commit response.

        The Compare endpoint documents 404 as generic "Resource not found" and
        422 as generic validation/spam failure. Neither status alone proves an
        old review head was garbage-collected. A separate Get-a-commit lookup
        provides the specific 422 message "No commit found for SHA: <sha>".
        Only that exact status+message pair is treated as an unavailable old
        review head. Permission, repository, rate-limit, network, malformed
        response, generic 404/422, and all Compare errors remain fail-closed.
        """
        need(isinstance(sha, str) and re.fullmatch(r"[0-9a-f]{40}", sha) is not None,
             "review head SHA is invalid")
        root = self.repo_root(source_repo)
        try:
            response = self.get_from(root, f"/commits/{sha}")
        except GitHubAPIError as exc:
            if (exc.status_code == 422
                    and exc.api_message == f"No commit found for SHA: {sha}"):
                return False
            raise
        need(isinstance(response, dict) and response.get("sha") == sha,
             f"GitHub commit lookup did not return the exact review head {sha}")
        return True

    def checks(self, sha, source_repo=None):
        root = self.repo_root(source_repo)
        result, page = [], 1
        while True:
            response = self.get_from(root, f"/commits/{sha}/check-runs?per_page=100&page={page}")
            batch = response.get("check_runs", [])
            need(isinstance(batch, list), f"invalid check-run response for {sha}")
            result.extend(batch)
            if len(batch) < 100:
                return result
            page += 1
            need(page <= 100, f"check-run pagination limit reached for {sha}")


def tree_changes(base, head):
    return {path: (base.get(path), head.get(path))
            for path in sorted(set(base) | set(head)) if base.get(path) != head.get(path)}


def fileset(records):
    names, expanded, by_name = set(), set(), {}
    for record in records:
        name = record.get("filename", "")
        need(name and name not in names, f"empty or duplicate PR file path: {name!r}")
        names.add(name)
        expanded.add(name)
        previous = record.get("previous_filename")
        if previous:
            expanded.add(previous)
        by_name[name] = record
    return names, expanded, by_name


def expand_reviewed_paths(selected, skipped, by_name):
    """Expand reviewed paths to rename predecessors without restoring skipped paths."""
    paths = set()
    for path in selected:
        paths.add(path)
        record = by_name.get(path)
        previous = record.get("previous_filename") if record else None
        if previous and previous not in skipped:
            paths.add(previous)
    return paths


def add_reviewed_paths(reviewed, paths, source):
    """Add evidence atomically and reject overlap across all coverage sources."""
    overlap = set(reviewed) & set(paths)
    need(not overlap,
         f"overlapping CodeRabbit review evidence for paths: {sorted(overlap)}")
    for path in sorted(paths):
        reviewed[path] = source


def alternative_paths_requiring_evidence(paths, reviewed):
    """Return alternative paths not already proved by the candidate's direct review."""
    paths = set(paths)
    return {
        path for path in paths
        if reviewed.get(path) != "candidate direct review"
    }


def add_alternative_paths(reviewed, alternatives, alternative_claims, paths):
    """Count redundant direct-review evidence once, keeping other overlap strict."""
    paths = set(paths)
    duplicate_alternatives = paths & alternative_claims
    need(not duplicate_alternatives,
         f"overlapping alternative evidence for paths: {sorted(duplicate_alternatives)}")
    alternative_claims.update(paths)

    direct_overlap = {
        path for path in paths
        if reviewed.get(path) == "candidate direct review"
    }
    newly_counted = paths - direct_overlap
    shard_overlap = newly_counted & set(reviewed)
    need(not shard_overlap,
         f"alternative evidence overlaps CodeRabbit shard coverage for paths: {sorted(shard_overlap)}")
    alternatives.update(newly_counted)


def enclosing_details_start(body, position):
    """Return the innermost open <details> ancestor at position, case-insensitively."""
    stack = []
    for tag in re.finditer(r"</?details\b[^>]*>", body[:position], re.I | re.S):
        if tag.group(0).lstrip().startswith("</"):
            need(bool(stack), "CodeRabbit review contains an unmatched details closing tag")
            stack.pop()
        else:
            stack.append(tag.start())
    need(bool(stack), "CodeRabbit skipped-file summary is not inside a details section")
    return stack[-1]


def mask_closed_markdown_fences(body):
    """Hide closed Markdown code fences while preserving source offsets.

    An unclosed fence is deliberately left untouched: deleting the remainder
    of a review body could hide a real skipped-file declaration and turn
    missing review evidence into apparent direct coverage.
    """
    line_index = MarkdownLineIndex(body, len(body))
    # Keep the same CR/LF boundaries as MarkdownLineIndex. str.splitlines()
    # also splits U+2028 and form feed, desynchronizing html_block_end indices.
    lines = [body[start:next_start]
             for start, _end, next_start in line_index.lines]
    masked = list(lines)
    index = 0
    while index < len(lines):
        # Backticks inside raw HTML blocks are literal text, not Markdown
        # fences. They must not hide a real skipped-file declaration.
        if line_index.html_block_end[index] is not None:
            index += 1
            continue
        opening = re.match(
            r"^ {0,3}(?:(?:[*+-]|[0-9]{1,9}[.)])[ \t]+)?(\x60{3,}|~{3,})(.*?)(?:\r\n|\n|\r)?$",
            lines[index])
        if opening is None:
            index += 1
            continue
        fence = opening.group(1)
        marker = fence[0]
        if marker == chr(96) and chr(96) in opening.group(2):
            index += 1
            continue
        content_indent = (
            line_index.list_content_indent[index]
            if line_index.list_context[index] else None
        )
        # A list-owned fence cannot close outside its containing item, and a
        # sibling item at the same or an ancestor indentation starts a new
        # Markdown container. Do not let a later fence close this one.
        search_limit = len(lines)
        if line_index.list_context[index]:
            opener_indent = line_index.list_marker_indent[index]
            for cursor in range(index + 1, len(lines)):
                if not lines[cursor].strip(" \t"):
                    continue
                if not line_index.list_context[cursor]:
                    search_limit = cursor
                    break
                if (line_index.list_item_marker[cursor]
                        and line_index.list_marker_indent[cursor] <= opener_indent):
                    search_limit = cursor
                    break
        close_index = next(
            (cursor for cursor in range(index + 1, search_limit)
             if MarkdownLineIndex._fence_closes(
                 lines[cursor], marker, len(fence), content_indent)),
            None,
        )
        if close_index is None:
            # The first unclosed fence owns the rest of the comment. Rescanning
            # later fence-looking lines could hide a real declaration nested
            # inside it and is quadratic for a sequence of unclosed openers.
            break
        for cursor in range(index, close_index + 1):
            line = lines[cursor]
            masked[cursor] = "".join(char if char in "\r\n" else " " for char in line)
        index = close_index + 1
    return "".join(masked)


class DetailsDepthParser(HTMLParser):
    """Track nested <details> tags while ignoring tag-like text in comments."""

    def __init__(self):
        super().__init__(convert_charrefs=False)
        self.depth = 0

    def handle_starttag(self, tag, attrs):
        if tag.lower() == "details":
            self.depth += 1

    def handle_endtag(self, tag):
        if tag.lower() == "details":
            self.depth = max(0, self.depth - 1)


class MarkdownLineIndex:
    """Precompute line, raw-HTML, and list context in one pass over the body."""

    LINE_BREAK = re.compile(r"\r\n|\r|\n")
    LIST_MARKER = re.compile(
        r"^(?P<indent> *)(?:(?P<bullet>[*+-])|(?P<ordered>[0-9]{1,9}[.)]))(?P<separator>[ \t]+)"
    )
    BLOCK_HTML = re.compile(
        r"^ {0,3}(?:</?(?:address|article|aside|base|basefont|blockquote|body|caption|center|col|colgroup|dd|details|dialog|dir|div|dl|dt|fieldset|figcaption|figure|footer|form|frame|frameset|h[1-6]|head|header|hr|html|iframe|legend|li|link|main|menu|menuitem|meta|nav|noframes|ol|optgroup|option|p|param|section|source|summary|table|tbody|td|tfoot|th|thead|title|tr|track|ul)\b)",
        re.I,
    )
    RAW_TAG_OPEN = re.compile(r"^ {0,3}<\s*(?:script|pre|style|textarea)\b", re.I)
    RAW_TAG_END = re.compile(r"</\s*(?:script|pre|style|textarea)\s*>", re.I)
    TYPE7_HTML = re.compile(
        r"""^[ ]{0,3}(?:
            </[A-Za-z][A-Za-z0-9-]*[ \t]*>
            |
            <[A-Za-z][A-Za-z0-9-]*
            (?:[ \t]+[A-Za-z_:][A-Za-z0-9_.:-]*
                (?:[ \t]*=[ \t]*(?:[^\s"'=<>\x60]+|'[^']*'|"[^"]*"))?
            )*
            [ \t]*/?>
        ) [ \t]*$""",
        re.X | re.I,
    )
    BLOCK_INTERRUPT = re.compile(
        r"^ {0,3}(?:\x60{3,}|~{3,}|>|#{1,6}(?:[ \t]+|$)|"
        r"(?:\*{3,}|-{3,}|_{3,})[ \t]*$|"
        r"(?:[*+-]|1[.)])[ \t]+)"
    )

    def __init__(self, body, limit):
        self.body = body
        self.limit = limit
        self.lines = []
        cursor = 0
        for separator in self.LINE_BREAK.finditer(body, 0, limit):
            self.lines.append((cursor, separator.start(), separator.end()))
            cursor = separator.end()
        self.lines.append((cursor, limit, limit))
        self.html_block_end = [None] * len(self.lines)
        self.list_item_marker = [False] * len(self.lines)
        self.list_context = [False] * len(self.lines)
        self.list_content_indent = [None] * len(self.lines)
        self.list_marker_indent = [None] * len(self.lines)
        # Identify Markdown list containers before HTML classification so a
        # block beginning after a list marker is recognized at item content.
        self._index_list_context()
        self._index_html_blocks()
        # Rebuild list context with raw HTML ranges excluded.
        self.list_item_marker = [False] * len(self.lines)
        self.list_context = [False] * len(self.lines)
        self.list_content_indent = [None] * len(self.lines)
        self.list_marker_indent = [None] * len(self.lines)
        self._index_list_context()

    @staticmethod
    def _html_kind(line, paragraph_open=False):
        if re.match(r"^ {0,3}<!--", line):
            return "comment"
        if re.match(r"^ {0,3}<\?", line):
            return "processing-instruction"
        if re.match(r"^ {0,3}<!\[CDATA\[", line):
            return "cdata"
        if re.match(r"^ {0,3}<![A-Z]", line):
            return "declaration"
        if MarkdownLineIndex.RAW_TAG_OPEN.match(line):
            return "raw-tag"
        if re.match(r"^ {0,3}<details\b", line, re.I):
            return "details"
        if MarkdownLineIndex.BLOCK_HTML.match(line):
            return "type6"
        # CommonMark HTML block type 7 starts with a complete standalone
        # open/close tag, but unlike types 1-6 it cannot interrupt a paragraph.
        if not paragraph_open and MarkdownLineIndex.TYPE7_HTML.fullmatch(line):
            return "type7"
        return None

    @classmethod
    def _html_terminator(cls, kind, line):
        if kind == "comment":
            return "-->" in line
        if kind == "processing-instruction":
            return "?>" in line
        if kind == "cdata":
            return "]]>" in line
        if kind == "declaration":
            return ">" in line
        if kind == "raw-tag":
            return cls.RAW_TAG_END.search(line) is not None
        return False

    def _index_html_blocks(self):
        active_kind = None
        active_fence = None
        active_list_content_indent = None
        block_start = 0
        paragraph_open = False

        for index, (start, end, next_start) in enumerate(self.lines):
            line = self.body[start:end]

            if active_kind in {"type6", "type7"}:
                if not line.strip(" \t"):
                    for covered in range(block_start, index):
                        self.html_block_end[covered] = start
                    active_kind = None
                    active_list_content_indent = None
                    paragraph_open = False
                    continue
                if (active_list_content_indent is not None
                        and self._indentation_columns(line) < active_list_content_indent):
                    # A type-6 HTML block inside a list item ends when the
                    # source leaves that item. Reprocess the outdented line as
                    # Markdown; an equally indented continuation stays raw HTML.
                    for covered in range(block_start, index):
                        self.html_block_end[covered] = start
                    active_kind = None
                    active_list_content_indent = None
                    paragraph_open = False
                    # Do not continue: this line belongs to the outer document.
                else:
                    continue

            if active_kind is not None:
                if self._html_terminator(active_kind, line):
                    for covered in range(block_start, index + 1):
                        self.html_block_end[covered] = next_start
                    active_kind = None
                    paragraph_open = False
                continue

            # Fenced code blocks take precedence over HTML blocks. Without
            # this state, a literal <details> example inside a fence can mark
            # subsequent real declarations as raw HTML during the pre-scan.
            # Raw HTML handling above takes precedence over fences: backticks
            # inside an HTML block are literal text.
            marker = self.LIST_MARKER.match(line) if self.list_item_marker[index] else None
            html_line = line[marker.end():] if marker is not None else line
            if active_fence is not None:
                fence_marker, fence_length, fence_content_indent, fence_marker_indent = active_fence
                if fence_content_indent is not None:
                    # A list-owned fence ends with its containing item. A
                    # sibling item at the same or an ancestor indentation is
                    # outside the fence even if it contains fence-looking text.
                    left_container = (
                        not self.list_context[index]
                        or (
                            self.list_item_marker[index]
                            and self.list_marker_indent[index] <= fence_marker_indent
                        )
                    )
                    if left_container:
                        active_fence = None
                    else:
                        if self._fence_closes(
                                line, fence_marker, fence_length, fence_content_indent):
                            active_fence = None
                        continue
                else:
                    if self._fence_closes(line, fence_marker, fence_length):
                        active_fence = None
                    continue

            opening = re.match(
                r"^ {0,3}(\x60{3,}|~{3,})(.*?)(?:\r\n|\n|\r)?$",
                html_line,
            )
            if opening is not None:
                fence = opening.group(1)
                info = opening.group(2)
                if fence[0] != chr(96) or chr(96) not in info:
                    active_fence = (
                        fence[0],
                        len(fence),
                        self.list_content_indent[index] if self.list_context[index] else None,
                        self.list_marker_indent[index] if self.list_context[index] else None,
                    )
                    continue

            kind = self._html_kind(html_line, False if marker is not None else paragraph_open)
            if kind is None:
                if marker is not None:
                    paragraph_open = bool(html_line.strip())
                elif self.BLOCK_INTERRUPT.match(line):
                    paragraph_open = False
                else:
                    paragraph_open = bool(line.strip()) and not line.startswith("    ")
                continue

            block_start = index
            paragraph_open = False
            if kind in {"details", "type6", "type7"}:
                # CommonMark type-6 HTML blocks terminate at a blank line,
                # not at a matching </details> tag. Inside a list, the block
                # also ends when a line outdents beyond the item's content.
                active_kind = "type6" if kind == "details" else kind
                active_list_content_indent = (
                    self.list_content_indent[index]
                    if self.list_context[index] else None
                )
            elif self._html_terminator(kind, html_line):
                self.html_block_end[index] = next_start
            else:
                active_kind = kind

        if active_kind is not None:
            for covered in range(block_start, len(self.lines)):
                self.html_block_end[covered] = self.limit

    @staticmethod
    def _indentation_columns(line):
        """Return leading indentation in CommonMark columns (tabs advance to 4)."""
        column = 0
        for char in line:
            if char == " ":
                column += 1
            elif char == "\t":
                column += 4 - (column % 4)
            else:
                break
        return column

    @classmethod
    def _fence_closes(cls, line, marker, length, content_indent=None):
        """Match a closing fence relative to its enclosing list item's content column."""
        if content_indent is not None:
            leading = re.match(r"^[ \t]*", line).group(0)
            indentation = cls._indentation_columns(leading)
            relative_indent = indentation - content_indent
            if relative_indent < 0 or relative_indent > 3:
                return False
            # Tabs are expanded to CommonMark columns before evaluating the
            # fence's 0-3 spaces relative to the list item's content column.
            line = " " * relative_indent + line[len(leading):]
        closing = re.compile(
            r"^ {0,3}" + re.escape(marker) + "{" + str(length)
            + r",}[ \t]*(?:\r\n|\n|\r)?$")
        return closing.fullmatch(line) is not None

    def _index_list_context(self):
        # Each item records its marker column and the content column following
        # its marker. A nested marker is recognized only in the CommonMark
        # indentation window of its parent's content, not merely because it
        # has four or more leading spaces (which could be indented code).
        containers = []
        paragraph_open = False

        for index, (start, end, _next_start) in enumerate(self.lines):
            line = self.body[start:end]
            if not line.strip(" \t"):
                # A blank line makes a list loose; it does not end its
                # container. A later indented marker may still be nested.
                paragraph_open = False
                continue

            if self.html_block_end[index] is not None:
                # Raw HTML inside a list item does not discard enclosing list
                # containers. Only pop containers whose content indentation
                # the HTML line has actually left.
                indentation = self._indentation_columns(line)
                while containers and indentation < containers[-1]["content_indent"]:
                    containers.pop()
                paragraph_open = False
                continue

            marker = self.LIST_MARKER.match(line)
            if marker is not None:
                indent = len(marker.group("indent"))
                marker_text = marker.group("bullet") or marker.group("ordered")
                column = indent + len(marker_text)
                for char in marker.group("separator"):
                    column += 4 - (column % 4) if char == "\t" else 1
                item = {"marker_indent": indent, "content_indent": column}

                while containers and indent < containers[-1]["marker_indent"]:
                    containers.pop()

                accepted = False
                while containers:
                    parent = containers[-1]
                    if indent == parent["marker_indent"]:
                        containers[-1] = item
                        accepted = True
                        break
                    if parent["content_indent"] <= indent <= parent["content_indent"] + 3:
                        containers.append(item)
                        accepted = True
                        break
                    if indent < parent["content_indent"]:
                        containers.pop()
                        continue
                    break

                if not containers and not accepted:
                    ordered = marker.group("ordered")
                    starts_root_list = (
                        indent <= 3
                        and (
                            not paragraph_open
                            or marker.group("bullet") is not None
                            or (ordered is not None and int(ordered[:-1]) == 1)
                        )
                    )
                    if starts_root_list:
                        containers.append(item)
                        accepted = True

                if accepted:
                    self.list_item_marker[index] = True
                    self.list_context[index] = True
                    self.list_content_indent[index] = column
                    self.list_marker_indent[index] = indent
                    paragraph_open = bool(line[marker.end():].strip())
                else:
                    # An ordered marker other than 1 does not interrupt an
                    # already-open paragraph under CommonMark 0.31.2.
                    paragraph_open = True
                continue

            if containers:
                indentation = self._indentation_columns(line)
                while containers and indentation < containers[-1]["content_indent"]:
                    containers.pop()
                if containers:
                    self.list_context[index] = True
                    self.list_content_indent[index] = containers[-1]["content_indent"]
                    self.list_marker_indent[index] = containers[-1]["marker_indent"]
                    paragraph_open = not bool(self.BLOCK_INTERRUPT.match(line))
                elif self.BLOCK_INTERRUPT.match(line):
                    paragraph_open = False
                else:
                    paragraph_open = not line.startswith("    ")
            elif self.BLOCK_INTERRUPT.match(line):
                paragraph_open = False
            else:
                # Four-space indentation outside a list is an indented code
                # block, not an open paragraph.
                paragraph_open = not line.startswith("    ")

    def line_number(self, position):
        low, high = 0, len(self.lines)
        while low < high:
            middle = (low + high) // 2
            if self.lines[middle][0] <= position:
                low = middle + 1
            else:
                high = middle
        return max(0, low - 1)


def markdown_block_end(body, position, limit, line_index=None, line_number=None):
    """Return (block_end, is_html) for the Markdown block containing position.

    Inline code may contain soft line breaks, but cannot cross blank lines,
    sibling list items, or interrupting block starts. Raw HTML blocks use
    their CommonMark terminators: comments end at the closing marker while
    type-6 blocks end at the first blank line. Their ranges are indexed once.
    """
    line_index = line_index or MarkdownLineIndex(body, limit)
    if line_number is None:
        line_number = line_index.line_number(position)

    html_end = line_index.html_block_end[line_number]
    if html_end is not None:
        return html_end, True

    current_is_list = line_index.list_context[line_number]
    for index in range(line_number + 1, len(line_index.lines)):
        start, end, _next_start = line_index.lines[index]
        if start >= limit:
            break
        line = body[start:end]
        if not line.strip(" \t"):
            return start, False
        if line_index.html_block_end[index] is not None:
            return start, False
        if current_is_list and line_index.list_item_marker[index]:
            return start, False
        if MarkdownLineIndex.BLOCK_INTERRUPT.match(line):
            return start, False
    return limit, False


def _is_backslash_escaped(text, position):
    """Return whether a punctuation character is escaped by an odd backslash run."""
    cursor = position - 1
    count = 0
    while cursor >= 0 and text[cursor] == "\\":
        count += 1
        cursor -= 1
    return count % 2 == 1


def mask_inline_code_spans(body):
    """Mask Markdown inline-code spans without changing source offsets.

    Closed block fences have already been masked. If the first remaining
    block-fence opener is unclosed, the rest of the body deliberately stays
    visible: an unclosed fence must not hide a real skipped-file declaration.
    """
    body = body or ""
    full_line_index = MarkdownLineIndex(body, len(body))
    limit = len(body)
    for line_number, (start, end, _next_start) in enumerate(full_line_index.lines):
        # Fence-looking text inside raw HTML blocks is literal HTML content,
        # not a Markdown fence and must not truncate the later declaration scan.
        if full_line_index.html_block_end[line_number] is not None:
            continue
        line = body[start:end]
        opening = re.match(
            r"^ {0,3}(?:(?:[*+-]|[0-9]{1,9}[.)])[ \t]+)?(\x60{3,}|~{3,})(.*?)(?:\r\n|\n|\r)?$",
            line)
        if opening is not None:
            marker = opening.group(1)[0]
            if not (marker == chr(96) and chr(96) in opening.group(2)):
                limit = start
                break

    masked = list(body)
    line_index = (full_line_index if limit == len(body)
                  else MarkdownLineIndex(body, limit))
    line_number = 0
    index = 0
    cached_block_end = -1
    cached_html_block = False
    while index < limit:
        while (line_number + 1 < len(line_index.lines)
               and line_index.lines[line_number + 1][0] <= index):
            line_number += 1
        # Inline HTML comments take precedence over backticks which occur
        # inside them. Conversely, a comment marker inside an already-open
        # Markdown code span is hidden when that span is masked below.
        if body.startswith("<!--", index):
            comment_end = body.find("-->", index + 4, limit)
            if comment_end >= 0:
                index = comment_end + 3
                continue
        if body[index] != chr(96) or _is_backslash_escaped(body, index):
            index += 1
            continue
        run_end = index
        while run_end < limit and body[run_end] == chr(96):
            run_end += 1
        run_length = run_end - index
        cursor = run_end
        close_end = None
        if index >= cached_block_end:
            cached_block_end, cached_html_block = markdown_block_end(
                body, index, limit, line_index, line_number)
        if cached_html_block:
            # Inline delimiters inside raw HTML are literal text, not code spans.
            index = cached_block_end
            continue
        block_limit = cached_block_end
        while cursor < block_limit:
            next_tick = body.find(chr(96), cursor, block_limit)
            if next_tick < 0:
                break
            candidate_end = next_tick
            while candidate_end < block_limit and body[candidate_end] == chr(96):
                candidate_end += 1
            if candidate_end - next_tick == run_length:
                close_end = candidate_end
                break
            cursor = candidate_end
        if close_end is None:
            # An unmatched inline delimiter is literal text, not a code span.
            index = run_end
            continue
        for position in range(index, close_end):
            if body[position] not in "\r\n":
                masked[position] = " "
        index = close_end
    return "".join(masked)


def mask_closed_html_comments(body):
    """Blank real HTML comments without starting inside Markdown code spans."""
    body = body or ""
    # A Markdown code span may contain literal HTML-comment markers. Use the
    # inline-code scanner to identify real comment delimiters, then blank only
    # those ranges in the original text to preserve offsets for later parsing.
    markdown_text = mask_inline_code_spans(body)
    masked = list(body)
    for match in re.finditer(r"<!--.*?-->", markdown_text, re.S):
        for position in range(match.start(), match.end()):
            if body[position] not in "\r\n":
                masked[position] = " "
    return "".join(masked)


def processed_files(body, *, with_skipped=False, pre_masked=False, markup_body=None):
    body = body or ""
    scan_body = body if pre_masked else mask_closed_markdown_fences(body)
    scan_body = mask_closed_html_comments(scan_body)
    if markup_body is None:
        markup_body = mask_inline_code_spans(scan_body)
    else:
        # Some callers pass markup masked on the full comment before slicing
        # a head-bound range. Apply the same offset-preserving HTML comment
        # mask after slicing so both parser entry points see identical markup.
        markup_body = mask_closed_html_comments(markup_body)

    # Only a real HTML summary title is a declaration. Count sections, not
    # raw phrase occurrences in prose or examples. Each section is bounded by
    # its own summary/details tags so duplicate declarations cannot be hidden.
    summary_openings = list(re.finditer(r"<summary\b[^>]*>", markup_body, re.I))
    selected_sections = []
    for index, opening in enumerate(summary_openings):
        next_open = (summary_openings[index + 1].start()
                     if index + 1 < len(summary_openings) else len(markup_body))
        segment = markup_body[opening.end():next_open]
        details_close = re.search(r"</details\s*>", segment, re.I)
        boundary = opening.end() + details_close.start() if details_close else next_open
        before_boundary = markup_body[opening.end():boundary]
        closing = re.search(r"</summary\s*>", before_boundary, re.I)
        if closing is None:
            partial_text = " ".join(
                unescape(re.sub(r"<[^>]*>", "", before_boundary)).split())
            need(not re.match(r"^Files\s+selected\s+for\s+processing\b", partial_text, re.I),
                 "CodeRabbit processed-file section is present but malformed (unterminated summary)")
            continue

        summary_content = before_boundary[:closing.start()]
        header = " ".join(unescape(re.sub(r"<[^>]*>", "", summary_content)).split())
        if re.match(r"^Files\s+selected\s+for\s+processing\b", header, re.I):
            section_start = opening.end() + closing.end()
            selected_sections.append((header, section_start, boundary))

    need(selected_sections, "CodeRabbit omitted its explicit processed-file list")
    need(len(selected_sections) == 1,
         "CodeRabbit must declare exactly one processed-file section; refusing ambiguous coverage")
    header, section_start, section_end = selected_sections[0]
    count_match = re.fullmatch(
        r"Files\s+selected\s+for\s+processing\s*:\s*(\d+)",
        header, re.I,
    )
    need(count_match is not None,
         "CodeRabbit omitted its explicit processed-file list: processed-file section has an unparseable count")
    expected = int(count_match.group(1))
    marker = chr(96)
    selected = []
    for line in scan_body[section_start:section_end].splitlines():
        found = re.match(r"^\s*[*-]\s+" + re.escape(marker) + r"([^" + re.escape(marker) + r"]+)" +
                         re.escape(marker) + r"\s*$", line)
        if found:
            selected.append(found.group(1).strip())
    need(len(selected) == expected, f"CodeRabbit declared {expected} files but listed {len(selected)}")
    need(len(selected) == len(set(selected)), "CodeRabbit processed-file list contains duplicate paths")

    # A selected path that CodeRabbit explicitly skips as similar to a prior
    # change is not evidence that the current review inspected the file.
    # Inspect summary headers only: prose that merely mentions the phrase is
    # not a skipped-file declaration. Keep the count inside that same summary
    # so malformed headers cannot consume text from later sections.
    # Parse every <summary> opening separately. A malformed earlier summary
    # must never consume the closing tag (or the title) of a later summary.
    summary_openings = list(re.finditer(r"<summary\b[^>]*>", markup_body, re.I))
    skipped_headers = []
    for index, opening in enumerate(summary_openings):
        next_open = (summary_openings[index + 1].start()
                     if index + 1 < len(summary_openings) else len(markup_body))
        segment = markup_body[opening.end():next_open]
        details_close = re.search(r"</details\s*>", segment, re.I)
        boundary = opening.end() + details_close.start() if details_close else next_open
        before_boundary = markup_body[opening.end():boundary]
        closing = re.search(r"</summary\s*>", before_boundary, re.I)
        if closing is None:
            partial_text = " ".join(unescape(re.sub(r"<[^>]*>", "", before_boundary)).split())
            need(not re.match(r"^Files\s+skipped\s+from\s+review\b", partial_text, re.I),
                 "CodeRabbit skipped-file section is present but malformed (unterminated summary)")
            continue

        summary_content = before_boundary[:closing.start()]
        header = " ".join(unescape(re.sub(r"<[^>]*>", "", summary_content)).split())
        if re.match(r"^Files\s+skipped\s+from\s+review\b", header, re.I):
            skipped_headers.append({
                "start": opening.start(),
                "end": opening.end() + closing.end(),
                "header": header,
            })

    if not skipped_headers:
        # Absence is different from malformed evidence. After checking every
        # summary opening above, retain the original selected-file list when
        # there is no skipped-file section at all.
        return (selected, set()) if with_skipped else selected

    need(len(skipped_headers) == 1,
         "CodeRabbit skipped-file section appears more than once; refusing ambiguous coverage")

    summary = skipped_headers[0]
    header = summary["header"]
    count_match = re.fullmatch(
        r"Files\s+skipped\s+from\s+review\b[^:]*:\s*(\d+)",
        header, re.I,
    )
    need(count_match is not None,
         "CodeRabbit skipped-file section is present but malformed (unparseable count or structure)")
    skipped_expected = int(count_match.group(1))

    details_start = enclosing_details_start(markup_body, summary["start"])
    depth = 0
    details_end = None
    for tag in re.finditer(r"</?details\b[^>]*>", markup_body[details_start:], re.I | re.S):
        token = tag.group(0)
        if token.startswith("</"):
            depth -= 1
        else:
            depth += 1
        if depth == 0:
            details_end = details_start + tag.start()
            break
    need(details_end is not None and details_end >= summary["end"],
         "CodeRabbit skipped-file section is present but malformed (unterminated details section)")

    skipped = []
    for line in scan_body[summary["end"]:details_end].splitlines():
        found = re.match(r"^\s*[*-]\s+(.+?)\s*$", line)
        if found:
            skipped.append(found.group(1).strip().strip(chr(96)))
    need(len(skipped) == skipped_expected,
         f"CodeRabbit declared {skipped_expected} skipped files but listed {len(skipped)}")
    need(len(skipped) == len(set(skipped)), "CodeRabbit skipped-file list contains duplicate paths")
    need(set(skipped).issubset(set(selected)),
         "CodeRabbit skipped-file list contains paths absent from the selected-file list")
    skipped_set = set(skipped)
    processed = [path for path in selected if path not in skipped_set]
    return (processed, skipped_set) if with_skipped else processed


def latest_review(reviews, sha, login):
    candidates = [item for item in reviews
                  if (item.get("user") or {}).get("login") == login
                  and item.get("commit_id") == sha
                  and item.get("state") != "PENDING"]
    # CodeRabbit round 13 (2026-11-17, assertive full review on head
    # 445dc368): a submitted_at TIE in the verdict selector resolves to the
    # LATER position in the response — the same tiebreaker declaring_review
    # already applies (round 12). Python's max() is stable and returns the
    # FIRST maximal element, so a tie between an earlier APPROVED and a
    # later CHANGES_REQUESTED/DISMISSED review on the same head would read
    # the APPROVED as "newest" and pass a head the chronologically newer
    # blocking review rejects. GitHub returns reviews in submission order,
    # so the later response position is the newer submission; the
    # (submitted_at, position) descending key selects it — fail-closed
    # either way, and consistent with the gate workflow's newest-review
    # verdict model.
    for _, item in sorted(enumerate(candidates),
                          key=lambda pair: (pair[1].get("submitted_at") or "", pair[0]),
                          reverse=True):
        return item
    return None


def candidate_review_snapshot(reviews, sha, login):
    """Stable evidence fingerprint for the current verdict and review baseline.

    Include every completed CodeRabbit review on this head plus all blocking
    reviews that can select the incremental review-range start. If any of
    these records changes while an App-comment declaration is being checked,
    the verifier must restart rather than report PASS from a stale snapshot.
    """
    blocking_states = {"CHANGES_REQUESTED", "DISMISSED"}
    return tuple(
        (item.get("id"), item.get("commit_id"), item.get("state"),
         item.get("submitted_at"), item.get("body") or "")
        for item in reviews
        if (item.get("user") or {}).get("login") == login
        and item.get("state") != "PENDING"
        and (item.get("commit_id") == sha or item.get("state") in blocking_states)
    )


def verify_coderabbit_check_on_head(client, head_sha):
    """Require CodeRabbit's successful service check on the exact coverage head.

    The trusted review-verdict workflow and this verifier read PR state in
    separate requests. When App-comment evidence is used, independently bind
    the service check to the SHA whose files this verifier actually covers.
    The formal Review object remains the verdict authority.
    """
    runs = [
        item for item in client.checks(head_sha)
        if item.get("name") == "CodeRabbit"
        and (item.get("app") or {}).get("slug") == "coderabbitai"
    ]
    need(runs, f"no CodeRabbit check run is registered on candidate head {head_sha}")
    latest = max(
        enumerate(runs),
        key=lambda pair: (
            pair[1].get("started_at") or pair[1].get("created_at") or "",
            pair[1].get("id") if isinstance(pair[1].get("id"), int) else pair[0],
        ),
    )[1]
    need(latest.get("head_sha") == head_sha,
         f"CodeRabbit check run is not bound to exact candidate head {head_sha}")
    need(latest.get("status") == "completed" and latest.get("conclusion") == "success",
         f"latest CodeRabbit check run on candidate head {head_sha} is not successful "
         f"(status={latest.get('status')}, conclusion={latest.get('conclusion')})")


def verify_final_candidate_state(client, number, candidate, initial_reviews,
                                require_head_review, app_declaration=None,
                                manual_review_items=None, shard_review_items=None):
    """Revalidate coverage evidence and finish with a live candidate-PR read.

    Counted review shards are re-fetched and their mutable App declarations,
    verdicts, and branch activity are revalidated. If the candidate uses an
    App declaration, it is read again after all shard checks, then the
    candidate verdict is re-read. These independent GitHub resources are not
    atomic; each snapshot is bounded by surrounding identity/activity reads.
    Review threads are re-read after the last review-history and
    service-check reads — for the candidate and every counted shard — so a
    thread reopened during those requests cannot survive a stale PASS.
    The candidate PR is the final remote read immediately before PASS.
    """
    for shard in shard_review_items or []:
        shard_number = shard["pr_number"]
        current_shard = client.pull(shard_number)
        need(current_shard.get("state") == "open",
             f"shard PR #{shard_number} closed while verifying coverage")
        need(current_shard.get("base", {}).get("ref") == shard["base_ref"] == "main"
             and current_shard.get("base", {}).get("sha") == shard["base_sha"],
             f"shard PR #{shard_number} base changed while verifying coverage")
        current_head = current_shard.get("head") or {}
        need(current_head.get("sha") == shard["head_sha"]
             and current_head.get("ref") == shard["head_ref"]
             and (current_head.get("repo") or {}).get("full_name") == shard["head_repo"],
             f"shard PR #{shard_number} head changed while verifying coverage")
        final_shard_reviews = client.reviews(shard_number)
        require_zero_findings_on_reviews(
            final_shard_reviews, shard["head_sha"], BOT,
            f"final review shard PR #{shard_number}")
        require_zero_findings_in_unresolved_threads(
            client.review_threads(shard_number),
            f"final review shard PR #{shard_number}")
        final_shard_review = exact_review(
            final_shard_reviews, shard["review_id"], shard["head_sha"], BOT, GOOD_STATES)
        # Round 1 on #891 (eligibility): revalidate the recorded review when
        # its declaration lives in the review BODY — same declaring_review
        # rules as the initial loop. App-comment declarations are
        # revalidated by their own comment path below.
        if declares_processed_files(final_shard_review.get("body", "")):
            final_eligible, _ = declaring_review(
                final_shard_reviews, shard["head_sha"], BOT, GOOD_STATES, with_skipped=True)
            need(final_eligible is not None and final_eligible.get("id") == final_shard_review["id"],
                 f"shard PR #{shard_number} recorded review {shard['review_id']} is no longer the eligible coverage declaration on this head")
        # Round 1 on #890 (separation): same rule as the initial shard loop —
        # the newest review must be an APPROVED, but the coverage
        # declaration review and the newest approval may differ.
        final_newest_shard = latest_review(final_shard_reviews, shard["head_sha"], BOT)
        need(final_newest_shard is not None
             and final_newest_shard.get("state") == "APPROVED",
             f"shard PR #{shard_number} latest CodeRabbit review is not APPROVED")
        need(
            candidate_review_snapshot(final_shard_reviews, shard["head_sha"], BOT)
            == shard["review_snapshot"],
            f"shard PR #{shard_number} review evidence changed while verifying coverage",
        )
        shard_app_declaration = shard.get("app_declaration")
        if shard_app_declaration is None:
            final_selected, final_skipped = processed_files(
                final_shard_review.get("body", ""), with_skipped=True)
            need(
                final_selected == shard["selected_files"]
                and final_skipped == set(shard.get("skipped_files", [])),
                f"shard PR #{shard_number} processed-file declaration changed while verifying coverage",
            )
        else:
            latest_shard_push = _head_pushed_at(
                client, shard["head_sha"], current_shard)
            need(latest_shard_push == shard_app_declaration["head_pushed_at"],
                 f"shard PR #{shard_number} branch activity changed while verifying its CodeRabbit App declaration")
            refreshed_comment, refreshed_declaration = declaring_bot_comment(
                client,
                client.issue_comments(shard_number),
                final_shard_reviews,
                shard["head_sha"],
                BOT,
                head_pushed_at=shard_app_declaration["head_pushed_at"],
                expected_range_start_sha=shard_app_declaration["expected_range_start_sha"],
                with_skipped=True,
            )
            need(
                refreshed_comment is not None
                and refreshed_comment.get("id") == shard_app_declaration["comment_id"]
                and refreshed_declaration[0] == shard["selected_files"]
                and refreshed_declaration[1] == set(shard.get("skipped_files", [])),
                f"shard PR #{shard_number} CodeRabbit App declaration changed while verifying coverage",
            )

            # The App-comment read is mutable evidence. Re-read the shard PR
            # and branch activity after it so an away-and-back push cannot
            # reuse a declaration from an earlier push round with the same SHA.
            post_comment_shard = client.pull(shard_number)
            need(post_comment_shard.get("state") == "open",
                 f"shard PR #{shard_number} closed after its CodeRabbit App declaration was read")
            need(post_comment_shard.get("base", {}).get("ref") == shard["base_ref"] == "main"
                 and post_comment_shard.get("base", {}).get("sha") == shard["base_sha"],
                 f"shard PR #{shard_number} base changed after its CodeRabbit App declaration was read")
            post_comment_head = post_comment_shard.get("head") or {}
            need(post_comment_head.get("sha") == shard["head_sha"]
                 and post_comment_head.get("ref") == shard["head_ref"]
                 and (post_comment_head.get("repo") or {}).get("full_name") == shard["head_repo"],
                 f"shard PR #{shard_number} head changed after its CodeRabbit App declaration was read")
            post_comment_push = _head_pushed_at(
                client, shard["head_sha"], post_comment_shard)
            need(post_comment_push == shard_app_declaration["head_pushed_at"],
                 f"shard PR #{shard_number} branch activity changed after its CodeRabbit App declaration was read")

            # A shard review may be dismissed or superseded while the App
            # declaration (including its GraphQL editor snapshot) is being
            # fetched. Re-read review history after that evidence and require
            # the same exact, latest accepted review snapshot before counting it.
            # Require CodeRabbit's successful service check on this exact
            # shard SHA before taking the final formal review-history snapshot.
            verify_coderabbit_check_on_head(client, shard["head_sha"])
            post_comment_shard_reviews = client.reviews(shard_number)
            require_zero_findings_on_reviews(
                post_comment_shard_reviews, shard["head_sha"], BOT,
                f"post-comment review shard PR #{shard_number}")
            post_comment_shard_review = exact_review(
                post_comment_shard_reviews,
                shard["review_id"],
                shard["head_sha"],
                BOT,
                GOOD_STATES,
            )
            post_comment_latest_shard = latest_review(
                post_comment_shard_reviews, shard["head_sha"], BOT)
            need(post_comment_latest_shard is not None
                 and post_comment_latest_shard.get("id") == post_comment_shard_review["id"]
                 and post_comment_latest_shard.get("state") == "APPROVED",
                 f"shard PR #{shard_number} review is no longer the latest accepted review after its CodeRabbit App declaration was read")
            need(
                candidate_review_snapshot(
                    post_comment_shard_reviews, shard["head_sha"], BOT)
                == shard["review_snapshot"],
                f"shard PR #{shard_number} review evidence changed after its CodeRabbit App declaration was read",
            )

            # Review history is now the final formal verdict snapshot. Re-read
            # the mutable App comment and GraphQL editor metadata afterwards;
            # an edit during the review-history request must not leave stale
            # declaration content paired with unchanged review evidence.
            final_app_comment, final_app_declaration = declaring_bot_comment(
                client,
                client.issue_comments(shard_number),
                post_comment_shard_reviews,
                shard["head_sha"],
                BOT,
                head_pushed_at=shard_app_declaration["head_pushed_at"],
                expected_range_start_sha=shard_app_declaration["expected_range_start_sha"],
                with_skipped=True,
            )
            need(
                final_app_comment is not None
                and final_app_comment.get("id") == shard_app_declaration["comment_id"]
                and final_app_declaration[0] == shard["selected_files"]
                and final_app_declaration[1] == set(shard.get("skipped_files", [])),
                f"shard PR #{shard_number} CodeRabbit App declaration changed after final shard review-history read",
            )

            # The final App declaration read is mutable. Re-read the formal
            # review history AFTER it so a dismissal or superseding verdict
            # during the comment/editor lookup cannot retain stale shard approval.
            final_app_reviews = client.reviews(shard_number)
            require_zero_findings_on_reviews(
                final_app_reviews, shard["head_sha"], BOT,
                f"final App review shard PR #{shard_number}")
            final_app_review = exact_review(
                final_app_reviews, shard["review_id"], shard["head_sha"], BOT, GOOD_STATES)
            final_app_latest = latest_review(final_app_reviews, shard["head_sha"], BOT)
            need(final_app_latest is not None
                 and final_app_latest.get("id") == final_app_review["id"]
                 and final_app_latest.get("state") == "APPROVED",
                 f"shard PR #{shard_number} review is no longer the latest accepted review after final CodeRabbit App declaration read")
            need(
                candidate_review_snapshot(final_app_reviews, shard["head_sha"], BOT)
                == shard["review_snapshot"],
                f"shard PR #{shard_number} review evidence changed after final CodeRabbit App declaration read",
            )

            # Recheck shard identity and branch activity after that final App
            # snapshot. The candidate PR remains the last remote request.
            final_app_shard = client.pull(shard_number)
            need(final_app_shard.get("state") == "open",
                 f"shard PR #{shard_number} closed after its final CodeRabbit App declaration was read")
            need(final_app_shard.get("base", {}).get("ref") == shard["base_ref"] == "main"
                 and final_app_shard.get("base", {}).get("sha") == shard["base_sha"],
                 f"shard PR #{shard_number} base changed after its final CodeRabbit App declaration was read")
            final_app_head = final_app_shard.get("head") or {}
            need(final_app_head.get("sha") == shard["head_sha"]
                 and final_app_head.get("ref") == shard["head_ref"]
                 and (final_app_head.get("repo") or {}).get("full_name") == shard["head_repo"],
                 f"shard PR #{shard_number} head changed after its final CodeRabbit App declaration was read")
            final_app_push = _head_pushed_at(
                client, shard["head_sha"], final_app_shard)
            need(final_app_push == shard_app_declaration["head_pushed_at"],
                 f"shard PR #{shard_number} branch activity changed after final shard review-history read")

        # Threads were first read before this loop's review-history,
        # App-declaration, and service-check reads. A CodeRabbit thread can
        # be reopened during any of those requests, so re-read the shard's
        # thread store after the last of them before counting its review.
        # Round 1 on #900 (final App-comment re-scan): the App-comment
        # findings scan is re-run after those same reads too — the coverage
        # declaration's source never gates it, so a marker published in a
        # shard App comment during the final reads cannot survive a stale
        # PASS even when every shard declared in the review body.
        scan_current_app_comment_for_findings(
            client, shard_number, shard["head_sha"],
            f" on shard PR #{shard_number}")
        require_zero_findings_in_unresolved_threads(
            client.review_threads(shard_number),
            f"final review shard PR #{shard_number}")

    current = client.pull(number)
    need(current.get("state") == "open",
         "candidate PR closed while verifying coverage; re-run this gate")
    need(current.get("base", {}).get("ref") == candidate["base"]["ref"] == "main"
         and current.get("base", {}).get("sha") == candidate["base"]["sha"],
         "candidate PR base changed while verifying coverage; re-run this gate")
    need(current.get("head", {}).get("sha") == candidate["head"]["sha"]
         and current.get("head", {}).get("ref") == candidate["head"].get("ref")
         and (current.get("head", {}).get("repo") or {}).get("full_name")
             == (candidate.get("head", {}).get("repo") or {}).get("full_name"),
         "candidate PR head changed while verifying coverage")

    if app_declaration is not None:
        latest_head_pushed_at = _head_pushed_at(
            client, current["head"]["sha"], current)
        need(latest_head_pushed_at == app_declaration["head_pushed_at"],
             "candidate branch push activity changed while verifying the CodeRabbit App declaration; re-run this gate")

        refreshed_comment, refreshed_declaration = declaring_bot_comment(
            client,
            client.issue_comments(number),
            initial_reviews,
            candidate["head"]["sha"],
            BOT,
            head_pushed_at=app_declaration["head_pushed_at"],
            expected_range_start_sha=app_declaration["expected_range_start_sha"],
            with_skipped=True,
        )
        need(
            refreshed_comment is not None
            and refreshed_comment.get("id") == app_declaration["comment_id"]
            and refreshed_declaration[0] == app_declaration["selected"]
            and refreshed_declaration[1] == set(app_declaration.get("skipped", [])),
            "CodeRabbit App declaration changed while verifying coverage; re-run this gate",
        )

    final_reviews = client.reviews(number)
    require_zero_findings_on_reviews(
        final_reviews, candidate["head"]["sha"], BOT, f"final candidate PR #{number}")
    require_zero_findings_in_unresolved_threads(
        client.review_threads(number), f"final candidate PR #{number}")
    final_latest = latest_review(final_reviews, candidate["head"]["sha"], BOT)
    if require_head_review:
        need(final_latest is not None and final_latest.get("state") == "APPROVED",
             "the latest CodeRabbit review changed or is no longer acceptable while verifying candidate coverage; re-run this gate")
    else:
        need(final_latest is None or final_latest.get("state") == "APPROVED",
             "a blocking CodeRabbit verdict arrived while verifying candidate coverage; re-run this gate")
    need(
        candidate_review_snapshot(final_reviews, candidate["head"]["sha"], BOT)
        == candidate_review_snapshot(initial_reviews, candidate["head"]["sha"], BOT),
        "CodeRabbit review evidence changed while verifying candidate coverage",
    )

    # A reused App comment can be edited after the first declaration re-read,
    # including while the final review-history query is in flight. Revalidate
    # the exact comment against the FINAL review snapshot now. This is the last
    # evidence read before the final live PR read, so an edit after a review
    # cannot be hidden by a stable PR head or activity timestamp.
    if app_declaration is not None:
        refreshed_comment, refreshed_declaration = declaring_bot_comment(
            client,
            client.issue_comments(number),
            final_reviews,
            candidate["head"]["sha"],
            BOT,
            head_pushed_at=app_declaration["head_pushed_at"],
            expected_range_start_sha=app_declaration["expected_range_start_sha"],
            with_skipped=True,
        )
        need(
            refreshed_comment is not None
            and refreshed_comment.get("id") == app_declaration["comment_id"]
            and refreshed_declaration[0] == app_declaration["selected"]
            and refreshed_declaration[1] == set(app_declaration.get("skipped", [])),
            "CodeRabbit App declaration changed after final review-history read; re-run this gate",
        )

        # The App declaration read above is the last mutable declaration
        # evidence. Re-check exact branch activity after it, not before it:
        # a branch can move away from this SHA and back while the PR snapshot
        # still looks identical.
        final_head_pushed_at = _head_pushed_at(
            client, candidate["head"]["sha"], current)
        need(final_head_pushed_at == app_declaration["head_pushed_at"],
             "candidate branch push activity changed after the final App declaration read; re-run this gate")

    # For each App-backed shard, branch activity is read both before and
    # after its final review-history snapshot. This detects a push-away-and-
    # return during that request. The review snapshot is the point-in-time
    # verdict; later GitHub reads cannot make the independent resources atomic.
    for shard in shard_review_items or []:
        declaration = shard.get("app_declaration")
        if declaration is None:
            continue
        shard_number = shard["pr_number"]
        final_shard = client.pull(shard_number)
        need(final_shard.get("state") == "open",
             f"shard PR #{shard_number} closed after final review-history verification")
        need(final_shard.get("base", {}).get("ref") == shard["base_ref"] == "main"
             and final_shard.get("base", {}).get("sha") == shard["base_sha"],
             f"shard PR #{shard_number} base changed after final review-history verification")
        final_shard_head = final_shard.get("head") or {}
        need(final_shard_head.get("sha") == shard["head_sha"]
             and final_shard_head.get("ref") == shard["head_ref"]
             and (final_shard_head.get("repo") or {}).get("full_name") == shard["head_repo"],
             f"shard PR #{shard_number} head changed after final review-history verification")
        final_shard_push = _head_pushed_at(
            client, shard["head_sha"], final_shard)
        need(final_shard_push == declaration["head_pushed_at"],
             f"shard PR #{shard_number} branch activity changed after final shard review-history verification; re-run this gate")

        final_shard_reviews = client.reviews(shard_number)
        require_zero_findings_on_reviews(
            final_shard_reviews, shard["head_sha"], BOT, "zero-findings review snapshot")
        final_shard_review = exact_review(
            final_shard_reviews, shard["review_id"], shard["head_sha"], BOT, GOOD_STATES)
        final_shard_latest = latest_review(
            final_shard_reviews, shard["head_sha"], BOT)
        need(final_shard_latest is not None
             and final_shard_latest.get("id") == final_shard_review["id"]
             and final_shard_latest.get("state") == "APPROVED",
             f"shard PR #{shard_number} review is no longer the latest accepted review after final branch activity verification")
        need(
            candidate_review_snapshot(final_shard_reviews, shard["head_sha"], BOT)
            == shard["review_snapshot"],
            f"shard PR #{shard_number} review evidence changed after final branch activity verification",
        )
        # The review-history request is itself a race window: the branch may
        # move away from the reviewed SHA and return while GitHub serves the
        # review snapshot. Re-read activity after that snapshot as well.
        post_review_shard_push = _head_pushed_at(
            client, shard["head_sha"], final_shard)
        need(post_review_shard_push == declaration["head_pushed_at"],
             f"shard PR #{shard_number} branch activity changed during final shard review-history read; re-run this gate")

        # Recheck the shard's independent CodeRabbit service status AFTER its
        # final App declaration snapshot, then make the formal review verdict
        # the later read. The service check cannot replace that verdict.
        verify_coderabbit_check_on_head(client, shard["head_sha"])
        post_check_shard_reviews = client.reviews(shard_number)
        require_zero_findings_on_reviews(
            post_check_shard_reviews, shard["head_sha"], BOT, "zero-findings review snapshot")
        post_check_shard_review = exact_review(
            post_check_shard_reviews, shard["review_id"], shard["head_sha"],
            BOT, GOOD_STATES)
        post_check_shard_latest = latest_review(
            post_check_shard_reviews, shard["head_sha"], BOT)
        need(post_check_shard_latest is not None
             and post_check_shard_latest.get("id") == post_check_shard_review["id"]
             and post_check_shard_latest.get("state") == "APPROVED",
             f"shard PR #{shard_number} review is no longer the latest accepted review after the final CodeRabbit service check")
        need(
            candidate_review_snapshot(
                post_check_shard_reviews, shard["head_sha"], BOT)
            == shard["review_snapshot"],
            f"shard PR #{shard_number} review evidence changed during the final CodeRabbit service-check read",
        )
        post_check_shard_push = _head_pushed_at(
            client, shard["head_sha"], final_shard)
        need(post_check_shard_push == declaration["head_pushed_at"],
             f"shard PR #{shard_number} branch activity changed during the final CodeRabbit service-check read")
        # The service-check and review-history reads above can overlap a
        # reopened CodeRabbit thread on this shard; re-read its thread store
        # after the last of them.
        require_zero_findings_in_unresolved_threads(
            client.review_threads(shard_number),
            f"final review shard PR #{shard_number}")

    # The shard loop above is the last independent review-shard read. When
    # the candidate itself uses an App comment, re-read that declaration only
    # after all shard reads; then re-read the candidate verdict after the
    # comment and its branch-activity check. This prevents a shard's late
    # verification requests from invalidating candidate coverage unnoticed.
    has_app_backed_shards = any(
        shard.get("app_declaration") is not None
        for shard in (shard_review_items or [])
    )
    if app_declaration is not None:
        verify_coderabbit_check_on_head(client, candidate["head"]["sha"])
        post_shard_candidate_reviews = client.reviews(number)
        require_zero_findings_on_reviews(
            post_shard_candidate_reviews, candidate["head"]["sha"], BOT, "zero-findings review snapshot")
        post_shard_candidate_latest = latest_review(
            post_shard_candidate_reviews, candidate["head"]["sha"], BOT)
        if require_head_review:
            need(post_shard_candidate_latest is not None
                 and post_shard_candidate_latest.get("state") == "APPROVED",
                 "latest CodeRabbit review changed after the final App declaration read or final shard verification; re-run this gate")
        else:
            need(post_shard_candidate_latest is None
                 or post_shard_candidate_latest.get("state") == "APPROVED",
                 "a blocking CodeRabbit verdict arrived after final shard verification; re-run this gate")
        need(
            candidate_review_snapshot(
                post_shard_candidate_reviews, candidate["head"]["sha"], BOT)
            == candidate_review_snapshot(
                initial_reviews, candidate["head"]["sha"], BOT),
            "CodeRabbit review evidence changed after final shard verification; re-run this gate",
        )

        post_shard_candidate_comment, post_shard_candidate_declaration = declaring_bot_comment(
            client,
            client.issue_comments(number),
            post_shard_candidate_reviews,
            candidate["head"]["sha"],
            BOT,
            head_pushed_at=app_declaration["head_pushed_at"],
            expected_range_start_sha=app_declaration["expected_range_start_sha"],
            with_skipped=True,
        )
        need(
            post_shard_candidate_comment is not None
            and post_shard_candidate_comment.get("id") == app_declaration["comment_id"]
            and post_shard_candidate_declaration[0] == app_declaration["selected"]
            and post_shard_candidate_declaration[1] == set(app_declaration.get("skipped", [])),
            "CodeRabbit candidate App declaration changed after final shard verification; re-run this gate",
        )
        post_shard_candidate_push = _head_pushed_at(
            client, candidate["head"]["sha"], current)
        need(post_shard_candidate_push == app_declaration["head_pushed_at"],
             "candidate branch activity changed after its post-shard App declaration read; re-run this gate")

        # The final candidate verdict follows the post-shard comment snapshot.
        # This is a point-in-time ordering, not an atomic lock over GitHub's
        # independently mutable reviews, comments, and branch activity.
        post_evidence_reviews = client.reviews(number)
        require_zero_findings_on_reviews(
            post_evidence_reviews, candidate["head"]["sha"], BOT, "zero-findings review snapshot")
    elif has_app_backed_shards:
        post_evidence_reviews = client.reviews(number)
        require_zero_findings_on_reviews(
            post_evidence_reviews, candidate["head"]["sha"], BOT, "zero-findings review snapshot")
    else:
        post_evidence_reviews = final_reviews

    post_evidence_latest = latest_review(
        post_evidence_reviews, candidate["head"]["sha"], BOT)
    if require_head_review:
        need(post_evidence_latest is not None
             and post_evidence_latest.get("state") == "APPROVED",
             "the latest CodeRabbit review changed after the final App declaration read or final shard verification; re-run this gate")
    else:
        need(post_evidence_latest is None
             or post_evidence_latest.get("state") == "APPROVED",
             "a blocking CodeRabbit verdict arrived after the final App declaration read or final shard verification; re-run this gate")
    need(
        candidate_review_snapshot(
            post_evidence_reviews, candidate["head"]["sha"], BOT)
        == candidate_review_snapshot(
            initial_reviews, candidate["head"]["sha"], BOT),
        "CodeRabbit review evidence changed after final shard verification; re-run this gate",
    )
    if app_declaration is not None:
        # The final review-history read can overlap an App-comment edit. Read
        # the declaration again AFTER that verdict snapshot so a withdrawn or
        # edited candidate declaration cannot survive on stale content.
        final_candidate_comment, final_candidate_declaration = declaring_bot_comment(
            client,
            client.issue_comments(number),
            post_evidence_reviews,
            candidate["head"]["sha"],
            BOT,
            head_pushed_at=app_declaration["head_pushed_at"],
            expected_range_start_sha=app_declaration["expected_range_start_sha"],
            with_skipped=True,
        )
        need(
            final_candidate_comment is not None
            and final_candidate_comment.get("id") == app_declaration["comment_id"]
            and final_candidate_declaration[0] == app_declaration["selected"]
            and final_candidate_declaration[1] == set(app_declaration.get("skipped", [])),
            "candidate App declaration changed after final review-history read; re-run this gate",
        )

        # The declaration/editor read is itself a race window for both branch
        # activity and review history. Re-read branch activity after it, then
        # take a fresh review snapshot before evaluating bot verdicts/manual
        # approvals. Keep the candidate PR identity read as the final request.
        final_candidate_push = _head_pushed_at(
            client, candidate["head"]["sha"], current)
        need(final_candidate_push == app_declaration["head_pushed_at"],
             "candidate branch push activity changed after the final App declaration read; re-run this gate")
        final_candidate_reviews = client.reviews(number)
        require_zero_findings_on_reviews(
            final_candidate_reviews, candidate["head"]["sha"], BOT, "zero-findings review snapshot")
        final_candidate_latest = latest_review(
            final_candidate_reviews, candidate["head"]["sha"], BOT)
        if require_head_review:
            need(final_candidate_latest is not None
                 and final_candidate_latest.get("state") == "APPROVED",
                 "latest CodeRabbit review changed during the final App declaration read; re-run this gate")
        else:
            need(final_candidate_latest is None
                 or final_candidate_latest.get("state") == "APPROVED",
                 "a blocking CodeRabbit review arrived during the final App declaration read; re-run this gate")
        need(
            candidate_review_snapshot(
                final_candidate_reviews, candidate["head"]["sha"], BOT)
            == candidate_review_snapshot(
                post_evidence_reviews, candidate["head"]["sha"], BOT),
            "CodeRabbit review evidence changed during the final App declaration read; re-run this gate",
        )

        # This is the final declaration snapshot: it follows the final
        # candidate review-history read above. Recheck branch activity and the
        # independent CodeRabbit service status after the mutable comment read.
        final_snapshot_comment, final_snapshot_declaration = declaring_bot_comment(
            client,
            client.issue_comments(number),
            final_candidate_reviews,
            candidate["head"]["sha"],
            BOT,
            head_pushed_at=app_declaration["head_pushed_at"],
            expected_range_start_sha=app_declaration["expected_range_start_sha"],
            with_skipped=True,
        )
        need(
            final_snapshot_comment is not None
            and final_snapshot_comment.get("id") == app_declaration["comment_id"]
            and final_snapshot_declaration[0] == app_declaration["selected"]
            and final_snapshot_declaration[1] == set(app_declaration.get("skipped", [])),
            "candidate App declaration changed after final review-history read; re-run this gate",
        )
        final_snapshot_push = _head_pushed_at(
            client, candidate["head"]["sha"], current)
        need(final_snapshot_push == app_declaration["head_pushed_at"],
             "candidate branch activity changed after the final App declaration read; re-run this gate")
        verify_coderabbit_check_on_head(client, candidate["head"]["sha"])
        # The formal verdict is authoritative over the independent service
        # check. Re-read reviews AFTER the last CodeRabbit check so a blocking
        # review arriving during that request cannot leave a stale PASS.
        post_check_reviews = client.reviews(number)
        require_zero_findings_on_reviews(
            post_check_reviews, candidate["head"]["sha"], BOT,
            f"post-check candidate PR #{number}")
        post_check_latest = latest_review(
            post_check_reviews, candidate["head"]["sha"], BOT)
        if require_head_review:
            need(post_check_latest is not None
                 and post_check_latest.get("state") == "APPROVED",
                 "latest CodeRabbit review changed during the final service-check read; re-run this gate")
        else:
            need(post_check_latest is None
                 or post_check_latest.get("state") == "APPROVED",
                 "a blocking CodeRabbit review arrived during the final service-check read; re-run this gate")
        need(
            candidate_review_snapshot(
                post_check_reviews, candidate["head"]["sha"], BOT)
            == candidate_review_snapshot(
                final_candidate_reviews, candidate["head"]["sha"], BOT),
            "CodeRabbit review evidence changed during the final service-check read; re-run this gate",
        )
        final_candidate_reviews = post_check_reviews
        post_check_push = _head_pushed_at(
            client, candidate["head"]["sha"], current)
        need(post_check_push == app_declaration["head_pushed_at"],
             "candidate branch push activity changed during the final service-check read; re-run this gate")
    else:
        final_candidate_reviews = post_evidence_reviews

    # Manual approvals are checked against the latest review snapshot taken
    # after the final App declaration and branch-activity reads.
    for item in manual_review_items or []:
        if item.get("kind") != "manual-review":
            continue
        reviewer = item["reviewerLogin"]
        author = (candidate.get("user") or {}).get("login", "")
        need(reviewer not in {author, BOT}, "manual reviewer must be independent")
        review = exact_review(
            final_candidate_reviews, item["reviewId"], candidate["head"]["sha"],
            reviewer, {"APPROVED"})
        need(review.get("author_association") in {"OWNER", "MEMBER", "COLLABORATOR"},
             "manual reviewer must be a repository owner, member, or collaborator")
        latest = latest_review(final_candidate_reviews, candidate["head"]["sha"], reviewer)
        need(latest and latest.get("id") == review["id"],
             "manual review is not latest on candidate head")
        need(item["evidenceUrl"] == review.get("html_url") and bool(review.get("html_url")),
             "manual review evidence URL does not identify the recorded review")

    # Threads were first read before the review-history, App-declaration, and
    # service-check reads above. A CodeRabbit thread can be reopened or added
    # during any of those requests, so re-read the candidate's thread store
    # now — after the last review/service read — while the candidate identity
    # read stays the final remote request before PASS.
    # Round 1 on #900 (final App-comment re-scan): the candidate's App-comment
    # findings scan is re-run after the same reads — the coverage
    # declaration's source (review body or App comment) never gates it, so a
    # marker published in an App comment during the final reads cannot
    # survive a stale PASS.
    scan_current_app_comment_for_findings(client, number, candidate["head"]["sha"])
    require_zero_findings_in_unresolved_threads(
        client.review_threads(number), f"final candidate PR #{number}")

    # This is deliberately the final remote request before PASS.
    final_pull = client.pull(number)
    need(final_pull.get("state") == "open",
         "candidate PR closed after the final review-history read; re-run this gate")
    need(final_pull.get("base", {}).get("ref") == candidate["base"]["ref"] == "main"
         and final_pull.get("base", {}).get("sha") == candidate["base"]["sha"],
         "candidate PR base changed after the final review-history read; re-run this gate")
    final_head = final_pull.get("head") or {}
    need(final_head.get("sha") == candidate["head"]["sha"]
         and final_head.get("ref") == candidate["head"].get("ref")
         and (final_head.get("repo") or {}).get("full_name")
             == (candidate.get("head", {}).get("repo") or {}).get("full_name"),
         "candidate PR head changed after the final review-history read; re-run this gate")

def has_actionable_findings(body):
    """Return whether CodeRabbit's current-head review payload contains findings.

    CodeRabbit publishes substantive findings in its review body or in its
    authenticated App issue comment. The current review format marks those
    sections with actionable-findings-layout / cr-comment markers and
    severity badges. A clean file-processing declaration or analysis-only
    comment does not contain these markers.
    """
    body = body or ""
    if not body.strip():
        return False

    # Round 1 on #890 (fenced examples): the count-line, heading, and
    # HTML-marker checks run on fence-masked text (the same masking family
    # the parser uses) — an "Analysis chain" fenced example showing
    # "**Actionable comments posted: 1**" must not reject a clean APPROVED.
    # Fences are closed-block masking; real markers outside code examples
    # stay fully visible. Round 1 on #892: multi-line INLINE code spans
    # (a `` … `` example wrapping the count line across lines) are masked
    # too — the count detector is line-anchored against a single line, but
    # a multi-line span leaves the example's own line intact inside the
    # span; masking the whole span hides it. A real unquoted count line
    # outside any span stays detectable.
    scan_text = mask_inline_code_spans(
        mask_closed_html_comments(mask_closed_markdown_fences(body)))
    # Round 1 on #889 + #890 (literal file names / strong-wrapped heading):
    # a listed file can be named literally "docs/<img alt='minor'>.md"; a
    # raw-body badge scan then reads the file NAME as a badge. The badge
    # checks run on declaration-blanked text: every processed-file
    # declaration's listed names are blanked using the parser's OWN summary
    # title normalization (strong-wrapped and plain headings alike), so a
    # file name can never impersonate badge structure while real badges —
    # emitted by the provider outside any declaration — stay visible.
    # badge_text omits HTML-COMMENT masking: the markers are HTML comments
    # themselves and comment masking would hide the real ones. The
    # declaration blanking plus fence and inline-code masking keep listed
    # file names from impersonating markers.
    badge_text = _blank_declared_lists(
        mask_inline_code_spans(mask_closed_markdown_fences(body)))
    # Round 1 on #898 (ordinary comments): the badge/pre-merge STRUCTURE
    # checks run on the comment-masked variant of the blanked basis —
    # quoted examples inside ordinary HTML comments must not read as
    # badges or pre-merge failures. The SPECIAL CodeRabbit markers above
    # and below keep their comment-preserving basis (they ARE comments).
    badge_scan = mask_closed_html_comments(badge_text)

    # Round 1 on #887 (structure anchoring): the markers are matched in the
    # structure the provider actually emits — an HTML comment
    # ("<!-- cr-comment:v1:… -->", "<!-- actionable-findings-layout:v1 -->",
    # "<!-- severity:major -->") — never as a bare substring anywhere in the
    # body, which read marker-like text inside a REVIEWED FILE PATH as a
    # finding. The badge shape stays covered by the alt-attribute check
    # below, which is structure-anchored by construction.
    markers = (
        "actionable-findings-layout:v1",
        "cr-comment:v1:",
        "actionable-architecture-row:start",
        "severity:critical",
        "severity:major",
        "severity:minor",
        "severity:trivial",
    )
    # The markers are HTML comments themselves, so fence/comment masking
    # would hide the REAL ones; they run on the declaration-blanked badge
    # text instead — a listed file name can no longer impersonate one.
    if any(f"<!-- {marker}" in badge_text.lower() for marker in markers):
        return True

    if re.search(
        r"""<img\b[^>]*\balt=["'](?:critical|major|minor|nitpick|trivial|additional comments)["']""",
        badge_scan,
        re.I,
    ):
        return True
    if re.search(
        r"""!\[[^\]]*\]\([^)\s]*(?:critical|major|minor|nitpick|trivial)[^)\s]*\)"""
        r"""|<img\b[^>]*src=["'][^"']*(?:critical|major|minor|nitpick|trivial)""",
        badge_scan,
    ):
        return True

    # Round 1 on #887: heading skipping stays INSIDE the line ([ \t], never
    # \s*) — the same measured line-crossing pathology as the count-line
    # detector (every line-start attempt rescanned all following blank
    # lines). Heading detection, positive counts, and CRLF line endings
    # keep their existing behavior (the heading prefix never anchors at a
    # line end, so the \r? of the count-line detector is not needed here).
    if re.search(
        r"""(?im)^[ \t]*#{2,5}[ \t]*(?:Actionable comments|Review comments|Architecture Findings|Inline Comments)\b""",
        scan_text,
    ):
        return True

    # Real provider output (measured: #822 review 5860914051, #841 review
    # 5916782542, #821 review 5856959031, #826 review 5899122453, #816
    # review 5836875126): a standalone bold count line that carries NO
    # other marker in the body. A review in this shape — a COMMENTED body
    # whose findings are all inline — would otherwise read as clean, so a
    # later empty approval on the same head could pass it through. Block
    # on any positive count; zero stays clean. Whitespace stays INSIDE the
    # line ([ \t], never \s*) — line-crossing classes made every line-start
    # attempt rescan all following blank lines (measured round 5: 1.71s at
    # 1000 blank lines, 13.61s at 2000) — and the optional \r keeps CRLF
    # bodies detected.
    if re.search(
        r"""(?im)^[ \t]*(?:>[ \t]*)*(?:\*{1,2})?Actionable comments posted:[ \t]*[1-9]\d*[ \t]*(?:\*{1,2})?\r?$""",
        scan_text,
    ):
        return True

    # Round 1 on #895 (threadless findings): positive counts also appear
    # inside the "Outside diff range comments" and "Nitpick comments"
    # sections (measured on this repository) — findings published as plain
    # review-body text create NO review threads, so the thread checks
    # cannot see them. The count line may be quoted ("> "); the section
    # heading may be a Markdown heading or bold.
    if re.search(
        # Round 1 on #900 (linear quote prefix): each space belongs to
        # exactly one part of the prefix — the repeated group ends at a
        # quote mark (no trailing space class), and the space classes of the
        # optional details/heading-marker groups precede their tokens, so a
        # long quoted or space-padded prefix cannot split its spaces across
        # overlapping repetitions (measured exponential blowup: "> " * 22 +
        # "Walkthrough" cost ~5.9s under the old shape).
        r"""(?is)(?:^|\n)(?:[ \t]*>)*(?:[ \t]*<details\b[^>]*>(?:[ \t]*\n[ \t]*>)*(?:[ \t]*\n)*[ \t]*<summary\b[^>]*>\s*)?(?:[ \t]*(?:#{2,5}|\*\*|<strong>))?[ \t]*[^\n<]{0,40}?(?:Outside diff range comments|Nitpick comments)(?:\)?[ \t]*[:=]?[ \t]*\(?[1-9]\d*\)?|\b(?:.{0,2000}?^[ \t]*(?:>[ \t]*)*(?:\*{1,2})?Actionable comments posted:[ \t]*[1-9]\d*[ \t]*(?:\*{1,2})?\r?$))""",
        # Round 1 on #898 + #899 (listed names, ordinary comments): the
        # heading check runs on the declaration-blanked, comment-masked
        # basis — a listed file named "src/Nitpick comments (2).java" must
        # not read as a heading, and a heading quoted inside an ordinary
        # HTML comment must not either. Blanking keeps headings (they are
        # not inside declaration lists) intact; special CodeRabbit markers
        # keep their comment-preserving basis elsewhere.
        badge_scan,
    ):
        return True

    # Round 1 on #886 (confinement): the pre-merge failure scan is anchored
    # to the pre-merge checks' OWN evidence, never a free-text sweep of
    # everything after the section header — that read a reviewed file path
    # like src/warning/A.java as a warning row. Two measured shapes carry
    # the failure state: the section's status line ("Pre-merge checks:
    # N failed. …", with the same bold/whitespace tolerance as the
    # count-line detector) and the warning-row badge asset
    # (pre-merge-checks-warning.svg), emitted only by pre-merge rows.
    if re.search(
        r"""(?im)^[ \t]*\*{0,2}[ \t]*Pre-merge checks:[ \t]*[1-9]\d*[ \t]+failed\b""",
        badge_scan,
    ):
        return True
    # Round 1 on #888 + #891 (badge structure): the warning badge is matched
    # by its actual emitted structure — a Markdown image reference or an
    # HTML img whose SOURCE is the badge asset — on the same masked,
    # declaration-blanked basis as the other badge checks (a fenced example
    # or a reviewed file named docs/pre-merge-checks-warning.md reads as
    # neither).
    if re.search(
        r"""!\[[^\]]*\]\([^)\s]*pre-merge-checks-warning\.svg[^)]*\)"""
        r"""|<img\b[^>]*src=["'][^"']*pre-merge-checks-warning\.svg""",
        badge_scan,
    ):
        return True

    return False


def has_actionable_findings_pre_masked(masked_body):
    """Marker detection on ALREADY-MASKED text (the round-window basis).

    The same detector set as has_actionable_findings, minus the masking the
    caller already applied: the HTML markers (themselves comments — kept
    visible by the window basis), the count/heading/pre-merge line anchors,
    and the badge scans on the declaration-blanked basis the window already
    carries. No fence or comment masking is re-derived from the slice.
    """
    body = masked_body or ""
    if not body.strip():
        return False
    markers = (
        "actionable-findings-layout:v1",
        "cr-comment:v1:",
        "actionable-architecture-row:start",
        "severity:critical",
        "severity:major",
        "severity:minor",
        "severity:trivial",
    )
    # The window basis keeps HTML comments visible; a marker comment inside
    # a fenced example was already hidden by the caller's fence masking, so
    # a visible "<!-- marker" here is a REAL marker.
    if any(f"<!-- {marker}" in body.lower() for marker in markers):
        return True
    # Round 1 on #898: the STRUCTURE checks run on the comment-masked
    # variant — ordinary-comment quoting must not read as badges; the
    # SPECIAL markers above keep the comment-preserving basis.
    structure_scan = mask_closed_html_comments(body)
    if re.search(
        r"""<img\b[^>]*\balt=["'](?:critical|major|minor|nitpick|trivial|additional comments)["']""",
        structure_scan, re.I,
    ):
        return True
    if re.search(
        r"""!\[[^\]]*\]\([^)\s]*(?:critical|major|minor|nitpick|trivial)[^)\s]*\)"""
        r"""|<img\b[^>]*src=["'][^"']*(?:critical|major|minor|nitpick|trivial)""",
        structure_scan,
    ):
        return True
    # Round 1 on #896 (ordinary-comment masking): the count/heading checks
    # run on a variant with ORDINARY HTML comments hidden — a quoted
    # "<!-- Actionable comments posted: 1 -->" example inside the window
    # would otherwise read as a real count line. The SPECIAL finding
    # markers (cr-comment / severity / actionable-findings-layout) are
    # checked above on the window basis itself: they are the real markers
    # the round window exists to detect.
    line_anchors = mask_closed_html_comments(body)
    if re.search(
        r"""(?im)^[ \t]*(?:>[ \t]*)*(?:\*{1,2})?Actionable comments posted:[ \t]*[1-9]\d*[ \t]*(?:\*{1,2})?\r?$""",
        line_anchors,
    ):
        return True

    # Round 1 on #895 (threadless findings): positive counts also appear
    # inside the "Outside diff range comments" and "Nitpick comments"
    # sections (measured on this repository) — findings published as plain
    # review-body text create NO review threads, so the thread checks
    # cannot see them. The count line may be quoted ("> "); the section
    # heading may be a Markdown heading or bold. Round 1 on #896: a
    # positive count in the HEADING ITSELF blocks ("Nitpick comments (2)")
    # whether or not an "Actionable comments posted" line follows; a zero
    # heading never blocks.
    if re.search(
        # Round 1 on #900 (linear quote prefix): each space belongs to
        # exactly one part of the prefix — the repeated group ends at a
        # quote mark (no trailing space class), and the space classes of the
        # optional details/heading-marker groups precede their tokens, so a
        # long quoted or space-padded prefix cannot split its spaces across
        # overlapping repetitions (measured exponential blowup: "> " * 22 +
        # "Walkthrough" cost ~5.9s under the old shape).
        r"""(?is)(?:^|\n)(?:[ \t]*>)*(?:[ \t]*<details\b[^>]*>(?:[ \t]*\n[ \t]*>)*(?:[ \t]*\n)*[ \t]*<summary\b[^>]*>\s*)?(?:[ \t]*(?:#{2,5}|\*\*|<strong>))?[ \t]*[^\n<]{0,40}?(?:Outside diff range comments|Nitpick comments)(?:\)?[ \t]*[:=]?[ \t]*\(?[1-9]\d*\)?|\b(?:.{0,2000}?^[ \t]*(?:>[ \t]*)*(?:\*{1,2})?Actionable comments posted:[ \t]*[1-9]\d*[ \t]*(?:\*{1,2})?\r?$))""",
        line_anchors,
    ):
        return True
    if re.search(
        r"""(?im)^[ \t]*#{2,5}[ \t]*(?:Actionable comments|Review comments|Architecture Findings|Inline Comments)\b""",
        line_anchors,
    ):
        return True
    if re.search(
        r"""(?im)^[ \t]*\*{0,2}[ \t]*Pre-merge checks:[ \t]*[1-9]\d*[ \t]+failed\b""",
        structure_scan,
    ):
        return True
    if re.search(
        r"""!\[[^\]]*\]\([^)\s]*pre-merge-checks-warning\.svg[^)]*\)"""
        r"""|<img\b[^>]*src=["'][^"']*pre-merge-checks-warning\.svg""",
        structure_scan,
    ):
        return True
    return False


def require_zero_findings(body, source, pre_masked=False):
    """Fail closed when the current CodeRabbit review contains any finding.

    ``pre_masked`` marks text whose Markdown masking (fences, HTML comments,
    inline spans) was already applied by the caller — a round window sliced
    from a fully masked comment. Re-deriving fence context from a slice can
    misread a fence that opened before the window (its closer then reads as
    a fresh opener and masks the REST of the window, hiding real markers);
    the pre-masked path detects markers directly on the given text.
    """
    if pre_masked:
        if has_actionable_findings_pre_masked(body):
            raise GateError(
                f"CodeRabbit reported review findings in {source}; "
                "the zero-findings merge policy blocks this PR"
            )
        return
    if has_actionable_findings(body):
        raise GateError(
            f"CodeRabbit reported review findings in {source}; "
            "the zero-findings merge policy blocks this PR"
        )


def require_zero_findings_on_reviews(reviews, head_sha, login, source):
    """Reject findings in every formal CodeRabbit review attached to this head."""
    for review in reviews:
        if ((review.get("user") or {}).get("login") == login
                and review.get("commit_id") == head_sha
                and review.get("state") != "PENDING"):
            require_zero_findings(
                review.get("body", ""),
                f"{source} review {review.get('id')} on head {head_sha[:10]}",
            )


def require_zero_findings_in_unresolved_threads(threads, source):
    """Reject unresolved inline findings authored by CodeRabbit.

    Threads are read through GraphQL, where a GitHub App bot's login carries
    no ``[bot]`` suffix — REST reports "coderabbitai[bot]" for the same
    account while GraphQL reports "coderabbitai". The author comparison must
    accept both spellings, or every unresolved-thread check silently passes.
    """
    for thread in threads:
        if thread.get("isResolved") is True:
            continue
        for comment in thread.get("comments", []):
            author = (comment.get("author") or {}).get("login")
            if author is not None and author.removesuffix("[bot]") == BOT.removesuffix("[bot]"):
                raise GateError(
                    f"unresolved CodeRabbit inline comment in {source} "
                    f"(thread {thread.get('id')}, comment {comment.get('id')}); "
                    "the zero-findings merge policy blocks this PR"
                )


def _is_processed_files_title(title):
    """The parser's own normalized heading semantics (declares_processed_files).

    Matches "Files selected for processing" after tag stripping, entity
    unescaping, and whitespace collapsing — the strong-wrapped and plain
    forms alike. Shared with the declaration-blanking regex so a listed file
    name can never be read as a badge through a heading form the parser
    itself accepts (round 1 on #890).
    """
    return re.match(r"^Files\s+selected\s+for\s+processing\b", title, re.I) is not None


def _blank_declared_lists(text):
    """Blank every processed-file declaration's listed names, offsets kept.

    Uses the parser's own summary-title normalization (strong-wrapped,
    entity-escaped, or plain headings) to find the declaration blocks, then
    blanks each block character-for-character (newlines preserved) so the
    badge checks can never read a LISTED FILE NAME as badge structure.
    An UNCLOSED declaration (no ``</details>``) blanks only its bullet name
    lines: the undelimited tail stays visible for the findings scan —
    blanking it would swallow failure markers published after the list.
    """
    def _blank(match):
        return re.sub(r"[^\n]", " ", match.group(0))

    # Round 1 on #897 (comment-hidden headings): declaration ranges are
    # discovered on a comment-masked VIEW of the text (ordinary HTML
    # comments hidden — a <summary> heading inside one is quoted example,
    # not a declaration), and the SAME spans are applied to the passed
    # text: the masking is offset-preserving, so the spans transfer
    # exactly and real declarations stay blanked as before.
    result = text
    discovery = mask_closed_html_comments(text)
    while True:
        openings = list(re.finditer(r"<summary\b[^>]*>", discovery, re.I))
        replacements = []
        for index, opening in enumerate(openings):
            next_open = (openings[index + 1].start()
                        if index + 1 < len(openings) else len(discovery))
            segment = discovery[opening.end():next_open]
            details_close = re.search(r"</details\s*>", segment, re.I)
            boundary = opening.end() + details_close.start() if details_close else next_open
            before_boundary = discovery[opening.end():boundary]
            closing = re.search(r"</summary\s*>", before_boundary, re.I)
            title_source = before_boundary[:closing.start()] if closing else before_boundary
            title = " ".join(unescape(re.sub(r"<[^>]*>", "", title_source)).split())
            if _is_processed_files_title(title) or re.match(r"^Files\s+skipped\b", title, re.I):
                if details_close:
                    # Well-formed declaration: blank the whole block through
                    # its closing tag — bounded by the tag itself.
                    block_end = opening.end() + details_close.end()
                    replacements.append((opening.start(), block_end))
                elif closing is not None:
                    # Round 1 on #901 (unclosed declaration): blank ONLY the
                    # bullet name lines of the section. The previous
                    # whole-block blanking ran to the next summary or the
                    # end of text, swallowing every failure marker published
                    # after an unterminated declaration. Listed names stay
                    # masked (they must not masquerade as headings or
                    # badges), and the text after the list stays VISIBLE
                    # for the findings scan — an undelimited declaration
                    # fails visibly, the same deliberate-visibility rule
                    # that governs unclosed Markdown fences.
                    section_start = opening.end() + closing.end()
                    section_text = discovery[section_start:next_open]
                    for bullet in re.finditer(
                            r"(?m)^[ \t]*[*-][ \t]+[^\n]*", section_text):
                        replacements.append(
                            (section_start + bullet.start(),
                             section_start + bullet.end()))
                # An unterminated <summary> title cannot open a name region:
                # the title text itself is never a findings heading, and
                # blanking past an unterminated summary would repeat the
                # same fail-open swallow this round closes.
        if not replacements:
            return result
        # Capture the exact substrings BEFORE any splice: every replacement
        # span is computed against the SAME text state, and the blanked form
        # is character-for-character (newlines kept), so splicing them back
        # in any order preserves offsets exactly.
        captured = [(start, end, text[start:end]) for start, end in replacements]
        for start, end, original in sorted(captured, reverse=True):
            result = (result[:start]
                      + re.sub(r"[^\n]", " ", original)
                      + result[end:])
        return result


def declares_processed_files(body):
    """Detect real selected-file summary headings, including malformed ones.

    Detection uses the same normalized title semantics as processed_files but
    does not require a colon or numeric count. A malformed newest declaration
    must be sent to the strict parser and fail closed instead of falling back.
    """
    scan_body = mask_inline_code_spans(
        mask_closed_html_comments(mask_closed_markdown_fences(body or "")))
    openings = list(re.finditer(r"<summary\b[^>]*>", scan_body, re.I))
    for index, opening in enumerate(openings):
        next_open = (openings[index + 1].start()
                     if index + 1 < len(openings) else len(scan_body))
        segment = scan_body[opening.end():next_open]
        details_close = re.search(r"</details\s*>", segment, re.I)
        boundary = opening.end() + details_close.start() if details_close else next_open
        before_boundary = scan_body[opening.end():boundary]
        closing = re.search(r"</summary\s*>", before_boundary, re.I)
        title_source = before_boundary[:closing.start()] if closing else before_boundary
        title = " ".join(unescape(re.sub(r"<[^>]*>", "", title_source)).split())
        if re.match(r"^Files\s+selected\s+for\s+processing\b", title, re.I):
            return True
    return False


def declaring_review(reviews, sha, login, states, *, with_skipped=False):
    """Newest review on this head that declares its processed-file list.

    CodeRabbit's ``request_changes_workflow`` posts its substantive review
    (state COMMENTED, body carrying ``Files selected for processing: N``) and
    then, once the findings are resolved, a SECOND empty-bodied APPROVED
    review. Taking the chronologically newest review as the coverage evidence
    therefore reads an empty body and fails with "CodeRabbit omitted its
    explicit processed-file list" even though the head is fully declared —
    measured live on PR #819 and PR #820 (2026-11-12): the only review on each
    head is ``APPROVED`` with an empty body, while the declaration sits on the
    paired substantive review.

    Coverage evidence is the declaration, not the chronology: the verdict
    state still belongs to the newest review (the gate workflow enforces it,
    and a CHANGES_REQUESTED review is never a good state here), and every
    candidate accepted by this function must already carry one of ``states``
    on this exact head. A body WITHOUT a declaration header is not evidence
    and is skipped; a body WITH the header that fails to parse is a malformed
    declaration and raises — it must never be papered over by falling back to
    an older review. Returns ``(review, selected_paths)`` or
    ``(None, None)``; the caller fails closed on ``None``.

    Decision (documented on PR #842's review): a ``CHANGES_REQUESTED``
    review is deliberately NOT accepted as coverage evidence even when a
    later empty-bodied APPROVED lands on the same head. The declaration
    describes the files as they stood when changes were requested; letting
    an approval that asserts nothing resurrect that declaration would
    weaken the fail-closed posture. No same-head CHANGES_REQUESTED-then-
    empty-APPROVED pair has been observed on this repository (measured on
    the #819/#820 review histories), and the escape if one ever appears is
    the proven one: a fresh review on the head.
    """
    newest_blocking = max(
        (item.get("submitted_at") or "" for item in reviews
         if (item.get("user") or {}).get("login") == login
         and item.get("commit_id") == sha
         and item.get("state") not in GOOD_STATES
         and item.get("state") != "PENDING"),
        default="",
    )
    candidates = [item for item in reviews
                  if (item.get("user") or {}).get("login") == login
                  and item.get("commit_id") == sha
                  and item.get("state") in states
                  and declares_processed_files(item.get("body", ""))
                  # A later empty approval cannot revive a declaration that
                  # predates a blocking same-head review. Equal timestamps
                  # fail closed because GitHub timestamps have 1-second precision.
                  and (item.get("submitted_at") or "") > newest_blocking]
    # CodeRabbit round 12 (2026-11-17T17:46Z, inline 4603504886): a
    # submitted_at TIE resolves to the LATER position in the response.
    # GitHub returns reviews chronologically, but Python's sort is stable —
    # reverse=True preserves the original order among equal keys, so a
    # tie between an older complete declaration and a newer malformed one
    # (both COMMENTED at the same submitted_at, then a later empty
    # approval) would return the OLDER declaration and PASS instead of
    # raising on the newest malformed one. The response position is the
    # tiebreaker: (submitted_at, position) descending selects the newest
    # submission the API carries, malformed or not — fail-closed either
    # way.
    for _, item in sorted(enumerate(candidates),
                          key=lambda pair: (pair[1].get("submitted_at") or "", pair[0]),
                          reverse=True):
        return item, processed_files(item.get("body", ""), with_skipped=with_skipped)
    return None, None


def _head_pushed_at(client, head_sha, candidate):
    """The GitHub-recorded push time for the exact candidate branch and SHA.

    GitHub's repository-activity endpoint supplies a server-side activity timestamp
    together with the branch ref and resulting after SHA. Requiring both
    values binds the lower bound to the exact PR head; Git author/committer
    dates are deliberately not used because they are commit metadata, not
    evidence of when GitHub received the branch update.
    """
    head = candidate.get("head") or {}
    head_repo = head.get("repo") or {}
    branch = head.get("ref")
    pushed_at = client.branch_push_time(
        branch, head_sha, source_repo=head_repo.get("full_name"))
    need(isinstance(pushed_at, str) and bool(pushed_at),
         f"GitHub repository-activity lookup returned no server timestamp for exact candidate "
         f"branch {branch!r}@{head_sha}")
    return pushed_at


REVIEWED_HEAD_RANGE = re.compile(
    r"Reviewing files that changed from the base of the PR and between"
    r"\s+(\S+)\s+and\s+(\S+)\.",
    re.I,
)


def head_bound_block(body, head_sha):
    """Select the declaration block bound to this exact head WITHOUT validating it.

    Returns the newest REVIEWED_HEAD_RANGE match ending at ``head_sha``,
    its section end offset, and the full-body Markdown-masked text. Carrying
    the masked body through later slicing preserves the original fence context.
    Returns ``None`` when the comment carries no block for this head. This is the
    pre-filter stage: it must NOT raise on a stale baseline start — the
    published start SHA is only checked later, against the one comment that
    survived the editor/time/blocking filters (CodeRabbit full-review round
    on 21f7d85b, Major finding: an older same-head block whose start no
    longer matches the derived baseline raised from inside the loop and
    aborted the whole fallback before the newer valid comment was reached).
    """
    text = body or ""
    # Preserve offsets while masking closed code examples before choosing a
    # review-range block for this head.
    scan_text = mask_closed_html_comments(mask_closed_markdown_fences(text))
    markup_text = mask_inline_code_spans(scan_text)
    ranges = list(REVIEWED_HEAD_RANGE.finditer(markup_text))
    matching = [match for match in ranges if match.group(2) == head_sha]
    if not matching:
        return None
    selected_range = matching[-1]
    next_range = next((match for match in ranges
                       if match.start() > selected_range.start()), None)
    section_end = next_range.start() if next_range else len(scan_text)
    return selected_range, section_end, scan_text


def processed_files_from_head_bound_block(body, block, expected_start_sha=None, *, with_skipped=False):
    """Parse one already-selected head-bound declaration block.

    The caller selects the block before parsing so stale declarations never
    become a fallback source. Both review-body and App-comment paths share
    this exact baseline and file-list validation.
    """
    selected_range, section_end, scan_text = block
    if expected_start_sha is not None:
        need(selected_range.group(1) == expected_start_sha,
             "CodeRabbit review range starts at "
             f"{selected_range.group(1)!r}, expected the trusted review baseline "
             f"{expected_start_sha!r}")
    section_start = selected_range.end()
    section_body = scan_text[section_start:section_end]
    # Mask inline-code spans on the FULL comment before slicing. Otherwise an
    # unclosed outer fence can be lost at the range boundary, causing an inner
    # fence-like example to hide a real skipped-file declaration.
    full_markup = mask_inline_code_spans(mask_closed_html_comments(scan_text))
    section_markup = full_markup[section_start:section_end]
    return processed_files(
        section_body,
        with_skipped=with_skipped,
        pre_masked=True,
        markup_body=section_markup,
    )


def processed_files_for_head(body, head_sha, expected_start_sha=None, *, with_skipped=False):
    """Parse only the CodeRabbit declaration block bound to this exact range.

    A reused CodeRabbit App comment can contain multiple review rounds and
    multiple "Files selected" lists. Select the latest range ending at the
    candidate head, then require its start to equal the independently derived
    review baseline (the latest preceding blocking review head, or the PR
    merge-base when no such ancestor exists). This prevents a comment that
    mentions the current head but omits intervening, unreviewed changes from
    supplying the file declaration. A malformed matching declaration raises;
    an older-head declaration returns None.
    """
    block = head_bound_block(body, head_sha)
    if block is None:
        return None
    return processed_files_from_head_bound_block(body, block, expected_start_sha, with_skipped=with_skipped)


def expected_review_range_start(client, reviews, head_sha, login,
                                merge_base_sha, source_repo=None):
    """Derive the earliest safe start for CodeRabbit's incremental review range.

    Live provider evidence from PRs #860, #867, and #868 shows that CodeRabbit
    uses the last blocking review's commit as the start of a subsequent review
    when that commit is an ancestor of the current head. With no prior blocking
    review (or after a force-push/rebase that removes that ancestor), it reviews
    from the PR merge-base. A blocking review on the current head also requires
    a full PR-range re-review. Review chronology and ancestry are verified
    against GitHub; the candidate's declared range never selects its own base.
    """
    current_reviews = [
        (position, item) for position, item in enumerate(reviews)
        if (item.get("user") or {}).get("login") == login
        and item.get("commit_id") == head_sha
        and item.get("state") != "PENDING"
        and item.get("submitted_at")
    ]
    need(current_reviews, "no completed CodeRabbit review on the current head")
    newest_current = max(
        current_reviews,
        key=lambda pair: (pair[1].get("submitted_at") or "", pair[0]),
    )
    # GitHub returns reviews in submission order. A timestamp can have only
    # second-level precision in the REST payload, so retain the response
    # position as the deterministic tiebreaker used by latest_review() and
    # declaring_review(). A blocker after the newest current-head review at
    # the same timestamp is not a prior blocker and must not move the range
    # baseline backwards.
    cutoff = (newest_current[1]["submitted_at"], newest_current[0])

    blocking_states = {"CHANGES_REQUESTED", "DISMISSED"}
    previous_blockers = [
        (position, item) for position, item in enumerate(reviews)
        if (item.get("user") or {}).get("login") == login
        and item.get("state") in blocking_states
        and item.get("submitted_at")
        and (item["submitted_at"], position) <= cutoff
    ]

    # A same-head request for changes means the next declaration must cover
    # the complete PR diff again, not only a delta from an earlier commit.
    if any(item.get("commit_id") == head_sha for _, item in previous_blockers):
        return merge_base_sha

    ordered = sorted(
        previous_blockers,
        key=lambda pair: (pair[1].get("submitted_at") or "", pair[0]),
        reverse=True,
    )
    for _, review in ordered:
        previous_head = review.get("commit_id")
        if not isinstance(previous_head, str) or not re.fullmatch(r"[0-9a-f]{40}", previous_head):
            continue
        # A force-push/rebase can make an old review commit unavailable. Skip
        # only when GitHub's Get-a-commit endpoint returns its exact
        # "No commit found for SHA: <sha>" 422 response. Generic 404/422,
        # permission failures, rate limits and Compare errors remain fatal.
        if not client.commit_is_resolvable(previous_head, source_repo):
            continue
        if client.merge_base(previous_head, head_sha, source_repo) == previous_head:
            return previous_head
    return merge_base_sha


def declaring_bot_comment(client, comments, reviews, sha, login, head_pushed_at=None,
                         expected_range_start_sha=None, with_skipped=False):
    """Newest CodeRabbit APPLICATION summary comment carrying the declaration.

    Measured provider drift (2026-12-12, PR #867 and PR #860): CodeRabbit now
    publishes the substantive review — the one whose body used to carry
    ``Files selected for processing: N`` — as a standalone ISSUE comment
    authored by the coderabbitai GitHub App, then completes the round with an
    empty-bodied APPROVED review object on the same head (comment
    7656450996 at 17:25:36Z between the 17:25:30Z acknowledgement and the
    18:15:13Z APPROVED review 6314581485, all on head 1d22b612). The body of
    the review object asserts nothing, so ``declaring_review`` alone can no
    longer find coverage evidence on this provider shape — every clean PR
    measured that day failed the verifier with "a bare empty-bodied approval
    is not coverage evidence" while the bot's explicit declaration sat one
    REST table away.

    Fail-closed binding rules for accepting a comment as the declaration:

    1. The comment must be authored by the SAME bot login that authors the
       verdict reviews, AND published through the official CodeRabbit GitHub
       App (``performed_via_github_app.slug == "coderabbitai"``) — the same
       identity dimension CodeRabbit itself authenticates with. A human
       comment quoting the header (measured: the #860 status comment at
       18:16:30Z embeds the phrase "Files selected for processing") must NOT
       count: app attribution cannot be obtained by a repository user.
    2. The comment body must carry the auto-generated marker
       ``coderabbit-ai-generated`` — CodeRabbit documents its own comments
       with this marker, and it is absent from human-authored imitations.
    3. The comment must be bound to the CURRENT head's review round. Its
       CodeRabbit review-range block must end at this exact head SHA; only
       the matching block's file list is parsed. The lower time bound comes
       from GitHub repository activity for this exact branch ref and after
       SHA (push, force_push, or branch_creation). Missing evidence fails
       closed; Git commit author/committer dates are not push timestamps.
    4. REST preserves the original author and app attribution if another
       repository writer edits a comment. Query GraphQL IssueComment.editor
       and lastEditedAt: accept an untouched comment only when both GraphQL
       edit fields are null and REST created_at equals updated_at; if edited,
       the final editor must be this CodeRabbit Bot login and lastEditedAt
       supplies the effective declaration time. Human/other editors and
       ambiguous edit metadata are rejected. A snapshot that CANNOT be
       verified (GraphQL metadata missing, or its body/updated_at drifting
       from the REST read) is not a rejection: the declaration is UNREADABLE,
       and an unreadable declaration NEWER than every surviving candidate
       stops the coverage decision instead of falling back to an older one
       (CodeRabbit round on d1c7dfb0, Minor finding). Only an unreadable
       declaration older than an already-verified candidate is skipped — it
       is superseded in the same total order the tie-check enforces — and
       only when its trusted REST updated_at is provably older than the
       newest surviving candidate's effective second; a same-second
       unreadable entry is a hidden tie and rejects the round (CodeRabbit
       round on 7a7493c8, Minor finding).
    5. The verdict itself still comes ONLY from review objects — the caller
       enforces GOOD_STATES before this fallback runs. A CHANGES_REQUESTED
       or DISMISSED newest review cannot be overridden by the declaration.

    Returns ``(comment, selected_paths)`` or ``(None, None)``; the caller
    fails closed on ``None``.
    """
    if not head_pushed_at or not expected_range_start_sha:
        # No provable push lower bound or review-range baseline: fail closed.
        return None, None
    marker = "coderabbit-ai-generated"
    head_reviews = [item for item in reviews
                    if (item.get("user") or {}).get("login") == login
                    and item.get("commit_id") == sha
                    and item.get("state") != "PENDING"]
    if not head_reviews:
        return None, None
    # Upper bound (CodeRabbit round on #868, Minor finding, adopted): the
    # declaration must not predate the NEWEST blocking (CHANGES_REQUESTED or
    # DISMISSED) review on this head — the documented PR #842 decision holds
    # for comment declarations exactly as it holds for review bodies: a
    # declaration that predates a request for changes describes the files as
    # they stood when changes were requested, and a later empty approval
    # must not resurrect it. A comment the app reuses and UPDATES after the
    # newest blocking review is this round's fresh declaration and stays
    # acceptable; that freshness rule is the same one declaring_review
    # enforces by taking the newest declaration only.
    blocking_times = [item.get("submitted_at") or "" for item in head_reviews
                      if item.get("state") not in GOOD_STATES]
    newest_blocking = max(blocking_times) if blocking_times else ""
    newest_review_time = max(item.get("submitted_at") or "" for item in head_reviews)
    # Stage 1 — cheap pre-filter (author, app, marker, head-bound block
    # selection). The block's raw text is kept unparsed: its start-SHA
    # baseline check raises on mismatch and must NOT run here — an older
    # same-head block whose start no longer matches the derived baseline
    # would abort the whole fallback before the newer valid comment is
    # evaluated (CodeRabbit full-review round on 21f7d85b, Major finding,
    # measured sequence: old A..H comment + blocking review re-basing the
    # expected start + fresh valid merge-base..H comment).
    declarations = []
    for item in comments:
        if (item.get("user") or {}).get("login") != login:
            continue
        app = item.get("performed_via_github_app") or {}
        if app.get("slug") != "coderabbitai":
            continue
        body = item.get("body") or ""
        if marker not in body:
            continue
        # The App can reuse one issue comment for multiple review rounds.
        # Keep every comment whose body carries a block for this exact head.
        block = head_bound_block(body, sha)
        if block is None:
            continue

        # Discard declarations that cannot qualify even if their GraphQL
        # editor snapshot were available. In particular, a comment born at
        # or before the newest blocking review is never fresh evidence: the
        # rule below rejects a reused pre-blocking comment even if CodeRabbit
        # edited it afterwards. Filtering it here prevents an already deleted
        # stale comment from aborting the editor lookup for a newer valid one.
        created = item.get("created_at") or ""
        updated = item.get("updated_at") or ""
        # The comment must be newly created after this exact push. GitHub
        # exposes lastEditedAt for the whole comment, not for an individual
        # review-range block, so editing an older comment cannot prove that
        # the block for this head was refreshed.
        if not created or not updated:
            continue
        # A GitHub App comment can be reused and edited, but lastEditedAt
        # timestamps the entire comment, not the particular review-range
        # block. A newer edit therefore cannot prove that this head's block
        # was rewritten; accept only a comment created after this exact push.
        if created <= head_pushed_at:
            continue
        if newest_blocking and created <= newest_blocking:
            continue
        if newest_review_time and created >= newest_review_time:
            continue
        declarations.append((item, block))
    if not declarations:
        return None, None

    # REST's author/app fields do not change when a human edits a bot comment.
    # GraphQL editor/lastEditedAt are the authoritative last-writer evidence.
    editor_metadata = client.comment_editors([item for item, _ in declarations])
    # CodeRabbit round on d1c7dfb0 (Minor finding, adopted): snapshot
    # verification failure is NOT a semantic rejection. When GraphQL returns
    # no metadata for the comment, or its body/updated_at drift from the REST
    # read (the App edited the comment between the two calls), the round's
    # freshest declaration is UNREADABLE — it may be the malformed one the
    # drift is hiding, and skipping it silently falls back to an OLDER
    # declaration that then passes coverage with an empty approval. Walk the
    # declarations NEWEST-first (REST updated_at is the effective declaration
    # time in both the unedited and the bot-edited case, and the comment id
    # orders same-second creations): the first snapshot-unverifiable
    # declaration reached while NO candidate has yet verified stops the
    # coverage decision (fail closed; the operator re-runs the gate once the
    # round's evidence is stable). Only an unverifiable declaration OLDER
    # than an already-verified surviving candidate is safely skipped — it is
    # superseded in the same total order the final tie-check enforces — UNLESS
    # its trusted REST updated_at TIES the newest surviving candidate's
    # effective second: the skipped entry never reaches the tie-check, so an
    # equal second cannot be proven older and the round is rejected instead
    # (CodeRabbit round on 7a7493c8, Minor finding, adopted).
    # REST ordering is only a traversal hint: GraphQL may reveal a later
    # effective update for a declaration whose REST snapshot is stale. Keep
    # unreadable entries pending until every verifiable candidate is known.
    declarations.sort(key=lambda pair: ((pair[0].get("updated_at") or ""),
                                         pair[0].get("id") or 0))
    candidates = []
    unreadable_declarations = []

    def skip_unreadable(item, why, observed_updated_at=None):
        """Defer unreadable-entry ordering until every candidate is known."""
        unreadable_declarations.append((item, why, observed_updated_at))

    for item, block in reversed(declarations):
        metadata = editor_metadata.get(item.get("node_id"))
        if metadata is None:
            skip_unreadable(item, "missing from the GraphQL response")
            continue
        # REST and GraphQL are separate API reads. Do not combine a REST body
        # from one version with editor/timestamp metadata from another: an
        # App edit can land between the calls, even inside the same timestamp
        # second. GraphQL's body + updatedAt must identify the exact REST
        # snapshot whose declaration will be parsed below.
        editor = metadata.get("editor")
        last_edited_at = metadata.get("last_edited_at")
        created = item.get("created_at") or ""
        updated = item.get("updated_at") or ""
        if (metadata.get("body") != (item.get("body") or "")
                or metadata.get("updated_at") != updated):
            skip_unreadable(
                item, "snapshot drift between the REST and GraphQL reads",
                observed_updated_at=metadata.get("updated_at"))
            continue
        if editor is None:
            if last_edited_at is not None or not created or updated != created:
                skip_unreadable(item, "missing or contradictory GraphQL editor metadata")
                continue
            effective = created
        elif editor.get("__typename") == "Bot" and editor.get("login") == login.removesuffix("[bot]"):
            if (not created or not last_edited_at
                    or last_edited_at < created or last_edited_at > updated):
                skip_unreadable(item, "CodeRabbit editor has missing or contradictory lastEditedAt metadata")
                continue
            effective = last_edited_at
        else:
            # A positively identified human or other App editor is not CodeRabbit evidence.
            continue
        # GitHub exposes lastEditedAt for the whole comment, not for each
        # declaration block. We accept an edited declaration only when the
        # latest formal review is strictly later than lastEditedAt. A later or
        # same-second review does not prove event ordering at GitHub's
        # timestamp precision; a new formal review on this exact head must
        # strictly follow the edit before the declaration can be accepted.
        if (effective <= head_pushed_at
                or (newest_review_time and effective >= newest_review_time)):
            continue
        # A declaration that TIMESTAMPS equal to the newest blocking review
        # carries no ordering evidence: "not before" must mean strictly
        # after. An equal-second declaration could be the pre-blocking one
        # published inside the same second (CodeRabbit full-review round on
        # 21f7d85b, Minor finding, SMT-modeled); rejecting the tie fails
        # closed — a genuinely later declaration lands a strictly greater
        # second and stays acceptable.
        if newest_blocking and effective <= newest_blocking:
            continue
        # CodeRabbit full-review round on e4b29b24 (Major finding, adopted):
        # freshness must be proven for the BLOCK this head is bound to, not
        # for the reused comment as a whole. lastEditedAt timestamps the
        # comment's latest edit; it cannot distinguish a fresh same-head
        # block from a pre-blocking one that the App preserved while updating
        # something else in the same reused comment. When a blocking review
        # on this head is NEWER than the comment's own creation, an edit
        # cannot resurrect the old block: the block predates the blocking
        # review whenever the comment itself does, and no GitHub field
        # timestamps an individual block inside a reused body. Fail closed
        # in exactly that shape: an edited comment born before the newest
        # blocking review is not coverage evidence for this head. A comment
        # CREATED after the blocking review carries a fresh block by
        # construction and stays acceptable either way.
        if newest_blocking and editor is not None and created <= newest_blocking:
            continue
        candidates.append((effective, item, block))
    if unreadable_declarations:
        if not candidates:
            _, why, _ = unreadable_declarations[0]
            if why == "missing from the GraphQL response":
                raise GateError(
                    "the newest CodeRabbit declaration comment could not be read through GraphQL; "
                    "there is no verified declaration to establish a safe ordering")
            raise GateError(
                "the newest CodeRabbit declaration comment drifted between the REST and GraphQL reads; "
                "there is no verified declaration to establish a safe ordering")
        newest_effective = max(candidate[0] for candidate in candidates)
        for item, why, observed_updated_at in unreadable_declarations:
            if why == "snapshot drift between the REST and GraphQL reads":
                # Neither snapshot is authoritative when they disagree. Only
                # skip this declaration when BOTH independent server-side
                # update timestamps prove it is older than the best verified
                # candidate. A newer REST timestamp must not be hidden by an
                # older GraphQL updatedAt value (or vice versa).
                observed_times = (
                    item.get("updated_at") or "",
                    observed_updated_at or "",
                )
                if any(
                    not isinstance(timestamp, str)
                    or re.fullmatch(
                        r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z", timestamp
                    ) is None
                    for timestamp in observed_times
                ):
                    raise GateError(
                        "unreadable CodeRabbit declaration (snapshot drift between the REST and GraphQL reads) "
                        "has no two trustworthy update timestamps; coverage cannot prove it is older")
                if any(timestamp >= newest_effective for timestamp in observed_times):
                    raise GateError(
                        "the CodeRabbit declaration drifted between the REST and GraphQL reads and at least "
                        f"one observed update time is not strictly older than the newest verifiable declaration "
                        f"({newest_effective}); coverage cannot order them — re-run this gate run once the "
                        "round's evidence is stable")
                continue

            # When GraphQL has no node, REST is the only available snapshot.
            # For contradictory editor metadata, use the REST timestamp as
            # the conservative bound; missing or malformed times fail closed.
            skipped_updated = item.get("updated_at") or ""
            if (not isinstance(skipped_updated, str)
                    or re.fullmatch(
                        r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z", skipped_updated
                    ) is None):
                raise GateError(
                    f"unreadable CodeRabbit declaration ({why}) has no trustworthy "
                    "update timestamp; coverage cannot prove it is older")
            if skipped_updated >= newest_effective:
                if why == "missing from the GraphQL response":
                    prefix = "the CodeRabbit declaration could not be read through GraphQL"
                else:
                    prefix = f"the CodeRabbit declaration is unreadable ({why})"
                raise GateError(
                    f"{prefix} and shares the effective second {newest_effective} "
                    "of the newest verifiable declaration or is newer; coverage "
                    "cannot order them — re-run this gate run once the round's evidence is stable")
    if not candidates:
        return None, None
    # CodeRabbit full-review round on e4b29b24 (Minor finding, adopted):
    # an effective-second TIE between two surviving candidates carries no
    # ordering evidence — resolving it by comment id (the previous sort
    # key) could select the older-typed candidate and skip parsing the
    # actually-newer malformed one, passing coverage it must reject. The
    # same fail-closed rule that governs ties with blocking reviews governs
    # ties between declarations: reject the tied group unless exactly one
    # candidate shares the newest effective second.
    candidates.sort(key=lambda triple: (triple[0], triple[1].get("id") or 0))
    newest_effective = candidates[-1][0]
    tied = [c for c in candidates if c[0] == newest_effective]
    need(len(tied) == 1,
         f"{len(tied)} CodeRabbit declarations share the same effective second "
         f"{newest_effective}; coverage cannot order them — fresh evidence required")
    _, comment, block = candidates[-1]
    selected_range, section_end, scan_text = block
    # Round 1 on #885 + round 1 on #886: the findings scan covers the
    # CURRENT round's content, including the preamble that precedes the
    # range line — the measured provider shapes put round content on both
    # sides of it (#884's App comment 8208318197 carries the pre-merge
    # table BEFORE the range line; #883's reused comment 8164973713
    # carries it after). The reuse model PREPENDS rounds, so when the
    # selected range is the FIRST range block the window starts at the
    # comment start; when it is not first, the preceding text belongs to
    # other rounds and stays excluded (no documented separator proves
    # where a later round's preamble ends). The earlier-round test runs on
    # the SAME masked basis the range selection itself used (inline code
    # spans masked too, offsets preserved): a range line quoted inside
    # backticks is never a selectable block and must not shadow the
    # preamble scan either (round 2 on #885).
    # BUT the window's TAIL is never provably the current round's when
    # older rounds trail in the same reused comment: the next-older
    # round's preamble sits between this round's declaration and its own
    # range line — measured in 8164973713, where the older round's
    # pre-merge table (offset 6979) falls between the current range (2561)
    # and the older range (14188). A failure indicator in that region may
    # belong to either round: the head is NOT accepted on text that cannot
    # be tied to its round — the rejection stands and names the ambiguity
    # instead of attributing the finding to the current head. Any future
    # separator format must be measured from real provider output and
    # documented here before it is used to narrow the window.
    earlier_range = any(match.start() < selected_range.start()
                        for match in REVIEWED_HEAD_RANGE.finditer(
                            mask_inline_code_spans(scan_text)))
    round_start = selected_range.start() if earlier_range else 0
    older_round_trails = section_end < len(scan_text)
    # Round 1 on #892 (masked window): the window is sliced from the FULLY
    # masked comment (fences, HTML comments, inline code — all offset-
    # preserving) instead of the raw body, then scanned WITHOUT re-masking:
    # re-deriving fence context from a slice could misread an outer fence
    # that opened before the window. An unclosed fence deliberately leaves
    # the rest of the text visible in the masked basis, so a finding
    # indicator in a later round's entry is never hidden by an earlier
    # round's unclosed example — the earlier_range check runs on the same
    # basis, so a quoted range cannot hide the window either.
    # Round 1 on #893 (marker-preserving window): the window basis keeps
    # HTML comments VISIBLE — the real finding markers ARE HTML comments
    # (<!-- cr-comment:v1:… -->, <!-- severity:major -->) and the comment-
    # masked basis hid them inside the round window (measured). Fences and
    # inline spans are masked, declared file lists are blanked, and the
    # window is scanned as-is with NO re-derived Markdown interpretation
    # after the slice — re-parsing a truncated block could misread the
    # structure that opened before it. Quoted markers inside fenced or
    # inline examples stay hidden by those maskings; a listed file name
    # stays blanked.
    window_basis = _blank_declared_lists(
        mask_inline_code_spans(mask_closed_markdown_fences(
            comment.get("body") or "")))
    try:
        require_zero_findings(
            window_basis[round_start:section_end],
            f"CodeRabbit App review comment {comment.get('id')}",
            pre_masked=True,
        )
    except GateError as exc:
        if not older_round_trails:
            raise
        raise GateError(
            f"CodeRabbit App review comment {comment.get('id')} carries a "
            "failure indicator inside a window whose round boundaries are "
            "ambiguous: older review rounds trail in the same reused comment "
            "and no documented separator proves which round the text belongs "
            "to. The current head is not accepted on text that cannot be tied "
            "to its round; re-run this gate after a fresh review round on "
            "this head.") from exc
    # Stage 2 — the fail-closed checks run only on the ONE newest surviving
    # candidate: the derived-baseline start check (raises on mismatch, never
    # falling back to an older comment) and the actual file-list parse.
    if expected_range_start_sha is not None:
        need(selected_range.group(1) == expected_range_start_sha,
             "CodeRabbit review range starts at "
             f"{selected_range.group(1)!r}, expected the trusted review baseline "
             f"{expected_range_start_sha!r}")
    body = comment.get("body") or ""
    selected = processed_files_from_head_bound_block(
        body, block, expected_range_start_sha, with_skipped=with_skipped)
    return comment, selected


def current_app_comments_for_findings(client, comments, sha, login):
    """Find EVERY CodeRabbit App issue comment bound to this head, for FINDINGS.

    Separated from declaring_bot_comment's declaration-eligibility rules
    (round 1 on #898): a comment posted AFTER the newest review is exactly
    the live comment a new finding would land in — the declaration path
    rejects it as unbound to a review round, but the findings scan must
    still see it. Identity rules stay: authored by the bot, published
    through the official CodeRabbit App, carrying the auto-generated
    marker, and containing a review-range block bound to this exact head.
    Round 1 on #900 (scan all matching comments): creation order does not
    decide which comment holds the newest content — a finding published
    in an earlier comment is not erased by a later clean comment, so
    EVERY matching comment is returned and scanned, not just the newest.
    Returns the matching comments as a list (possibly empty).
    """
    marker = "coderabbit-ai-generated"
    matches = []
    for item in comments:
        if (item.get("user") or {}).get("login") != login:
            continue
        if not (item.get("performed_via_github_app") or {}).get("slug") == "coderabbitai":
            continue
        body = item.get("body") or ""
        if marker not in body:
            continue
        block = head_bound_block(body, sha)
        if block is None:
            continue
        matches.append(item)
    return matches


def scan_current_app_comment_for_findings(client, number, sha, label_suffix=""):
    """Scan every current CodeRabbit App issue comment bound to this head.

    The shared findings window (round 1 on #899): the head-bound block
    anchors the round, older review trails in a reused comment push the
    window start to the newest range, and the zero-findings policy runs
    pre-masked on the blanked basis. Used at the initial candidate/shard
    reads AND re-run after the final review-history and service-check
    reads (round 1 on #900): the coverage declaration's source never
    gates this scan — an App comment is mutable evidence independent of
    which review supplied the coverage. Round 1 on #901: EVERY block
    ending at the current head is scanned as its own window — a reused
    comment republishing the same head's range after a re-review carries
    two same-head rounds, and the newest clean block never erases a
    finding published in the earlier one.
    """
    comments = current_app_comments_for_findings(
        client, client.issue_comments(number), sha, BOT)
    for comment in comments:
        body = comment.get("body") or ""
        # Round 1 on #901 (every same-head block): a reused comment can
        # carry MULTIPLE review-range blocks ending at the current head —
        # a re-review on the same head republishes the range line in the
        # same reused comment. The newest block alone (head_bound_block's
        # declaration selection) is not the whole round story: an EARLIER
        # same-head block carrying a finding must not be erased by a later
        # clean block. Every block ending at this head is scanned as its
        # own window — the FIRST block's window starts at the comment start
        # (its preamble is current-round content, the #884/#885 measured
        # shape), any other block's window starts at its own range line
        # (the preceding text belongs to other rounds), and each window
        # ends where the next range block begins. The coverage
        # declaration's own selection in head_bound_block is unchanged.
        scan_text = mask_closed_html_comments(mask_closed_markdown_fences(body))
        markup_text = mask_inline_code_spans(scan_text)
        ranges = list(REVIEWED_HEAD_RANGE.finditer(markup_text))
        window_basis = _blank_declared_lists(
            mask_inline_code_spans(mask_closed_markdown_fences(body)))
        for index, selected_range in enumerate(ranges):
            if selected_range.group(2) != sha:
                continue
            section_end = (ranges[index + 1].start()
                           if index + 1 < len(ranges) else len(scan_text))
            round_start = selected_range.start() if index > 0 else 0
            require_zero_findings(
                window_basis[round_start:section_end],
                f"CodeRabbit App review comment {comment.get('id')}{label_suffix}",
                pre_masked=True,
            )


def exact_review(reviews, review_id, sha, login, states):
    found = [item for item in reviews if item.get("id") == review_id]
    need(len(found) == 1, f"review {review_id} not found exactly once")
    item = found[0]
    need((item.get("user") or {}).get("login") == login, f"review {review_id} has wrong author")
    need(item.get("commit_id") == sha, f"review {review_id} is stale; expected head {sha}")
    need(item.get("state") in states, f"review {review_id} has unacceptable state {item.get('state')!r}")
    need(item.get("submitted_at"), f"review {review_id} has no submission timestamp")
    return item


def validate_manifest(data):
    need(data.get("schemaVersion") == 1, "manifest schemaVersion must be 1")
    need(data.get("maxFilesPerReview") == MAX_FILES, "manifest maxFilesPerReview must be 100")
    shards = data.get("reviewShards")
    alternatives = data.get("alternativeCoverage", [])
    need(isinstance(shards, list), "reviewShards must be an array")
    need(isinstance(alternatives, list), "alternativeCoverage must be an array")
    seen = set()
    for shard in shards:
        need(isinstance(shard, dict), "review shard must be an object")
        number, review_id = shard.get("prNumber"), shard.get("reviewId")
        need(isinstance(number, int) and number > 0, "review shard needs a positive prNumber")
        need(isinstance(review_id, int) and review_id > 0, "review shard needs a positive reviewId")
        need(number not in seen, f"PR #{number} appears more than once")
        seen.add(number)
        need(shard.get("role") == "review",
             "reviewShards must contain independent review PRs only; candidate review is discovered from the candidate head")
    for item in alternatives:
        need(isinstance(item, dict), "alternative coverage must be an object")
        paths = item.get("paths")
        need(isinstance(paths, list) and paths and all(isinstance(path, str) and path for path in paths),
             "alternative evidence requires non-empty paths")
        need(len(paths) == len(set(paths)), "alternative evidence contains duplicate paths")
        need(item.get("reason") and item.get("evidenceUrl"), "alternative evidence needs reason and evidenceUrl")
        need(item.get("kind") in {"check", "manual-review"},
             f"unsupported alternative evidence kind: {item.get('kind')!r}")
        if item["kind"] == "check":
            need(item.get("checkName"), "check evidence requires checkName")
        else:
            need(item.get("reviewerLogin") and isinstance(item.get("reviewId"), int),
                 "manual review evidence requires reviewerLogin and reviewId")


def validate_alternative_config(config):
    need(config.get("schemaVersion") == 1, "trusted alternative-check config schemaVersion must be 1")
    checks = config.get("checks")
    need(isinstance(checks, dict), "trusted alternative-check config requires checks object")
    for name, rule in checks.items():
        need(isinstance(name, str) and name, "trusted check name must be non-empty")
        need(isinstance(rule, dict), f"trusted rule for {name!r} must be an object")
        apps = rule.get("appSlugs")
        patterns = rule.get("pathPatterns")
        workflow_path = rule.get("workflowPath")
        events = rule.get("events")
        need(isinstance(apps, list) and apps and all(isinstance(x, str) and x for x in apps),
             f"trusted rule for {name!r} requires appSlugs")
        need(isinstance(patterns, list) and patterns and all(isinstance(x, str) and x for x in patterns),
             f"trusted rule for {name!r} requires pathPatterns")
        need(isinstance(workflow_path, str) and workflow_path.startswith(".github/workflows/")
             and all(part not in {"", ".", ".."} for part in workflow_path.split("/")),
             f"trusted rule for {name!r} requires a safe workflowPath")
        need(isinstance(events, list) and events and all(isinstance(x, str) and x for x in events),
             f"trusted rule for {name!r} requires events")


def verify_alternative(item, candidate, candidate_reviews, client, alternative_config,
                       verify_evidence=True):
    paths = set(item["paths"])
    head = candidate["head"]["sha"]
    if item["kind"] == "manual-review":
        if not verify_evidence:
            return paths
        reviewer = item["reviewerLogin"]
        author = (candidate.get("user") or {}).get("login", "")
        need(reviewer not in {author, BOT}, "manual reviewer must be independent")
        review = exact_review(candidate_reviews, item["reviewId"], head, reviewer, {"APPROVED"})
        need(review.get("author_association") in {"OWNER", "MEMBER", "COLLABORATOR"},
             "manual reviewer must be a repository owner, member, or collaborator")
        latest = latest_review(candidate_reviews, head, reviewer)
        need(latest and latest.get("id") == review["id"],
             "manual review is not latest on candidate head")
        need(item["evidenceUrl"] == review.get("html_url") and bool(review.get("html_url")),
             "manual review evidence URL does not identify the recorded review")
    else:
        check_name = item["checkName"]
        rule = alternative_config.get("checks", {}).get(check_name)
        need(rule is not None, f"check {check_name!r} is not allowlisted by trusted base configuration")
        allowed_apps = set(rule["appSlugs"])
        patterns = rule["pathPatterns"]
        for path in paths:
            need(any(fnmatch.fnmatchcase(path, pattern) for pattern in patterns),
                 f"path {path!r} is outside trusted path patterns for {check_name!r}")
        if not verify_evidence:
            return paths
        workflow_path = rule["workflowPath"]
        base_tree = client.tree(candidate["base"]["sha"])
        candidate_head_repo = (candidate.get("head", {}).get("repo") or {}).get("full_name")
        need(bool(candidate_head_repo), "candidate head repository is unavailable for workflow verification")
        head_tree = client.tree(head, candidate_head_repo)
        trusted_workflow = base_tree.get(workflow_path)
        need(trusted_workflow is not None and head_tree.get(workflow_path) == trusted_workflow,
             "candidate changed the trusted workflow file used for alternative evidence")
        checks = [run for run in client.checks(head)
                  if run.get("name") == check_name
                  and run.get("head_sha") == head
                  and (run.get("app") or {}).get("slug") in allowed_apps]
        need(checks, f"no candidate-head check {check_name!r} from a trusted GitHub App")
        # Select by launch time, not completion time: a newer in-progress
        # run supersedes an older successful run and must keep the gate closed.
        latest = max(
            enumerate(checks),
            key=lambda pair: (
                pair[1].get("started_at") or pair[1].get("created_at") or "",
                pair[1].get("id") if isinstance(pair[1].get("id"), int) else pair[0],
            ),
        )[1]
        need(latest.get("status") == "completed" and latest.get("conclusion") == "success",
             f"latest trusted {check_name} run is not successful")
        workflow_run = client.workflow_run(latest.get("details_url"))
        need(workflow_run.get("path") == workflow_path,
             "check run was not produced by the trusted workflow")
        need(workflow_run.get("event") in rule["events"],
             "check run was produced by an unexpected workflow event")
        need(workflow_run.get("head_sha") == head,
             "trusted workflow run does not match the candidate head")
        need(latest.get("html_url") == item["evidenceUrl"],
             "check evidence URL is not the latest trusted run")
    return paths


def verify_path_content(path, candidate_changes, shard_base, shard_head, candidate_base, candidate_head):
    need(path in candidate_changes, f"reviewed path is outside candidate diff: {path}")
    need(shard_base.get(path) == candidate_base.get(path), f"base content changed after review: {path}")
    need(shard_head.get(path) == candidate_head.get(path), f"head content changed after review: {path}")


def coverage_obligation(candidate_changes, manifest_path):
    """Split the changed-path set into the coverage obligation and gate metadata.

    The manifest file is the coverage gate's own metadata: inert JSON, schema
    validated, never executed. It cannot be covered by a review of itself (its
    content lists the review IDs that would have to review it), so it is
    excluded from the coverage obligation explicitly and never silently.
    """
    excluded = sorted({manifest_path} & set(candidate_changes))
    return set(candidate_changes) - {manifest_path}, excluded


def ensure_exact_coverage(candidate_changes, reviewed, alternatives):
    reviewed_paths = set(reviewed)
    overlap = reviewed_paths & alternatives
    need(not overlap, f"paths have both CodeRabbit and alternative evidence: {sorted(overlap)}")
    covered = reviewed_paths | alternatives
    missing = set(candidate_changes) - covered
    extra = covered - set(candidate_changes)
    need(not extra, f"evidence includes paths outside candidate: {sorted(extra)}")
    need(not missing, f"changed files have no review evidence: {sorted(missing)}")


def run(repo, number, manifest_path, alternative_config, trusted_base_sha, token):
    client = GitHub(repo, token)
    candidate = client.pull(number)
    need(candidate.get("state") == "open", "candidate PR must remain open during coverage verification")
    need(candidate.get("base", {}).get("ref") == "main", "coverage gate only applies to main-targeting PRs")
    base_sha, head_sha = candidate["base"]["sha"], candidate["head"]["sha"]
    candidate_head_repo = (candidate.get("head", {}).get("repo") or {}).get("full_name")
    need(bool(candidate_head_repo), "candidate head repository is unavailable")
    need(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", candidate_head_repo) is not None,
         "candidate head repository name is invalid")
    need(base_sha == trusted_base_sha, f"PR base {base_sha} differs from trusted workflow base {trusted_base_sha}")
    candidate_merge_base = client.merge_base(base_sha, head_sha, candidate_head_repo)
    base_tree = client.tree(candidate_merge_base)
    head_tree = client.tree(head_sha, candidate_head_repo)
    candidate_changes = tree_changes(base_tree, head_tree)
    need(candidate_changes, "candidate has no changed paths")

    candidate_records = client.files(number)
    _, candidate_expanded, candidate_by_name = fileset(candidate_records)
    need(candidate_expanded == set(candidate_changes), "candidate PR file list differs from complete Git-tree diff")
    candidate_reviews = client.reviews(number)
    require_zero_findings_on_reviews(
        candidate_reviews, head_sha, BOT, f"candidate PR #{number}")
    require_zero_findings_in_unresolved_threads(
        client.review_threads(number), f"candidate PR #{number}")
    newest = latest_review(candidate_reviews, head_sha, BOT)
    direct = set()
    app_declaration = None
    # The direct/oversized verdict uses the REST file count — the same basis as
    # the gate workflow and CodeRabbit's own per-review ceiling. Tree paths
    # double-count renames (old + new name), which would misroute a
    # rename-heavy candidate into the manifest path despite an existing review.
    if len(candidate_by_name) <= MAX_FILES:
        need(newest is not None, f"no CodeRabbit review on current candidate head {head_sha}")
        # CodeRabbit rounds 10-11 (2026-11-17, review 5939887782 and the
        # assertive full review at 16:45Z): the NEWEST review's state gates
        # the coverage evidence before any declaration is accepted, and the
        # gate is the workflow's own verdict model verbatim — GOOD_STATES
        # only. A newest CHANGES_REQUESTED **or DISMISSED** review rejects
        # coverage even when an older complete declaration exists on the
        # same head (the round-10 exclusion-only check left DISMISSED
        # through). The gate workflow's poll enforces the same model; the
        # verifier must never contradict it (a green poll that raced ahead
        # of a blocking review landing on the same head must not survive
        # here). The declaring pair measured live on #819/#820/#831 stays
        # accepted: a newest APPROVED state — even an empty-bodied one — is
        # a good state over a full declaration.
        need(newest.get("state") == "APPROVED",
             f"latest CodeRabbit review on head {head_sha} is {newest.get('state')}; "
             "the zero-findings policy requires an APPROVED verdict")
        review, declaration = declaring_review(
            candidate_reviews, head_sha, BOT, GOOD_STATES, with_skipped=True)
        declaration_source = "review body"
        if review is not None:
            require_zero_findings(
                review.get("body", ""),
                f"CodeRabbit direct review {review.get('id')} on head {head_sha[:10]}",
            )
        # Round 1 on #898 (findings/coverage separation): the CURRENT App
        # comment is looked up and scanned whether or not the coverage
        # declaration came from the review body — a valid review-body
        # declaration must not hide a real marker published in the App
        # comment for this head. declaring_bot_comment's own identity,
        # head, and round rules exclude stale comments; a comment failing
        # those rules (None) is not evidence of anything.
        # Round 1 on #900 (declaration parsing on demand): the App
        # comment's coverage declaration is parsed ONLY when the review
        # body supplied none — declaring_bot_comment enforces the
        # declared-vs-listed file consistency and can reject an App
        # comment whose declaration the valid body declaration never
        # needed. The findings scan below stays independent and runs in
        # both branches. Round 1 on #902 (freshness data on demand): the
        # range-baseline and branch-push computations moved INSIDE the
        # no-body-declaration branch — an unreadable branch activity must
        # not reject coverage that never uses App-comment freshness; the
        # findings scan needs neither value.
        if declaration is None:
            expected_start_sha = expected_review_range_start(
                client, candidate_reviews, head_sha, BOT,
                candidate_merge_base, candidate_head_repo)
            candidate_head_pushed_at = _head_pushed_at(client, head_sha, candidate)
            comment, comment_declaration = declaring_bot_comment(
                client, client.issue_comments(number), candidate_reviews, head_sha, BOT,
                head_pushed_at=candidate_head_pushed_at,
                expected_range_start_sha=expected_start_sha,
                with_skipped=True)
            # Round 1 on #899 (source identity): app_declaration is created
            # ONLY when the comment actually supplies the coverage; the
            # body declaration keeps its own source identity.
            if comment is not None:
                declaration = comment_declaration
                review, declaration_source = comment, "CodeRabbit app comment"
                selected, skipped = declaration
                app_declaration = {
                    "head_pushed_at": candidate_head_pushed_at,
                    "expected_range_start_sha": expected_start_sha,
                    "comment_id": review.get("id"),
                    "selected": selected,
                    "skipped": sorted(skipped),
                }
        # Round 1 on #898 (findings/coverage separation) + #900 (scan all
        # matching comments): the CURRENT App comments for this head are
        # scanned for findings through the lightweight lookup — identity/
        # head rules exclude stale comments, creation order does not pick
        # a winner, and the scan is not bound to declaring_bot_comment's
        # review-round ordering or to the coverage declaration's source.
        scan_current_app_comment_for_findings(client, number, head_sha)
        # No review-body declaration AND no App-comment declaration:
        # coverage evidence is missing; the verdict gate above already ran
        # (GOOD_STATES enforced from the review objects). The need() below
        # fails closed on that case.
        if declaration is not None:
            selected, skipped = declaration
        else:
            selected, skipped = None, None
        need(review is not None,
             "no CodeRabbit review on the current candidate head declares its processed-file list "
             "(a bare empty-bodied approval is not coverage evidence)")
        declared_candidate_files = set(selected) | set(skipped)
        need(len(declared_candidate_files) <= MAX_FILES,
             f"candidate CodeRabbit declaration lists {len(declared_candidate_files)} files, exceeding the 100-file cap; "
             "an empty direct list must be covered by the trusted manifest/shard path")
        declared_candidate_paths = expand_reviewed_paths(
            declared_candidate_files, set(), candidate_by_name)
        need(declared_candidate_paths <= set(candidate_changes),
             "candidate CodeRabbit declaration lists paths outside its diff: "
             f"{sorted(declared_candidate_paths-set(candidate_changes))}")
        # Validate every declared path, including skipped ones, but count only
        # files that CodeRabbit actually processed as direct-review evidence.
        direct.update(expand_reviewed_paths(selected, skipped, candidate_by_name))
        need(direct <= set(candidate_changes),
             f"candidate CodeRabbit review lists paths outside its diff: {sorted(direct-set(candidate_changes))}")
        if direct == set(candidate_changes):
            if declaration_source == "CodeRabbit app comment":
                refreshed_start_sha = expected_review_range_start(
                    client, candidate_reviews, head_sha, BOT,
                    candidate_merge_base, candidate_head_repo)
                need(refreshed_start_sha == expected_start_sha,
                     "the CodeRabbit review-range baseline changed while verifying the App-comment declaration; re-run this gate")
            verify_final_candidate_state(
                client, number, candidate, candidate_reviews,
                require_head_review=True,
                app_declaration=app_declaration)
            print(f"PASS — all {len(candidate_changes)} changed paths are listed in CodeRabbit review "
                  f"{review['id']} (declaration source: {declaration_source}).")
            return
    else:
        print(f"Oversized candidate: {len(candidate_changes)} changed paths exceed the {MAX_FILES}-file "
              "per-review ceiling; a direct head review cannot exist by the bot's own limit. "
              "Coverage authority: the review-shard manifest with exact one-to-one verification.")

    # The candidate manifest is fetched as inert JSON from the exact head SHA.
    # No file or executable from the untrusted candidate checkout is used.
    manifest = client.file_json(manifest_path, head_sha, candidate_head_repo)
    validate_manifest(manifest)
    validate_alternative_config(alternative_config)
    obligation, gate_metadata = coverage_obligation(candidate_changes, manifest_path)
    if obligation and len(candidate_by_name) > MAX_FILES:
        need(bool(manifest["reviewShards"]),
             "oversized candidate requires at least one independent CodeRabbit review shard")
    elif obligation and not (direct & obligation):
        need(bool(manifest["reviewShards"]),
             "candidate with no direct CodeRabbit-reviewed obligation paths requires at least one independent review shard")
    if gate_metadata:
        print(f"Gate metadata excluded from the coverage obligation (inert schema-validated JSON, "
              f"never silently omitted): {', '.join(gate_metadata)}")

    reviewed, alternatives, alternative_claims = {}, set(), set()
    # Preserve valid direct-review evidence when skipped paths are completed
    # through the trusted manifest. The same overlap guard applies to all
    # candidate, shard, and alternative evidence.
    if direct:
        add_reviewed_paths(
            reviewed,
            direct & obligation,
            "candidate direct review",
        )
    shard_review_items = []
    for shard in manifest["reviewShards"]:
        number_for_shard = shard["prNumber"]
        need(number_for_shard != number,
             "candidate PR review is discovered directly from the current head and must not be listed as a shard")
        pull = client.pull(number_for_shard)
        shard_head = pull["head"]["sha"]
        shard_head_repo = (pull.get("head", {}).get("repo") or {}).get("full_name")
        need(bool(shard_head_repo), f"shard PR #{number_for_shard} head repository is unavailable")
        need(pull.get("state") == "open", f"shard PR #{number_for_shard} must remain open during verification")
        need(pull["base"]["sha"] == base_sha and pull["base"]["ref"] == "main",
             f"shard PR #{number_for_shard} must use exact candidate base {base_sha}")
        need(shard.get("role") == "review", "reviewShards entries must declare role='review'")
        reviews = client.reviews(number_for_shard)
        require_zero_findings_on_reviews(
            reviews, shard_head, BOT, f"review shard PR #{number_for_shard}")
        require_zero_findings_in_unresolved_threads(
            client.review_threads(number_for_shard),
            f"review shard PR #{number_for_shard}")
        r = exact_review(reviews, shard["reviewId"], shard_head, BOT, GOOD_STATES)
        # Round 1 on #891 (eligibility): the manifest's reviewId alone is not
        # authority — the declaration it names must still be the shard's
        # LIVE eligible declaration under declaring_review's own rules (the
        # newest declaration on this head, strictly after any blocking
        # review). A stale manifest entry naming an older declaration must
        # not count; a valid COMMENTED declaration followed by an
        # empty APPROVED (the measured request_changes_workflow pair)
        # stays eligible.
        if declares_processed_files(r.get("body", "")):
            # Round 1 on #891 (eligibility): when the declaration lives in the
            # review BODY, the recorded review must still be the shard's
            # LIVE eligible declaration under declaring_review's own rules
            # (the newest body declaration on this head, strictly after any
            # blocking review). An App-comment declaration is validated by
            # its own comment path below instead.
            eligible, _ = declaring_review(reviews, shard_head, BOT, GOOD_STATES, with_skipped=True)
            need(eligible is not None and eligible.get("id") == r["id"],
                 f"shard PR #{number_for_shard} recorded review {shard['reviewId']} is no longer the eligible coverage declaration on this head")
        # Round 1 on #890 (separation): the shard's coverage declaration and
        # the newest approval are DIFFERENT reviews by design — the measured
        # request_changes_workflow shape posts the substantive COMMENTED
        # declaration and then an empty-bodied APPROVED on the same head.
        # The newest review must be an approval (or another GOOD state);
        # it does NOT have to be the declaration itself.
        newest_shard = latest_review(reviews, shard_head, BOT)
        need(newest_shard is not None
             and newest_shard.get("state") == "APPROVED",
             f"shard PR #{number_for_shard} latest CodeRabbit review is not APPROVED")
        shard_merge_base = client.merge_base(base_sha, shard_head, shard_head_repo)

        shard_app_declaration = None
        # Round 1 on #898 (findings/coverage separation) + #900 (scan all
        # matching comments): the shard's App comments are scanned for
        # findings through the lightweight lookup — same identity/head
        # rules as the candidate path, every matching comment scanned,
        # and the scan runs whether the declaration came from the review
        # body or the comment; a stale comment never qualifies.
        shard_declares_in_body = declares_processed_files(r.get("body", ""))
        # Round 1 on #899 (shard findings independence): the zero-findings
        # policy applies to shards too, independent of coverage-eligibility.
        # Round 1 on #902 (freshness data on demand): the range-baseline and
        # branch-push computations moved inside the no-body-declaration
        # branch below — an unreadable branch activity must not reject
        # coverage that never uses App-comment freshness; the findings
        # scan needs neither value.
        scan_current_app_comment_for_findings(
            client, number_for_shard, shard_head, f" on shard PR #{number_for_shard}")
        if shard_declares_in_body:
            require_zero_findings(
                r.get("body", ""),
                f"CodeRabbit direct review {r.get('id')} on shard PR #{number_for_shard}",
            )
            selected_files, skipped_files = processed_files(
                r.get("body", ""), with_skipped=True)
        else:
            # Round 1 on #900 (declaration parsing on demand): the App
            # comment's coverage declaration is parsed ONLY when the shard
            # review body supplied none — an invalid App declaration must
            # not veto a valid body declaration, mirroring the candidate
            # path. The findings scan above already ran independently.
            expected_start_sha = expected_review_range_start(
                client, reviews, shard_head, BOT, shard_merge_base, shard_head_repo)
            shard_head_pushed_at = _head_pushed_at(client, shard_head, pull)
            shard_comment, shard_comment_declaration = declaring_bot_comment(
                client,
                client.issue_comments(number_for_shard),
                reviews,
                shard_head,
                BOT,
                head_pushed_at=shard_head_pushed_at,
                expected_range_start_sha=expected_start_sha,
                with_skipped=True,
            )
            need(shard_comment is not None,
                 f"shard PR #{number_for_shard} review has no verified processed-file declaration")
            selected_files, skipped_files = shard_comment_declaration
            comment = shard_comment
            shard_app_declaration = {
                "head_pushed_at": shard_head_pushed_at,
                "expected_range_start_sha": expected_start_sha,
                "comment_id": comment.get("id"),
                "selected": selected_files,
                "skipped": sorted(skipped_files),
            }

        declared_shard_files = set(selected_files) | set(skipped_files)
        need(0 < len(selected_files) <= MAX_FILES and len(declared_shard_files) <= MAX_FILES,
             "a CodeRabbit shard must process at least one file and declare no more than 100 files")
        shard_review_items.append({
            "pr_number": number_for_shard,
            "head_sha": shard_head,
            "head_ref": pull["head"].get("ref"),
            "head_repo": shard_head_repo,
            "base_sha": pull["base"]["sha"],
            "base_ref": pull["base"]["ref"],
            "review_id": r["id"],
            "review_snapshot": candidate_review_snapshot(reviews, shard_head, BOT),
            "selected_files": selected_files,
            "skipped_files": sorted(skipped_files),
            "app_declaration": shard_app_declaration,
        })

        records = client.files(number_for_shard)
        names, expanded, by_name = fileset(records)
        need(0 < len(records) <= MAX_FILES, f"shard PR #{number_for_shard} exceeds 100 files")
        declared_shard_paths = expand_reviewed_paths(
            declared_shard_files, set(), by_name)
        need(declared_shard_paths == expanded,
             f"CodeRabbit declaration does not match the complete REST file list and rename diff "
             f"in shard PR #{number_for_shard}")
        # The shard's REST file list is computed against the shard's own
        # merge base (three-dot compare), not the candidate's. When main moved
        # after the candidate base, a shard cut from the current main tip
        # carries main-only files (e.g. this gate's own workflow); comparing
        # its head tree against the candidate merge-base tree would report them
        # as shard changes and fail every shard. Use the shard's merge base.
        shard_base = client.tree(shard_merge_base)
        shard_head_tree = client.tree(shard_head, shard_head_repo)
        need(set(tree_changes(shard_base, shard_head_tree)) == expanded,
             f"shard PR #{number_for_shard} REST file list differs from full Git-tree diff")

        paths = expand_reviewed_paths(selected_files, skipped_files, by_name)
        for path in paths:
            verify_path_content(path, candidate_changes, shard_base, shard_head_tree,
                                base_tree, head_tree)
        direct_overlap = {
            path for path in paths
            if reviewed.get(path) == "candidate direct review"
        }
        add_reviewed_paths(
            reviewed,
            paths - direct_overlap,
            f"PR #{number_for_shard} review {r['id']}",
        )

    counted_alternative_items = []
    for item in manifest.get("alternativeCoverage", []):
        declared_paths = set(item["paths"])
        evidence_paths = alternative_paths_requiring_evidence(declared_paths, reviewed)
        paths = verify_alternative(
            item, candidate, candidate_reviews, client, alternative_config,
            verify_evidence=bool(evidence_paths),
        )
        need(paths <= set(candidate_changes), f"alternative evidence outside candidate: {sorted(paths-set(candidate_changes))}")
        add_alternative_paths(reviewed, alternatives, alternative_claims, paths)
        if evidence_paths:
            counted_alternative_items.append(item)

    ensure_exact_coverage(obligation, reviewed, alternatives)

    # Only alternatives that actually contribute paths are live merge evidence.
    # A stale or failing redundant check must not veto files already proven by
    # direct CodeRabbit review; counted checks are revalidated after shard reads.
    # Counted manual reviews are checked against the final review snapshot below.
    counted_alternative_checks = [
        item for item in counted_alternative_items if item.get("kind") == "check"
    ]
    counted_manual_reviews = [
        item for item in counted_alternative_items if item.get("kind") == "manual-review"
    ]
    for item in counted_alternative_checks:
        verify_alternative(item, candidate, candidate_reviews, client, alternative_config)

    # The manifest route may follow a partial direct declaration or an
    # oversized diff. Revalidate the live PR and review verdict only after
    # every shard/check read, with reviews as the final remote request.
    verify_final_candidate_state(
        client, number, candidate, candidate_reviews,
        require_head_review=(len(candidate_by_name) <= MAX_FILES),
        app_declaration=app_declaration,
        manual_review_items=counted_manual_reviews,
        shard_review_items=shard_review_items)

    # Check runs can change while the final shard/candidate evidence is being
    # read. Re-fetch every counted trusted check only AFTER that work, then
    # take a fresh candidate activity/review/App-declaration snapshot.
    for item in counted_alternative_checks:
        verify_alternative(item, candidate, candidate_reviews, client, alternative_config)

    # Round 1 on #890 (late reopen): every counted shard's thread store is
    # re-read AFTER the final alternative-check reads, so a CodeRabbit
    # thread reopened on a shard during those requests cannot survive a
    # stale PASS; the candidate's own thread re-read below still follows.
    # Round 1 on #900 (final App-comment re-scan): each shard's App-comment
    # findings scan is re-run after those same reads, regardless of the
    # shard's coverage-declaration source.
    for shard in shard_review_items:
        scan_current_app_comment_for_findings(
            client, shard["pr_number"], shard["head_sha"],
            f" on shard PR #{shard['pr_number']}")
        require_zero_findings_in_unresolved_threads(
            client.review_threads(shard["pr_number"]),
            f"final review shard PR #{shard['pr_number']}")

    post_check_pull = client.pull(number)
    need(post_check_pull.get("state") == "open",
         "candidate PR closed after final alternative-check verification; re-run this gate")
    need(post_check_pull.get("base", {}).get("ref") == candidate["base"]["ref"] == "main"
         and post_check_pull.get("base", {}).get("sha") == candidate["base"]["sha"],
         "candidate PR base changed after final alternative-check verification; re-run this gate")
    post_check_head = post_check_pull.get("head") or {}
    need(post_check_head.get("sha") == candidate["head"]["sha"]
         and post_check_head.get("ref") == candidate["head"].get("ref")
         and (post_check_head.get("repo") or {}).get("full_name")
             == (candidate.get("head", {}).get("repo") or {}).get("full_name"),
         "candidate PR head changed after final alternative-check verification; re-run this gate")

    if app_declaration is not None:
        post_check_push = _head_pushed_at(client, candidate["head"]["sha"], post_check_pull)
        need(post_check_push == app_declaration["head_pushed_at"],
             "candidate branch activity changed during final alternative-check verification; re-run this gate")

    # The latest candidate review snapshot follows the final branch-activity
    # read, so verdicts and manual approvals cannot be stale across that read.
    post_check_reviews = client.reviews(number)
    require_zero_findings_on_reviews(
        post_check_reviews, candidate["head"]["sha"], BOT, "zero-findings review snapshot")
    post_check_latest = latest_review(post_check_reviews, candidate["head"]["sha"], BOT)
    if len(candidate_by_name) <= MAX_FILES:
        need(post_check_latest is not None and post_check_latest.get("state") == "APPROVED",
             "latest CodeRabbit review changed during final alternative-check verification; re-run this gate")
    else:
        need(post_check_latest is None or post_check_latest.get("state") == "APPROVED",
             "a blocking CodeRabbit review arrived during final alternative-check verification; re-run this gate")
    need(
        candidate_review_snapshot(post_check_reviews, candidate["head"]["sha"], BOT)
        == candidate_review_snapshot(candidate_reviews, candidate["head"]["sha"], BOT),
        "CodeRabbit review evidence changed during final alternative-check verification; re-run this gate",
    )

    final_candidate_reviews = post_check_reviews

    if app_declaration is not None:
        post_check_comment, post_check_declaration = declaring_bot_comment(
            client,
            client.issue_comments(number),
            post_check_reviews,
            candidate["head"]["sha"],
            BOT,
            head_pushed_at=app_declaration["head_pushed_at"],
            expected_range_start_sha=app_declaration["expected_range_start_sha"],
            with_skipped=True,
        )
        need(
            post_check_comment is not None
            and post_check_comment.get("id") == app_declaration["comment_id"]
            and post_check_declaration[0] == app_declaration["selected"]
            and post_check_declaration[1] == set(app_declaration.get("skipped", [])),
            "candidate App declaration changed after final alternative-check verification; re-run this gate",
        )

        # The final App comment/editor read is mutable too. Re-read exact
        # branch activity after it, then re-fetch candidate review history so
        # a newly blocking verdict/dismissed manual approval cannot survive.
        post_app_push = _head_pushed_at(
            client, candidate["head"]["sha"], post_check_pull)
        need(post_app_push == app_declaration["head_pushed_at"],
             "candidate branch push activity changed after final App declaration read; re-run this gate")
        final_candidate_reviews = client.reviews(number)
        require_zero_findings_on_reviews(
            final_candidate_reviews, candidate["head"]["sha"], BOT, "zero-findings review snapshot")
        final_candidate_latest = latest_review(
            final_candidate_reviews, candidate["head"]["sha"], BOT)
        if len(candidate_by_name) <= MAX_FILES:
            need(final_candidate_latest is not None
                 and final_candidate_latest.get("state") == "APPROVED",
                 "latest CodeRabbit review changed during final App declaration read; re-run this gate")
        else:
            need(final_candidate_latest is None
                 or final_candidate_latest.get("state") == "APPROVED",
                 "a blocking CodeRabbit review arrived during final App declaration read; re-run this gate")
        need(
            candidate_review_snapshot(
                final_candidate_reviews, candidate["head"]["sha"], BOT)
            == candidate_review_snapshot(
                post_check_reviews, candidate["head"]["sha"], BOT),
            "CodeRabbit review evidence changed during final App declaration read; re-run this gate",
        )

    # Revalidate manual-review alternatives against the last review snapshot.
    for item in counted_manual_reviews:
        verify_alternative(item, candidate, final_candidate_reviews, client, alternative_config)

    # The final review-history, service-check, and App-declaration reads
    # above can overlap a reopened CodeRabbit thread on the candidate.
    # Re-read the thread store after the last of them, keeping the candidate
    # identity read as the final remote request before PASS.
    # Round 1 on #900 (final App-comment re-scan): the App-comment findings
    # scan is re-run after those same reads — the coverage declaration's
    # source never gates it, and app_declaration being absent (body-sourced
    # coverage) must not skip it.
    scan_current_app_comment_for_findings(
        client, number, candidate["head"]["sha"])
    require_zero_findings_in_unresolved_threads(
        client.review_threads(number), f"final candidate PR #{number}")

    # Final candidate identity read follows the last mutable evidence read.
    final_candidate = client.pull(number)
    need(final_candidate.get("state") == "open",
         "candidate PR closed after final review and coverage verification; re-run this gate")
    need(final_candidate.get("base", {}).get("ref") == candidate["base"]["ref"] == "main"
         and final_candidate.get("base", {}).get("sha") == candidate["base"]["sha"],
         "candidate PR base changed after final review and coverage verification; re-run this gate")
    final_candidate_head = final_candidate.get("head") or {}
    need(final_candidate_head.get("sha") == candidate["head"]["sha"]
         and final_candidate_head.get("ref") == candidate["head"].get("ref")
         and (final_candidate_head.get("repo") or {}).get("full_name")
             == (candidate.get("head", {}).get("repo") or {}).get("full_name"),
         "candidate PR head changed after final review and coverage verification; re-run this gate")

    print(f"PASS — candidate {head_sha}; paths={len(candidate_changes)} "
          f"(coverage obligation {len(obligation)} + gate metadata {len(gate_metadata)}), "
          f"CodeRabbit={len(reviewed)}, alternatives={len(alternatives)}, "
          f"review shards={len(manifest['reviewShards'])}.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", default=os.getenv("GITHUB_REPOSITORY"))
    parser.add_argument("--pr-number", type=int, required=True)
    parser.add_argument("--manifest-path", required=True)
    parser.add_argument("--alternative-config", required=True)
    parser.add_argument("--trusted-base-sha", required=True)
    parser.add_argument("--max-files-per-review", type=int, default=MAX_FILES)
    args = parser.parse_args()
    if not args.repository:
        parser.error("--repository or GITHUB_REPOSITORY is required")
    if args.max_files_per_review != MAX_FILES:
        parser.error("this repository enforces exactly 100 files per CodeRabbit review")
    token = os.getenv("GITHUB_TOKEN") or os.getenv("GH_TOKEN") or ""
    try:
        with open(args.alternative_config, encoding="utf-8") as handle:
            alternative_config = json.load(handle)
        validate_alternative_config(alternative_config)
        run(args.repository, args.pr_number, args.manifest_path,
            alternative_config, args.trusted_base_sha, token)
    except (GateError, OSError, json.JSONDecodeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
