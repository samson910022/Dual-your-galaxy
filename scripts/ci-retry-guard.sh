#!/usr/bin/env bash
# ci-retry-guard.sh — retry wrapper for CI gradle invocations.
#
# Usage: bash scripts/ci-retry-guard.sh <max-attempts> <sleep-seconds> <label> -- <command...>
#
# Runs <command...> with combined stdout+stderr streamed to the console AND
# captured to a log. If the command fails AND its output carries a
# dependency-verification signature, the guard retries the command at most
# 2 times (3 attempts total, still capped by <max-attempts>), evicting the
# Gradle modules cache before each verification retry. The verification cap
# counts total attempts and shares the same counter with transient failures,
# so interleaved failures may leave fewer than 2 verification retries.
# A truncated/corrupt download is indistinguishable in the output from a
# tampered artifact, but retrying under strict verification does not weaken
# it: EVERY attempt is re-verified against verification-metadata.xml, so a
# tampered artifact (or a
# wrong pin) fails every attempt and only correct bytes can pass. This guard
# never writes new verification metadata, never disables verification, and
# never skips a pin. If verification still fails at the cap, the guard prints
# a ::error:: with the matched lines and exits 1 (fail-fast at the cap, not
# on the first attempt). Signature detection is two-pass: a line-based grep,
# then a CR-dropped, newline-collapsed fallback with the SAME VERIFICATION_RE
# (Gradle wraps long lines, so a signature can be split across line
# boundaries).
# All other failures are retried up to <max-attempts>, sleeping
# <sleep-seconds> between attempts. Exit 0 when the command eventually
# succeeds; nonzero otherwise.
#
# Deliberately `set -u` + pipefail only: callers assert exit codes, so no
# `set -e`.
set -uo pipefail
# GNU grep in UTF-8 locales treats `.` as a character match, which breaks the
# 200-byte byte budget and cannot match invalid-UTF-8 gap bytes; CI runners
# export LANG=C.UTF-8. LC_ALL=C is applied INLINE to the greps (and kept on
# the tr reprint filters) rather than exported, so the wrapped command's
# environment is untouched (JDK 17 file.encoding is locale-derived).

if [ "$#" -lt 4 ]; then
  echo "usage: ci-retry-guard.sh <max-attempts> <sleep-seconds> <label> -- <command...>" >&2
  exit 2
fi
if ! [[ "$1" =~ ^[0-9]+$ ]] || ! (( 10#$1 >= 1 )); then
  echo "ci-retry-guard.sh: <max-attempts> must be a positive integer (got '$1')" >&2
  exit 2
fi
if ! [[ "$2" =~ ^[0-9]+$ ]]; then
  echo "ci-retry-guard.sh: <sleep-seconds> must be a non-negative integer (got '$2')" >&2
  exit 2
fi
MAX_ATTEMPTS="$1"; SLEEP_SECONDS="$2"; LABEL="$3"; shift 3
case "$LABEL" in *[[:cntrl:]]*) echo "ci-retry-guard.sh: <label> must not contain control characters" >&2; exit 2;; esac
if [ "${1:-}" = "--" ]; then
  shift
fi
if [ "$#" -lt 1 ]; then
  echo "ci-retry-guard.sh: no command given" >&2
  exit 2
fi

# Bounded-retry verification signatures (case-insensitive, extended grep). 'Dependency
# verification failed' and 'verification-metadata' are the observed CI #304
# signatures and stay as-is; the `verification[ -]metadata` branch additionally
# matches the spaced 'Verification metadata' wording (grep -E alternation is
# byte-based, so the hyphen class keeps 'verification-metadata' intact). The
# checksum branch requires co-occurrence with verification context on the same
# line (grep -E is line-based) so a proxy-504 body containing 'checksum
# mismatch' WITHOUT verification wording does NOT hard-fail the guard; the
# 'artifacts? failed verification' and 'failed verification:' branches cover the
# other observed wordings. The signature-verification branch covers the PGP
# failure detail Gradle emits ('Signature verification failed: ...'). The bare 'checksum verification failed' branch
# covers the standalone wording with no trailing verification/metadata/artifact
# context (the legacy checksum branch requires that trailing context and would
# miss a bare line). The newline-collapsed fallback below re-matches with the
# SAME regex; after CR-dropping + LF collapsing a wrap stands for one extra
# byte (a CRLF wrap also stands for one byte). Any of
# these wordings appearing in a FAILED run is classified as a
# dependency-verification failure and gets the bounded verification retry
# described in the header (re-verified on every attempt). Note:
# the legacy checksum branch STILL requires the trailing context; keep the
# bare alternative in sync when touching it.
VERIFICATION_RE='Dependency verification failed|verification[ -]metadata|artifacts? failed verification|failed verification:|checksum (verification|mismatch|failed|missing).{0,200}(verification|metadata|artifact)|artifact (verification|checksum) failed|signature verification (failed|failure|error|exception)|checksum verification failed'

LOG=$(mktemp "${TMPDIR:-/tmp}/ci-retry-guard.XXXXXX.log")
[ -n "$LOG" ] || { echo "ci-retry-guard.sh: mktemp failed" >&2; exit 2; }
trap 'rm -f "$LOG"' EXIT

# Verification failures get at most 2 retries (3 attempts total), and never
# more attempts than the caller-specified <max-attempts>. The caller cap is
# not raised: a caller that passed max-attempts=1 or 2 keeps that budget.
VERIFICATION_MAX_ATTEMPTS=3
verification_cap=$((10#$MAX_ATTEMPTS))
if [ "$verification_cap" -gt "$VERIFICATION_MAX_ATTEMPTS" ]; then
  verification_cap="$VERIFICATION_MAX_ATTEMPTS"
fi
max_verification_retries=$((verification_cap - 1))

# Evict the Gradle modules cache before a verification retry so a corrupt or
# truncated download cannot be replayed from cache. This is deliberately
# command-agnostic: the guard executes an arbitrary "$@" (call sites include
# `env VAR=value ./gradlew ...` and `./gradlew --version`), so injecting a
# Gradle-only dependency-refresh flag would be unsafe and would
# have to special-case every wrapped command shape. Deleting modules-2 only
# forces a re-download; strict verification still runs on the next attempt.
# The eviction is skipped (with a warning) for an unset, empty, root, or
# relative gradle home — only a non-empty absolute path other than "/" may
# be evicted — so a mis-set GRADLE_USER_HOME can never turn this into a
# blanket rm -rf.
evict_gradle_modules_cache() {
  local gradle_home modules_cache
  if [ -n "${GRADLE_USER_HOME:-}" ]; then
    gradle_home="$GRADLE_USER_HOME"
  elif [ -n "${HOME:-}" ]; then
    gradle_home="$HOME/.gradle"
  else
    echo "$LABEL: skipping Gradle modules cache eviction: GRADLE_USER_HOME and HOME are unset"
    return 0
  fi
  case "$gradle_home" in
    ""|"/"|"."|"..")
      echo "$LABEL: skipping Gradle modules cache eviction for unsafe gradle home '$gradle_home'"
      return 0 ;;
  esac
  case "$gradle_home" in
    /*) ;;
    *)
      echo "$LABEL: skipping Gradle modules cache eviction for unsafe gradle home '$gradle_home'"
      return 0 ;;
  esac
  modules_cache="$gradle_home/caches/modules-2"
  if [ "$modules_cache" = "/caches/modules-2" ]; then
    echo "$LABEL: skipping Gradle modules cache eviction for unsafe path '$modules_cache'"
    return 0
  fi
  if [ -e "$modules_cache" ]; then
    echo "$LABEL: removing possibly corrupt Gradle modules cache before verification retry: $modules_cache"
    rm -rf -- "$modules_cache" || echo "$LABEL: warning: could not remove $modules_cache; retrying anyway"
  fi
}

attempt=1
verification_retries=0
while true; do
  : > "$LOG"
  "$@" 2>&1 | tee "$LOG"
  rc=${PIPESTATUS[0]}
  if [ "$rc" -eq 0 ]; then
    exit 0
  fi
  verification_kind=""
  verification_multiline=0
  if LC_ALL=C grep -Eaqi "$VERIFICATION_RE" "$LOG"; then
    verification_kind="dependency-verification error"
  else
    # Multiline fallback: Gradle wraps long lines, so a verification signature
    # can be split across line boundaries and defeat the line-based grep above.
    # Drop CR bytes and collapse LF to spaces, then re-match with the SAME
    # VERIFICATION_RE. After collapsing, a LF wrap stands for one extra byte
    # (CR bytes are dropped, so a CRLF wrap also stands for exactly one extra
    # byte), so the legacy `.{0,200}` co-occurrence budget survives wraps; the
    # budget still caps the collapsed gap at 200 bytes. An LF wrap mid-token
    # cannot match, but CR bytes are dropped everywhere in the collapsed
    # stream, so a mid-token CR stitches bytes (deliberate, fail-closed-biased
    # over-match — endorsed because deleting bytes can only strengthen matches,
    # never create a non-match or fake a clean bill). Note the widened
    # surface: the co-occurrence alternative can now match across arbitrary line
    # boundaries anywhere in the log (still bounded to 200 collapsed bytes; the
    # anchor must still precede the context word), and `artifact` matches as a
    # substring (e.g. `artifactory`) — accepted trade-off, pinned by the
    # `artifactory-in-budget` fixture; the over-budget direction is pinned by
    # proxy-504-checksum-no-context and overbudget-split-signature. A proxy-504 body with 'checksum mismatch' but no
    # verification/metadata/artifact wording within the budget STILL does not
    # match. Full attempt output is already teed to the console; at the
    # verification cap, print the matched signature(s) bounded (head -n 3),
    # not the whole collapsed log.
    if LC_ALL=C grep -Eaqi "$VERIFICATION_RE" < <(tr -d '\r' < "$LOG" | tr '\n' ' '); then
      verification_kind="dependency-verification error SPLIT ACROSS LINES (multiline match)"
      verification_multiline=1
    fi
  fi
  if [ -n "$verification_kind" ]; then
    if [ "$attempt" -lt "$verification_cap" ]; then
      echo "$LABEL attempt $attempt failed with a $verification_kind — verification retry $((verification_retries + 1)) of $max_verification_retries; evicting possibly corrupt Gradle modules cache and re-verifying on the next attempt"
      evict_gradle_modules_cache
      echo "$LABEL attempt $attempt failed, sleep $SLEEP_SECONDS"
      sleep "$SLEEP_SECONDS"
      verification_retries=$((verification_retries + 1))
      attempt=$((attempt + 1))
      continue
    fi
    echo "::error::$LABEL failed with a $verification_kind after $verification_retries verification retries ($attempt attempts total; verification still failing) — giving up (fix verification-metadata.xml or the pinned checksums). Matched lines:"
    if [ "$verification_multiline" -eq 1 ]; then
      tr -d '\r' < "$LOG" | tr '\n' ' ' | LC_ALL=C grep -Eaio "$VERIFICATION_RE" | head -n 3 | LC_ALL=C tr -d '\000-\010\013\014\016-\037\177' | sed 's/^/     matched: /'
    else
      LC_ALL=C grep -Enia "$VERIFICATION_RE" "$LOG" | head -n 3 | LC_ALL=C tr -d '\000-\010\013\014\015-\037\177'
    fi
    exit 1
  fi
  if [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
    echo "$LABEL attempt $attempt failed (max $MAX_ATTEMPTS)"
    exit 1
  fi
  echo "$LABEL attempt $attempt failed, sleep $SLEEP_SECONDS"
  sleep "$SLEEP_SECONDS"
  attempt=$((attempt + 1))
done
