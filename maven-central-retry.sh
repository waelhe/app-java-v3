#!/bin/sh
# POSIX-shell helper shared by CI and the Docker build. Retry Maven Central
# HTTP 429 responses only; compilation and all unrelated failures fail fast.
run_maven_with_central_429_retry() {
  maven_retry_log_file="$1"
  shift

  maven_retry_max_attempts="${MAVEN_CENTRAL_429_MAX_ATTEMPTS:-3}"
  maven_retry_delay_seconds="${MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS:-15}"
  maven_retry_attempt=1
  maven_retry_exit_code=0

  case "$maven_retry_max_attempts" in
    ''|*[!0-9]*)
      echo "MAVEN_CENTRAL_429_MAX_ATTEMPTS must be a positive integer." >&2
      return 2
      ;;
  esac
  case "$maven_retry_delay_seconds" in
    ''|*[!0-9]*)
      echo "MAVEN_CENTRAL_429_RETRY_DELAY_SECONDS must be a non-negative integer." >&2
      return 2
      ;;
  esac

  # Strip leading zeros before numeric comparisons and arithmetic. POSIX shell
  # arithmetic recognizes octal constants, so values such as "08" must not
  # reach $((...)) unchanged. Parameter expansion is POSIX; the 10# form is
  # not supported by shells such as dash.
  while :; do
    case "$maven_retry_max_attempts" in
      0*) maven_retry_max_attempts=${maven_retry_max_attempts#0} ;;
      *) break ;;
    esac
  done
  : "${maven_retry_max_attempts:=0}"
  case "$maven_retry_max_attempts" in
    0)
      echo "MAVEN_CENTRAL_429_MAX_ATTEMPTS must be a positive integer." >&2
      return 2
      ;;
  esac

  while :; do
    case "$maven_retry_delay_seconds" in
      0*) maven_retry_delay_seconds=${maven_retry_delay_seconds#0} ;;
      *) break ;;
    esac
  done
  # A zero delay is valid; stripping its leading zeros leaves an empty string.
  : "${maven_retry_delay_seconds:=0}"

  while [ "$maven_retry_attempt" -le "$maven_retry_max_attempts" ]; do
    if "$@" >"$maven_retry_log_file" 2>&1; then
      cat "$maven_retry_log_file"
      return 0
    else
      maven_retry_exit_code=$?
    fi

    if ! grep -Eiq \
      'HTTP Status: 429|HTTP/[0-9.]+[[:space:]]+429|429[[:space:]]+Too Many Requests|status[^[:alnum:]]*429|status code:[[:space:]]*429|HTTP response code: 429' \
      "$maven_retry_log_file"; then
      cat "$maven_retry_log_file" >&2
      return "$maven_retry_exit_code"
    fi

    if [ "$maven_retry_attempt" -ge "$maven_retry_max_attempts" ]; then
      cat "$maven_retry_log_file" >&2
      echo "Maven Central still returned HTTP 429 after $maven_retry_attempt attempt(s)." >&2
      return "$maven_retry_exit_code"
    fi

    maven_retry_next_attempt=$((maven_retry_attempt + 1))
    echo "Maven Central returned HTTP 429; retrying attempt $maven_retry_next_attempt/$maven_retry_max_attempts after ${maven_retry_delay_seconds}s." >&2
    sleep "$maven_retry_delay_seconds"
    maven_retry_attempt="$maven_retry_next_attempt"
    maven_retry_delay_seconds=$((maven_retry_delay_seconds * 2))
  done

  return "$maven_retry_exit_code"
}
