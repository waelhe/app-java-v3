
#!/usr/bin/env bash
set -euo pipefail

# GraphQL schema compatibility gate — the GraphQL twin of
# .ci/check-openapi-compat.sh (the same design: baseline-first on a fresh
# database, the release tag's OWN runtime schema vs the current tree's
# runtime schema, breaking changes fail unless documented in the allowlist).
#
# SDL generation is SYMMETRIC and owned by this script alone: the same
# injected, self-contained JUnit dump test (below, DUMP_TEST_HEREDOC) is
# written into BOTH trees and executed with the same Maven invocation and
# the same CI-provided service containers, booting each tree's OWN
# default profile (the twin gate's java -jar boot semantics) — the printed
# SDL comes from graphql-java's graphql.schema.idl.SchemaPrinter over the
# booted GraphQlSource in each tree, so generated types (the Connection
# family), applied type-definition configurers and runtime wiring are all
# part of the compared artifact. The dump test never enters either
# tree's history.
#
# Bootstrap semantics (honest, same spirit as the OpenAPI gate's no-tag
# skip — but decided from the tag's OWN tree, never from a run failure):
# the gate skips the BASELINE/COMPARISON only when there is no baseline to
# compare against — no release tag at all, or a tag without any
# src/main/resources/graphql/*.graphqls file in its tree. Since the Phase-5
# contract channel (PR #605, CodeRabbit round 3 adopted 2026-10-17) made the
# ci.yml job upload current-schema.graphqls unconditionally, the current
# side now ALWAYS boots and dumps on these paths too — aligning the code
# with this header's own standing invariant ("the current side MUST always
# dump; a current-side failure is a gate failure") and with the channel's
# need (every green round publishes the current runtime SDL, baseline or
# not). A tag that HAS a GraphQL surface must produce its baseline dump: a
# baseline-side dump failure (compile error, boot failure, dependency
# download failure under -U, an unavailable database) FAILS the gate — a
# missing-baseline skip must never mask a broken baseline.
#
# Environment (mirrors the OpenAPI gate job):
#   SPRING_DATASOURCE_URL / USERNAME / PASSWORD, SPRING_DATA_REDIS_* —
#   the CI service containers.
#   GRAPHQL_BASELINE_TAG — optional tag override (default: newest tag).

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
# shellcheck source=.ci/prepare-baseline-maven-wrapper.sh
source "$ROOT_DIR/.ci/prepare-baseline-maven-wrapper.sh"
WORK_DIR="$ROOT_DIR/.ci/graphql-compat"
DUMP_FILE="marketplace-app/target/graphql-schema.graphqls"
DUMP_CLASS_DIR="marketplace-app/src/test/java/com/marketplace/app/graphql"
DUMP_CLASS="GraphQlSchemaDumpGate.java"
mkdir -p "$WORK_DIR"

LATEST_TAG="${GRAPHQL_BASELINE_TAG:-$(git tag --sort=-creatordate | head -n1)}"
CURRENT_SHA="$(git rev-parse HEAD)"

# 1 = no baseline to compare against (no tag, or tag without a GraphQL
# surface): skip the baseline/comparison phases only — the current side
# still boots and dumps below (see the header's bootstrap semantics).
BOOTSTRAP=0
if [[ -z "$LATEST_TAG" ]]; then
  echo "No release tag found. No GraphQL schema baseline to compare against — the current runtime schema is still dumped and uploaded."
  BOOTSTRAP=1
else
  echo "Using GraphQL schema baseline tag: $LATEST_TAG"
fi

# The tag's own surface inventory, measured from the tag object itself
# before any checkout: a tree without src/main/resources/graphql/*.graphqls
# has no GraphQL schema to baseline against — the one true bootstrap case.
# Everything else (a surface-carrying tag whose dump fails) is a broken
# baseline and fails the gate below.
if [[ "$BOOTSTRAP" -eq 0 ]]; then
  TAG_TREE_FILES="$(git ls-tree -r --name-only "$LATEST_TAG")"
  if [[ "$TAG_TREE_FILES" != *"src/main/resources/graphql/"*".graphqls"* ]]; then
    echo "NOTICE: baseline tag $LATEST_TAG carries no GraphQL schema (no src/main/resources/graphql/*.graphqls in its tree) — no baseline to compare against. The current runtime schema is still dumped and uploaded. See .ci/check-graphql-compat.sh header for the bootstrap semantics."
    BOOTSTRAP=1
  fi
fi

# The self-contained dump test — compiled into whichever tree is checked
# out. It uses only framework APIs that exist across every version in
# play (the GraphQlSource bean since spring-graphql 1.0; the SDL printer
# of record is graphql.schema.idl.SchemaPrinter — present in graphql-java
# across the whole resolved range, and verified in the 25.0 artifact the
# Boot 4.1.1 BOM resolves; note graphql.schema.GraphQLSchemaPrinter does
# NOT exist in graphql-java — an injected test that imports it cannot
# compile, and a non-compiling baseline used to pass the gate through the
# old run-failure skip). The test boots the application's OWN default
# profile — the exact boot semantics of the OpenAPI twin's java -jar leg,
# against the same CI-provided service containers via the step's env
# vars — and writes the deterministic SDL print. The TEST profile is
# deliberately NOT used (measured on v0.1.0): the test profile is a
# tree-specific moving target — the tag's context fails to satisfy a
# SecurityConfig dependency (AuthorizationServerSettings) that later
# trees' test arrangements provide, while the tag's own default-profile
# boot is exactly what runs in production and in the twin gate, and is
# proven green on the same tag. The boot is FULL (a live web server on a
# random port, runners and all) — the twin's java -jar semantics exactly,
# not a stripped-down context.
write_dump_test() {
  mkdir -p "$DUMP_CLASS_DIR"
  cat > "$DUMP_CLASS_DIR/$DUMP_CLASS" <<'EOF'
package com.marketplace.app.graphql;

import java.nio.file.Files;
import java.nio.file.Path;
import graphql.schema.idl.SchemaPrinter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.graphql.execution.GraphQlSource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GraphQlSchemaDumpGate {

    @Autowired
    private GraphQlSource graphQlSource;

    @Test
    void dumpRuntimeSchema() throws Exception {
        String sdl = new SchemaPrinter().print(graphQlSource.schema());
        Path out = Path.of("target", "graphql-schema.graphqls");
        Files.createDirectories(out.getParent());
        Files.writeString(out, sdl);
    }
}
EOF
}

remove_dump_test() {
  rm -f "$DUMP_CLASS_DIR/$DUMP_CLASS"
}

# ------------------------------------------------------------- baseline phase
if [[ "$BOOTSTRAP" -eq 0 ]]; then
  # F-A1 (CodeRabbit full review 2026-11-30): the baseline phase restores the
  # wrapper file from the INDEX on BOTH its success and failure paths (the two
  # `git checkout -q -- .mvn/wrapper/maven-wrapper.properties` sites below).
  # A locally modified, uncommitted wrapper file would be silently overwritten
  # by either restore — the run must refuse up front (fail-closed, the house
  # gate posture) instead of destroying the developer's uncommitted work.
  if ! git diff --quiet -- .mvn/wrapper/maven-wrapper.properties \
          || ! git diff --cached --quiet -- .mvn/wrapper/maven-wrapper.properties; then
    echo "FAIL: .mvn/wrapper/maven-wrapper.properties carries uncommitted modifications — the baseline phase restores it from the index and would destroy them. Commit or stash the file first."
    exit 1
  fi
  # R-1 (CodeRabbit full review 2026-11-30T18:45Z, round 4 — finding 1): the
  # interruption cleanup, armed AFTER the guard and BEFORE the wrapper prep —
  # exactly the window in which the tree gets detached at $LATEST_TAG with a
  # modified wrapper file and the dump test class in place. A SIGINT/SIGTERM
  # (or any early exit) mid-phase used to leave exactly that state: the two
  # existing restorations only run on the scripted success/failure legs. The
  # EXIT trap makes the cleanup run on EVERY exit path from here on (the
  # current phase below inherits it); the INT/TERM handlers terminate the
  # script (exit 130/143) so the EXIT trap fires for them too. The cleanup is
  # IDEMPOTENT (checkout -- of a tracked file, rm -f, checkout of the
  # recorded branch head) and keeps the two in-script restorations: they run
  # EARLIER on their legs and the trap's repeat is a no-op by construction.
  # $CURRENT_SHA is captured before any checkout moves the tree, so the trap
  # restores the branch head even when the interrupt lands while detached at
  # the baseline tag.
  graphql_compat_cleanup() {
    git checkout -q -- .mvn/wrapper/maven-wrapper.properties || true
    remove_dump_test
    git checkout -q "$CURRENT_SHA" || true
  }
  trap graphql_compat_cleanup EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  git checkout -q "$LATEST_TAG"
  prepare_baseline_maven_wrapper "$ROOT_DIR/.mvn/wrapper/maven-wrapper.properties"
  write_dump_test
  # `clean` is load-bearing (the OpenAPI gate's measured lesson): the two
  # phases build different trees through the same target/ — a stale
  # incremental copy would ship the previous phase's classes.
  if ! ./mvnw -U -q -pl marketplace-app -am clean test -Dtest=GraphQlSchemaDumpGate \
        -Dsurefire.failIfNoSpecifiedTests=false -DskipITs \
        > "$WORK_DIR/baseline-maven.log" 2>&1; then
    git checkout -q -- .mvn/wrapper/maven-wrapper.properties
    remove_dump_test
    git checkout -q "$CURRENT_SHA"
    echo "FAIL: baseline tag $LATEST_TAG carries a GraphQL schema but its dump run failed — the baseline is broken, not absent."
    echo "=== baseline Maven failure (last 120 lines) ==="
    tail -n 120 "$WORK_DIR/baseline-maven.log" || true
    echo "=== end baseline Maven failure ==="
    echo "Full log is also uploaded as a workflow artifact."
    exit 1
  fi
  # The temporary archive URL rewrite belongs only to the historical tag.
  # Restore its tracked wrapper file before returning to the current tree.
  git checkout -q -- .mvn/wrapper/maven-wrapper.properties
  if [[ ! -f "$DUMP_FILE" ]]; then
    remove_dump_test
    git checkout -q "$CURRENT_SHA"
    echo "FAIL: baseline tag $LATEST_TAG produced no schema dump despite carrying a GraphQL schema. See .ci/graphql-compat/baseline-maven.log."
    exit 1
  fi
  cp "$DUMP_FILE" "$WORK_DIR/baseline-schema.graphqls"
  remove_dump_test
fi

# ------------------------------------------------------------- current phase
git checkout -q "$CURRENT_SHA"
write_dump_test
./mvnw -U -q -pl marketplace-app -am clean test -Dtest=GraphQlSchemaDumpGate \
      -Dsurefire.failIfNoSpecifiedTests=false -DskipITs \
      > "$WORK_DIR/current-maven.log" 2>&1 || {
    remove_dump_test
    echo "Current tree failed to produce the schema dump — see $WORK_DIR/current-maven.log"
    exit 1
}
cp "$DUMP_FILE" "$WORK_DIR/current-schema.graphqls"
remove_dump_test

if [[ "$BOOTSTRAP" -eq 1 ]]; then
  echo "No GraphQL baseline available — the current runtime schema dump is ready and uploaded; comparison skipped (bootstrap)."
  exit 0
fi

# ------------------------------------------------------------- classification
exit_code=0
python3 "$ROOT_DIR/.ci/graphql-compat-classifier.py" \
  "$WORK_DIR/baseline-schema.graphqls" \
  "$WORK_DIR/current-schema.graphqls" \
  "$ROOT_DIR/.ci/graphql-compat-allowlist.yml" || exit_code=$?

if [[ "$exit_code" -ne 0 ]]; then
  echo
  echo "=== baseline SDL ==="; cat "$WORK_DIR/baseline-schema.graphqls"
  echo "=== current SDL ==="; cat "$WORK_DIR/current-schema.graphqls"
fi
exit "$exit_code"

