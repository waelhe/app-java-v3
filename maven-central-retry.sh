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
    ''|*[!0-9]*|0|00|000)
      # Reject every representation of zero, including multi-digit ones like
      # "00": a leading-zero zero passes a plain '0' pattern, and the
      # while-loop condition would then fail before running the command while
      # the function still returns 0 — reporting success without Maven having
      # run at all (CodeRabbit round on c332abae).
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

  # Normalize both values to plain decimal before any arithmetic: Bash (and
  # POSIX shells that treat leading zeros as octal) reject "08"/"09" in
  # $((...)) — a developer setting RETRY_DELAY_SECONDS=08 passes the digit
  # guard above, then the first sleep/backoff computation aborts the whole
  # gate under set -e before the second attempt (CodeRabbit round on
  # 07da7e9c3e, measured: [ 08 ] fails, [ 8 ] succeeds on Bash 5.2.15).
  # Pure-POSIX zero-stripping via parameter expansion (no 10#, which dash
  # rejects as a syntax error): keep plain values unchanged and make
  # leading-zero forms (007, 08) behave as their decimal integers.
  while :; do
    case "$maven_retry_max_attempts" in
      0*) maven_retry_max_attempts=${maven_retry_max_attempts#0} ;;
      *) break ;;
    esac
  done
  : "${maven_retry_max_attempts:=0}"
  while :; do
    case "$maven_retry_delay_seconds" in
      0*) maven_retry_delay_seconds=${maven_retry_delay_seconds#0} ;;
      *) break ;;
    esac
  done

  while [ "$maven_retry_attempt" -le "$maven_retry_max_attempts" ]; do
    if "$@" >"$maven_retry_log_file" 2>&1; then
      cat "$maven_retry_log_file"
      return 0
    else
      maven_retry_exit_code=$?
    fi

    if ! grep -Eiq \
      'HTTP Status: 429|HTTP/[0-9.]+[[:space:]]+429|429[[:space:]]+Too Many Requests|status[^[:alnum:]]*429|HTTP response code: 429' \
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
