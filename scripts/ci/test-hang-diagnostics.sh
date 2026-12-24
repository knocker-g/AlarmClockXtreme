#!/usr/bin/env bash
# Checks run-with-hang-diagnostics.sh against a small real Gradle build in a temporary directory.
# Needs an otherwise JVM-free user account, such as a CI runner, because it stops JVMs started during each case.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

cp -r "$ROOT/gradle" "$ROOT/gradlew" "$WORK/"
rm -f "$WORK/gradle/verification-metadata.xml" "$WORK"/gradle/*.versions.toml
chmod +x "$WORK/gradlew"
mkdir -p "$WORK/src/test/java/probe"
echo 'rootProject.name = "hang-probe"' > "$WORK/settings.gradle"
cat > "$WORK/build.gradle" <<'GRADLE'
plugins { id 'java' }
repositories { mavenCentral() }
dependencies { testImplementation 'junit:junit:4.13.2' }
GRADLE
cat > "$WORK/src/test/java/probe/PassingTest.java" <<'JAVA'
package probe;
public class PassingTest { @org.junit.Test public void passes() {} }
JAVA
cat > "$WORK/src/test/java/probe/FailingTest.java" <<'JAVA'
package probe;
public class FailingTest { @org.junit.Test public void fails() { org.junit.Assert.fail("expected by the self-test"); } }
JAVA
cat > "$WORK/src/test/java/probe/HangingTest.java" <<'JAVA'
package probe;
public class HangingTest {
    @org.junit.Test public void neverReturns() throws Exception { new java.util.concurrent.CountDownLatch(1).await(); }
}
JAVA

fail() { echo "::error::$1"; ls -l "$DIAG"; cat "$DIAG"/hang-summary.txt "$DIAG/console.log" 2>/dev/null; exit 1; }

# run_case NAME LIMIT TEST_CLASS : sets CODE and TOOK
run_case() {
  DIAG="$WORK/diag-$1"
  mkdir -p "$DIAG"
  local start=$SECONDS
  CODE=0
  ( cd "$WORK" && HANG_LIMIT_SECONDS="$2" HANG_DIAGNOSTICS_DIR="$DIAG" HANG_DUMP_GAP_SECONDS=2 \
      HANG_DUMP_TIMEOUT_SECONDS=4 HANG_COLLECT_TIMEOUT_SECONDS=60 HANG_STOP_GRACE_SECONDS=5 GITHUB_STEP_SUMMARY= \
      bash "$HERE/run-with-hang-diagnostics.sh" ./gradlew --no-daemon --init-script "$HERE/test-progress.init.gradle" \
      test --tests "$3" ) > "$DIAG/console.log" 2>&1 || CODE=$?
  TOOK=$((SECONDS - start))
  echo "$1: exit=$CODE seconds=$TOOK"
}

no_new_jvm() { [ "$(pgrep -u "$(id -u)" -x java | sort)" = "$BASELINE" ]; }
BASELINE="$(pgrep -u "$(id -u)" -x java | sort || true)"

run_case pass 240 '*PassingTest'
[ "$CODE" -eq 0 ] || fail "A passing build must return 0"
[ ! -e "$DIAG/hang-summary.txt" ] || fail "A passing build must not collect dumps"
grep -q $'\tEND\t:test\tprobe.PassingTest\tpasses' "$DIAG/test-progress.tsv" || fail "Test progress was not recorded"

run_case failure 240 '*FailingTest'
[ "$CODE" -eq 1 ] || fail "A failing build must keep its own exit code"
[ ! -e "$DIAG/hang-summary.txt" ] || fail "A failing build must not collect dumps"

run_case hang 25 '*HangingTest'
[ "$CODE" -eq 124 ] || fail "A hang must fail with 124"
for round in 1 2; do
  grep -lq 'probe.HangingTest.neverReturns' "$DIAG"/threads-$round-*.txt || fail "Dump $round does not show the hanging test"
  grep -lq 'org.gradle.launcher' "$DIAG"/threads-$round-*.txt || fail "Dump $round does not include Gradle"
done
grep -q $'\t:test\tprobe.HangingTest\tneverReturns' "$DIAG/hang-summary.txt" || fail "The running test is not named"
no_new_jvm || fail "JVMs are still running after a hang"

# A frozen test JVM cannot answer jstack; the collection must still end and the job must still fail.
( for _ in $(seq 60); do
    pid="$(jps -l 2>/dev/null | awk '$2 ~ /GradleWorkerMain/ { print $1 }')"
    [ -n "$pid" ] && sleep 2 && kill -STOP $pid && break
    sleep 1
  done ) &
run_case frozen 25 '*HangingTest'
wait
[ "$CODE" -eq 124 ] || fail "A frozen JVM must fail with 124"
grep -q 'jstack failed or timed out' "$DIAG/hang-summary.txt" || fail "The failed dump must be reported"
grep -q 'collection_finished' "$DIAG/hang-summary.txt" || fail "The collection must finish"
[ "$TOOK" -lt 90 ] || fail "The collection must stay bounded"
no_new_jvm || fail "The frozen JVM is still running"

echo "All hang diagnostics checks passed"
