#!/usr/bin/env python3
# Lint-baseline ratchet: fail closed if a baselined finding silently grows,
# swaps id/message/location, re-enters as a version notice, undergoes
# replacement of one entry's errorLine1 within a duplicate identity, or
# gains a severity downgrade.
#
# Usage:
#   python3 scripts/check-lint-baseline.py [--root DIR] [DIR]
#   python3 scripts/check-lint-baseline.py --print-identities [--root DIR] [DIR]
# (--root defaults to "."; a bare positional DIR is also accepted, mirroring
# the [repo-root] positional style of scripts/check-app-identity.sh.
# --print-identities recomputes PINNED_IDENTITIES + PINNED_ERRORLINE_HASHES
# FROM the baselines under --root, prints them in Python syntax to stdout
# and exits 0; it is the reviewed pin-update tool and is never passed by CI.)
#
# Exit 0 prints one "PASS: lint baseline ratchet holds ..." line. Exit 1
# prints one "::error::<reason>" line per failed assertion to stderr.
# Missing or unparseable files always fail loudly, never pass silently.
#
# What this gate pins (see docs/LINT_BASELINE.md for the governance rules):
#   * Layer A (identity): the exact per-module multiset of normalized
#     identities (id, message, normalized_file) of app/lint-baseline.xml,
#     core/lint-baseline.xml and hook/lint-baseline.xml -- catches count
#     growth, same-total id swaps, and same-id message/file replacements.
#     Normalized file: backslashes become '/', a leading './' is stripped,
#     and a Gradle transform-hash segment
#     ($GRADLE_USER_HOME/caches/transforms-4/<hash>/transformed/<rest>) is
#     collapsed to $GRADLE_USER_HOME/transformed/<rest> (the artifact
#     segment, e.g. service-102.0.0 vs api-102.0.0, is preserved).
#   * Layer B (errorLine1 distinguisher): per-module sha256 over the
#     multiplicity-expanded sorted canonical lines
#     id + NUL + message + NUL + normalized_file + NUL +
#     (errorLine1 or "").strip() joined with "\n" (utf-8) -- catches
#     replacement of one entry's errorLine1 with new content among entries
#     sharing one Layer A identity. Entries without errorLine1 contribute
#     an empty field. A pure permutation of existing errorLine1 values
#     between same-identity entries necessarily passes the sorted
#     multiset; such a permutation is not claimed to be caught.
#   * NO GradleDependency / AndroidGradlePluginVersion entries in any
#     baseline (those 36 version notices are path-ignored in app/lint.xml,
#     never baselined); this check is explicit and runs before the generic
#     Layer A mismatch.
#   * app/lint.xml carries exactly one severity attribute, on
#     QueryAllPackagesPermission with severity="warning" and no element
#     children, and the two version checks exist with NO severity
#     attribute and exactly one <ignore path="../gradle/libs.versions.toml"/>
#     child (no regexp attribute) each; exact lint.xml issue set
#     {QueryAllPackagesPermission: 1, AndroidGradlePluginVersion: 1,
#     GradleDependency: 1}.
#
# Residual limits (honest contract): this is a ratchet, not a fix, and it
# does not run lint; passing does NOT mean any baselined entry was fixed.
# line/column are NOT pinned by design (pure line/column drift passes),
# errorLine2 is not pinned, errorLine1 is compared stripped (leading/
# trailing whitespace ignored, internal content pinned via Layer B), and
# the transform-hash path segment is normalized away. Message wording
# changes on an AGP upgrade will fail loud here (and in lint); updating
# the pin then requires a reviewed PR that regenerates the pin with
# --print-identities (recomputing pins FROM the reviewed baselines under
# --root), lists the diff, and updates the self-test pinned substrings
# (never a wholesale baseline regeneration to hide the change).
#
# Only the Python standard library is used (xml.etree.ElementTree).
import argparse
import hashlib
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

# ---------------------------------------------------------------------------
# PINNED BASELINES -- the exact per-module identity multisets (Layer A) and
# errorLine1 hashes (Layer B) this ratchet allows. The pins below were
# generated programmatically (ElementTree over the current baseline files,
# decoded attribute values via repr(); never hand-copied raw XML, so entity
# forms such as &quot; and a literal &#8211; in messages are the decoded
# strings). UPDATE RULE: change these pins only via --print-identities in a
# reviewed PR that lists the diff and also updates the counts in
# docs/LINT_BASELINE.md (56 baselined + 36 path-ignored). Never regenerate
# baselines to satisfy this script without review; never add
# GradleDependency/AndroidGradlePluginVersion here. --print-identities
# recomputes pins FROM the reviewed baselines under --root. A pin update
# must also update the self-test's pinned substrings that embed pin values
# (the errorLine hash prefix arm `(prefix …)` and the pass arms' count
# substring `(app 51, core 1, hook 4`).
# Verified against the real files: app 23 identities/51 total, core 1/1,
# hook 3/4 (56 total).
# ---------------------------------------------------------------------------
PINNED_IDENTITIES = {
    "app": Counter({
        ('IconLauncherShape', 'Launcher icon used as round icon did not have a circular shape', 'src/main/res/mipmap-hdpi/ic_launcher_round.png'): 1,
        ('IconLauncherShape', 'Launcher icon used as round icon did not have a circular shape', 'src/main/res/mipmap-xhdpi/ic_launcher_round.png'): 1,
        ('IconLauncherShape', 'Launcher icon used as round icon did not have a circular shape', 'src/main/res/mipmap-xxhdpi/ic_launcher_round.png'): 1,
        ('IconLauncherShape', 'Launcher icon used as round icon did not have a circular shape', 'src/main/res/mipmap-xxxhdpi/ic_launcher_round.png'): 1,
        ('ObsoleteLintCustomCheck', 'Lint found an issue registry (`io.github.libxposed.lint.LibXposedIssueRegistry`) which requires a newer API level. That means that the custom lint checks are intended for a newer lint version; please upgrade.', '$GRADLE_USER_HOME/transformed/service-102.0.0/jars/lint.jar'): 1,
        ('ObsoleteSdkInt', 'This folder configuration (`v26`) is unnecessary; `minSdkVersion` is 29. Merge all the resources in this folder into `mipmap-anydpi`.', 'src/main/res/mipmap-anydpi-v26'): 1,
        ('PluralsCandidate', 'Formatting %d followed by words ("clones"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 2,
        ('PluralsCandidate', 'Formatting %d followed by words ("items"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 4,
        ('PluralsCandidate', 'Formatting %d followed by words ("more"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 1,
        ('PluralsCandidate', 'Formatting %d followed by words ("only"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 2,
        ('PluralsCandidate', 'Formatting %d followed by words ("selected"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 1,
        ('PluralsCandidate', 'Formatting %d followed by words ("shown"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 1,
        ('PluralsCandidate', 'Formatting %d followed by words ("succeeded"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 1,
        ('PluralsCandidate', 'Formatting %d followed by words ("total"): This should probably be a plural rather than a string', 'src/main/res/values-en/strings.xml'): 3,
        ('QueryAllPackagesPermission', 'A `<queries>` declaration should generally be used instead of QUERY_ALL_PACKAGES; see https://g.co/dev/packagevisibility for details', 'src/main/AndroidManifest.xml'): 1,
        ('TypographyDashes', 'Replace "-" with an "en dash" character (–, &#8211;) ?', 'src/main/res/values-b+zh+Hant/strings.xml'): 8,
        ('TypographyDashes', 'Replace "-" with an "en dash" character (–, &#8211;) ?', 'src/main/res/values-en/strings.xml'): 8,
        ('TypographyDashes', 'Replace "-" with an "en dash" character (–, &#8211;) ?', 'src/main/res/values/strings.xml'): 8,
        ('TypographyOther', 'Replace (c) with copyright symbol © (&#169;) ?', 'src/main/res/values-b+zh+Hant/strings.xml'): 1,
        ('TypographyOther', 'Replace (c) with copyright symbol © (&#169;) ?', 'src/main/res/values-en/strings.xml'): 1,
        ('TypographyOther', 'Replace (c) with copyright symbol © (&#169;) ?', 'src/main/res/values/strings.xml'): 1,
        ('UnusedResources', 'The resource `R.string.pre_clear_uninstall_verify_truncated_suffix_format` appears to be unused', 'src/main/res/values/strings.xml'): 1,
        ('UseTomlInstead', 'Use the existing version catalog reference (`libs.junit.junit`) instead', 'build.gradle.kts'): 1,
    }),
    "core": Counter({
        ('UseTomlInstead', 'Use the existing version catalog reference (`libs.junit.junit`) instead', 'build.gradle.kts'): 1,
    }),
    "hook": Counter({
        ('ObsoleteLintCustomCheck', 'Lint found an issue registry (`io.github.libxposed.lint.LibXposedIssueRegistry`) which requires a newer API level. That means that the custom lint checks are intended for a newer lint version; please upgrade.', '$GRADLE_USER_HOME/transformed/api-102.0.0/jars/lint.jar'): 1,
        ('UseTomlInstead', 'Use the existing version catalog reference (`libs.junit.junit`) instead', 'build.gradle.kts'): 1,
        ('UseTomlInstead', 'Use version catalog instead', 'build.gradle.kts'): 2,
    }),
}

PINNED_ERRORLINE_HASHES = {
    "app": 'b0aee74d472a2a44345869bc8e7ec885c32690769fb6c17f66e81fd57267e2f8',
    "core": '17580a1f078a23334e1c2dea6c45db318557ec7c3a454102b5cf731ffdb3a9e8',
    "hook": 'ed00e87fd1d68626e9415a14214dd625e5131fd74610de28e89fef0448d20d4f',
}

TRANSFORM_HASH_RE = re.compile(
    r"^\$GRADLE_USER_HOME/caches/transforms-4/[^/]+/transformed/(.+)$"
)

FORBIDDEN_BASELINE_IDS = ("GradleDependency", "AndroidGradlePluginVersion")
VERSION_ISSUE_IDS = ("AndroidGradlePluginVersion", "GradleDependency")
VERSION_IGNORE_PATH = "../gradle/libs.versions.toml"
SEVERITY_PIN_ID = "QueryAllPackagesPermission"
SEVERITY_PIN_VALUE = "warning"
PINNED_LINT_XML_ISSUES = {
    "QueryAllPackagesPermission": 1,
    "AndroidGradlePluginVersion": 1,
    "GradleDependency": 1,
}


def parse_xml(path, label, errors):
    """Parse path, appending a ::error:: reason to errors on failure."""
    if not path.is_file():
        errors.append(f"{label}: missing file {path}")
        return None
    try:
        return ET.parse(path).getroot()
    except ET.ParseError as exc:
        errors.append(f"{label}: unparseable file {path}: {exc}")
        return None
    except OSError as exc:
        errors.append(f"{label}: unreadable file {path}: {exc}")
        return None


def collect_direct_issues(tree_root, expected_root, label, rel, path, errors):
    """Return direct-child <issue> elements, or None on fail-closed errors.

    Validates the root tag exactly and rejects namespaced tags, mirroring
    scripts/check-exported-components.py discipline. Only direct children
    count: an <issue> nested in a wrapper cannot satisfy the pins.
    """
    if not isinstance(tree_root.tag, str):
        errors.append(
            f"{label}: unexpected root tag {tree_root.tag!r}, expected "
            f"'{expected_root}' in {path} ({rel})"
        )
        return None
    if "}" in tree_root.tag:
        errors.append(
            f"{label}: namespaced root tag {tree_root.tag!r} in {path} "
            f"({rel}): expected '{expected_root}'"
        )
        return None
    if tree_root.tag != expected_root:
        errors.append(
            f"{label}: unexpected root tag '{tree_root.tag}', expected "
            f"'{expected_root}' in {path} ({rel})"
        )
        return None
    issues = []
    bad_tag = False
    for el in list(tree_root):
        if not isinstance(el.tag, str):
            continue
        if "}" in el.tag:
            errors.append(
                f"{label}: namespaced tag {el.tag!r} in {path} ({rel}): "
                f"fail closed"
            )
            bad_tag = True
            continue
        if el.tag == "issue":
            issues.append(el)
    if bad_tag:
        return None
    return issues


def normalize_file(raw_file):
    """Normalize a baseline location file for identity comparison.

    Backslash normalization runs BEFORE the transform-hash regex, per the
    pinned contract. line/column/errorLine* are excluded here by design.
    """
    normalized = raw_file.replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    match = TRANSFORM_HASH_RE.match(normalized)
    if match:
        normalized = "$GRADLE_USER_HOME/transformed/" + match.group(1)
    return normalized


def id_counts_from_identities(identities):
    """Derive per-id counts from an identity Counter (single source)."""
    counts = Counter()
    for (issue_id, _message, _file), count in identities.items():
        counts[issue_id] += count
    return counts


def errorline_hash(canonical_lines):
    joined = "\n".join(sorted(canonical_lines))
    return hashlib.sha256(joined.encode("utf-8")).hexdigest()


def collect_baseline_identities(root, module, errors):
    """Collect one baseline's identities + canonical lines (shared path).

    Returns (Counter, canonical_lines), or (None, None) after appending
    fail-closed errors. Used by both check mode and --print-identities so
    recomputed pins match the checker's parsing exactly.
    """
    rel = f"{module}/lint-baseline.xml"
    path = root / rel
    if not path.is_file():
        errors.append(f"{module}: missing baseline file {path} ({rel})")
        return None, None
    tree_root = parse_xml(path, f"{module} baseline", errors)
    if tree_root is None:
        return None, None
    direct_issues = collect_direct_issues(
        tree_root, "issues", f"{module} baseline", rel, path, errors
    )
    if direct_issues is None:
        return None, None
    actual = Counter()
    canonical_lines = []
    bad_identity = False
    for el in direct_issues:
        issue_id = el.get("id")
        if not issue_id:
            errors.append(
                f"{module}: baseline issue without id in {path} ({rel})"
            )
            bad_identity = True
            continue
        message = el.get("message")
        if not message:
            errors.append(
                f"{module}: baseline issue {issue_id!r} without message "
                f"in {path} ({rel})"
            )
            bad_identity = True
            continue
        locations = [child for child in list(el)
                     if child.tag == "location"]
        if len(locations) != 1:
            errors.append(
                f"{module}: baseline issue {issue_id!r} must have "
                f"exactly 1 <location> in {path} ({rel}), found "
                f"{len(locations)}"
            )
            bad_identity = True
            continue
        raw_file = locations[0].get("file")
        if raw_file is None or raw_file == "":
            errors.append(
                f"{module}: baseline issue {issue_id!r} has empty "
                f"location file in {path} ({rel})"
            )
            bad_identity = True
            continue
        normalized_file = normalize_file(raw_file)
        if not normalized_file:
            errors.append(
                f"{module}: baseline issue {issue_id!r} has empty "
                f"location file in {path} ({rel})"
            )
            bad_identity = True
            continue
        identity = (issue_id, message, normalized_file)
        actual[identity] += 1
        canonical_lines.append(
            issue_id + "\0" + message + "\0" + normalized_file + "\0"
            + (el.get("errorLine1") or "").strip()
        )
    if bad_identity:
        return None, None
    return actual, canonical_lines


def append_forbidden_id_errors(module, path, rel, actual_ids, errors):
    """Append an error per forbidden version id present in a baseline."""
    for vid in FORBIDDEN_BASELINE_IDS:
        if actual_ids.get(vid):
            errors.append(
                f"{module}: lint baseline contains forbidden {vid} "
                f"entry (x{actual_ids[vid]}) in {path} ({rel}): version "
                f"notices are path-ignored in app/lint.xml and must "
                f"never be baselined"
            )


def compute_pins_from_root(root, errors):
    """Recompute pins from the baselines under root (print-mode path).

    Builds per-module identity Counters and errorLine hashes exactly as
    check mode does, and refuses forbidden version entries rather than
    printing pins that would legitimize them. Caller must print nothing
    when errors is non-empty.
    """
    identities = {}
    hashes = {}
    for module in ("app", "core", "hook"):
        actual, canonical_lines = collect_baseline_identities(
            root, module, errors
        )
        if actual is None:
            continue
        rel = f"{module}/lint-baseline.xml"
        path = root / rel
        append_forbidden_id_errors(
            module, path, rel, id_counts_from_identities(actual), errors
        )
        identities[module] = actual
        hashes[module] = errorline_hash(canonical_lines)
    return identities, hashes


def print_identities(identities, hashes):
    """Print recomputed pins as Python syntax (reviewed update tool)."""
    print("PINNED_IDENTITIES = {")
    for module in ("app", "core", "hook"):
        print(f'    "{module}": Counter({{')
        for identity, count in sorted(identities[module].items()):
            print(f"        {identity!r}: {count},")
        print("    }),")
    print("}")
    print()
    print("PINNED_ERRORLINE_HASHES = {")
    for module in ("app", "core", "hook"):
        print(f'    "{module}": {hashes[module]!r},')
    print("}")


def check_baselines(root, errors):
    totals = {}
    for module in ("app", "core", "hook"):
        rel = f"{module}/lint-baseline.xml"
        path = root / rel
        expected = Counter(PINNED_IDENTITIES[module])
        expected_ids = id_counts_from_identities(expected)
        exp_total = sum(expected.values())
        actual, canonical_lines = collect_baseline_identities(
            root, module, errors
        )
        if actual is None:
            continue
        totals[module] = sum(actual.values())
        actual_ids = id_counts_from_identities(actual)
        # Explicit forbidden-id check first, so re-adding a version notice
        # is named as such even though the identity diff also fires.
        append_forbidden_id_errors(module, path, rel, actual_ids, errors)
        if actual != expected:
            added = actual - expected
            removed = expected - actual
            added_ids = actual_ids - expected_ids
            removed_ids = expected_ids - actual_ids
            errors.append(
                f"{module} lint baseline mismatch: expected total "
                f"{exp_total}, actual total {sum(actual.values())}; "
                f"expected ids {dict(sorted(expected_ids.items()))}, "
                f"actual ids {dict(sorted(actual_ids.items()))}; "
                f"added ids {dict(sorted(added_ids.items()))}, "
                f"removed ids {dict(sorted(removed_ids.items()))}; "
                f"added identities {dict(sorted(added.items()))}, "
                f"removed identities {dict(sorted(removed.items()))} ({rel})"
            )
        actual_hash = errorline_hash(canonical_lines)
        expected_hash = PINNED_ERRORLINE_HASHES[module]
        if actual_hash != expected_hash:
            errors.append(
                f"{module} lint baseline errorLine1 hash mismatch: "
                f"expected hash {expected_hash} "
                f"(prefix {expected_hash[:12]}), "
                f"actual hash {actual_hash} (prefix {actual_hash[:12]}) ({rel})"
            )
    return totals


def check_app_lint_xml(root, errors):
    rel = "app/lint.xml"
    path = root / rel
    if not path.is_file():
        errors.append(f"app/lint.xml: missing file {path} ({rel})")
        return
    tree_root = parse_xml(path, "app/lint.xml", errors)
    if tree_root is None:
        return
    issues = collect_direct_issues(
        tree_root, "lint", "app/lint.xml", rel, path, errors
    )
    if issues is None:
        return

    actual_lint_ids = Counter(el.get("id") or "<no id>" for el in issues)
    expected_lint_ids = Counter(PINNED_LINT_XML_ISSUES)
    if actual_lint_ids != expected_lint_ids:
        errors.append(
            f"app/lint.xml issue set mismatch: expected ids "
            f"{dict(sorted(expected_lint_ids.items()))}, actual ids "
            f"{dict(sorted(actual_lint_ids.items()))} ({rel})"
        )

    query_matches = [el for el in issues if el.get("id") == SEVERITY_PIN_ID]
    if len(query_matches) == 1:
        query_children = [child for child in list(query_matches[0])
                          if isinstance(child.tag, str)]
        if query_children:
            found_children = [(child.tag, child.get("path"),
                                 child.get("regexp"))
                                for child in query_children]
            errors.append(
                f"app/lint.xml: '{SEVERITY_PIN_ID}' must have NO element "
                f"children, found children {found_children} ({rel})"
            )

    severity_bearing = [(el.get("id") or "<no id>", el.get("severity"))
                          for el in issues if el.get("severity") is not None]
    if len(severity_bearing) != 1:
        errors.append(
            f"app/lint.xml severity pin violated: expected exactly 1 issue "
            f"with a severity attribute ({SEVERITY_PIN_ID} "
            f"severity=\"{SEVERITY_PIN_VALUE}\"), found "
            f"{len(severity_bearing)} {severity_bearing} ({rel})"
        )
    elif severity_bearing[0] != (SEVERITY_PIN_ID, SEVERITY_PIN_VALUE):
        found_id, found_sev = severity_bearing[0]
        errors.append(
            f"app/lint.xml severity pin violated: the sole severity-bearing "
            f"issue must be {SEVERITY_PIN_ID} severity=\"{SEVERITY_PIN_VALUE}\", "
            f"found {found_id} severity=\"{found_sev}\" ({rel})"
        )

    for vid in VERSION_ISSUE_IDS:
        matches = [el for el in issues if el.get("id") == vid]
        if not matches:
            errors.append(
                f"app/lint.xml: missing required issue '{vid}' (the narrow "
                f"path-ignore for version notices must exist) ({rel})"
            )
            continue
        if len(matches) != 1:
            errors.append(
                f"app/lint.xml: expected exactly 1 issue '{vid}', found "
                f"{len(matches)} ({rel})"
            )
            continue
        el = matches[0]
        sev = el.get("severity")
        if sev is not None:
            errors.append(
                f"app/lint.xml: '{vid}' must have NO severity attribute "
                f"(narrow path ignore only, never a severity downgrade), "
                f"found severity=\"{sev}\" ({rel})"
            )
        children = [child for child in list(el)
                    if isinstance(child.tag, str)]
        found_children = [(child.tag, child.get("path"),
                             child.get("regexp")) for child in children]
        if not (
            len(children) == 1
            and children[0].tag == "ignore"
            and children[0].get("path") == VERSION_IGNORE_PATH
            and children[0].get("regexp") is None
        ):
            errors.append(
                f"app/lint.xml: '{vid}' must carry exactly one <ignore "
                f"path=\"{VERSION_IGNORE_PATH}\"/> child with no regexp "
                f"attribute, found children {found_children} ({rel})"
            )


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Ratchet lint baselines so they cannot silently grow "
                    "or swap entries (see docs/LINT_BASELINE.md).",
        allow_abbrev=False,
    )
    parser.add_argument("--root", default=None,
                        help="repo root to check (default: .)")
    parser.add_argument("--print-identities", action="store_true",
                        help="recompute PINNED_IDENTITIES and "
                             "PINNED_ERRORLINE_HASHES from the baselines "
                             "under --root, print as Python syntax "
                             "and exit 0 (reviewed pin-update tool)")
    parser.add_argument("root_pos", nargs="?", default=None,
                        help="repo root as a positional argument "
                             "(alternative to --root)")
    args = parser.parse_args(argv)
    if args.root is not None and args.root_pos is not None \
            and args.root_pos != args.root:
        print(f"::error::conflicting roots: --root '{args.root}' vs "
              f"positional '{args.root_pos}'", file=sys.stderr)
        return 1
    if args.root_pos is not None:
        root_arg = args.root_pos
    elif args.root is not None:
        root_arg = args.root
    else:
        root_arg = "."
    root = Path(root_arg)
    if args.print_identities:
        errors = []
        try:
            identities, hashes = compute_pins_from_root(root, errors)
        except SystemExit:
            raise
        except Exception as exc:  # pragma: no cover - fail closed
            print(f"::error::internal: {type(exc).__name__}: {exc}",
                  file=sys.stderr)
            return 1
        if errors:
            for error in errors:
                print(f"::error::{error}", file=sys.stderr)
            return 1
        print_identities(identities, hashes)
        return 0

    errors = []
    try:
        totals = check_baselines(root, errors)
        check_app_lint_xml(root, errors)
    except SystemExit:
        raise
    except Exception as exc:  # pragma: no cover - fail closed
        print(f"::error::internal: {type(exc).__name__}: {exc}",
              file=sys.stderr)
        return 1

    if errors:
        for error in errors:
            print(f"::error::{error}", file=sys.stderr)
        return 1
    total = sum(sum(d.values()) for d in PINNED_IDENTITIES.values())
    print(
        f"PASS: lint baseline ratchet holds "
        f"(app {totals.get('app', 0)}, core {totals.get('core', 0)}, "
        f"hook {totals.get('hook', 0)}; {total} baselined; "
        f"no version entries; single {SEVERITY_PIN_ID} severity exception)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
