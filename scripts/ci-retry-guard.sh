#!/usr/bin/env bash
# ci-retry-guard.sh — retry wrapper for CI gradle invocations.
#
# Usage: bash scripts/ci-retry-guard.sh <max-attempts> <sleep-seconds> <label> -- <command...>
#
# Runs <command...> with combined stdout+stderr streamed to the console AND
# captured to a log. If the command fails AND its output carries a
# dependency-verification signature, the guard retries it under a
# per-verification budget: verification-classified failures get at most 2
# retries (3 verification attempts) regardless of interleaved transient
# failures, while total attempts are still capped by the caller-specified
# <max-attempts>. For example, with a caller cap of 5, two transient failures
# followed by one verification failure and then success succeed on attempt 4
# (attempts eviction before attempt 4), whereas a transient failure followed by
# persistent verification failures exhausts on attempt 4 after 2 verification
# retries. Before each verification retry the guard tries to evict the Gradle
# modules cache (see the eviction safety contract below); a skipped eviction
# warns but never blocks the retry. Only explicit Gradle user home sources are
# consulted (effective/guard GRADLE_USER_HOME or the guard-env opt-in
# CI_RETRY_GUARD_GRADLE_USER_HOME); $HOME is never used. A truncated/corrupt download is
# indistinguishable in the output from a tampered artifact, but retrying
# under strict verification does not weaken it: EVERY attempt is re-verified
# against verification-metadata.xml, so a tampered artifact (or a wrong pin)
# fails every attempt and only correct bytes can pass. This guard never
# writes new verification metadata, never disables verification, and never
# skips a pin. Each verification retry emits a ::warning:: stating the
# classification and retry number, and a later success after verification
# retries emits a separate ::warning:: that the cause of the first failure is
# unconfirmed and should be investigated in the log. If verification still
# fails at either cap, the guard prints a ::error:: with the matched lines
# and exits 1 (fail-fast at the cap, not on the first attempt). That
# exhaustion guidance is investigation-first: check the artifact/repository
# and the Gradle dependency-verification report, compare
# checksums/signatures against a trusted source, and update
# verification-metadata.xml/pins only after maintainer review — never
# auto-update. Signature detection is two-pass: a line-based grep,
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
if ! [[ "$1" =~ ^[0-9]+$ ]]; then
  echo "ci-retry-guard.sh: <max-attempts> must be a positive integer" >&2
  exit 2
fi
# Reject absurd caps before arithmetic: strip leading zeros (so '007' stays
# valid and is handled by 10# below) and require at most 6 significant digits.
max_attempts_significant="$1"
while [ "${#max_attempts_significant}" -gt 1 ] && [ "${max_attempts_significant#0}" != "$max_attempts_significant" ]; do
  max_attempts_significant="${max_attempts_significant#0}"
done
if [ "${#max_attempts_significant}" -gt 6 ]; then
  echo "ci-retry-guard.sh: <max-attempts> must be at most 999999" >&2
  exit 2
fi
if ! (( 10#$1 >= 1 )); then
  echo "ci-retry-guard.sh: <max-attempts> must be a positive integer" >&2
  exit 2
fi
if ! [[ "$2" =~ ^[0-9]+$ ]]; then
  echo "ci-retry-guard.sh: <sleep-seconds> must be a non-negative integer" >&2
  exit 2
fi
# Analogous absurd-value cap for sleep: strip leading zeros ('000' stays valid
# as 0, '0007' is accepted) and require at most 6 significant digits.
sleep_seconds_significant="$2"
while [ "${#sleep_seconds_significant}" -gt 1 ] && [ "${sleep_seconds_significant#0}" != "$sleep_seconds_significant" ]; do
  sleep_seconds_significant="${sleep_seconds_significant#0}"
done
if [ "${#sleep_seconds_significant}" -gt 6 ]; then
  echo "ci-retry-guard.sh: <sleep-seconds> must be at most 999999" >&2
  exit 2
fi
MAX_ATTEMPTS="$1"; SLEEP_SECONDS="$2"; LABEL="$3"; shift 3
# The label is interpolated into ::warning::/::error:: annotations, so reject
# control characters, '%' (which could break annotation escapes), and '::'
# anywhere in the label (which could forge an annotation qualifier).
case "$LABEL" in *::*|*%*) echo "ci-retry-guard.sh: <label> must not contain control characters, '%', or '::'" >&2; exit 2;; esac
if ( LC_ALL=C; case "$LABEL" in *[[:cntrl:]]*) exit 0;; esac; exit 1 ); then echo "ci-retry-guard.sh: <label> must not contain control characters, '%', or '::'" >&2; exit 2; fi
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
# bare alternative in sync when touching it. Matched lines reprinted at
# exhaustion are control-stripped and then %-escaped (% -> %25) as
# defense-in-depth: those reprints are prefixed, non-annotation lines, so
# the escaping is extra insurance rather than the primary control; the
# label itself rejects '%' above.
VERIFICATION_RE='Dependency verification failed|verification[ -]metadata|artifacts? failed verification|failed verification:|checksum (verification|mismatch|failed|missing).{0,200}(verification|metadata|artifact)|artifact (verification|checksum) failed|signature verification (failed|failure|error|exception)|checksum verification failed'

# Resolve trusted helper binaries once (no PATH fallback for rm).
_REALPATH_BIN=""
if [ -f /usr/bin/realpath ] && [ -x /usr/bin/realpath ]; then
  _REALPATH_BIN=/usr/bin/realpath
elif [ -f /bin/realpath ] && [ -x /bin/realpath ]; then
  _REALPATH_BIN=/bin/realpath
fi

RM_BIN=""
if [ -f /bin/rm ] && [ -x /bin/rm ]; then
  RM_BIN=/bin/rm
elif [ -f /usr/bin/rm ] && [ -x /usr/bin/rm ]; then
  RM_BIN=/usr/bin/rm
fi

LOG=$(mktemp "${TMPDIR:-/tmp}/ci-retry-guard.XXXXXX.log")
[ -n "$LOG" ] || { echo "ci-retry-guard.sh: mktemp failed" >&2; exit 2; }

cleanup_guard_log() {
  if [ -n "${RM_BIN:-}" ]; then
    "$RM_BIN" -f "$LOG"
  elif [ -x /bin/rm ]; then
    /bin/rm -f "$LOG"
  elif [ -x /usr/bin/rm ]; then
    /usr/bin/rm -f "$LOG"
  fi
}
trap cleanup_guard_log EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# Per-verification budget: verification-classified failures get at most 2
# retries (3 verification attempts), counted independently of interleaved
# transient failures, and never more attempts than the caller-specified
# <max-attempts>. The caller cap is not raised: a caller that passed
# max-attempts=1 or 2 keeps that budget, and the caller cap bounds the total
# number of attempts even when transient failures are interleaved (see the
# header example). For a pure verification sequence this is min(caller, 3).
VERIFICATION_MAX_ATTEMPTS=3
max_attempts_num=$((10#$MAX_ATTEMPTS))
verification_cap="$max_attempts_num"
if [ "$verification_cap" -gt "$VERIFICATION_MAX_ATTEMPTS" ]; then
  verification_cap="$VERIFICATION_MAX_ATTEMPTS"
fi
max_verification_retries=$((verification_cap - 1))

# Effective environment for cache residence: parse only simple leading forms
# of the wrapped command "$@" once, before the loop, with a three-state scan.
# Evidence (pinned Gradle 8.7 experiments): with GRADLE_USER_HOME unset,
# Gradle falls back to the passwd user.home/.gradle IGNORING $HOME; with it
# set empty, Gradle uses the cwd; -g/-Dgradle.user.home override the env.
# $HOME is therefore NEVER consulted below — only explicit sources count
# (effective/guard GRADLE_USER_HOME, and the guard-env opt-in in resolution).
#
# CLI pre-scan (independent, whole-"$@" anchored-token scan, before the loop):
# any token matching -g/-g?*/--gradle-user-home[=*]/-Dgradle.user.home[=*]/
# -Duser.home[=*]/-I/-I?*/--init-script[=*] sets EFF_UNKNOWN=1. The user-home
# forms override the env GRADLE_USER_HOME this parser would otherwise trust
# (-Duser.home only matters when no explicit GUH source wins, but keeping
# the scan unconditional is simpler and fail-closed). Init scripts do not
# by themselves change user-home selection, but an init script could
# redirect settings.gradleUserHomeDir, so -I/--init-script UNKNOWN is a
# conservative false positive. Anchored patterns only: an assignment token
# such as FOO=-g does not match. False positives merely skip eviction
# (fail-closed, retry proceeds).
#
# The VAR=value assignment test runs BEFORE the `env|*/env` glob in every
# state: a legitimate assignment value may itself end in `/env`
# (e.g. GRADLE_USER_HOME=/path/env, or FOO=/x/env) and must not be misjudged
# as a nested env token. Shell-ident assignments (^[A-Za-z_][A-Za-z0-9_]*=):
# state 0 -> break (bare, see below); states 1/2 -> capture GRADLE_USER_HOME
# only (seen flag + value, last wins) and continue with the state unchanged;
# every other ident name is capture-ignore — explicitly including HOME
# (never consulted) and CI_RETRY_GUARD_GRADLE_USER_HOME (a wrapped assignment
# of the opt-in var must NEVER become a source; the guard reads only its own
# environment for it). Exception: GRADLE_OPTS/JAVA_TOOL_OPTIONS/
# JDK_JAVA_OPTIONS/_JAVA_OPTIONS whose value contains `user.home` set
# EFF_UNKNOWN=1 and break (those vars can override user.home behind the
# parser's back; _JAVA_OPTIONS is honored by the JVM like JAVA_TOOL_OPTIONS).
# A non-ident token containing `=` in state 1/2 (GNU env accepts X.Y=1,
# X-Y=1, 1X=1, ...): EFF_UNKNOWN=1 and break — never silently stop and fall
# back to a wrong (guard) cache. In state 0 such a token is just the command.
# Other non-assignment tokens: `env`/`*/env` -> state 1 from any state
# (0=>1, 1 stays 1, 2=>1) and continue; `--` -> state 1=>2 and continue, in
# any other state break; `-*` -> in state 1 set EFF_UNKNOWN=1 and break, in
# any other state break; anything else is the command and breaks.
#   state 0 (start): a plain command inherits the guard environment, so
#     ending the scan here (including at a bare leading assignment, which
#     the guard could never execute end-to-end via "$@") and falling back
#     to the guard's GRADLE_USER_HOME (or the guard-env opt-in) is correct.
#   state 1 (after-env): only `--` enters state 2. A lone `-` is NOT an
#     end-of-options marker: GNU/uutils `env -` clears the environment
#     (equivalent to -i; verified empirically), so it falls into `-*` below
#     like -i/-u/-S/--chdir/... — complex options are deliberately NOT
#     parsed, EFF_UNKNOWN=1 ends the scan, and the eviction skips
#     fail-closed and NEVER falls back, because the effective environment
#     cannot be determined from the guard's own.
#   state 2 (after-dashdash): VAR=value assignments are still captured (GNU
#     env accepts NAME=VALUE pairs after `--`). An `env`/`*/env` token here
#     transitions BACK to state 1 and scanning continues: after `--`, `env`
#     is syntactically the command, but GNU semantics still parse its own
#     assignments when it runs, so it is another nested env layer (iterative
#     nesting such as `env -- env -- env GUH=x cmd` must work). Treating it
#     as a plain command and falling back to the guard environment would
#     evict the wrong cache.
# A captured GRADLE_USER_HOME sets EFF_SEEN_GRADLE_USER_HOME even when the
# value is empty; the last assignment wins for the value. Seen-but-empty is
# NOT unset (see the eviction resolution): it means the wrapped command
# really sets that variable to empty. Real execution of "$@" is unchanged.
EFF_GRADLE_USER_HOME=""
EFF_UNKNOWN=0
EFF_SEEN_GRADLE_USER_HOME=0
# CLI pre-scan: user-home CLI forms override the env; init-script forms are
# conservative UNKNOWN (an init script could redirect gradleUserHomeDir).
for eff_arg in "$@"; do
  case "$eff_arg" in
    -g|-g?*|--gradle-user-home|--gradle-user-home=*|-Dgradle.user.home|-Dgradle.user.home=*|-Duser.home|-Duser.home=*|-I|-I?*|--init-script|--init-script=*)
      EFF_UNKNOWN=1 ;;
  esac
done
eff_state=0
for eff_arg in "$@"; do
  # Assignment precedence: test VAR=value before any env glob (see header).
  if [[ "$eff_arg" =~ ^[A-Za-z_][A-Za-z0-9_]*= ]]; then
    if [ "$eff_state" -eq 0 ]; then
      break
    fi
    eff_name="${eff_arg%%=*}"
    eff_value="${eff_arg#*=}"
    case "$eff_name" in
      GRADLE_OPTS|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS)
        case "$eff_value" in
          *user.home*) EFF_UNKNOWN=1; break ;;
        esac ;;
      GRADLE_USER_HOME) EFF_GRADLE_USER_HOME="$eff_value"; EFF_SEEN_GRADLE_USER_HOME=1 ;;
    esac
    continue
  fi
  # Non-ident `=` token after env (state 1/2): unknown, never silent-break.
  if [ "$eff_state" -ne 0 ]; then
    case "$eff_arg" in
      *=*) EFF_UNKNOWN=1; break ;;
    esac
  fi
  case "$eff_arg" in
    env|*/env)
      eff_state=1
      continue ;;
    --)
      if [ "$eff_state" -eq 1 ]; then
        eff_state=2
        continue
      fi
      break ;;
    -*)
      if [ "$eff_state" -eq 1 ]; then
        EFF_UNKNOWN=1
      fi
      break ;;
    *)
      break ;;
  esac
done

# Evict the Gradle modules cache before a verification retry so a corrupt or
# truncated download cannot be replayed from cache. Supported wrapped forms
# are a direct command inheriting the guard environment and simple
# env-wrapped assignments (see the EFF parser above); injecting a Gradle-only
# dependency-refresh flag into "$@" would be unsafe. Prefix wrappers such
# as sudo/timeout/`bash -c ...` are UNSUPPORTED: the parser cannot see
# through them, so resolution may fall back to the validated guard/opt-in
# path — a documented residual risk accepted for those forms. Deleting
# modules-2 only forces a re-download; strict verification still runs on
# the next attempt.
#
# Safety contract (fail-closed): eviction is attempted only for a job-owned
# Gradle user home that is absolute, has at least 2 path components, and has
# no empty, `.` or `..` components and no control characters or '%'. Every
# prefix path of the modules cache (each ancestor of gradle_home,
# gradle_home/caches and modules-2 itself, including a dangling symlink) must
# not be a symbolic link, and — when realpath is available and the cache
# exists — its canonical path must equal the lexical path. Ownership cannot
# be proven beyond these lexical/symlink/canonical checks, so any doubt is a
# SKIP: a fixed-text ::warning:: (never the raw path in an annotation) plus a
# nonzero return, while the verification retry proceeds regardless. The
# caller ignores the return status for control flow. Returns 0 when the
# cache was evicted or there was nothing to evict, 1 when skipped or removal
# failed.
evict_gradle_modules_cache() {
  local gradle_home modules_cache rest component prefix canonical component_count
  gradle_home=""
  canonical=""
  component_count=0
  prefix=""
  # Explicit-source resolution (see the EFF parser comment for the Gradle
  # 8.7 HOME evidence: $HOME is never consulted, only explicit sources):
  if [ "${EFF_UNKNOWN:-0}" -eq 1 ]; then
    # (0) Unknown effective environment: fail closed, never fall back.
    echo "::warning::$LABEL skipping Gradle modules cache eviction: effective Gradle environment cannot be determined"
    return 1
  elif [ "${EFF_SEEN_GRADLE_USER_HOME:-0}" -eq 1 ]; then
    # (1) Effective GRADLE_USER_HOME was seen in the wrapped env forms.
    if [ -n "${EFF_GRADLE_USER_HOME:-}" ]; then
      gradle_home="$EFF_GRADLE_USER_HOME"
    else
      echo "::warning::$LABEL skipping Gradle modules cache eviction: no explicit Gradle user home configured"
      return 1
    fi
  elif [ -n "${GRADLE_USER_HOME+x}" ]; then
    # (2) Guard GRADLE_USER_HOME present (even when empty): it wins over opt-in.
    if [ -n "${GRADLE_USER_HOME:-}" ]; then
      gradle_home="$GRADLE_USER_HOME"
    else
      echo "::warning::$LABEL skipping Gradle modules cache eviction: no explicit Gradle user home configured"
      return 1
    fi
  elif [ -n "${CI_RETRY_GUARD_GRADLE_USER_HOME:-}" ]; then
    # (3) Guard-env opt-in (never sourced from wrapped assignments). The
    # opt-in is a guard-side assertion; wrapped Gradle ignores that var and
    # would fall back to user.home/.gradle — so a guard-env inherited
    # GRADLE_OPTS/JAVA_TOOL_OPTIONS/JDK_JAVA_OPTIONS/_JAVA_OPTIONS carrying
    # `user.home` redirects the real home away from the assertion: UNKNOWN.
    case "${GRADLE_OPTS:-} ${JAVA_TOOL_OPTIONS:-} ${JDK_JAVA_OPTIONS:-} ${_JAVA_OPTIONS:-}" in
      *user.home*)
        echo "::warning::$LABEL skipping Gradle modules cache eviction: effective Gradle environment cannot be determined"
        return 1 ;;
    esac
    gradle_home="$CI_RETRY_GUARD_GRADLE_USER_HOME"
  else
    # (4) No explicit source anywhere.
    echo "::warning::$LABEL skipping Gradle modules cache eviction: no explicit Gradle user home configured"
    return 1
  fi
  case "$gradle_home" in
    /*) ;;
    *)
      echo "::warning::$LABEL skipping Gradle modules cache eviction: unsafe Gradle user home path"
      return 1 ;;
  esac
  case "$gradle_home" in
    *%*|*//*|*/)
      echo "::warning::$LABEL skipping Gradle modules cache eviction: unsafe Gradle user home path"
      return 1 ;;
  esac
  if ( LC_ALL=C; case "$gradle_home" in *[[:cntrl:]]*) exit 0;; esac; exit 1 ); then
    echo "::warning::$LABEL skipping Gradle modules cache eviction: unsafe Gradle user home path"
    return 1
  fi
  # Pure-bash lexical walk (portable, no arrays): count components and reject
  # empty, '.' or '..' components; fewer than 2 components is unsafe.
  rest="${gradle_home#/}"
  while [ -n "$rest" ]; do
    case "$rest" in
      */*) component="${rest%%/*}"; rest="${rest#*/}" ;;
      *) component="$rest"; rest="" ;;
    esac
    case "$component" in
      ""|"."|"..")
        echo "::warning::$LABEL skipping Gradle modules cache eviction: unsafe Gradle user home path"
        return 1 ;;
    esac
    component_count=$((component_count + 1))
  done
  if [ "$component_count" -lt 2 ]; then
    echo "::warning::$LABEL skipping Gradle modules cache eviction: unsafe Gradle user home path"
    return 1
  fi
  modules_cache="$gradle_home/caches/modules-2"
  # Symlink walk over every prefix path of modules_cache; -L also catches a
  # dangling symlink (where -e alone would miss it).
  rest="${modules_cache#/}"
  while [ -n "$rest" ]; do
    case "$rest" in
      */*) component="${rest%%/*}"; rest="${rest#*/}" ;;
      *) component="$rest"; rest="" ;;
    esac
    prefix="$prefix/$component"
    if [ -L "$prefix" ]; then
      echo "::warning::$LABEL skipping Gradle modules cache eviction: Gradle modules cache path contains a symbolic link"
      return 1
    fi
  done
  # Optional canonical cross-check, only when realpath exists. If realpath is
  # unavailable, the lexical + symlink walk above is the floor.
  if [ -n "${_REALPATH_BIN:-}" ]; then
    if [ -e "$modules_cache" ]; then
      canonical="$("$_REALPATH_BIN" "$modules_cache" 2>/dev/null || true)"
      if [ "$canonical" != "$modules_cache" ]; then
        echo "::warning::$LABEL skipping Gradle modules cache eviction: Gradle modules cache path does not match its canonical path"
        return 1
      fi
    fi
  fi
  # Final invariant immediately before any removal.
  if [ ! -d "$modules_cache" ] || [ -L "$modules_cache" ]; then
    if [ -e "$modules_cache" ] || [ -L "$modules_cache" ]; then
      echo "::warning::$LABEL skipping Gradle modules cache eviction: Gradle modules cache path is not a directory"
      return 1
    fi
    echo "$LABEL: no modules cache to evict"
    return 0
  fi
  # Path is lexical-safe here (no control chars, no '%'), so this plain line
  # is single-line safe; annotations above never carry the raw path.
  if [ -z "${RM_BIN:-}" ]; then
    echo "::warning::$LABEL skipping Gradle modules cache eviction: rm unavailable"
    return 1
  fi
  echo "$LABEL: removing possibly corrupt Gradle modules cache before verification retry: $modules_cache"
  if "$RM_BIN" -rf -- "$modules_cache"; then
    return 0
  fi
  echo "::warning::$LABEL could not remove Gradle modules cache before verification retry; retrying anyway"
  echo "$LABEL: warning: could not remove Gradle modules cache; retrying anyway"
  return 1
}

attempt=1
verification_retries=0
verification_failures=0
while true; do
  : > "$LOG"
  "$@" 2>&1 | tee "$LOG"
  rc=${PIPESTATUS[0]}
  if [ "$rc" -eq 0 ]; then
    if [ "$verification_retries" -gt 0 ]; then
      echo "::warning::$LABEL verification failure recovered after $verification_retries verification retries; cause of first failure unconfirmed - investigate matched output in log"
    fi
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
    verification_failures=$((verification_failures + 1))
    if [ "$verification_failures" -le "$max_verification_retries" ] && [ "$attempt" -lt "$max_attempts_num" ]; then
      echo "$LABEL attempt $attempt failed with a $verification_kind — verification retry $verification_failures of $max_verification_retries; re-verifying on the next attempt under strict verification"
      echo "::warning::$LABEL dependency-verification failure classified on attempt $attempt; retrying under strict verification (verification retry $verification_failures of $max_verification_retries)"
      evict_gradle_modules_cache
      echo "$LABEL attempt $attempt failed, sleep $SLEEP_SECONDS"
      sleep "$SLEEP_SECONDS"
      verification_retries=$((verification_retries + 1))
      attempt=$((attempt + 1))
      continue
    fi
    echo "::error::$LABEL failed with a $verification_kind after $verification_retries verification retries ($attempt attempts total; verification still failing) — giving up (investigate the artifact/repository and the Gradle dependency-verification report; compare checksums/signatures against a trusted source; update verification-metadata.xml/pins only after maintainer review; never auto-update). Matched lines:"
    if [ "$verification_multiline" -eq 1 ]; then
      tr -d '\r' < "$LOG" | tr '\n' ' ' | LC_ALL=C grep -Eaio "$VERIFICATION_RE" | head -n 3 | LC_ALL=C tr -d '\000-\010\013\014\016-\037\177' | sed 's/^/     matched: /' | sed 's/%/%25/g'
    else
      LC_ALL=C grep -Enia "$VERIFICATION_RE" "$LOG" | head -n 3 | LC_ALL=C tr -d '\000-\010\013\014\015-\037\177' | sed 's/%/%25/g'
    fi
    exit 1
  fi
  if [ "$attempt" -ge "$max_attempts_num" ]; then
    echo "$LABEL attempt $attempt failed (max $MAX_ATTEMPTS)"
    exit 1
  fi
  echo "$LABEL attempt $attempt failed, sleep $SLEEP_SECONDS"
  sleep "$SLEEP_SECONDS"
  attempt=$((attempt + 1))
done
