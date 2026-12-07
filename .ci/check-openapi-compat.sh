#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
# shellcheck source=.ci/prepare-baseline-maven-wrapper.sh
source "$ROOT_DIR/.ci/prepare-baseline-maven-wrapper.sh"
WORK_DIR="$ROOT_DIR/.ci/openapi-compat"
mkdir -p "$WORK_DIR"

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

generate_spec() {
  local label="$1"
  local out_file="$2"

  # `clean` is load-bearing (measured 2026-09-29, content/seed-qudsayya-v1):
  # the baseline phase does `git checkout <tag>` and rebuilds WITHOUT
  # touching target/ — Maven's incremental resource copy keeps target/classes
  # entries for files the checkout DELETES (deletion does not refresh source
  # mtimes, so the stale classpath copy looks up-to-date). The baseline jar
  # then ships resources the tag never had. Latent since the tag path was
  # born: the geo seed ghosted in silently (checksum matched => no-op). The
  # placeholder-gated content seed turned it into a hard boot failure
  # (FlywayException: no value provided for placeholder ${seedContent} —
  # the tag's application.yml does not define it). A clean build guarantees
  # each phase's jar contains exactly its own tree.
  # -U also retries artifacts Maven previously cached as missing. The
  # baseline tag can reference a valid release that a transient Central
  # response marked absent; without -U, the shared ~/.m2 cache may repeat
  # that false negative and prevent the compatibility comparison from running.
  ./mvnw -U -q -pl marketplace-app -am clean package -DskipTests
  java -jar marketplace-app/target/marketplace-app-*.jar >"$WORK_DIR/${label}.log" 2>&1 &
  local app_pid=$!
  trap 'kill $app_pid >/dev/null 2>&1 || true' RETURN

  for _ in $(seq 1 90); do
    if curl -fsS "http://127.0.0.1:8080/v3/api-docs" -o "$out_file"; then
      kill $app_pid >/dev/null 2>&1 || true
      wait $app_pid 2>/dev/null || true
      trap - RETURN
      return 0
    fi
    sleep 2
  done

  echo "Failed to fetch /v3/api-docs for $label build"
  kill $app_pid >/dev/null 2>&1 || true
  wait $app_pid 2>/dev/null || true
  exit 1
}

# Baseline tag FIRST, current SECOND (order is load-bearing — measured
# 2026-09-29, content/seed-qudsayya-v1): both phases boot against the SAME
# service-container database. The old order (current, then baseline) made the
# baseline boot against a history the current build had already migrated to
# HEAD — v0.1.0's Flyway then failed validation ("Detected applied migration
# not resolved locally: seed geo qudsaya / seed content qudsayya") on every
# repeatable seed added after the tag. It only ever passed because stale
# target/classes ghosts (fixed above) accidentally shipped current resources
# inside the "baseline" jar. Generating baseline-first on the FRESH database
# lets the tag migrate its own chain cleanly; the current phase afterwards
# migrates FORWARD from the tag's state: V1..V31 are frozen files with
# identical checksums (the never-edit rule + MigrationChecksumGuardTest), and
# the tag-era R__seed_oauth2_client checksum difference is a pending
# repeatable, not a validation error — it re-applies as the retired no-op.
BASELINE_BRANCH="openapi-baseline-$LATEST_TAG"
# Round 11 (CodeRabbit 2026-12-01T15:30:50Z on 98a15ff26 — the Iijn finding,
# Major): the baseline phase below rewrites a TRACKED file in place and
# restores it from the index on both its success and failure paths (the
# `git checkout -q -- .mvn/wrapper/maven-wrapper.properties` site plus the
# EXIT trap). A locally modified, uncommitted wrapper file would be silently
# destroyed by either restore — refuse up front (fail-closed, the house gate
# posture, the same refusal the GraphQL compat check performs) instead of
# destroying the developer's uncommitted work.
if ! git diff --quiet -- .mvn/wrapper/maven-wrapper.properties \
        || ! git diff --cached --quiet -- .mvn/wrapper/maven-wrapper.properties; then
  echo "FAIL: .mvn/wrapper/maven-wrapper.properties carries uncommitted modifications — the baseline phase restores it from the index and would destroy them. Commit or stash the file first."
  exit 1
fi
# F1 (CodeRabbit full review 2026-11-28): the wrapper repoint below rewrites a
# TRACKED file in-place. If the baseline phase fails anywhere between the
# repoint and the explicit restore (generate_spec exits 1 on a failed boot or
# a missed /v3/api-docs), set -e leaves the worktree on the tag with the
# archive-URL override still applied. An EXIT trap restores the file on ANY
# early exit from that window; it is cleared right after the explicit
# successful restore below so the normal path never runs it twice.
# Round 12 (CodeRabbit 2026-12-01T17:10:08Z — the Ly9q finding): the trap
# ALSO returns the worktree to the CURRENT_SHA the check started from — a
# baseline-phase failure used to leave the developer's tree detached on the
# LATEST_TAG, needing a manual restore (the wrapper alone was restored).
# Both restore legs carry || true (idempotent, never masking the original
# failure) and mirror the GraphQL cleanup's shape.
trap 'git -C "$ROOT_DIR" checkout -q -- .mvn/wrapper/maven-wrapper.properties 2>/dev/null || true; git -C "$ROOT_DIR" checkout -q "$CURRENT_SHA" 2>/dev/null || true' EXIT
git checkout -q "$LATEST_TAG"
prepare_baseline_maven_wrapper "$ROOT_DIR/.mvn/wrapper/maven-wrapper.properties"
generate_spec "baseline" "$WORK_DIR/baseline-openapi.json"
# The archive URL override is scoped to the historical baseline only.
git checkout -q -- .mvn/wrapper/maven-wrapper.properties
trap - EXIT

cd "$ROOT_DIR"
git checkout -q "$CURRENT_SHA"
generate_spec "current" "$WORK_DIR/current-openapi.json"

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
