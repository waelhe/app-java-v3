#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
WORK_DIR="$ROOT_DIR/.ci/openapi-compat"
WRAPPER_PROPERTIES=".mvn/wrapper/maven-wrapper.properties"
mkdir -p "$WORK_DIR"

# Retry only transient Maven Central HTTP 429 responses; fail immediately for
# unrelated build errors. The retry helper is covered by the .ci unit suite.
source "$ROOT_DIR/maven-central-retry.sh"
# Release-tag baselines often start with an empty Maven cache. Give only this
# compatibility build a wider bounded window for HTTP 429; other failures still
# fail immediately, and callers may explicitly override the attempt count.
export MAVEN_CENTRAL_429_MAX_ATTEMPTS="${MAVEN_CENTRAL_429_MAX_ATTEMPTS:-5}"

LATEST_TAG="${OPENAPI_BASELINE_TAG:-$(git tag --sort=-creatordate | head -n1)}"
if [[ -z "$LATEST_TAG" ]]; then
  echo "No release tag found. Skipping OpenAPI compatibility gate."
  exit 0
fi

echo "Using OpenAPI baseline tag: $LATEST_TAG"

if ! git rev-parse "$LATEST_TAG" >/dev/null 2>&1; then
  echo "Tag '$LATEST_TAG' not found locally; fetch tags before running this script."
  exit 2
fi

CURRENT_SHA="$(git rev-parse HEAD)"

# Keep the release-tag baseline in a separate detached worktree. The
# comparison must never checkout a tag or restore files/index entries in the
# caller's worktree: a concurrent developer edit must remain untouched.
BASELINE_WORKTREE="$(mktemp -d "${TMPDIR:-/tmp}/marketplace-openapi-baseline.XXXXXX")"
# Git prints and stores the physical worktree path. Normalize it before both
# registration checks and cleanup so a symlinked TMPDIR cannot leave a stale
# registered worktree behind after a failing post-checkout hook.
BASELINE_WORKTREE="$(cd "$BASELINE_WORKTREE" && pwd -P)"
rmdir "$BASELINE_WORKTREE"
cleanup_baseline_worktree_on_exit() {
  local exit_code=$?
  # A post-checkout hook can fail after Git has registered the new worktree.
  # Registration, not a flag assigned after the command returns, is the source
  # of truth for cleanup.
  if git -C "$ROOT_DIR" worktree list --porcelain |
      grep -Fx -- "worktree $BASELINE_WORKTREE" >/dev/null; then
    if ! git -C "$ROOT_DIR" worktree remove --force "$BASELINE_WORKTREE"; then
      echo "Failed to remove isolated OpenAPI baseline worktree: $BASELINE_WORKTREE" >&2
      if [[ "$exit_code" -eq 0 ]]; then exit_code=1; fi
    fi
    if ! git -C "$ROOT_DIR" worktree prune; then
      echo "Failed to prune isolated OpenAPI baseline worktree metadata." >&2
      if [[ "$exit_code" -eq 0 ]]; then exit_code=1; fi
    fi
  fi
  exit "$exit_code"
}
trap cleanup_baseline_worktree_on_exit EXIT

generate_spec() {
  local repo_dir="$1"
  local label="$2"
  local out_file="$3"

  (
    cd "$repo_dir"
    # `clean` is load-bearing: each jar must contain only resources from its
    # own tree, never stale target/classes. -U retries cached missing artifacts.
    run_maven_with_central_429_retry "$WORK_DIR/${label}-maven.log" \
      ./mvnw -U -q -pl marketplace-app -am clean package -DskipTests

    java -jar marketplace-app/target/marketplace-app-*.jar >"$WORK_DIR/${label}.log" 2>&1 &
    local app_pid=$!
    trap "kill \"$app_pid\" >/dev/null 2>&1 || true; wait \"$app_pid\" 2>/dev/null || true" EXIT

    for _ in $(seq 1 90); do
      if curl -fsS "http://127.0.0.1:8080/v3/api-docs" -o "$out_file"; then
        return 0
      fi
      sleep 2
    done

    echo "Failed to fetch /v3/api-docs for $label build"
    return 1
  )
}

env -u GIT_INDEX_FILE git -C "$ROOT_DIR" worktree add --detach "$BASELINE_WORKTREE" "$LATEST_TAG"
# The baseline tag may pin an older Maven Wrapper distribution not present in
# setup-java's wrapper cache. Borrow the candidate wrapper only in this worktree.
git -C "$ROOT_DIR" show "$CURRENT_SHA:$WRAPPER_PROPERTIES" > "$BASELINE_WORKTREE/$WRAPPER_PROPERTIES"
generate_spec "$BASELINE_WORKTREE" "baseline" "$WORK_DIR/baseline-openapi.json"

git -C "$ROOT_DIR" worktree remove --force "$BASELINE_WORKTREE"
git -C "$ROOT_DIR" worktree prune

# Build the candidate in the original worktree, which this script never checks out.
generate_spec "$ROOT_DIR" "current" "$WORK_DIR/current-openapi.json"

# Breaking-change gate: endpoint deletions, schema narrowing, status/media type changes.
# The tool runs pinned (2.1.7) and exports its OFFICIAL JSON report (--json):
# the JSON carries the tool's full semantic model — every node ships its own
# compatible/incompatible verdict computed by the official model
# (ComposedChanged.isCoreChanged) — so the verifier below classifies from the
# tool's own verdicts instead of re-deriving them from console prose. That
# closes the measured [UNREPRESENTABLE] gap of the console era: the console
# renderer prints "- Add <param>" for every parameter addition without
# required-ness, so COMPATIBLE optional additions could not be told apart
# from INCOMPATIBLE required ones and every add failed closed. The console
# rendering is still captured as the human-readable log/artifact. Pin
# rationale: a fail-closed gate must not ride a floating :latest whose JSON
# shape can drift under the parser; the version bump is a one-line change
# with its own release-notes read (version-policy style).
# Fail-closed hygiene (CodeRabbit review on #716, 2026-10-24): remove any
# previous JSON report BEFORE the run. WORK_DIR is a persistent in-repo
# (.ci/openapi-compat) directory, so a report left by an earlier invocation
# survives; if openapi-diff fails or crashes without writing a fresh report,
# the verifier below must never read that stale one and accept a result that
# does not belong to the current pair of specs.
rm -f "$WORK_DIR/openapi-diff-report.json"
openapi_diff_exit=0
docker run --rm -t -v "$WORK_DIR:/spec" openapitools/openapi-diff:2.1.7 \
  /spec/baseline-openapi.json /spec/current-openapi.json \
  --fail-on-incompatible --json /spec/openapi-diff-report.json \
  > "$WORK_DIR/openapi-diff-report.txt" 2>&1 || openapi_diff_exit=$?

if [[ "$openapi_diff_exit" -eq 0 ]]; then
  echo "OpenAPI backward compatibility gate passed."
  exit 0
fi

# Incompatible changes detected: an empty exceptions list is always a failure;
# a non-empty list must cover every reported breaking change. Optional
# parameter additions are COMPATIBLE per the official model
# (ChangedParameters.isCoreChanged) and pass without an exception;
# required-parameter additions are breaks documented with
# kind: parameter-add allowlist entries; security-requirement removals
# (SECURITY_REQUIREMENTS_DECREASED per ChangedSecurityRequirements.
# isCoreChanged — enabled by default) are breaks documented with
# kind: security-remove allowlist entries; response breaks and deleted
# endpoints keep their (path, status) coverage exactly as before.
verify_exit=0
bash "$ROOT_DIR/.ci/verify-openapi-exceptions.sh" \
  "$WORK_DIR/openapi-diff-report.json" "$ROOT_DIR/.ci/openapi-compat-allowlist.yml" \
  || verify_exit=$?

cat "$WORK_DIR/openapi-diff-report.txt"

if [[ "$verify_exit" -eq 0 ]]; then
  echo "OpenAPI incompatible changes detected; all covered by documented exceptions in .ci/openapi-compat-allowlist.yml."
  exit 0
fi
echo "OpenAPI incompatible changes detected and not fully covered by documented exceptions. Fix .ci/openapi-compat-allowlist.yml before merge."
exit 1
