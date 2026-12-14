#!/usr/bin/env python3
# Lint-baseline ratchet: fail closed if a baselined finding silently grows,
# swaps id, re-enters as a version notice, or gains a severity downgrade.
#
# Usage:
#   python3 scripts/check-lint-baseline.py [--root DIR] [DIR]
# (--root defaults to "."; a bare positional DIR is also accepted, mirroring
# the [repo-root] positional style of scripts/check-app-identity.sh.)
#
# Exit 0 prints one "PASS: lint baseline ratchet holds ..." line. Exit 1
# prints one "::error::<reason>" line per failed assertion to stderr.
# Missing or unparseable files always fail loudly, never pass silently.
#
# What this gate pins (see docs/LINT_BASELINE.md for the governance rules):
#   * the exact per-module issue-id multiset (total AND per-id counts) of
#     app/lint-baseline.xml, core/lint-baseline.xml and hook/lint-baseline.xml
#     -- catches both count growth and same-total id swaps;
#   * NO GradleDependency / AndroidGradlePluginVersion entries in any
#     baseline (those 36 version notices are path-ignored in app/lint.xml,
#     never baselined);
#   * app/lint.xml carries exactly one severity attribute, on
#     QueryAllPackagesPermission with severity="warning" and no element
#     children, and the two version checks exist with NO severity
#     attribute and exactly one <ignore path="../gradle/libs.versions.toml"/>
#     child (no regexp attribute) each; exact lint.xml issue set
#     {QueryAllPackagesPermission: 1, AndroidGradlePluginVersion: 1,
#     GradleDependency: 1}.
#
# What this gate CANNOT do: it is a ratchet, not a fix. It pins issue ids
# only -- it does not check baseline messages/locations, does not run lint,
# and passing it does NOT mean any baselined entry was fixed. Entries still
# freeze unfixed pre-existing findings (docs/LINT_BASELINE.md).
#
# Only the Python standard library is used (xml.etree.ElementTree).
import argparse
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

# ---------------------------------------------------------------------------
# PINNED BASELINES -- the exact per-module issue-id multisets this ratchet
# allows. UPDATE RULE: change these numbers only in a reviewed PR that also
# updates the counts in docs/LINT_BASELINE.md (56 baselined + 36
# path-ignored). Never regenerate baselines to satisfy this script without
# review; never add GradleDependency/AndroidGradlePluginVersion here.
# Verified against the real files: app 51, core 1, hook 4 (56 total).
# ---------------------------------------------------------------------------
PINNED_BASELINES = {
    "app": {
        "TypographyDashes": 24,
        "PluralsCandidate": 15,
        "IconLauncherShape": 4,
        "TypographyOther": 3,
        "UseTomlInstead": 1,
        "UnusedResources": 1,
        "QueryAllPackagesPermission": 1,
        "ObsoleteSdkInt": 1,
        "ObsoleteLintCustomCheck": 1,
    },
    "core": {
        "UseTomlInstead": 1,
    },
    "hook": {
        "ObsoleteLintCustomCheck": 1,
        "UseTomlInstead": 3,
    },
}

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


def check_baselines(root, errors):
    totals = {}
    for module in ("app", "core", "hook"):
        rel = f"{module}/lint-baseline.xml"
        path = root / rel
        expected = Counter(PINNED_BASELINES[module])
        exp_total = sum(expected.values())
        if not path.is_file():
            errors.append(f"{module}: missing baseline file {path} ({rel})")
            continue
        tree_root = parse_xml(path, f"{module} baseline", errors)
        if tree_root is None:
            continue
        direct_issues = collect_direct_issues(
            tree_root, "issues", f"{module} baseline", rel, path, errors
        )
        if direct_issues is None:
            continue
        actual = Counter()
        bad_id = False
        for el in direct_issues:
            issue_id = el.get("id")
            if not issue_id:
                errors.append(
                    f"{module}: baseline issue without id in {path} ({rel})"
                )
                bad_id = True
                continue
            actual[issue_id] += 1
        if bad_id:
            continue
        totals[module] = sum(actual.values())
        # Explicit forbidden-id check first, so re-adding a version notice
        # is named as such even though the multiset diff also fires.
        for vid in FORBIDDEN_BASELINE_IDS:
            if actual.get(vid):
                errors.append(
                    f"{module}: lint baseline contains forbidden {vid} "
                    f"entry (x{actual[vid]}) in {path} ({rel}): version "
                    f"notices are path-ignored in app/lint.xml and must "
                    f"never be baselined"
                )
        if actual != expected:
            added = actual - expected
            removed = expected - actual
            errors.append(
                f"{module} lint baseline mismatch: expected total "
                f"{exp_total}, actual total {sum(actual.values())}; "
                f"expected ids {dict(sorted(expected.items()))}, "
                f"actual ids {dict(sorted(actual.items()))}; "
                f"added {dict(sorted(added.items()))}, "
                f"removed {dict(sorted(removed.items()))} ({rel})"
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
    )
    parser.add_argument("--root", default=None,
                        help="repo root to check (default: .)")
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
    total = sum(sum(d.values()) for d in PINNED_BASELINES.values())
    print(
        f"PASS: lint baseline ratchet holds "
        f"(app {totals.get('app', 0)}, core {totals.get('core', 0)}, "
        f"hook {totals.get('hook', 0)}; {total} baselined; "
        f"no version entries; single {SEVERITY_PIN_ID} severity exception)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
