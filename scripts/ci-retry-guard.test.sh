#!/usr/bin/env bash
# Self-test for scripts/ci-retry-guard.sh — pins the bounded-retry semantics
# of the dependency-verification signature check used by every until-gradlew
# retry loop in CI. A persistent verification failure is retried at most
# 2 times (3 verification attempts, counted per-verification regardless of
# interleaved transient failures and still capped in total by the caller's
# max-attempts) and then exits 1; a verification failure that clears (e.g. a
# transient corrupt download re-verified clean) exits 0 on the retry. Every
# other failure may
# retry up to the attempt cap and must exit 1 at the cap, unchanged.
#
# Signature detection is two-pass: a line-based `grep -E`, then a
# CR-dropped, newline-collapsed fallback (`tr -d '\r' | tr '\n' ' '`, with the
# grep fed via process substitution) with the SAME VERIFICATION_RE. The legacy
# `.{0,200}` co-occurrence budget survives collapsing (a wrap stands for one
# extra byte — exactly one, even for CRLF, because CR bytes are dropped), so a
# proxy-504 body with 'checksum mismatch' but no verification|metadata|artifact
# wording within the budget still does NOT hard-fail — pinned below by the
# proxy-504 fixture. Its substring mirror image — 'artifact' present only as
# a substring of 'artifactory' inside the budget, with no verification|metadata
# wording anywhere in the body — DOES classify as verification (bounded
# retry, then exit 1), pinned below by the artifactory-in-budget fixture. A
# signature SPLIT ACROSS LINES (including across a CRLF boundary) is caught
# by the fallback and classified as verification — pinned below. Also
# pinned below: a split whose collapsed gap exceeds the 200-byte budget is NOT
# matched and is retried up to the cap (overbudget-split-signature), a
# CRLF-wrapped signature is classified as verification
# (split-crlf-signature), and the fallback
# reprint is bounded to 3 `matched:` lines even when more matches exist
# (split-signatures-many + standalone count check at the end). Argument
# validation: labels carrying control characters (CR, LF) are rejected with
# exit 2 before the wrapped command runs ('label containing CR rejected',
# 'label containing LF rejected'; invocations == 0, the [[:cntrl:]] class pin). NUL-gap
# fixtures pin the `-a` flag that lets GNU grep's `.` span \x00: a NUL byte in
# the co-occurrence gap classifies as verification on a single line
# (nul-gap-singleline, line-based pass) and across a line boundary
# (nul-gap-split-signature, multiline fallback), each retried to the
# verification cap. Cache eviction between verification retries is pinned
# by a dedicated fixture at the end (sentinel under a per-case
# GRADLE_USER_HOME must be gone after a verify-then-ok run).
#
# Phase 2 pins the hardened Phase 1 semantics in depth: the fake records
# sentinel presence at EACH invocation, checked runs assert exit code,
# invocation count, sentinel vectors, and ::warning::/::error:: substrings
# with occurrence counts. Persistent verification at caller max 5 must stop
# at 3 attempts for every classifier mode (line modes must NOT carry the
# SPLIT ACROSS LINES kind; split modes must), persistent ordinary failures
# must run to max 5 without ever classifying or evicting, caller caps
# 3/2/1 truncate the per-verification budget distinctly, and mixed
# transient/verification sequences pin that the 2-retry verification budget
# counts verification failures only (interleaved transient failures do not
# consume it, but the caller total cap always applies). The eviction-skip
# matrix pins fail-closed behaviour (symlink/lexical rejections warn, the
# victim survives, no ::warning:: line carries a raw path, and the retry
# still proceeds), and the effective-environment matrix pins exactly which
# sentinel vanishes for every env-wrapping form — including unknown
# effective-environment forms (env options) that must skip eviction
# entirely rather than fall back to the guard's cache.
#
# Synthetic "gradle" commands are emitted as a bash script written to a temp
# dir (FAKE_MODE selects the behavior, every invocation is counted in
# INVOCATIONS_FILE). Invocation shape matches the android.yml call sites:
#   bash scripts/ci-retry-guard.sh <max> <sleep> <label> -- <command...>
#
# Intentionally `set -u` (not -e): both pass and fail exit codes are asserted.
set -u

# Ambient disinfection: the guard-env opt-in must never leak from the outer
# environment into a fixture; opt-in fixtures set it explicitly per case.
# Same for the user.home-bearing JVM/Gradle option vars: fixtures that need
# them set them explicitly on the guard invocation environment.
unset CI_RETRY_GUARD_GRADLE_USER_HOME
unset GRADLE_OPTS JAVA_OPTS JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS

cd "$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"

GUARD="scripts/ci-retry-guard.sh"
# Absolute guard path for fixtures that cd into a case dir (relative-GUH probes).
GUARD_ABS="$PWD/scripts/ci-retry-guard.sh"

if [ ! -f "$GUARD" ]; then
  echo "::error::guard script missing: $GUARD" >&2
  exit 1
fi

# Canonicalize TMPDIR (macOS: /tmp and /var are symlinks) so every case dir
# is already in canonical form: the guard's eviction compares the lexical
# modules-cache path against its realpath, and a symlinked TMPDIR prefix
# would make every seeded sentinel look non-canonical and skip eviction.
# A no-op on ubuntu CI where TMPDIR is unset or already canonical. Fallback
# when realpath is missing or fails: physical `pwd -P` in TMPDIR; if that
# also yields nothing, keep the original TMPDIR untouched.
canonical_tmpdir=""
if command -v realpath >/dev/null 2>&1; then
  canonical_tmpdir="$(realpath -- "${TMPDIR:-/tmp}" 2>/dev/null || true)"
fi
if [ -z "$canonical_tmpdir" ]; then
  canonical_tmpdir="$(cd -- "${TMPDIR:-/tmp}" 2>/dev/null && pwd -P)"
fi
if [ -n "$canonical_tmpdir" ]; then
  TMPDIR="$canonical_tmpdir"
  export TMPDIR
fi

SUITE_TMP="$(mktemp -d "${TMPDIR:-/tmp}/ci-retry-guard-test.XXXXXX")" || {
  echo "::error::mktemp -d failed" >&2
  exit 1
}
trap 'rm -rf "$SUITE_TMP"' EXIT

FAKE_GRADLE="$SUITE_TMP/fake-gradle"
cat > "$FAKE_GRADLE" <<'EOF'
#!/usr/bin/env bash
# Synthetic stand-in for ./gradlew used by ci-retry-guard.test.sh.
# FAKE_MODE selects the emitted output/exit code; every invocation appends a
# line to INVOCATIONS_FILE so the suite can assert the exact attempt count.
printf 'call\n' >> "${INVOCATIONS_FILE:?}"
attempt="$(wc -l < "$INVOCATIONS_FILE" | tr -d ' ')"
# Sentinel presence AT THIS INVOCATION (before any eviction the guard may do
# between attempts): lets fixtures pin eviction-before-retry timing exactly.
# Uses the fake's own GRADLE_USER_HOME — under `env GRADLE_USER_HOME=X fake`
# that is X, which is the cache the guard is supposed to evict.
if [ -n "${SENTINEL_LOG:-}" ]; then
  if [ -n "${GRADLE_USER_HOME:-}" ] && [ -e "$GRADLE_USER_HOME/caches/modules-2/corrupt-sentinel" ]; then
    printf 'present\n' >> "$SENTINEL_LOG"
  else
    printf 'absent\n' >> "$SENTINEL_LOG"
  fi
fi
# Rearm helper (R2-2 *_rearm* modes only): restore the sentinel at the END
# of a failed attempt, so the next attempt's start-of-attempt record tells
# whether the guard evicted before EVERY retry (absent) or only the first
# (present). Called only on failed attempts in the new modes, never on success.
rearm_sentinel() {
  if [ -n "${SENTINEL_LOG:-}" ] && [ -n "${GRADLE_USER_HOME:-}" ]; then
    mkdir -p "$GRADLE_USER_HOME/caches/modules-2" && : > "$GRADLE_USER_HOME/caches/modules-2/corrupt-sentinel"
  fi
}
mode="${FAKE_MODE:?}"
case "$mode" in
  verify-junit-bom)
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'
    exit 1 ;;
  verify-failed-verification)
    echo 'failed verification: org/example/lib'
    exit 1 ;;
  verify-metadata-checksum)
    echo 'verification-metadata: checksum mismatch'
    exit 1 ;;
  verify-verification-metadata-prefix)
    # 'Verification-metadata ...' prefix wording (pre-existing hyphen branch
    # pinned as a wording variant; still matched by the old regex).
    echo 'Verification-metadata could not be parsed; see gradle/verification-metadata.xml'
    exit 1 ;;
  verify-verification-metadata-space)
    # Spaced 'Verification metadata' wording (CI-5) — deliberately NO hyphenated
    # path or hyphenated 'verification-metadata' anywhere on the line, so this
    # pin fires on the `verification[ -]metadata` class alone (the pre-existing
    # hyphen branch does not match this line).
    echo 'Verification metadata failed to verify'
    exit 1 ;;
  verify-signature-verification)
    # Bare PGP wording (CI-5) — matches no pre-existing branch (no 'artifact',
    # no trailing 'failed verification:'); pins the 'signature verification'
    # alternative alone.
    echo 'Signature verification failed'
    exit 1 ;;
  verify-checksum-verification-failed)
    # Bare checksum wording (CI-5) — the legacy checksum branch requires
    # trailing verification/metadata/artifact context, so this pins the new
    # standalone 'checksum verification failed' alternative alone.
    echo 'Checksum verification failed'
    exit 1 ;;
  verify-then-ok)
    # Transient corrupt-download model (PR #91): attempt 1 fails verification,
    # attempt 2 re-downloads clean bytes, re-verifies against the same pin and
    # succeeds. The guard must exit 0 with exactly 2 invocations.
    if [ "$attempt" -ge 2 ]; then
      echo 'BUILD SUCCESSFUL in 12s'
      exit 0
    fi
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'
    exit 1 ;;
  split-verify-then-ok)
    # Same transient model, but the signature is split across lines on
    # attempt 1 so only the multiline fallback classifies it; attempt 2
    # succeeds. Pins that the fallback path also retries (not just fails).
    if [ "$attempt" -ge 2 ]; then
      echo 'BUILD SUCCESSFUL in 12s'
      exit 0
    fi
    printf 'Dependency verification\nfailed for org.junit:junit-bom:5.9.2\n'
    exit 1 ;;
  http-504)
    echo 'FAILURE: Could not GET https://repo.example.com/org/junit/junit-bom/5.9.2/junit-bom-5.9.2.pom. Received status code 504 from server: Gateway Timeout'
    exit 1 ;;
  connect-etimedout)
    echo 'org.gradle.internal.resource.transport.http.HttpRequestException: Could not GET https://repo.example.com/maven-metadata.xml connect timed out (ETIMEDOUT)'
    exit 1 ;;
  flaky-then-ok)
    if [ "$attempt" -ge 2 ]; then
      echo 'BUILD SUCCESSFUL in 12s'
      exit 0
    fi
    echo 'FAILURE: Received status code 504 from server: Gateway Timeout'
    exit 1 ;;
  silent-flaky)
    # Prints nothing but exits non-zero on attempt 1, then succeeds.
    if [ "$attempt" -ge 2 ]; then
      exit 0
    fi
    exit 1 ;;
  silent-persistent)
    # Prints nothing and always exits non-zero: the always-classify and
    # evict-on-ordinary mutants must still NOT classify or evict this.
    exit 1 ;;
  ok)
    echo 'BUILD SUCCESSFUL in 1s'
    exit 0 ;;
  env-passthrough)
    # Pins the `-- env VAR=value <cmd>` form used by android.yml's release
    # manifest-merge step. The fake REQUIRES the exported variable AND that it
    # equal exactly 1: without it the ${VAR:?} expansion exits non-zero, and a
    # wrong value (e.g. `=0`) fails the explicit check below. Either way a
    # guard (or fixture) that drops the `env` prefix or passes the wrong value
    # makes the fake exit non-zero, so the passthrough fixture goes RED.
    printf 'ALLOW_RELEASE_MANIFEST_MERGE=%s\n' "${ALLOW_RELEASE_MANIFEST_MERGE:?ALLOW_RELEASE_MANIFEST_MERGE not exported}"
    [ "$ALLOW_RELEASE_MANIFEST_MERGE" = 1 ] || exit 1
    exit 0 ;;
  split-signature)
    # Signature printed across two lines: the line-based pass cannot match;
    # the newline-collapsed fallback can and classifies it as verification.
    printf 'Dependency verification\nfailed for org.junit:junit-bom:5.9.2\n'
    exit 1 ;;
  split-checksum-context)
    # Line 1 carries 'checksum mismatch' with NO verification|metadata|artifact
    # word on the same line, so the line-based pass does NOT match; line 2
    # supplies the 'artifact' context word. The collapsed stream has
    # 'checksum mismatch ... artifact' well within the 200-byte budget, so
    # the fallback classifies it as verification.
    printf 'checksum mismatch for org.example:library\nwhile verifying artifact foo\n'
    exit 1 ;;
  proxy-504-checksum-no-context)
    # False-positive resistance pin: 'checksum mismatch' in a proxy-504
    # transport body, followed by MORE THAN 200 bytes of unrelated filler
    # before the first verification|metadata|artifact word — beyond the
    # co-occurrence budget shared by both passes, so this does NOT
    # hard-fail and is retried up to the cap.
    printf 'FAILURE: Could not GET https://repo.example.com/org/junit/junit-bom/5.9.2/junit-bom-5.9.2.pom. Received status code 504 from server: Gateway Timeout; checksum mismatch while relaying the response body through the proxy and the mirror kept the connection open and streamed ordinary payload bytes that carry no repository policy wording at all and the client simply saw a truncated body before the artifact download eventually resumed from a different mirror host\n'
    exit 1 ;;
  artifactory-in-budget)
    # Substring trade-off pin: 'checksum mismatch' followed 17 bytes later
    # by 'artifact' (only as a substring of 'artifactory'), with NO
    # verification|metadata wording anywhere in the line, so the legacy
    # checksum branch's co-occurrence budget matches — the guard classifies
    # it as verification (accepted substring trade-off pinned here).
    printf 'FAILURE: Could not GET https://repo.example.com/x/y.pom. Received status code 504 from server: Gateway Timeout; checksum mismatch relayed through artifactory proxy for org.example:lib-marker\n'
    exit 1 ;;
  split-signatures-many)
    # Five wrapped verification signatures; the line-based pass cannot match
    # any of them, the fallback matches all five — the reprint must bound
    # itself to head -n 3.
    for i in 1 2 3 4 5; do
      printf 'Dependency verification\nfailed for org.example.lib:1.0.0\n'
    done
    exit 1 ;;
  split-crlf-signature)
    # Same split as split-signature but with CRLF endings; the line-based
    # pass cannot match line 1, the CR/LF-collapsed fallback can.
    printf 'Dependency verification\r\nfailed for org.junit:junit-bom:5.9.2\r\n'
    exit 1 ;;
  nul-gap-singleline)
    # A single-line transport body with a NUL byte in the co-occurrence gap
    # between 'checksum mismatch' and the context word 'artifact' (plus raw
    # filler bytes). The gap is ~100 bytes, well within the 200-byte budget.
    # GNU grep's '.' cannot span a NUL without -a, so this pins -a on the
    # line-based pass. No verification|metadata|artifact wording appears
    # before the trailing context word.
    printf 'checksum mismatch \x00\x01\x02 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa artifact\n'
    exit 1 ;;
  nul-gap-split-signature)
    # A wrapped two-line case for the .-window with NULs: line 1 carries
    # 'checksum mismatch' followed by a NUL and raw high bytes but NO
    # verification|metadata|artifact word, so neither line matches the
    # line-based pass; the CR/LF-collapsed fallback matches within budget
    # only with -a (NUL is a matchable byte).
    printf 'verification failed: checksum mismatch \x00\xde\xad\xbe\xef\nwhile verifying artifact foo\n'
    exit 1 ;;
  overbudget-split-signature)
    # Fallback MISS pin: 'checksum mismatch' followed by more than 200 bytes
    # (measured 275) of unrelated filler before the first
    # verification|metadata|artifact word, so the collapsed co-occurrence
    # budget is exceeded — neither pass matches and the guard retries to the
    # cap. Line 2 deliberately contains no verification|metadata wording.
    printf 'checksum mismatch the response body travelled through a relay and a mirror and carried nothing repository specific whatsoever and the client merely observed a truncated stream of ordinary bytes on the wire before the mirror moved the fetch onto a different host entirely x\nwhile relaying the artifact bytes for org.example:library\n'
    exit 1 ;;
  mixed-ttv-ok)
    # Per-attempt classes: T,T,V,OK. The single verification failure at
    # attempt 3 gets exactly 1 verification retry (eviction before attempt 4).
    case "$attempt" in
      1|2) echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1 ;;
      3) echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
      *) echo 'BUILD SUCCESSFUL in 1s'; exit 0 ;;
    esac ;;
  mixed-ttvvv)
    # T,T,V,V,V...: verification failures at attempts 3,4,5 exhaust the
    # 2-retry per-verification budget at the caller cap (attempt 5 of max 5).
    if [ "$attempt" -le 2 ]; then
      echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1
    fi
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
  mixed-tvvv)
    # T,V,V,V...: exhausts after 2 verification retries at attempt 4 of max 5.
    if [ "$attempt" -eq 1 ]; then
      echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1
    fi
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
  mixed-vtvv)
    # V,T,V,V...: the transient attempt 2 must not consume verification budget.
    case "$attempt" in
      2) echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1 ;;
      *) echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
    esac ;;
  mixed-vttto)
    # V,T,T,T,OK: one verification retry was actually taken (attempt 1 -> 2).
    case "$attempt" in
      1) echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
      2|3|4) echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1 ;;
      *) echo 'BUILD SUCCESSFUL in 1s'; exit 0 ;;
    esac ;;
  mixed-ttttv)
    # T,T,T,T,V: the verification failure lands exactly on the caller cap.
    if [ "$attempt" -le 4 ]; then
      echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1
    fi
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
  mixed-tv)
    # T,V,V...: with max 2 the caller cap truncates before any V retry.
    if [ "$attempt" -eq 1 ]; then
      echo 'FAILURE: Received status code 504 from server: Gateway Timeout'; exit 1
    fi
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'; exit 1 ;;
  verify-percent-line)
    # Line-mode matched-reprint % pin: the raw line carries a literal
    # 'forged%0Aevil' token; only the escaped reprint ('forged%250Aevil')
    # may appear in guard output beyond the streamed raw fake line.
    echo 'Dependency verification failed forged%0Aevil'
    exit 1 ;;
  verify-percent-split)
    # Multiline twin: neither line alone matches (context word 'artifact'
    # is on line 2); the collapsed fallback match spans the %-token, so
    # the %-escaped reprint must carry 'forged%250Aevil'.
    printf 'checksum mismatch forged%%0Aevil\nartifact\n'
    exit 1 ;;
  verify-rearm-then-ok)
    # R2-2 second-eviction pin: V,V,OK with the sentinel rearmed after each
    # failed attempt. Attempt 3 starts absent ONLY if the guard evicted
    # before attempt 3 too (i.e. on every verification retry, not just first).
    if [ "$attempt" -ge 3 ]; then
      echo 'BUILD SUCCESSFUL in 1s'
      exit 0
    fi
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'
    rearm_sentinel
    exit 1 ;;
  verify-rearm-persistent)
    # R2-2: V on every attempt, rearmed after each failure. The terminal
    # failure at the cap is rearmed by the fake and must REMAIN (the guard
    # does not evict when it is not retrying).
    echo 'Dependency verification failed for org.junit:junit-bom:5.9.2'
    rearm_sentinel
    exit 1 ;;
  transient-rearm-persistent)
    # R2-2 ordinary twin: 504 on every attempt, rearmed after each failure.
    # Any eviction on the generic path shows up as absent at the next attempt.
    echo 'FAILURE: Received status code 504 from server: Gateway Timeout'
    rearm_sentinel
    exit 1 ;;
  *)
    echo "fake-gradle: unknown FAKE_MODE '$mode'" >&2
    exit 99 ;;
esac
EOF
chmod +x "$FAKE_GRADLE"

total=0
matched=0
mismatched=0

ok() {
  matched=$((matched + 1))
  total=$((total + 1))
  printf 'PASS fixture %s\n' "$1"
}

fail() {
  mismatched=$((mismatched + 1))
  total=$((total + 1))
  printf '::error::FAIL fixture %s\n' "$1"
  if [ -n "${2:-}" ]; then
    sed 's/^/     /' "$2"
  fi
}

# --- checked-run harness (Phase 2) -------------------------------------------
# run_checked retains the case dir and exposes RCASE_*/ROUT_LOG/RSENTINEL_CSV
# for assert_* calls; finish_fixture closes exactly one counted fixture (and
# cleans its case dir). Bespoke fixtures (eviction/EFF matrices) use new_case
# + direct guard invocations + finish_case_run the same way, so assertions
# never leak across fixtures. Old run_guard keeps its signature/behaviour.
SEED_SENTINEL=0
RCASE_DIR=""; RCASE_RC=""; RCASE_INV=""; ROUT_LOG=""; RSENTINEL_LOG=""; RSENTINEL_CSV=""; RCASE_ACTIVE=0
fixture_failed=0
fixture_problems=""

count_substr() { # <file> <fixed-needle> -> stdout occurrence count (-a: NUL fixtures make output binary to plain grep -o)
  local c
  c="$(grep -F -a -o -- "$2" "$1" 2>/dev/null | wc -l | tr -d ' ')"
  printf '%s' "${c:-0}"
}
assert_eq() { # <desc> <expected> <actual>
  if [ "$2" != "$3" ]; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: expected=$2 actual=$3] "
  fi
}
assert_ne() { # <desc> <not-expected> <actual>
  if [ "$2" = "$3" ]; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: must differ from $2] "
  fi
}
assert_contains() { # <desc> <file> <fixed-needle>
  if ! grep -Fq -- "$3" "$2"; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: missing '$3'] "
  fi
}
assert_not_contains() { # <desc> <file> <fixed-needle>
  if grep -Fq -- "$3" "$2"; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: unexpected '$3'] "
  fi
}
assert_count() { # <desc> <file> <fixed-needle> <expected-count>
  assert_eq "$1" "$4" "$(count_substr "$2" "$3")"
}
assert_no_line_start() { # <desc> <file> <line-prefix>
  if grep -q "^$3" "$2"; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: line-start '$3' present] "
  fi
}
assert_no_warning_contains() { # <desc> <file> <fixed-needle>: no ::warning:: line carries it
  if grep '^::warning::' "$2" | grep -Fq -- "$3"; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: ::warning:: line contains '$3'] "
  fi
}
assert_exists() { # <desc> <path>
  if [ ! -e "$2" ]; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: missing path] "
  fi
}
assert_absent() { # <desc> <path> (-e; dangling links are asserted via assert_link)
  if [ -e "$2" ]; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: path still exists] "
  fi
}
assert_link() { # <desc> <path>
  if [ ! -L "$2" ]; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[$1: symlink missing] "
  fi
}
assert_shared_paths_absent() { # <desc>: preflight gate for shared-path (GUH=/tmp, GUH=/, HOME=/) fixtures
  # Test-only safety: those fixtures must rely on the guard skipping BEFORE
  # any rm, and must never seed or delete shared paths. Returns 0 when every
  # shared path is absent (caller runs the fixture); returns 1 when any
  # exists — still marking the fixture failed loudly, and the caller must
  # gate on this return value and skip the guard invocation entirely.
  local shared_path present=0
  for shared_path in /tmp/caches/modules-2 /caches/modules-2 /.gradle/caches/modules-2; do
    if [ -e "$shared_path" ] || [ -L "$shared_path" ]; then
      fixture_failed=1
      present=1
      fixture_problems="${fixture_problems}[$1: PREFLIGHT shared path $shared_path already exists; gating: guard invocation skipped for this fixture (shared path not seeded/deleted here)] "
    fi
  done
  if [ "$present" -eq 1 ]; then
    return 1
  fi
  return 0
}

seed_sentinel() { # <path>: create parent dirs + the corrupt-sentinel file
  mkdir -p "$(dirname -- "$1")"
  printf 'corrupt-download-sentinel\n' > "$1"
}

new_case() { # bespoke checked fixture: fresh case dir + standard result files
  # Harness discipline: exactly-once counting. If a previous case was never
  # finished, auto-finish it now (with its accumulated failed flag) before
  # starting the next case, then reset the collector for the new case.
  if [ "${RCASE_ACTIVE:-0}" -eq 1 ]; then
    finish_fixture "auto-finished previous case (new_case called before finish_fixture)"
  fi
  fixture_failed=0
  fixture_problems=""
  RCASE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/ci-retry-guard-test.XXXXXX")"
  : > "$RCASE_DIR/invocations"
  : > "$RCASE_DIR/sentinel.log"
  ROUT_LOG="$RCASE_DIR/output.log"
  RSENTINEL_LOG="$RCASE_DIR/sentinel.log"
  RSENTINEL_CSV=""
  RCASE_RC=""; RCASE_INV=""
  RCASE_ACTIVE=1
}

finish_case_run() { # after a direct guard invocation: snapshots rc-derived data
  RCASE_INV="$(wc -l < "$RCASE_DIR/invocations" | tr -d ' ')"
  RSENTINEL_CSV="$(paste -sd, "$RSENTINEL_LOG")"
}

run_checked() { # <fake-mode> <max> <sleep> <label> <command...>
  local mode="$1" max="$2" sleep_s="$3" label="$4"
  shift 4
  local seed="$SEED_SENTINEL"
  SEED_SENTINEL=0
  new_case
  if [ "$seed" = "1" ]; then
    seed_sentinel "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
  fi
  INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="$mode" SENTINEL_LOG="$RSENTINEL_LOG" \
    GRADLE_USER_HOME="$RCASE_DIR/gradle-home" \
    env -u ALLOW_RELEASE_MANIFEST_MERGE -u CI_RETRY_GUARD_GRADLE_USER_HOME bash "$GUARD" "$max" "$sleep_s" "$label" -- "$@" >"$ROUT_LOG" 2>&1
  RCASE_RC=$?
  finish_case_run
}

finish_fixture() { # <name> [dump-file]
  local name="$1" dump="${2:-$ROUT_LOG}"
  # Vacuous-pass guard: a checked fixture whose output log was never created
  # (or is unreadable) cannot pass on grep helpers silently matching nothing.
  # Checks $dump (the file this call actually asserts/dumps), not the global.
  if [ ! -f "$dump" ] || [ ! -r "$dump" ]; then
    fixture_failed=1
    fixture_problems="${fixture_problems}[output log missing/unreadable: $dump] "
  fi
  if [ "$fixture_failed" -eq 0 ]; then
    ok "$name"
  elif [ -f "$dump" ]; then
    fail "$name failed-checks:${fixture_problems}" "$dump"
  else
    fail "$name failed-checks:${fixture_problems}"
  fi
  fixture_failed=0
  fixture_problems=""
  if [ "${RCASE_ACTIVE:-0}" -eq 1 ] && [ -n "$RCASE_DIR" ] && [ -d "$RCASE_DIR" ]; then
    rm -rf "$RCASE_DIR"
  fi
  RCASE_ACTIVE=0
  RCASE_DIR=""
}

# run_guard <name> <expected-rc> <expected-invocations> <fake-mode> <guard args...>
# Invokes the guard exactly as android.yml does, with sleep=0 for speed, and
# asserts BOTH the exit code and the number of times the command ran.
run_guard() {
  local name="$1" expected_rc="$2" expected_invocations="$3" fake_mode="$4"
  shift 4
  local case_dir case_rc case_invocations expected_desc
  case_dir="$(mktemp -d "${TMPDIR:-/tmp}/ci-retry-guard-test.XXXXXX")"
  : > "$case_dir/invocations"
  # Strip any ambient ALLOW_RELEASE_MANIFEST_MERGE so the env fixtures below
  # can ONLY pass via the explicit `-- env ALLOW_RELEASE_MANIFEST_MERGE=1` in
  # the guard arguments — an ambient export cannot mask a dropped `env`
  # prefix. Harmless for every other fixture.
  # GRADLE_USER_HOME is pinned to the per-case temp dir so the guard's
  # verification-retry cache eviction can never touch a real ~/.gradle.
  INVOCATIONS_FILE="$case_dir/invocations" FAKE_MODE="$fake_mode" \
    GRADLE_USER_HOME="$case_dir/gradle-home" \
    env -u ALLOW_RELEASE_MANIFEST_MERGE -u SENTINEL_LOG -u CI_RETRY_GUARD_GRADLE_USER_HOME bash "$GUARD" "$@" >"$case_dir/output.log" 2>&1
  case_rc=$?
  case_invocations="$(wc -l < "$case_dir/invocations" | tr -d ' ')"
  if [ "$case_rc" = "$expected_rc" ] && [ "$case_invocations" = "$expected_invocations" ]; then
    ok "$name (exit $case_rc, invocations $case_invocations)"
  else
    expected_desc="expected exit $expected_rc + invocations $expected_invocations, got exit $case_rc + invocations $case_invocations"
    fail "$name ($expected_desc)" "$case_dir/output.log"
  fi
  rm -rf "$case_dir"
}

# Legacy run_guard segment (a)-(h) + argument validation: rc/invocation-count
# regression history. Superseded in depth by the Phase 2 checked matrices
# below (persistent-V/ordinary at max 5, caller caps, mixed sequences), which
# duplicate these scenarios with annotation/sentinel asserts; this segment is
# retained as the original bounded-retry baseline.

# --- (a) dependency-verification signatures: bounded retry, then exit 1 ------
# Persistent verification failures retry at most 2 times (3 attempts total
# when the caller cap is >= 3) and then exit 1 — strict verification re-runs
# on every attempt, so a tampered artifact or a wrong pin still fails all 3.
run_guard 'verification signature: Dependency verification failed (junit-bom) persistent -> 3 attempts, exit 1' \
  1 3 verify-junit-bom \
  3 0 "test verify-junit-bom" -- "$FAKE_GRADLE"
run_guard 'verification signature: failed verification: persistent -> 3 attempts, exit 1' \
  1 3 verify-failed-verification \
  3 0 "test failed-verification" -- "$FAKE_GRADLE"
run_guard 'verification signature: verification-metadata checksum mismatch persistent -> 3 attempts, exit 1' \
  1 3 verify-metadata-checksum \
  3 0 "test verification-metadata" -- "$FAKE_GRADLE"
run_guard 'verification signature: Verification-metadata prefix (could not be parsed) persistent -> 3 attempts, exit 1' \
  1 3 verify-verification-metadata-prefix \
  3 0 "test verification-metadata-prefix" -- "$FAKE_GRADLE"
run_guard 'verification signature: Verification metadata (spaced wording) persistent -> 3 attempts, exit 1' \
  1 3 verify-verification-metadata-space \
  3 0 "test verification-metadata-space" -- "$FAKE_GRADLE"
run_guard 'verification signature: Signature verification failed persistent -> 3 attempts, exit 1' \
  1 3 verify-signature-verification \
  3 0 "test signature-verification" -- "$FAKE_GRADLE"
run_guard 'verification signature: Checksum verification failed (bare) persistent -> 3 attempts, exit 1' \
  1 3 verify-checksum-verification-failed \
  3 0 "test checksum-verification-failed" -- "$FAKE_GRADLE"

# --- (a2) verification failure that clears on retry: exit 0 -------------------
# PR #91 model: attempt 1 verification fails (corrupt download), attempt 2
# re-downloads correct bytes and passes the SAME pin.
run_guard 'verification failure then success on 2nd attempt (exits 0, invocations 2)' \
  0 2 verify-then-ok \
  3 0 "test verify-then-ok" -- "$FAKE_GRADLE"
run_guard 'split verification failure then success on 2nd attempt via multiline fallback (exits 0, invocations 2)' \
  0 2 split-verify-then-ok \
  3 0 "test split-verify-then-ok" -- "$FAKE_GRADLE"
# Verification cap is independent of a larger caller cap (workflow call sites
# pass 5): persistent verification must stop at 3 attempts, not burn all 5.
run_guard 'persistent verification with caller max 5 stops at verification cap (exit 1, invocations 3)' \
  1 3 verify-junit-bom \
  5 0 "test verify-cap-over-max5" -- "$FAKE_GRADLE"
# ...and never exceeds a smaller caller cap either.
run_guard 'persistent verification with caller max 2 stops at caller cap (exit 1, invocations 2)' \
  1 2 verify-junit-bom \
  2 0 "test verify-cap-under-max2" -- "$FAKE_GRADLE"

# --- (b)/(f) transient transport failures: retried up to the cap, rc 1 --------
run_guard 'transient HTTP 504 retried up to cap (invocations == cap)' \
  1 3 http-504 \
  3 0 "test http-504" -- "$FAKE_GRADLE"
run_guard 'transient ETIMEDOUT retried up to cap (invocations == cap)' \
  1 2 connect-etimedout \
  2 0 "test etimedout" -- "$FAKE_GRADLE"
run_guard 'proxy-504 checksum mismatch NOT within 200-byte budget is retried (invocations == cap)' \
  1 3 proxy-504-checksum-no-context \
  3 0 "test proxy-504-checksum-no-context" -- "$FAKE_GRADLE"
run_guard 'overbudget split signature (collapsed gap > 200 bytes) is retried to cap (invocations == cap)' \
  1 3 overbudget-split-signature \
  3 0 "test overbudget-split-signature" -- "$FAKE_GRADLE"
run_guard 'artifactory-in-budget pins substring match classifies as verification (exit 1, invocations 3)' \
  1 3 artifactory-in-budget \
  3 0 "test artifactory-in-budget" -- "$FAKE_GRADLE"

# --- (c) silent failure then success on the 2nd attempt ------------------------
run_guard 'silent failure then success on 2nd attempt (exits 0, invocations 2)' \
  0 2 silent-flaky \
  5 0 "test silent-flaky" -- "$FAKE_GRADLE"

# transient failure then success on the 2nd attempt
run_guard 'transient 504 then success on 2nd attempt (exits 0, invocations 2)' \
  0 2 flaky-then-ok \
  5 0 "test flaky-then-ok" -- "$FAKE_GRADLE"

# --- (d) passing command: exits 0, exactly one invocation ----------------------
run_guard 'passing command is not retried (exits 0, invocations 1)' \
  0 1 ok \
  3 0 "test ok" -- "$FAKE_GRADLE"

# --- (h) `env VAR=value` wrapper passthrough (android.yml:508 call form) ------
# The release manifest-merge step invokes the guard as:
#   bash scripts/ci-retry-guard.sh 5 30 <label> -- env ALLOW_RELEASE_MANIFEST_MERGE=1 ./gradlew ...
# The `env-passthrough` fake mode requires the exported variable, so dropping
# the `-- env` prefix makes the success fixture go RED (it would retry to
# the cap with a non-zero exit). The other three fixtures pin that wrapping
# the command in `env` does not alter verification bounded-retry, transient
# retry, or eventual-success semantics.
run_guard 'env passthrough via -- env VAR=... (pass, 1 invocation)' \
  0 1 env-passthrough \
  3 0 "test env passthrough" -- env ALLOW_RELEASE_MANIFEST_MERGE=1 "$FAKE_GRADLE"
# Phase 2: moved to caller max 5 with annotation asserts (still invocations 3).
run_checked verify-junit-bom 5 0 "test env verification-bounded-retry" env ALLOW_RELEASE_MANIFEST_MERGE=1 "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 3 "$RCASE_INV"
assert_contains "error marker" "$ROUT_LOG" '::error::'
assert_contains "after 2 retries" "$ROUT_LOG" 'after 2 verification retries'
assert_contains "still failing" "$ROUT_LOG" 'verification still failing'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
finish_fixture 'env wrapper preserves verification bounded retry at max 5 (exit 1, invocations 3, annotations)'
run_guard 'env wrapper preserves transient retry (exit 1, 3 invocations)' \
  1 3 http-504 \
  3 0 "test env transient" -- env ALLOW_RELEASE_MANIFEST_MERGE=1 "$FAKE_GRADLE"
run_guard 'env wrapper preserves flaky-then-ok (exit 0, 2 invocations)' \
  0 2 flaky-then-ok \
  5 0 "test env flaky-then-ok" -- env ALLOW_RELEASE_MANIFEST_MERGE=1 "$FAKE_GRADLE"

# --- (e) multiline fallback: signature split across lines classifies ---------
# The guard collapses newlines to spaces and re-matches with the SAME
# VERIFICATION_RE, so a signature Gradle wrapped across line boundaries is
# classified as verification and retried to the cap (exit 1, 3 invocations
# with caller max 3); the bounded reprint happens only on the final attempt.
run_guard 'split verification signature via multiline fallback retried to cap (exit 1, invocations 3)' \
  1 3 split-signature \
  3 0 "test split-signature" -- "$FAKE_GRADLE"
run_guard 'split checksum context via multiline fallback retried to cap (exit 1, invocations 3)' \
  1 3 split-checksum-context \
  3 0 "test split-checksum-context" -- "$FAKE_GRADLE"
run_guard 'split CRLF signature via multiline fallback retried to cap (exit 1, invocations 3)' \
  1 3 split-crlf-signature \
  3 0 "test split-crlf-signature" -- "$FAKE_GRADLE"
run_guard '5 split signatures via multiline fallback retried to cap (exit 1, invocations 3)' \
  1 3 split-signatures-many \
  3 0 "test split-signatures-many" -- "$FAKE_GRADLE"

# --- (g) NUL bytes in the co-occurrence gap: -a pins on both passes ---------
# GNU grep's `.` cannot span \x00 without -a, so a hostile transport body
# carrying NUL bytes inside the gap failed open even under LC_ALL=C. Both
# fixtures carry no verification|metadata|artifact wording except the context
# word after the NULs, within the 200-byte budget.
run_guard 'NUL byte in gap classifies as verification (line-based pass, -a; exit 1, invocations 3)' \
  1 3 nul-gap-singleline \
  3 0 "test nul-gap-singleline" -- "$FAKE_GRADLE"
run_guard 'NUL bytes in wrapped gap classify as verification via multiline fallback (exit 1, invocations 3)' \
  1 3 nul-gap-split-signature \
  3 0 "test nul-gap-split-signature" -- "$FAKE_GRADLE"

# --- argument validation: exit 2, command never runs (invocations == 0) --------
run_guard 'argument validation: max-attempts abc' \
  2 0 ok \
  abc 0 "test max-attempts-abc" -- "$FAKE_GRADLE"
run_guard 'argument validation: max-attempts 0' \
  2 0 ok \
  0 0 "test max-attempts-zero" -- "$FAKE_GRADLE"
run_guard 'argument validation: missing command' \
  2 0 ok \
  3 0 "test missing-command" --
run_guard 'argument validation: missing sleep' \
  2 0 ok \
  3
run_guard 'argument validation: label containing CR rejected' \
  2 0 ok \
  3 0 $'test\rlabel' -- "$FAKE_GRADLE"
run_guard 'argument validation: label containing LF rejected' \
  2 0 ok \
  3 0 $'test\nlabel' -- "$FAKE_GRADLE"

# --- Phase2 (2): persistent verification at caller max 5, every classifier ---
# Each mode must stop at the per-verification cap (invocations 3, not 5) with
# the exhaustion annotations, exactly 2 classified-retry warnings, no recovered
# warning, and an eviction before attempts 2 and 3 (sentinel present,absent,
# absent). Split modes must carry the SPLIT ACROSS LINES kind; line modes must
# NOT — the latter pins that the single-line NUL fixture classified on the
# line-based pass (its `-a`), not via the fallback.
for pv_spec in \
  'verify-junit-bom line' \
  'verify-failed-verification line' \
  'verify-metadata-checksum line' \
  'verify-verification-metadata-prefix line' \
  'verify-verification-metadata-space line' \
  'verify-signature-verification line' \
  'verify-checksum-verification-failed line' \
  'artifactory-in-budget line' \
  'nul-gap-singleline line' \
  'split-signature split' \
  'split-checksum-context split' \
  'split-crlf-signature split' \
  'split-signatures-many split' \
  'nul-gap-split-signature split'
do
  pv_mode="${pv_spec%% *}"; pv_kind="${pv_spec##* }"
  SEED_SENTINEL=1
  run_checked "$pv_mode" 5 0 "test persistent-V5 $pv_mode" "$FAKE_GRADLE"
  assert_eq "rc" 1 "$RCASE_RC"
  assert_eq "invocations" 3 "$RCASE_INV"
  assert_contains "error marker" "$ROUT_LOG" '::error::'
  assert_contains "after 2 retries" "$ROUT_LOG" 'after 2 verification retries'
  assert_contains "still failing" "$ROUT_LOG" 'verification still failing'
  assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
  assert_not_contains "no recovered warning" "$ROUT_LOG" 'verification failure recovered'
  assert_eq "sentinel vector" 'present,absent,absent' "$RSENTINEL_CSV"
  assert_absent "final sentinel gone" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
  if [ "$pv_kind" = "split" ]; then
    assert_contains "split kind" "$ROUT_LOG" 'SPLIT ACROSS LINES'
  else
    assert_not_contains "line kind has no SPLIT" "$ROUT_LOG" 'SPLIT ACROSS LINES'
  fi
  finish_fixture "persistent-V max5 $pv_mode ($pv_kind)"
done

# --- Phase2 (3): persistent ordinary failures at caller max 5 ----------------
# Ordinary failures must run to the caller cap (5), must NEVER classify as
# verification (0 classified warnings, no ::error::/still-failing line), and
# must NEVER evict (sentinel present at every attempt and at the end). This
# kills both always-classify and evict-on-ordinary mutants.
for po_mode in http-504 proxy-504-checksum-no-context overbudget-split-signature connect-etimedout silent-persistent; do
  SEED_SENTINEL=1
  run_checked "$po_mode" 5 0 "test persistent-ordinary5 $po_mode" "$FAKE_GRADLE"
  assert_eq "rc" 1 "$RCASE_RC"
  assert_eq "invocations" 5 "$RCASE_INV"
  assert_not_contains "no still-failing" "$ROUT_LOG" 'verification still failing'
  assert_count "no classified warnings" "$ROUT_LOG" 'dependency-verification failure classified' 0
  assert_count "no error annotations" "$ROUT_LOG" '::error::' 0
  assert_not_contains "no recovered warning" "$ROUT_LOG" 'verification failure recovered'
  assert_eq "sentinel vector" 'present,present,present,present,present' "$RSENTINEL_CSV"
  assert_exists "final sentinel intact" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
  finish_fixture "persistent-ordinary max5 $po_mode"
done

# --- Phase2 (4): caller caps discriminate the verification budget ------------
SEED_SENTINEL=1
run_checked verify-junit-bom 3 0 "test cap max3" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 3 "$RCASE_INV"
assert_contains "error marker" "$ROUT_LOG" '::error::'
assert_contains "after 2 retries" "$ROUT_LOG" 'after 2 verification retries'
assert_contains "still failing" "$ROUT_LOG" 'verification still failing'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
assert_eq "sentinel vector" 'present,absent,absent' "$RSENTINEL_CSV"
finish_fixture 'caller cap max3 persistent-V (invocations 3, error annotations, sentinel evicted)'

SEED_SENTINEL=1
run_checked verify-junit-bom 2 0 "test cap max2" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "after 1 retry" "$ROUT_LOG" 'after 1 verification retries'
assert_contains "still failing" "$ROUT_LOG" 'verification still failing'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 1
assert_eq "sentinel vector" 'present,absent' "$RSENTINEL_CSV"
assert_absent "final sentinel gone" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'caller cap max2 persistent-V (invocations 2, after 1 retry, sentinel absent at a2)'

SEED_SENTINEL=1
run_checked verify-junit-bom 1 0 "test cap max1" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 1 "$RCASE_INV"
assert_contains "after 0 retries" "$ROUT_LOG" 'after 0 verification retries'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 0
assert_eq "sentinel vector" 'present' "$RSENTINEL_CSV"
assert_exists "final sentinel intact" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'caller cap max1 persistent-V (invocations 1, after 0 retries, sentinel present)'

# --- Phase2 (5): sentinel-before-retry timing --------------------------------
for vo_mode in verify-then-ok split-verify-then-ok; do
  SEED_SENTINEL=1
  run_checked "$vo_mode" 3 0 "test sentinel-before-retry $vo_mode" "$FAKE_GRADLE"
  assert_eq "rc" 0 "$RCASE_RC"
  assert_eq "invocations" 2 "$RCASE_INV"
  assert_eq "sentinel vector" 'present,absent' "$RSENTINEL_CSV"
  assert_absent "final sentinel gone" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
  assert_contains "recovered after 1" "$ROUT_LOG" 'verification failure recovered after 1 verification retries'
  assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 1
  if [ "$vo_mode" = "split-verify-then-ok" ]; then
    assert_contains "split kind" "$ROUT_LOG" 'SPLIT ACROSS LINES'
  fi
  finish_fixture "sentinel-before-retry $vo_mode (present,absent; recovered after 1)"
done

# --- Phase2 (6): mixed transient/verification sequences -----------------------
# Warning counts are asserted by the classified/recovered substrings, never
# by counting ::warning:: lines in total.
SEED_SENTINEL=1
run_checked mixed-ttv-ok 5 0 "test mixed ttvok" "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"
assert_eq "invocations" 4 "$RCASE_INV"
assert_eq "sentinel vector" 'present,present,present,absent' "$RSENTINEL_CSV"
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 1
assert_contains "recovered after 1" "$ROUT_LOG" 'verification failure recovered after 1 verification retries'
assert_count "no error annotations" "$ROUT_LOG" '::error::' 0
finish_fixture 'mixed TTVOK max5 (rc0 inv4, retryWarn1, recovered1)'

SEED_SENTINEL=1
run_checked mixed-ttvvv 5 0 "test mixed ttvvv" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 5 "$RCASE_INV"
assert_contains "after 2 at attempt 5" "$ROUT_LOG" 'after 2 verification retries (5 attempts total'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
assert_not_contains "no recovered warning" "$ROUT_LOG" 'verification failure recovered'
assert_eq "sentinel vector" 'present,present,present,absent,absent' "$RSENTINEL_CSV"
finish_fixture 'mixed TTVVV max5 (rc1 inv5, after 2 at 5 attempts, retryWarn2)'

SEED_SENTINEL=1
run_checked mixed-tvvv 5 0 "test mixed tvvv" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 4 "$RCASE_INV"
assert_contains "after 2 at attempt 4" "$ROUT_LOG" 'after 2 verification retries (4 attempts total'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
assert_eq "sentinel vector" 'present,present,absent,absent' "$RSENTINEL_CSV"
finish_fixture 'mixed TVVV max5 (rc1 inv4, after 2, retryWarn2)'

SEED_SENTINEL=1
run_checked mixed-vtvv 5 0 "test mixed vtvv" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 4 "$RCASE_INV"
assert_contains "after 2 at attempt 4" "$ROUT_LOG" 'after 2 verification retries (4 attempts total'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
assert_eq "sentinel vector" 'present,absent,absent,absent' "$RSENTINEL_CSV"
finish_fixture 'mixed VTVV max5 (rc1 inv4, after 2, retryWarn2)'

SEED_SENTINEL=1
run_checked mixed-vttto 5 0 "test mixed vttto" "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"
assert_eq "invocations" 5 "$RCASE_INV"
assert_contains "recovered after 1" "$ROUT_LOG" 'verification failure recovered after 1 verification retries'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 1
assert_count "no error annotations" "$ROUT_LOG" '::error::' 0
assert_eq "sentinel vector" 'present,absent,absent,absent,absent' "$RSENTINEL_CSV"
finish_fixture 'mixed VTTTO max5 (rc0 inv5, recovered after 1, sentinel present then absent x4)'

SEED_SENTINEL=1
run_checked mixed-ttttv 5 0 "test mixed ttttv" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 5 "$RCASE_INV"
assert_contains "after 0 at attempt 5" "$ROUT_LOG" 'after 0 verification retries (5 attempts total'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 0
assert_eq "sentinel vector" 'present,present,present,present,present' "$RSENTINEL_CSV"
assert_exists "final sentinel intact" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'mixed TTTTV max5 (terminal V at caller cap, after 0, retryWarn0)'

SEED_SENTINEL=1
run_checked mixed-tv 2 0 "test mixed tv max2" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "after 0 at attempt 2" "$ROUT_LOG" 'after 0 verification retries (2 attempts total'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 0
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
assert_exists "final sentinel intact" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'mixed TV max2 (caller cap truncates, after 0, sentinel present)'

# --- Phase2 (7): eviction skip matrix ----------------------------------------
# Fake is verify-then-ok (V,O) unless noted: rc0/inv2 proves the retry
# proceeds even when eviction is skipped. Every seeded victim must survive,
# a skipping warning must appear, and no ::warning:: line may carry a raw
# victim path. GUH=/tmp, GUH=/ and HOME=/ are warning-only probes: nothing
# is seeded at (or deleted from) any shared path — safety comes from the
# guard rejecting the path before any rm.
new_case
guh="$RCASE_DIR/guh"; victim="$RCASE_DIR/victim-caches"
mkdir -p "$guh" "$victim/modules-2"
seed_sentinel "$victim/modules-2/corrupt-sentinel"
ln -s "$victim" "$guh/caches"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict symlink caches" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw victim path in warnings" "$ROUT_LOG" "$victim"
assert_exists "victim sentinel survives" "$victim/modules-2/corrupt-sentinel"
assert_link "caches symlink remains" "$guh/caches"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: symlink caches -> victim survives'

new_case
guh="$RCASE_DIR/guh"; victim="$RCASE_DIR/victim-modules"
mkdir -p "$guh/caches" "$victim"
seed_sentinel "$victim/corrupt-sentinel"
ln -s "$victim" "$guh/caches/modules-2"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict symlink modules" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw victim path in warnings" "$ROUT_LOG" "$victim"
assert_exists "victim sentinel survives" "$victim/corrupt-sentinel"
assert_link "modules-2 symlink remains" "$guh/caches/modules-2"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: symlink modules-2 -> victim survives'

new_case
guh="$RCASE_DIR/guh"; mkdir -p "$guh"
ln -s "$RCASE_DIR/no-such-target" "$guh/caches"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict dangling caches" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw target path in warnings" "$ROUT_LOG" "$RCASE_DIR/no-such-target"
assert_link "dangling caches link remains" "$guh/caches"
finish_fixture 'evict skip: dangling symlink caches (link remains)'

new_case
guh="$RCASE_DIR/guh"; mkdir -p "$guh/caches"
ln -s "$RCASE_DIR/no-such-target" "$guh/caches/modules-2"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict dangling modules" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw target path in warnings" "$ROUT_LOG" "$RCASE_DIR/no-such-target"
assert_link "dangling modules-2 link remains" "$guh/caches/modules-2"
finish_fixture 'evict skip: dangling symlink modules-2 (link remains)'

new_case
real_guh="$RCASE_DIR/real-guh"; guh="$RCASE_DIR/guh-link"
seed_sentinel "$real_guh/caches/modules-2/corrupt-sentinel"
ln -s "$real_guh" "$guh"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict symlink guh" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw victim path in warnings" "$ROUT_LOG" "$real_guh"
assert_exists "victim sentinel survives" "$real_guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: symlink GUH itself survives'

new_case
mkdir -p "$RCASE_DIR/realparent"
ln -s "$RCASE_DIR/realparent" "$RCASE_DIR/link"
guh="$RCASE_DIR/link/guh"
seed_sentinel "$RCASE_DIR/realparent/guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict symlink ancestor" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw victim path in warnings" "$ROUT_LOG" "$RCASE_DIR/realparent"
assert_exists "victim sentinel survives" "$RCASE_DIR/realparent/guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: symlink ancestor above GUH survives'

new_case
seed_sentinel "$RCASE_DIR/relative/path/caches/modules-2/corrupt-sentinel"
( cd "$RCASE_DIR" && INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="relative/path" bash "$GUARD_ABS" 3 0 "test evict relative" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1 )
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw relative path in warnings" "$ROUT_LOG" 'relative/path'
assert_exists "seeded sentinel survives" "$RCASE_DIR/relative/path/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: relative GUH (seeded under cwd) survives'

new_case
guh="$RCASE_DIR/guh//inner"
seed_sentinel "$RCASE_DIR/guh/inner/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict doubleslash" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$RCASE_DIR/guh"
assert_exists "seeded sentinel survives" "$RCASE_DIR/guh/inner/caches/modules-2/corrupt-sentinel"
finish_fixture 'evict skip: GUH with // component survives'

new_case
guh="$RCASE_DIR/./guh"
seed_sentinel "$RCASE_DIR/guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict dotcomp" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$guh"
assert_exists "seeded sentinel survives" "$RCASE_DIR/guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'evict skip: GUH with /./ component survives'

new_case
mkdir -p "$RCASE_DIR/sub"
guh="$RCASE_DIR/sub/../guh"
seed_sentinel "$RCASE_DIR/guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict dotdot" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$guh"
assert_exists "seeded sentinel survives" "$RCASE_DIR/guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'evict skip: GUH with /../ component survives'

new_case
guh="$RCASE_DIR/guh/"
seed_sentinel "$RCASE_DIR/guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict trailslash" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$RCASE_DIR/guh"
assert_exists "seeded sentinel survives" "$RCASE_DIR/guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'evict skip: trailing-slash GUH survives'

# GUH=/tmp: warning-only probe. Nothing seeded at /tmp/caches/… and the
# guard must skip BEFORE any rm (single-component lexical rejection).
# Shared-path preflight (test-only safety): fail loudly if any shared
# modules cache already exists on this machine; never seed or delete it.
new_case
if assert_shared_paths_absent "shared-path preflight GUH=/tmp"; then
  INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
    GRADLE_USER_HOME="/tmp" bash "$GUARD" 3 0 "test evict tmp" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
  RCASE_RC=$?; finish_case_run
  assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
  assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
  assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" '/tmp'
fi
finish_fixture 'evict skip: GUH=/tmp warning only (no seeding, no deletion)'

new_case
if assert_shared_paths_absent "shared-path preflight GUH=/"; then
  INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
    GRADLE_USER_HOME="/" bash "$GUARD" 3 0 "test evict root" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
  RCASE_RC=$?; finish_case_run
  assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
  assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
  assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" '/'
fi
finish_fixture 'evict skip: GUH=/ warning only'

new_case
if assert_shared_paths_absent "shared-path preflight HOME=/"; then
  INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
    env -u GRADLE_USER_HOME HOME=/ bash "$GUARD" 3 0 "test evict homeroot" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
  RCASE_RC=$?; finish_case_run
  assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
  assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
fi
finish_fixture 'evict skip: HOME=/ with GUH unset warning only'

new_case
guh="$RCASE_DIR/guh%25"
seed_sentinel "$guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict pctpath" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$RCASE_DIR"
assert_exists "seeded sentinel survives" "$guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: %-in-path GUH survives'

new_case
guh="$RCASE_DIR/guh"$'\t'"inner"
seed_sentinel "$guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict tabpath" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$RCASE_DIR"
assert_exists "seeded sentinel survives" "$guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: tab-in-path GUH survives'

new_case
guh="$RCASE_DIR/guh"$'\n'"inner"
seed_sentinel "$guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict nlpath" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw GUH in warnings" "$ROUT_LOG" "$RCASE_DIR"
assert_exists "seeded sentinel survives" "$guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,present' "$RSENTINEL_CSV"
finish_fixture 'evict skip: newline-in-path GUH survives'

new_case
guh="$RCASE_DIR/guh"; mkdir -p "$guh/caches"
printf 'not-a-directory\n' > "$guh/caches/modules-2"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict notdir" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_contains "not-a-directory warning" "$ROUT_LOG" 'is not a directory'
assert_exists "modules-2 regular file survives" "$guh/caches/modules-2"
finish_fixture 'evict skip: modules-2 regular file survives'

new_case
mkdir -p "$RCASE_DIR"
printf 'guh-is-a-file\n' > "$RCASE_DIR/guh-file"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guh-file" bash "$GUARD" 3 0 "test evict guhfile" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "plain no-cache line" "$ROUT_LOG" 'no modules cache to evict'
assert_count "zero skip warnings" "$ROUT_LOG" 'skipping Gradle modules cache eviction' 0
assert_exists "GUH file untouched" "$RCASE_DIR/guh-file"
finish_fixture 'evict: GUH-is-a-file is plain no-cache rc0'

new_case
mkdir -p "$RCASE_DIR/guh"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guh" bash "$GUARD" 3 0 "test evict nocache" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "plain no-cache line" "$ROUT_LOG" 'no modules cache to evict'
assert_count "zero skip warnings" "$ROUT_LOG" 'skipping Gradle modules cache eviction' 0
finish_fixture 'evict: normal no-cache plain line, zero skip warnings'

# Positive controls: unusual-but-lexical-safe paths must still evict.
new_case
guh="$RCASE_DIR/guh with spaces"
seed_sentinel "$guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict spaces" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "seeded sentinel evicted" "$guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,absent' "$RSENTINEL_CSV"
finish_fixture 'evict positive: spaces-in-path GUH evicts'

new_case
guh="$RCASE_DIR/guh[x]"
seed_sentinel "$guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict glob" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "seeded sentinel evicted" "$guh/caches/modules-2/corrupt-sentinel"
assert_eq "sentinel vector" 'present,absent' "$RSENTINEL_CSV"
finish_fixture "evict positive: glob-char 'guh[x]' GUH evicts"

# Removal failure: caches dir read-only (non-root CI user) makes rm fail;
# the retry must still recover. Do NOT assert sentinel survival (rm may
# partially remove). Restore perms before finish_fixture cleanup. As root,
# chmod 0555 does not block rm, so the could-not-remove warning must not be
# asserted there — only rc0/recovery (either outcome is accepted).
new_case
guh="$RCASE_DIR/guh"
seed_sentinel "$guh/caches/modules-2/corrupt-sentinel"
chmod 0555 "$guh/caches"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$guh" bash "$GUARD" 3 0 "test evict rmfail" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
if [ "$(id -u)" -eq 0 ]; then
  : # root: rm succeeds despite 0555; recovery asserts above are the pin
else
  assert_contains "could not remove warning" "$ROUT_LOG" 'could not remove'
fi
chmod 0755 "$guh/caches"
finish_fixture 'evict: removal failure warns and retry recovers (chmod 555 caches)'

# --- Phase2 (8): effective-environment matrix --------------------------------
# VO fake (verify-then-ok); sentinels distinguish WHICH cache the guard
# evicted. Guard GUH is $RCASE_DIR/guard-guh unless a case says otherwise.
new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff plain" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff plain env GUH=eff: eff gone, guard intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff usrbin" -- /usr/bin/env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff /usr/bin/env GUH=eff: eff gone, guard intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff dd" -- env -- "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff env -- GUH=eff: eff gone, guard intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff nested" -- env env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff env env GUH=eff: eff gone, guard intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff dd nested" -- env -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff env -- env GUH=eff: eff gone, guard intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff dd dd nested" -- env -- env -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff env -- env -- env GUH=eff: eff gone, guard intact'

# Unknown effective environments: ALL sentinels intact + cannot-be-determined
# warning (never fall back). The -i/- forms pass the fake's needed vars
# AFTER the option, as assignments, so the fake can still run. These
# expectations (--chdir is an option, lone `-` clears like -i, -i clears)
# assume GNU/uutils `env` semantics as on ubuntu-latest CI.
new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff envi" -- env -i "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "INVOCATIONS_FILE=$RCASE_DIR/invocations" "FAKE_MODE=verify-then-ok" "SENTINEL_LOG=$RSENTINEL_LOG" "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test eff envi skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'eff env -i GUH=eff: both intact + unknown warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff envu" -- env -u GRADLE_USER_HOME "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'eff env -u GUH: both intact + unknown warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff chdir" -- env "--chdir=$RCASE_DIR" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'eff env --chdir GUH=eff: both intact + unknown warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff dash" -- env - "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "INVOCATIONS_FILE=$RCASE_DIR/invocations" "FAKE_MODE=verify-then-ok" "SENTINEL_LOG=$RSENTINEL_LOG" "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'eff env - GUH=eff: both intact + unknown warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff dashhome" -- env - "HOME=$RCASE_DIR/effhome" "INVOCATIONS_FILE=$RCASE_DIR/invocations" "FAKE_MODE=verify-then-ok" "SENTINEL_LOG=$RSENTINEL_LOG" "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "effhome sentinel intact" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'eff env - HOME=eff: both intact + unknown warning'

# Seen-but-empty resolution branches. HOME is never consulted (pinned Gradle
# 8.7: unset GUH ignores $HOME, empty GUH means cwd), so every case below
# must skip eviction with all sentinels intact.
new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" HOME="$RCASE_DIR/guardhome" \
  bash "$GUARD" 3 0 "test eff guhemptyhome" -- env "GRADLE_USER_HOME=" "HOME=$RCASE_DIR/effhome" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "effhome sentinel intact (HOME never consulted)" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guardhome sentinel intact (HOME never consulted)" "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test eff guhemptyhome skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'eff seen-empty GUH= HOME=effhome: all intact + no-explicit skip warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" HOME="$RCASE_DIR/guardhome" \
  bash "$GUARD" 3 0 "test eff guhempty" -- env "GRADLE_USER_HOME=" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "guardhome sentinel intact (HOME never consulted)" "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test eff guhempty skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'eff seen-empty GUH= alone: all intact + no-explicit skip warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" HOME="$RCASE_DIR/guardhome" \
  bash "$GUARD" 3 0 "test eff guhemptyhomeempty" -- env "GRADLE_USER_HOME=" "HOME=" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "effhome sentinel intact" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guardhome sentinel intact" "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit warning" "$ROUT_LOG" '::warning::test eff guhemptyhomeempty skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'eff seen-empty GUH= HOME=: all intact + no-explicit warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff lastwins" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "GRADLE_USER_HOME=" "HOME=$RCASE_DIR/effhome" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "effhome sentinel intact (HOME never consulted)" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "eff sentinel intact (overridden by empty)" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test eff lastwins skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'eff last-wins GUH=eff GUH= HOME=effhome: all intact + no-explicit skip warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff homeprec" -- env "HOME=$RCASE_DIR/effhome" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "guard sentinel evicted (real GUH precedence)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "effhome sentinel intact" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff env HOME=eff with guard GUH set: guard gone (precedence)'

new_case
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  env -u GRADLE_USER_HOME HOME="$RCASE_DIR/guardhome" \
  bash "$GUARD" 3 0 "test eff homenoguh" -- env "HOME=$RCASE_DIR/effhome" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "effhome sentinel intact (HOME never consulted)" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guardhome sentinel intact (HOME never consulted)" "$RCASE_DIR/guardhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test eff homenoguh skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'eff env HOME=eff with guard GUH unset: all intact + no-explicit skip warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff stopcmd" -- env "$FAKE_GRADLE" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "guard sentinel evicted (scan stopped at command)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "eff sentinel intact (assignment was a command arg)" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff stop-at-command: env <fake> GUH=eff-as-arg evicts guard only'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/envdir/env/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff guhenvval" -- env "GRADLE_USER_HOME=$RCASE_DIR/envdir/env" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "<dir>/env sentinel evicted" "$RCASE_DIR/envdir/env/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff assignment value ending /env: env GUH=<dir>/env evicted'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff fooenvval" -- env "FOO=$RCASE_DIR/envdir/env" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "eff sentinel evicted" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff assignment FOO=<dir>/env GUH=eff: eff gone'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/envdir/env/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff homeenvval" -- env "GRADLE_USER_HOME=" "HOME=$RCASE_DIR/envdir/env" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "<dir>/env/.gradle sentinel intact (HOME never consulted)" "$RCASE_DIR/envdir/env/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test eff homeenvval skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'eff assignment env GUH= HOME=<dir>/env: all intact + no-explicit skip warning'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/relative/eff/caches/modules-2/corrupt-sentinel"
( cd "$RCASE_DIR" && INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD_ABS" 3 0 "test eff relative" -- env "GRADLE_USER_HOME=relative/eff" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1 )
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction'
assert_no_warning_contains "no raw relative path in warnings" "$ROUT_LOG" 'relative/eff'
assert_exists "guard sentinel intact (no fallback deletion)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "relative eff sentinel intact" "$RCASE_DIR/relative/eff/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff unsafe relative GUH via env: skip, guard intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test eff bare" -- "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
# Pinned limitation: a bare assignment argv can never execute via "$@"
# (bash treats it as the command name), so the fake never runs. Assert
# only rc != 0 and that nothing was evicted — never an exact rc.
assert_ne "rc nonzero" 0 "$RCASE_RC"
assert_eq "invocations" 0 "$RCASE_INV"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'eff bare argv limitation: invocations 0, all intact, rc!=0'

# --- Round2 R2-1: non-ident assignments + CLI overrides -> UNKNOWN ----------
# Dual sentinels A=guard-GUH, B=eff-GUH (C=cli-GUH where applicable). The old
# parser broke silently at GNU-env-legal non-shell-ident assignments
# (X.Y=1 / X-Y=1 / 1X=1), then fell back to the guard GUH and evicted A
# instead of B. Now any such token in state 1/2 is EFF_UNKNOWN (both intact),
# and Gradle CLI user-home/init-script tokens anywhere in "$@" pre-scan to
# UNKNOWN because they override the env the parser would otherwise trust.
for r2_spec in 'X.Y=1' 'X-Y=1' '1X=1'; do
  r2_tok="${r2_spec%%=*}"
  new_case
  seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
  seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
  INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
    GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
    bash "$GUARD" 3 0 "test r2 nonident $r2_tok" -- env "$r2_spec" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
  RCASE_RC=$?; finish_case_run
  assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
  assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
  assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
  assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r2 nonident '"$r2_tok"' skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
  finish_fixture "R2-1 non-ident env '$r2_spec' GUH=B: A+B intact + unknown"
done

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r2 fooattr" -- env "FOO=-g" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "B eff sentinel evicted (FOO=-g is not a CLI token)" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_not_contains "no unknown warning" "$ROUT_LOG" 'cannot be determined'
finish_fixture 'R2-1 control env FOO=-g GUH=B: B evicted (anchored CLI scan)'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r2 gradleopts" -- env "GRADLE_OPTS=-Duser.home=/tmp" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'R2-1 env GRADLE_OPTS contains user.home: A+B intact + unknown'

for cli_spec in '-g' '-Dgradle.user.home=' '--gradle-user-home=' '-I'; do
  new_case
  seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
  seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
  seed_sentinel "$RCASE_DIR/cli-guh/caches/modules-2/corrupt-sentinel"
  if [ "$cli_spec" = "-g" ] || [ "$cli_spec" = "-I" ]; then
    cli_tok="$cli_spec"
    # -g/-I take the following token as their value (seeded cli-guh path).
    INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
      GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
      bash "$GUARD" 3 0 "test r2 cli $cli_spec" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" "$cli_tok" "$RCASE_DIR/cli-guh" >"$ROUT_LOG" 2>&1
  else
    cli_tok="$cli_spec$RCASE_DIR/cli-guh"
    INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
      GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
      bash "$GUARD" 3 0 "test r2 cli $cli_spec" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" "$cli_tok" >"$ROUT_LOG" 2>&1
  fi
  RCASE_RC=$?; finish_case_run
  assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
  assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
  assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
  assert_exists "C cli sentinel intact" "$RCASE_DIR/cli-guh/caches/modules-2/corrupt-sentinel"
  assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
  finish_fixture "R2-1 CLI override $cli_spec (fake arg): A+B+C intact + unknown"
done

# --- Round2 precedence/opt-in: explicit sources only, HOME never consulted ---
new_case
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  env -u GRADLE_USER_HOME bash "$GUARD" 3 0 "test r2 optin" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "opt-in sentinel evicted" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_exists "effhome sentinel untouched (HOME never consulted)" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
finish_fixture 'R2 opt-in positive: guard GUH unset + opt-in evicted, effhome untouched'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  bash "$GUARD" 3 0 "test r2 seenempty optin" -- env "GRADLE_USER_HOME=" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "opt-in sentinel intact (seen-empty beats opt-in)" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test r2 seenempty optin skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'R2 seen-empty GUH= + opt-in: all intact (seen-empty beats opt-in)'

new_case
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME= CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  bash "$GUARD" 3 0 "test r2 presentempty optin" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "opt-in sentinel intact (present-empty beats opt-in)" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_exists "effhome sentinel intact" "$RCASE_DIR/effhome/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test r2 presentempty optin skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'R2 present-empty guard GUH + opt-in: all intact (present-empty beats opt-in)'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  bash "$GUARD" 3 0 "test r2 guardbeats" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "guard sentinel evicted (guard beats opt-in)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "opt-in sentinel intact" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
finish_fixture 'R2 guard=A + opt-in=B: A evicted, B intact'

new_case
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  env -u GRADLE_USER_HOME -u CI_RETRY_GUARD_GRADLE_USER_HOME \
  bash "$GUARD" 3 0 "test r2 spoof" -- env "CI_RETRY_GUARD_GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "eff sentinel intact (wrapped opt-in assignment ignored)" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "opt sentinel intact" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_contains "no-explicit skip warning" "$ROUT_LOG" '::warning::test r2 spoof skipping Gradle modules cache eviction: no explicit Gradle user home configured'
finish_fixture 'R2 wrapped spoof env CI_RETRY_GUARD_GRADLE_USER_HOME=B: all intact (never a source)'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
GRADLE_USER_HOME="$RCASE_DIR/guard-guh" CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  bash "$GUARD" 3 0 "test r2 envi optin" -- env -i "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "INVOCATIONS_FILE=$RCASE_DIR/invocations" "FAKE_MODE=verify-then-ok" "SENTINEL_LOG=$RSENTINEL_LOG" "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "opt-in sentinel intact (unknown beats opt-in)" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'R2 env -i GUH=B + guard opt-in: UNKNOWN, all intact'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/relative/opt/caches/modules-2/corrupt-sentinel"
( cd "$RCASE_DIR" && INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  env -u GRADLE_USER_HOME CI_RETRY_GUARD_GRADLE_USER_HOME="relative/opt" \
  bash "$GUARD_ABS" 3 0 "test r2 optin relative" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1 )
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_contains "unsafe skip warning" "$ROUT_LOG" 'skipping Gradle modules cache eviction: unsafe Gradle user home path'
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "relative opt-in sentinel intact" "$RCASE_DIR/relative/opt/caches/modules-2/corrupt-sentinel"
finish_fixture 'R2 opt-in unsafe relative path: skip, all intact'

# --- Round2 security P3: user.home-bearing env/CLI forms -> UNKNOWN ----------
# The JVM honors _JAVA_OPTIONS (like JAVA_TOOL_OPTIONS) and Gradle honors
# -Duser.home; with only the opt-in source available, either form would make
# the real Gradle home <evil>/.gradle while the guard evicted the opt-in.
new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  env -u GRADLE_USER_HOME bash "$GUARD" 3 0 "test r2 javaopts" -- env "_JAVA_OPTIONS=-Duser.home=$RCASE_DIR/evil" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "opt-in sentinel intact" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r2 javaopts skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'R2-P3 opt-in + env _JAVA_OPTIONS=-Duser.home=<evil>: all intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  env -u GRADLE_USER_HOME bash "$GUARD" 3 0 "test r2 duserhome" -- "$FAKE_GRADLE" "-Duser.home=$RCASE_DIR/evil" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "opt-in sentinel intact" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
assert_exists "guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r2 duserhome skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'R2-P3 opt-in + CLI -Duser.home=<evil>: all intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/cli-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r2 joinedg" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" "-g$RCASE_DIR/cli-guh" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "C cli sentinel intact" "$RCASE_DIR/cli-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'R2-P3 joined -g<path> attached form: A+B+C intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/cli-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r2 separateg" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" --gradle-user-home "$RCASE_DIR/cli-guh" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "C cli sentinel intact" "$RCASE_DIR/cli-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" 'effective Gradle environment cannot be determined'
finish_fixture 'R2-P3 --gradle-user-home <path> separate-arg form: A+B+C intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r2 ddnonident" -- env -- 'X.Y=1' "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r2 ddnonident skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'R2-P3 state2 non-ident env -- X.Y=1 GUH=B: A+B intact + UNKNOWN'

# --- Round2 R2-2: second-eviction pin (rearm sentinel per failed attempt) ----
# A seed-once sentinel cannot distinguish evicting on the first verification
# retry only from evicting on every retry; rearming after each failed attempt
# makes each inter-attempt eviction individually observable.
SEED_SENTINEL=1
run_checked verify-rearm-then-ok 5 0 "test rearm then ok" "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"
assert_eq "invocations" 3 "$RCASE_INV"
assert_eq "sentinel vector" 'present,absent,absent' "$RSENTINEL_CSV"
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
assert_contains "recovered after 2" "$ROUT_LOG" 'verification failure recovered after 2 verification retries'
assert_absent "final sentinel absent" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'R2-2 verify-rearm-then-ok max5 (rc0 inv3, evicted before attempts 2 AND 3)'

SEED_SENTINEL=1
run_checked verify-rearm-persistent 5 0 "test rearm persistent" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 3 "$RCASE_INV"
assert_eq "sentinel vector" 'present,absent,absent' "$RSENTINEL_CSV"
assert_contains "after 2 retries" "$ROUT_LOG" 'after 2 verification retries'
assert_count "retry warnings" "$ROUT_LOG" 'dependency-verification failure classified' 2
assert_exists "final sentinel present (no eviction at exhaustion)" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'R2-2 verify-rearm-persistent max5 (rc1 inv3, terminal rearm remains)'

SEED_SENTINEL=1
run_checked transient-rearm-persistent 5 0 "test rearm transient" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"
assert_eq "invocations" 5 "$RCASE_INV"
assert_eq "sentinel vector" 'present,present,present,present,present' "$RSENTINEL_CSV"
assert_count "no classified warnings" "$ROUT_LOG" 'dependency-verification failure classified' 0
assert_not_contains "no still-failing" "$ROUT_LOG" 'verification still failing'
assert_count "no error annotations" "$ROUT_LOG" '::error::' 0
assert_exists "final sentinel present" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture 'R2-2 transient-rearm-persistent max5 (rc1 inv5, never evicted)'

# --- Final P3: guard-env user.home vars must not redirect the opt-in source --
new_case
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  JAVA_TOOL_OPTIONS="-Duser.home=$RCASE_DIR/evil" CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  env -u GRADLE_USER_HOME bash "$GUARD" 3 0 "test r2 optin userhome" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "opt-in sentinel intact" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r2 optin userhome skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'final-P3 opt-in + guard-env JAVA_TOOL_OPTIONS user.home: all intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" JAVA_TOOL_OPTIONS="-Duser.home=$RCASE_DIR/evil" CI_RETRY_GUARD_GRADLE_USER_HOME="$RCASE_DIR/opt-guh" \
  bash "$GUARD" 3 0 "test r2 guh beats userhome" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
# Round3: the inherited check is hoisted before resolution, so user.home in
# guard-env JAVA_TOOL_OPTIONS gates even the explicit guard GUH branch.
# (-Dgradle.user.home would beat explicit GUH env; -Duser.home alone would
# not, but the substring gate conservatively treats both fail-closed.)
assert_exists "guard sentinel intact (inherited user.home gates guard GUH too)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "opt-in sentinel intact" "$RCASE_DIR/opt-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r2 guh beats userhome skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'final-P3 control guard GUH=A + user.home env + opt-in=B: all intact + UNKNOWN (hoisted gate)'

# --- Round3 R3-1: JAVA_OPTS arm + inherited user.home gates ALL branches -----
new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r3 wrapped javaopts" -- env "JAVA_OPTS=-Duser.home=$RCASE_DIR/evil" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "B eff sentinel intact" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/.gradle/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r3 wrapped javaopts skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'R3-1 F1 wrapped JAVA_OPTS user.home: all intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" JAVA_OPTS="-Dgradle.user.home=$RCASE_DIR/evil" \
  bash "$GUARD" 3 0 "test r3 inherited guardguh" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact (inherited check gates branch 2)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r3 inherited guardguh skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'R3-1 F2 inherited JAVA_OPTS gradle.user.home + explicit guard GUH: all intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/evil/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" JAVA_TOOL_OPTIONS="-Dgradle.user.home=$RCASE_DIR/evil" \
  bash "$GUARD" 3 0 "test r3 inherited seen" -- env "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_exists "B eff sentinel intact (inherited check gates branch 1)" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "evil sentinel intact" "$RCASE_DIR/evil/caches/modules-2/corrupt-sentinel"
assert_contains "cannot be determined" "$ROUT_LOG" '::warning::test r3 inherited seen skipping Gradle modules cache eviction: effective Gradle environment cannot be determined'
finish_fixture 'R3-1 F3 inherited JAVA_TOOL_OPTIONS gradle.user.home + seen GUH: all intact + UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" JAVA_OPTS="-Xmx1g" \
  bash "$GUARD" 3 0 "test r3 inherited ordinary" -- "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "A guard sentinel evicted (ordinary inherited opts)" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_not_contains "no cannot-be-determined warning" "$ROUT_LOG" 'cannot be determined'
finish_fixture 'R3-1 F4a control inherited JAVA_OPTS=-Xmx1g: A evicted, no UNKNOWN'

new_case
seed_sentinel "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
seed_sentinel "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
INVOCATIONS_FILE="$RCASE_DIR/invocations" FAKE_MODE="verify-then-ok" SENTINEL_LOG="$RSENTINEL_LOG" \
  GRADLE_USER_HOME="$RCASE_DIR/guard-guh" \
  bash "$GUARD" 3 0 "test r3 wrapped ordinary" -- env "JAVA_OPTS=-Xmx1g" "GRADLE_USER_HOME=$RCASE_DIR/eff-guh" "$FAKE_GRADLE" >"$ROUT_LOG" 2>&1
RCASE_RC=$?; finish_case_run
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "B eff sentinel evicted (ordinary wrapped opts)" "$RCASE_DIR/eff-guh/caches/modules-2/corrupt-sentinel"
assert_exists "A guard sentinel intact" "$RCASE_DIR/guard-guh/caches/modules-2/corrupt-sentinel"
assert_not_contains "no cannot-be-determined warning" "$ROUT_LOG" 'cannot be determined'
finish_fixture 'R3-1 F4b control wrapped JAVA_OPTS=-Xmx1g: B evicted, A intact, no UNKNOWN'

# --- Phase2 (9): label / digit caps / usage sanitize / matched-line % ----------
for bad_label in 'bad%label' 'a::b' ' ::error::x'; do
  run_checked ok 3 0 "$bad_label" "$FAKE_GRADLE"
  assert_eq "rc" 2 "$RCASE_RC"
  assert_eq "invocations" 0 "$RCASE_INV"
  assert_contains "label fixed message" "$ROUT_LOG" 'must not contain control characters'
  finish_fixture "label rejected: '$bad_label' exit2 inv0"
done

SEED_SENTINEL=1
run_checked verify-then-ok 3 0 'a:b' "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"
assert_eq "invocations" 2 "$RCASE_INV"
assert_absent "seeded sentinel evicted (allowed label runs normally)" "$RCASE_DIR/gradle-home/caches/modules-2/corrupt-sentinel"
finish_fixture "label 'a:b' allowed: VO rc0 inv2"

run_checked ok 1000000 0 "test max 1000000" "$FAKE_GRADLE"
assert_eq "rc" 2 "$RCASE_RC"; assert_eq "invocations" 0 "$RCASE_INV"
assert_contains "max cap message" "$ROUT_LOG" '<max-attempts> must be at most 999999'
finish_fixture 'max-attempts 1000000 rejected exit2 inv0'

run_checked ok 0001000000 0 "test max 0001000000" "$FAKE_GRADLE"
assert_eq "rc" 2 "$RCASE_RC"; assert_eq "invocations" 0 "$RCASE_INV"
finish_fixture 'max-attempts 0001000000 rejected exit2 inv0 (leading zeros stripped)'

run_checked ok 99999999999999999999999999 0 "test max 26digit" "$FAKE_GRADLE"
assert_eq "rc" 2 "$RCASE_RC"; assert_eq "invocations" 0 "$RCASE_INV"
finish_fixture 'max-attempts 26-digit rejected exit2 inv0 (before arithmetic)'

run_checked ok 0000000 0 "test max allzero" "$FAKE_GRADLE"
assert_eq "rc" 2 "$RCASE_RC"; assert_eq "invocations" 0 "$RCASE_INV"
assert_contains "positive message" "$ROUT_LOG" '<max-attempts> must be a positive integer'
finish_fixture 'max-attempts 0000000 rejected exit2 inv0 (all-zero is not positive)'

run_checked ok $'3\n::error::forged' 0 "test newline max" "$FAKE_GRADLE"
assert_eq "rc" 2 "$RCASE_RC"; assert_eq "invocations" 0 "$RCASE_INV"
assert_eq "single fixed output line" 1 "$(wc -l < "$ROUT_LOG" | tr -d ' ')"
assert_no_line_start "no forged line-start error" "$ROUT_LOG" '::error::forged'
assert_contains "fixed positive message" "$ROUT_LOG" 'ci-retry-guard.sh: <max-attempts> must be a positive integer'
finish_fixture 'usage newline-max: single fixed line, no forged ::error::'

# Accepted caps use the immediately-succeeding fake only — NEVER a
# persistent mode (which would loop up to the absurd cap).
run_checked ok 999999 0 "test max 999999" "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 1 "$RCASE_INV"
finish_fixture 'max-attempts 999999 accepted with OK-immediately fake (inv1)'

run_checked ok 0999999 0 "test max 0999999" "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 1 "$RCASE_INV"
finish_fixture 'max-attempts 0999999 accepted with OK-immediately fake (inv1)'

run_checked ok 3 1000000 "test sleep cap" "$FAKE_GRADLE"
assert_eq "rc" 2 "$RCASE_RC"; assert_eq "invocations" 0 "$RCASE_INV"
assert_contains "sleep cap message" "$ROUT_LOG" '<sleep-seconds> must be at most 999999'
finish_fixture 'sleep 1000000 rejected exit2 inv0'

# 0007 acceptance without a real 7s sleep: max=1 means the transient fake's
# first failure hits the caller cap immediately (no between-attempt sleep),
# so rc1/inv1 (not exit2) proves the argument was accepted, fast.
run_checked flaky-then-ok 1 0007 "test sleep 0007" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"; assert_eq "invocations" 1 "$RCASE_INV"
assert_not_contains "no sleep cap message" "$ROUT_LOG" 'must be at most 999999'
finish_fixture 'sleep 0007 accepted (TO fake at max1, no real sleep)'

run_checked flaky-then-ok 3 0000 "test sleep 0000" "$FAKE_GRADLE"
assert_eq "rc" 0 "$RCASE_RC"; assert_eq "invocations" 2 "$RCASE_INV"
finish_fixture 'sleep 0000 accepted (TO fake rc0 inv2)'

run_checked verify-percent-line 1 0 "test percent line" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"; assert_eq "invocations" 1 "$RCASE_INV"
assert_contains "escaped percent token" "$ROUT_LOG" 'forged%250Aevil'
assert_no_line_start "no forged line-start error" "$ROUT_LOG" '::error::forged'
assert_not_contains "line kind has no SPLIT" "$ROUT_LOG" 'SPLIT ACROSS LINES'
finish_fixture 'matched-line % escape (line mode max1): forged%250Aevil, no forged line'

run_checked verify-percent-split 1 0 "test percent split" "$FAKE_GRADLE"
assert_eq "rc" 1 "$RCASE_RC"; assert_eq "invocations" 1 "$RCASE_INV"
assert_contains "escaped percent token" "$ROUT_LOG" 'forged%250Aevil'
assert_no_line_start "no forged line-start error" "$ROUT_LOG" '::error::forged'
assert_contains "split kind" "$ROUT_LOG" 'SPLIT ACROSS LINES'
finish_fixture 'matched-line % escape (multiline mode max1): forged%250Aevil, no forged line'

# --- regex pin: the VERIFICATION_RE assignment line must stay exactly this -----
# A future weakening of the script's signature regex (removed alternative,
# loosened context requirement) changes this line and fails the fixture.
EXPECTED_RE_LINE="VERIFICATION_RE='Dependency verification failed|verification[ -]metadata|artifacts? failed verification|failed verification:|checksum (verification|mismatch|failed|missing).{0,200}(verification|metadata|artifact)|artifact (verification|checksum) failed|signature verification (failed|failure|error|exception)|checksum verification failed'"
ACTUAL_RE_LINE="$(grep -E '^VERIFICATION_RE=' "$GUARD" || true)"
# Phase 2 strengthening: exactly one assignment line, and no `+=` appends
# that could silently widen the pinned regex after the pinned line.
ACTUAL_RE_COUNT="$(grep -c '^VERIFICATION_RE=' "$GUARD" || true)"
ACTUAL_RE_PLUS_COUNT="$(grep -c '^VERIFICATION_RE+=' "$GUARD" || true)"
total=$((total + 1))
if [ "$ACTUAL_RE_LINE" = "$EXPECTED_RE_LINE" ] && [ "$ACTUAL_RE_COUNT" = "1" ] && [ "$ACTUAL_RE_PLUS_COUNT" = "0" ]; then
  matched=$((matched + 1))
  printf 'PASS fixture regex pin (VERIFICATION_RE literal unchanged)\n'
else
  mismatched=$((mismatched + 1))
  printf '::error::FAIL fixture regex pin (VERIFICATION_RE assignment line changed)\n'
  printf '     expected: %s\n' "$EXPECTED_RE_LINE"
  printf '     actual:   %s\n' "$ACTUAL_RE_LINE"
  printf '     counts: assign=%s plus-assign=%s (expected 1 and 0)\n' "$ACTUAL_RE_COUNT" "$ACTUAL_RE_PLUS_COUNT"
fi

# --- bound pin: the multiline-fallback reprint is capped at 3 matched: lines -
# split-signatures-many emits 5 wrapped signatures; the fallback reprint must
# print at most 3 'matched:' lines even though 5 matches exist, and only on
# the final attempt (earlier verification retries must not reprint). run_guard
# itself cannot assert this (it only checks rc + invocation count), so run the
# guard directly and count the reprinted lines; also pin invocations == 3.
# Phase 2: moved to caller max 5 with annotation asserts.
total=$((total + 1))
bound_dir="$(mktemp -d "${TMPDIR:-/tmp}/ci-retry-guard-test.XXXXXX")"
: > "$bound_dir/invocations"
INVOCATIONS_FILE="$bound_dir/invocations" FAKE_MODE="split-signatures-many" \
  GRADLE_USER_HOME="$bound_dir/gradle-home" \
  env -u SENTINEL_LOG bash "$GUARD" 5 0 "test split-signatures-many-bound" -- "$FAKE_GRADLE" >"$bound_dir/output.log" 2>&1
bound_rc=$?
bound_count="$(grep -c '^     matched: ' "$bound_dir/output.log" || true)"
bound_invocations="$(wc -l < "$bound_dir/invocations" | tr -d ' ')"
bound_classified="$(grep -F -o -- 'dependency-verification failure classified' "$bound_dir/output.log" | wc -l | tr -d ' ')"
if [ "$bound_rc" = "1" ] && [ "$bound_count" = "3" ] && [ "$bound_invocations" = "3" ] \
  && grep -Fq '::error::' "$bound_dir/output.log" \
  && grep -Fq 'after 2 verification retries' "$bound_dir/output.log" \
  && grep -Fq 'SPLIT ACROSS LINES' "$bound_dir/output.log" \
  && [ "$bound_classified" = "2" ]; then
  matched=$((matched + 1))
  printf 'PASS fixture fallback reprint bounded to 3 matched: lines (split-signatures-many at max 5, invocations 3, annotations)\n'
else
  mismatched=$((mismatched + 1))
  printf '::error::FAIL fixture fallback reprint bound (expected exit 1 + 3 matched: lines + 3 invocations + annotations, got exit %s + %s matched: + %s invocations + %s classified)\n' "$bound_rc" "$bound_count" "$bound_invocations" "$bound_classified"
  sed 's/^/     /' "$bound_dir/output.log"
fi
rm -rf "$bound_dir"

# --- cache-eviction pin: verification retry evicts modules-2 -----------------
# A sentinel under <GRADLE_USER_HOME>/caches/modules-2 must be gone after a
# verify-then-ok run: the guard evicts the possibly corrupt cache before the
# retry (command-agnostically; no Gradle flag is injected into "$@").
total=$((total + 1))
cache_dir="$(mktemp -d "${TMPDIR:-/tmp}/ci-retry-guard-test.XXXXXX")"
mkdir -p "$cache_dir/gradle-home/caches/modules-2"
printf 'corrupt-download-sentinel\n' > "$cache_dir/gradle-home/caches/modules-2/corrupt-sentinel"
: > "$cache_dir/invocations"
INVOCATIONS_FILE="$cache_dir/invocations" FAKE_MODE="verify-then-ok" \
  GRADLE_USER_HOME="$cache_dir/gradle-home" \
  env -u SENTINEL_LOG bash "$GUARD" 3 0 "test cache-eviction" -- "$FAKE_GRADLE" >"$cache_dir/output.log" 2>&1
cache_rc=$?
cache_invocations="$(wc -l < "$cache_dir/invocations" | tr -d ' ')"
if [ "$cache_rc" = "0" ] && [ "$cache_invocations" = "2" ] && [ ! -e "$cache_dir/gradle-home/caches/modules-2/corrupt-sentinel" ] && [ ! -d "$cache_dir/gradle-home/caches/modules-2" ]; then
  matched=$((matched + 1))
  printf 'PASS fixture verification retry evicts Gradle modules cache (verify-then-ok, invocations 2, sentinel gone)\n'
else
  mismatched=$((mismatched + 1))
  printf '::error::FAIL fixture cache eviction (expected exit 0 + 2 invocations + modules-2 gone, got exit %s + %s invocations, modules-2 present=%s)\n' "$cache_rc" "$cache_invocations" "$([ -d "$cache_dir/gradle-home/caches/modules-2" ] && echo yes || echo no)"
  sed 's/^/     /' "$cache_dir/output.log"
fi
rm -rf "$cache_dir"

# --- exhaustion message pin: ::error:: states retries + still failing -------
# On persistent verification failure the final message must be a ::error::
# that states how many verification retries were performed and that
# verification is still failing.
total=$((total + 1))
msg_dir="$(mktemp -d "${TMPDIR:-/tmp}/ci-retry-guard-test.XXXXXX")"
: > "$msg_dir/invocations"
INVOCATIONS_FILE="$msg_dir/invocations" FAKE_MODE="verify-junit-bom" \
  GRADLE_USER_HOME="$msg_dir/gradle-home" \
  env -u SENTINEL_LOG bash "$GUARD" 3 0 "test verification-exhaustion-message" -- "$FAKE_GRADLE" >"$msg_dir/output.log" 2>&1
msg_rc=$?
msg_invocations="$(wc -l < "$msg_dir/invocations" | tr -d ' ')"
if [ "$msg_rc" = "1" ] && [ "$msg_invocations" = "3" ] \
  && grep -Fq '::error::' "$msg_dir/output.log" \
  && grep -Fq '2 verification retries' "$msg_dir/output.log" \
  && grep -Fq 'verification still failing' "$msg_dir/output.log"; then
  matched=$((matched + 1))
  printf 'PASS fixture exhaustion message states 2 verification retries + verification still failing (exit 1, invocations 3)\n'
else
  mismatched=$((mismatched + 1))
  printf '::error::FAIL fixture exhaustion message (expected exit 1 + 3 invocations + ::error:: with retry count and still-failing wording, got exit %s + %s invocations)\n' "$msg_rc" "$msg_invocations"
  sed 's/^/     /' "$msg_dir/output.log"
fi
rm -rf "$msg_dir"

echo "----"
printf 'summary: %d fixtures, %d as expected, %d mismatched\n' "$total" "$matched" "$mismatched"
if [ "$mismatched" -ne 0 ]; then
  exit 1
fi
exit 0
