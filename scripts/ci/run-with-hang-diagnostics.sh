#!/usr/bin/env bash
# Runs a build command with a time limit. At the limit it records the running tests and two spaced thread dumps of every
# JVM the command started, stops the command, and fails with exit code 124. It never retries and never hides a failure.
# Usage: run-with-hang-diagnostics.sh COMMAND [ARG...]
set -uo pipefail

LIMIT="${HANG_LIMIT_SECONDS:?}"
DIAG="${HANG_DIAGNOSTICS_DIR:?}"
DUMP_GAP="${HANG_DUMP_GAP_SECONDS:-30}"
DUMP_TIMEOUT="${HANG_DUMP_TIMEOUT_SECONDS:-20}"
COLLECT_TIMEOUT="${HANG_COLLECT_TIMEOUT_SECONDS:-300}"
STOP_GRACE="${HANG_STOP_GRACE_SECONDS:-15}"
export CI_TEST_PROGRESS_FILE="${CI_TEST_PROGRESS_FILE:-$DIAG/test-progress.tsv}"

mkdir -p "$DIAG"
: > "$CI_TEST_PROGRESS_FILE"

utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }
java_pids() { pgrep -u "$(id -u)" -x java | sort; }

BEFORE="$(java_pids)"
# Gradle starts its daemon and test JVMs in other process groups, so new JVMs are found by comparison.
our_java_pids() { comm -13 <(printf '%s\n' "$BEFORE") <(java_pids); }

running_tests() {
  awk -F'\t' '
    { key = $3 FS $4 FS $5 }
    $2 == "START" { started[key] = $1 }
    $2 == "END" { delete started[key] }
    END { for (key in started) print started[key] FS key }
  ' "$CI_TEST_PROGRESS_FILE" | sort
}

collect() {
  local round pid main out
  {
    echo "limit_seconds=$LIMIT"
    echo "command_started=$STARTED"
    echo "limit_reached=$(utc)"
  } > "$DIAG/hang-summary.txt"
  for round in 1 2; do
    [ "$round" -eq 1 ] || sleep "$DUMP_GAP"
    {
      echo
      echo "== dump $round at $(utc)"
      echo "-- tests started and not finished (started, task, class, test)"
      running_tests
      echo "-- last test events"
      tail -n 5 "$CI_TEST_PROGRESS_FILE"
      echo "-- JVMs (pid, elapsed s, cpu %, main class)"
    } >> "$DIAG/hang-summary.txt"
    for pid in $(our_java_pids); do
      # Main class only: full command lines and environments are never recorded.
      main="$(timeout -k 2 "$DUMP_TIMEOUT" jps -l 2>/dev/null | awk -v pid="$pid" '$1 == pid { print $2 }')"
      echo "$pid $(ps -o etimes=,pcpu= -p "$pid") ${main:-unknown}" >> "$DIAG/hang-summary.txt"
      out="$DIAG/threads-$round-$pid.txt"
      echo "dump $round of $pid (${main:-unknown}) at $(utc)" > "$out"
      timeout -k 5 "$DUMP_TIMEOUT" jstack -l "$pid" >> "$out" 2>&1 ||
        echo "jstack failed or timed out with exit code $?" | tee -a "$out" >> "$DIAG/hang-summary.txt"
    done
  done
  echo "collection_finished=$(utc)" >> "$DIAG/hang-summary.txt"
}

signal_all() {
  local pid
  kill "-$1" -- "-$COMMAND_PID" 2>/dev/null
  for pid in $(our_java_pids); do kill "-$1" "$pid" 2>/dev/null; done
}

# stopped_within SECONDS
stopped_within() {
  for _ in $(seq "$1"); do
    [ -z "$(our_java_pids)" ] && ! kill -0 "$COMMAND_PID" 2>/dev/null && return 0
    sleep 1
  done
  return 1
}

stop_command() {
  signal_all TERM
  stopped_within "$STOP_GRACE" && return
  signal_all KILL
  stopped_within 10 || echo "::error::JVMs survived SIGKILL: $(our_java_pids | tr '\n' ' ')"
}

STARTED="$(utc)"
setsid "$@" &
COMMAND_PID=$!
trap 'stop_command; exit 143' TERM INT

DEADLINE=$((SECONDS + LIMIT))
while kill -0 "$COMMAND_PID" 2>/dev/null; do
  if [ "$SECONDS" -ge "$DEADLINE" ]; then
    echo "::error::Build exceeded ${LIMIT}s. Collecting thread dumps before stopping it."
    collect &
    COLLECT_PID=$!
    for _ in $(seq "$COLLECT_TIMEOUT"); do
      kill -0 "$COLLECT_PID" 2>/dev/null || break
      sleep 1
    done
    if kill -0 "$COLLECT_PID" 2>/dev/null; then
      kill -KILL "$COLLECT_PID" 2>/dev/null
      echo "collection stopped after ${COLLECT_TIMEOUT}s" >> "$DIAG/hang-summary.txt"
    fi
    stop_command
    wait "$COMMAND_PID" 2>/dev/null
    cat "$DIAG/hang-summary.txt"
    if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
      { echo '### Build stopped at the time limit'; echo '```'; cat "$DIAG/hang-summary.txt"; echo '```'; } >> "$GITHUB_STEP_SUMMARY"
    fi
    exit 124
  fi
  sleep 2
done
wait "$COMMAND_PID"
