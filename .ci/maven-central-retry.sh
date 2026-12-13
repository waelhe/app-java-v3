#!/usr/bin/env bash
# Retry Maven Central rate limiting only. Do not retry compilation, test, or
# other repository failures: those need an actionable fix, not repeated builds.
run_maven_with_central_429_retry() {
  local log_file="$1"
  shift

  local max_attempts="${MAVEN_CENTRAL_429_MAX_ATTEMPTS:-3}"
  local delay_seconds="${MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS:-15}"
  local attempt=1
  local exit_code=0

  if [[ ! "$max_attempts" =~ ^[1-9][0-9]*$ ]]; then
    echo "MAVEN_CENTRAL_429_MAX_ATTEMPTS must be a positive integer." >&2
    return 2
  fi
  if [[ ! "$delay_seconds" =~ ^[0-9]+$ ]]; then
    echo "MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS must be a non-negative integer." >&2
    return 2
  fi

  while (( attempt <= max_attempts )); do
    if "$@" >"$log_file" 2>&1; then
      cat "$log_file"
      return 0
    else
      exit_code=$?
    fi

    if ! grep -Eiq \
      'HTTP Status: 429|HTTP/[0-9.]+[[:space:]]+429|429[[:space:]]+Too Many Requests|status[^[:alnum:]]*429' \
      "$log_file"; then
      cat "$log_file" >&2
      return "$exit_code"
    fi

    if (( attempt == max_attempts )); then
      cat "$log_file" >&2
      echo "Maven Central still returned HTTP 429 after $attempt attempt(s)." >&2
      return "$exit_code"
    fi

    echo "Maven Central returned HTTP 429; retrying attempt $((attempt + 1))/$max_attempts after ${delay_seconds}s." >&2
    sleep "$delay_seconds"
    attempt=$((attempt + 1))
    delay_seconds=$((delay_seconds * 2))
  done

  return "$exit_code"
}
