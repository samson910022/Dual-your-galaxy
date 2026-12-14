#!/usr/bin/env bash
# Self-test for scripts/check-lint-baseline.py (no Gradle, no device).
#
# Approach: mutated copies of the REAL baseline/lint.xml files in a temp
# dir, mirroring scripts/check-app-identity.test.sh (which writes a
# throwaway fake repo per arm) and the inline-generated negative case in
# scripts/check-shizuku-provider.test.sh. This keeps the production script
# pin-table-only (no --pin-file CLI for fixture-sized pins) while still
# exercising every fail arm against the real pinned counts: an extra
# entry, a same-total id swap, a re-added version entry, an added severity
# downgrade, a missing baseline file, an extra ignore, a new ignore-only
# issue, a removed version issue, a changed ignore path, a removed
# severity pin, a shrinking baseline, a same-id message replacement, a
# same-id file replacement, a same-identity errorLine1 replacement (hash
# layer), plus pass arms for pure line/column drift and for a pure
# transform-hash segment change, plus four print-mode checks
# (--print-identities recomputes pins from --root, abbreviation and
# conflicting-root rejection).
#
# Each arm pins BOTH the expected exit code and the ::error:: reason, so a
# drifted checker cannot pass by accident. Mirrors
# scripts/check-app-identity.test.sh: set -u (not -e) because both pass and
# non-zero exits are asserted.
set -u

cd "$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
CHECKER="scripts/check-lint-baseline.py"

if [ ! -f "$CHECKER" ]; then
  echo "::error::checker missing: $CHECKER" >&2
  exit 1
fi

SUITE_TMP="$(mktemp -d "${TMPDIR:-/tmp}/check-lint-baseline-test.XXXXXX")" || {
  echo "::error::mktemp -d failed" >&2
  exit 1
}
trap 'rm -rf "$SUITE_TMP"' EXIT

make_copy() {
  dest="$1"
  mkdir -p "$dest/app" "$dest/core" "$dest/hook" || exit 1
  cp app/lint-baseline.xml "$dest/app/lint-baseline.xml" || exit 1
  cp app/lint.xml "$dest/app/lint.xml" || exit 1
  cp core/lint-baseline.xml "$dest/core/lint-baseline.xml" || exit 1
  cp hook/lint-baseline.xml "$dest/hook/lint-baseline.xml" || exit 1
}

add_issue() {
  ADD_FILE="$1" ADD_ID="$2" ADD_MSG="$3" \
  ADD_LOC_FILE="${4:-src/main/res/values/strings.xml}" \
  ADD_ERRORLINE1="${5:-    ratchet self-test extra entry}" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
tree = ET.parse(os.environ["ADD_FILE"])
el = ET.SubElement(tree.getroot(), "issue")
el.set("id", os.environ["ADD_ID"])
el.set("message", os.environ["ADD_MSG"])
if os.environ["ADD_ERRORLINE1"]:
    el.set("errorLine1", os.environ["ADD_ERRORLINE1"])
loc = ET.SubElement(el, "location")
loc.set("file", os.environ["ADD_LOC_FILE"])
loc.set("line", "1")
loc.set("column", "1")
tree.write(os.environ["ADD_FILE"], encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation add_issue failed for $1" >&2
    exit 1
  fi
}

swap_first_id() {
  SWAP_FILE="$1" SWAP_FROM="$2" SWAP_TO="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["SWAP_FILE"]
tree = ET.parse(path)
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["SWAP_FROM"]:
        el.set("id", os.environ["SWAP_TO"])
        break
else:
    sys.exit("no issue with id " + os.environ["SWAP_FROM"] + " in " + path)
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation swap_first_id failed for $1" >&2
    exit 1
  fi
}

set_issue_severity() {
  SEV_FILE="$1" SEV_ID="$2" SEV_VAL="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["SEV_FILE"]
tree = ET.parse(path)
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["SEV_ID"]:
        el.set("severity", os.environ["SEV_VAL"])
        break
else:
    sys.exit("no issue with id " + os.environ["SEV_ID"] + " in " + path)
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation set_issue_severity failed for $1" >&2
    exit 1
  fi
}

add_ignore_to_issue() {
  ADDIGN_FILE="$1" ADDIGN_ID="$2" ADDIGN_PATH="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["ADDIGN_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["ADDIGN_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["ADDIGN_ID"] + " in " + path)
child = ET.SubElement(target, "ignore")
child.set("path", os.environ["ADDIGN_PATH"])
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation add_ignore_to_issue failed for $1" >&2
    exit 1
  fi
}

append_issue_with_ignore() {
  APPISSUE_FILE="$1" APPISSUE_ID="$2" APPISSUE_PATH="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["APPISSUE_FILE"]
tree = ET.parse(path)
root = tree.getroot()
if root.tag != "lint":
    sys.exit("unexpected root tag " + repr(root.tag) + " in " + path)
el = ET.SubElement(root, "issue")
el.set("id", os.environ["APPISSUE_ID"])
child = ET.SubElement(el, "ignore")
child.set("path", os.environ["APPISSUE_PATH"])
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation append_issue_with_ignore failed for $1" >&2
    exit 1
  fi
}

remove_issue() {
  REMIS_FILE="$1" REMIS_ID="$2" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["REMIS_FILE"]
tree = ET.parse(path)
root = tree.getroot()
target = None
for el in list(root):
    if el.tag == "issue" and el.get("id") == os.environ["REMIS_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["REMIS_ID"] + " in " + path)
root.remove(target)
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation remove_issue failed for $1" >&2
    exit 1
  fi
}

change_ignore_path() {
  CHGIGN_FILE="$1" CHGIGN_ID="$2" CHGIGN_PATH="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["CHGIGN_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["CHGIGN_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["CHGIGN_ID"] + " in " + path)
child = None
for c in list(target):
    if c.tag == "ignore":
        child = c
        break
if child is None:
    sys.exit("no ignore child on issue " + os.environ["CHGIGN_ID"] + " in " + path)
child.set("path", os.environ["CHGIGN_PATH"])
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation change_ignore_path failed for $1" >&2
    exit 1
  fi
}

remove_issue_attr() {
  REMATTR_FILE="$1" REMATTR_ID="$2" REMATTR_ATTR="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["REMATTR_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["REMATTR_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["REMATTR_ID"] + " in " + path)
attr = os.environ["REMATTR_ATTR"]
if attr not in target.attrib:
    sys.exit("issue " + os.environ["REMATTR_ID"] + " has no attribute " + attr + " in " + path)
del target.attrib[attr]
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation remove_issue_attr failed for $1" >&2
    exit 1
  fi
}

remove_first_issue() {
  REMFIRST_FILE="$1" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["REMFIRST_FILE"]
tree = ET.parse(path)
root = tree.getroot()
target = None
for el in list(root):
    if el.tag == "issue":
        target = el
        break
if target is None:
    sys.exit("no issue element in " + path)
root.remove(target)
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation remove_first_issue failed for $1" >&2
    exit 1
  fi
}

change_issue_message() {
  MSG_FILE="$1" MSG_ID="$2" MSG_FROM="$3" MSG_TO="$4" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["MSG_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["MSG_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["MSG_ID"] + " in " + path)
message = target.get("message")
if message is None or os.environ["MSG_FROM"] not in message:
    sys.exit("issue " + os.environ["MSG_ID"] + " message lacks " + os.environ["MSG_FROM"] + " in " + path)
target.set("message", message.replace(os.environ["MSG_FROM"], os.environ["MSG_TO"], 1))
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation change_issue_message failed for $1" >&2
    exit 1
  fi
}

change_issue_file() {
  CHFILE_FILE="$1" CHFILE_ID="$2" CHFILE_FROM="$3" CHFILE_TO="$4" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["CHFILE_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["CHFILE_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["CHFILE_ID"] + " in " + path)
locations = [c for c in list(target) if c.tag == "location"]
if len(locations) != 1:
    sys.exit("issue " + os.environ["CHFILE_ID"] + " has " + str(len(locations)) + " locations in " + path)
if locations[0].get("file") != os.environ["CHFILE_FROM"]:
    sys.exit("issue " + os.environ["CHFILE_ID"] + " file " + repr(locations[0].get("file")) + " != " + repr(os.environ["CHFILE_FROM"]) + " in " + path)
locations[0].set("file", os.environ["CHFILE_TO"])
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation change_issue_file failed for $1" >&2
    exit 1
  fi
}

change_first_errorline1() {
  ERRLINE_FILE="$1" ERRLINE_ID="$2" ERRLINE_NEW="$3" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["ERRLINE_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["ERRLINE_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["ERRLINE_ID"] + " in " + path)
current = target.get("errorLine1")
if current is None:
    sys.exit("issue " + os.environ["ERRLINE_ID"] + " has no errorLine1 in " + path)
if current.strip() == os.environ["ERRLINE_NEW"].strip():
    sys.exit("issue " + os.environ["ERRLINE_ID"] + " errorLine1 already equals replacement in " + path)
target.set("errorLine1", os.environ["ERRLINE_NEW"])
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation change_first_errorline1 failed for $1" >&2
    exit 1
  fi
}

drift_line_column() {
  DRIFTLC_FILE="$1" python3 - <<'PY'
import os, sys, xml.etree.ElementTree as ET
path = os.environ["DRIFTLC_FILE"]
tree = ET.parse(path)
changed = 0
for el in tree.getroot().iter("issue"):
    for loc in list(el):
        if loc.tag != "location":
            continue
        for attr in ("line", "column"):
            value = loc.get(attr)
            if value is None:
                continue
            try:
                loc.set(attr, str(int(value) + 999))
            except ValueError:
                sys.exit("non-integer " + attr + "=" + repr(value) + " in " + path)
            changed += 1
if changed == 0:
    sys.exit("no line/column attributes to drift in " + path)
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation drift_line_column failed for $1" >&2
    exit 1
  fi
}

drift_transform_hash() {
  DRIFTTR_FILE="$1" DRIFTTR_ID="$2" python3 - <<'PY'
import os, re, sys, xml.etree.ElementTree as ET
path = os.environ["DRIFTTR_FILE"]
tree = ET.parse(path)
target = None
for el in tree.getroot().iter("issue"):
    if el.get("id") == os.environ["DRIFTTR_ID"]:
        target = el
        break
if target is None:
    sys.exit("no issue with id " + os.environ["DRIFTTR_ID"] + " in " + path)
locations = [c for c in list(target) if c.tag == "location"]
if len(locations) != 1:
    sys.exit("issue " + os.environ["DRIFTTR_ID"] + " has " + str(len(locations)) + " locations in " + path)
raw = locations[0].get("file") or ""
match = re.match(r"^(\$GRADLE_USER_HOME/caches/transforms-4/)[^/]+(/transformed/.+)$", raw)
if not match:
    sys.exit("issue " + os.environ["DRIFTTR_ID"] + " file lacks transform-hash segment: " + repr(raw) + " in " + path)
new_file = match.group(1) + "00000000000000000000000000000000" + match.group(2)
if new_file == raw:
    sys.exit("transform-hash drift did not change file in " + path)
locations[0].set("file", new_file)
tree.write(path, encoding="utf-8", xml_declaration=True)
PY
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "::error::mutation drift_transform_hash failed for $1" >&2
    exit 1
  fi
}

total=0
matched=0
mismatched=0

run_arm() {
  name="$1"; repo="$2"; expected_rc="$3"; reason="$4"; reason2="${5:-}"
  output="$(python3 "$CHECKER" --root "$repo" 2>&1)"
  rc=$?
  good=true
  [ "$rc" -eq "$expected_rc" ] || good=false
  printf '%s\n' "$output" | grep -qF -- "$reason" || good=false
  if [ -n "$reason2" ]; then
    printf '%s\n' "$output" | grep -qF -- "$reason2" || good=false
  fi
  total=$((total + 1))
  if [ "$good" = true ]; then
    matched=$((matched + 1))
    printf 'PASS arm %s (expected exit %d, got %d; reason pinned)\n' "$name" "$expected_rc" "$rc"
  else
    mismatched=$((mismatched + 1))
    printf '::error::FAIL arm %s (expected exit %d + reason %q, got exit %d)\n' \
      "$name" "$expected_rc" "$reason" "$rc"
    printf '%s\n' "$output" | sed 's/^/     /'
  fi
}

# 1. PASS: the real repo root satisfies the pinned ratchet.
run_arm "pass-real-repo" "." 0 "PASS: lint baseline ratchet holds"

# 2. FAIL: count growth (one extra UnusedResources entry -> 51 in app).
r="$SUITE_TMP/fail-count-growth"
make_copy "$r"
add_issue "$r/app/lint-baseline.xml" "UnusedResources" "ratchet self-test extra entry" "src/main/res/values/strings.xml" "    ratchet self-test extra entry"
run_arm "fail-count-growth" "$r" 1 "app lint baseline mismatch" "added ids {'UnusedResources': 1}"

# 3. FAIL: id swap at the same total (TypographyDashes -> TypographyOther).
r="$SUITE_TMP/fail-id-swap"
make_copy "$r"
swap_first_id "$r/app/lint-baseline.xml" "TypographyDashes" "TypographyOther"
run_arm "fail-id-swap" "$r" 1 "app lint baseline mismatch" "added ids {'TypographyOther': 1}, removed ids {'TypographyDashes': 1}"

# 4. FAIL: a version notice re-enters the baseline.
r="$SUITE_TMP/fail-version-entry"
make_copy "$r"
add_issue "$r/app/lint-baseline.xml" "GradleDependency" "ratchet self-test version entry is available: 9.9.9" "build.gradle.kts" "    ratchet self-test version entry"
run_arm "fail-version-entry" "$r" 1 "contains forbidden GradleDependency entry" "must never be baselined"

# 5. FAIL: an extra severity downgrade appears in app/lint.xml.
r="$SUITE_TMP/fail-severity-override"
make_copy "$r"
set_issue_severity "$r/app/lint.xml" "GradleDependency" "ignore"
run_arm "fail-severity-override" "$r" 1 "'GradleDependency' must have NO severity attribute" "expected exactly 1 issue with a severity attribute"

# 6. FAIL: a baseline file is missing entirely.
r="$SUITE_TMP/fail-missing-file"
make_copy "$r"
rm "$r/core/lint-baseline.xml" || exit 1
run_arm "fail-missing-file" "$r" 1 "core: missing baseline file" "core/lint-baseline.xml"

# 7. FAIL: an extra broad ignore beside the correct version path ignore.
r="$SUITE_TMP/fail-extra-ignore"
make_copy "$r"
add_ignore_to_issue "$r/app/lint.xml" "GradleDependency" "**"
run_arm "fail-extra-ignore" "$r" 1 "must carry exactly one <ignore" "'**'"

# 8. FAIL: a new ignore-only issue expands the lint.xml issue set.
r="$SUITE_TMP/fail-new-ignore-issue"
make_copy "$r"
append_issue_with_ignore "$r/app/lint.xml" "all" "**"
run_arm "fail-new-ignore-issue" "$r" 1 "app/lint.xml issue set mismatch" "'all': 1"

# 9. FAIL: a required version issue is removed from app/lint.xml.
r="$SUITE_TMP/fail-version-removed"
make_copy "$r"
remove_issue "$r/app/lint.xml" "GradleDependency"
run_arm "fail-version-removed" "$r" 1 "missing required issue 'GradleDependency'" "app/lint.xml issue set mismatch"

# 10. FAIL: a version ignore path drifts from the pinned catalog path.
r="$SUITE_TMP/fail-ignore-path-changed"
make_copy "$r"
change_ignore_path "$r/app/lint.xml" "GradleDependency" "../gradle/other.toml"
run_arm "fail-ignore-path-changed" "$r" 1 "must carry exactly one <ignore" "../gradle/other.toml"

# 11. FAIL: the sole severity pin is removed from QueryAllPackagesPermission.
r="$SUITE_TMP/fail-query-severity-removed"
make_copy "$r"
remove_issue_attr "$r/app/lint.xml" "QueryAllPackagesPermission" "severity"
run_arm "fail-query-severity-removed" "$r" 1 "app/lint.xml severity pin violated" "expected exactly 1 issue with a severity attribute"

# 12. FAIL: the app baseline shrinks by one entry (50 -> 49).
r="$SUITE_TMP/fail-shrink"
make_copy "$r"
remove_first_issue "$r/app/lint-baseline.xml"
run_arm "fail-shrink" "$r" 1 "app lint baseline mismatch" "actual total 49"

# 13. FAIL: same-id message replacement (sole UnusedResources, new R.string).
r="$SUITE_TMP/fail-same-id-message-replace"
make_copy "$r"
change_issue_message "$r/app/lint-baseline.xml" "UnusedResources" "pre_clear_uninstall_verify_truncated_suffix_format" "ratchet_self_test_replaced_format"
run_arm "fail-same-id-message-replace" "$r" 1 "app lint baseline mismatch" "ratchet_self_test_replaced_format"

# 14. FAIL: same-id file replacement (sole UnusedResources location file).
r="$SUITE_TMP/fail-same-id-file-replace"
make_copy "$r"
change_issue_file "$r/app/lint-baseline.xml" "UnusedResources" "src/main/res/values/strings.xml" "src/main/res/values-en/strings.xml"
run_arm "fail-same-id-file-replace" "$r" 1 "app lint baseline mismatch" "('UnusedResources', 'The resource \`R.string.pre_clear_uninstall_verify_truncated_suffix_format\` appears to be unused', 'src/main/res/values-en/strings.xml'): 1"

# 15. FAIL: same-identity errorLine1 replacement (one TypographyDashes entry).
r="$SUITE_TMP/fail-same-id-errorline-replace"
make_copy "$r"
change_first_errorline1 "$r/app/lint-baseline.xml" "TypographyDashes" "    ratchet self-test replaced error line"
run_arm "fail-same-id-errorline-replace" "$r" 1 "app lint baseline errorLine1 hash mismatch" "(prefix 1d459bb833ab)"

# 16. PASS: pure line/column drift is not pinned (all line/column +999).
# core is now empty (0 entries) and hook's sole entry carries no
# line/column, so drift those baselines only where such attributes exist;
# the fail-closed helper stays unchanged for files that do have them.
r="$SUITE_TMP/pass-line-drift"
make_copy "$r"
drift_line_column "$r/app/lint-baseline.xml"
if grep -q 'line=' "$r/core/lint-baseline.xml"; then
  drift_line_column "$r/core/lint-baseline.xml"
fi
if grep -q 'line=' "$r/hook/lint-baseline.xml"; then
  drift_line_column "$r/hook/lint-baseline.xml"
fi
run_arm "pass-line-drift" "$r" 0 "PASS: lint baseline ratchet holds" "(app 50, core 0, hook 1"

# 17. PASS: pure transform-hash segment drift is normalized away.
r="$SUITE_TMP/pass-transform-hash-drift"
make_copy "$r"
drift_transform_hash "$r/app/lint-baseline.xml" "ObsoleteLintCustomCheck"
drift_transform_hash "$r/hook/lint-baseline.xml" "ObsoleteLintCustomCheck"
run_arm "pass-transform-hash-drift" "$r" 0 "PASS: lint baseline ratchet holds" "(app 50, core 0, hook 1"

# Print-mode checks: --print-identities recomputes pins from --root.
print_total=0
print_matched=0
print_mismatched=0

# P1. PASS: print-identities on the real root exits 0 and prints both pins.
print_total=$((print_total + 1))
output="$(python3 "$CHECKER" --print-identities --root . 2>&1)"
rc=$?
good=true
[ "$rc" -eq 0 ] || good=false
printf '%s\n' "$output" | grep -qF -- "PINNED_IDENTITIES" || good=false
printf '%s\n' "$output" | grep -qF -- "PINNED_ERRORLINE_HASHES" || good=false
if [ "$good" = true ]; then
  print_matched=$((print_matched + 1))
  printf 'PASS print-check print-identities-real-root (expected exit 0, got %d; both pin names printed)\n' "$rc"
else
  print_mismatched=$((print_mismatched + 1))
  printf '::error::FAIL print-check print-identities-real-root (expected exit 0 + PINNED_IDENTITIES/PINNED_ERRORLINE_HASHES, got exit %d)\n' "$rc"
  printf '%s\n' "$output" | sed 's/^/     /'
fi

# P2. PASS: print-identities on a mutated-message copy prints the mutated
# text, proving pins are recomputed from the files under --root.
r="$SUITE_TMP/print-identities-mutated-message"
make_copy "$r"
change_issue_message "$r/app/lint-baseline.xml" "UnusedResources" "pre_clear_uninstall_verify_truncated_suffix_format" "ratchet_print_recomputed_format"
print_total=$((print_total + 1))
output="$(python3 "$CHECKER" --print-identities --root "$r" 2>&1)"
rc=$?
good=true
[ "$rc" -eq 0 ] || good=false
printf '%s\n' "$output" | grep -qF -- "PINNED_IDENTITIES =" || good=false
printf '%s\n' "$output" | grep -qF -- "ratchet_print_recomputed_format" || good=false
if [ "$good" = true ]; then
  print_matched=$((print_matched + 1))
  printf 'PASS print-check print-identities-mutated-message (expected exit 0, got %d; mutated message recomputed)\n' "$rc"
else
  print_mismatched=$((print_mismatched + 1))
  printf '::error::FAIL print-check print-identities-mutated-message (expected exit 0 + ratchet_print_recomputed_format, got exit %d)\n' "$rc"
  printf '%s\n' "$output" | sed 's/^/     /'
fi

# P3. FAIL (argparse): abbreviated --print must not trigger print mode.
print_total=$((print_total + 1))
output="$(python3 "$CHECKER" --print --root . 2>&1)"
rc=$?
good=true
[ "$rc" -ne 0 ] || good=false
printf '%s\n' "$output" | grep -qF -- "unrecognized arguments" || good=false
if printf '%s\n' "$output" | grep -qF -- "PASS: lint baseline ratchet holds"; then
  good=false
fi
if [ "$good" = true ]; then
  print_matched=$((print_matched + 1))
  printf 'PASS print-check abbreviated-print-rejected (expected non-zero exit, got %d; argparse error, no PASS line)\n' "$rc"
else
  print_mismatched=$((print_mismatched + 1))
  printf '::error::FAIL print-check abbreviated-print-rejected (expected non-zero exit + unrecognized arguments + no PASS line, got exit %d)\n' "$rc"
  printf '%s\n' "$output" | sed 's/^/     /'
fi

# P4. FAIL: conflicting --root/positional roots rejected in print mode too.
print_total=$((print_total + 1))
output="$(python3 "$CHECKER" --print-identities --root . "$SUITE_TMP/pass-transform-hash-drift" 2>&1)"
rc=$?
good=true
[ "$rc" -ne 0 ] || good=false
printf '%s\n' "$output" | grep -qF -- "conflicting roots" || good=false
if printf '%s\n' "$output" | grep -qF -- "PINNED_IDENTITIES ="; then
  good=false
fi
if [ "$good" = true ]; then
  print_matched=$((print_matched + 1))
  printf 'PASS print-check print-identities-conflicting-roots (expected non-zero exit, got %d; conflicting roots, no pins printed)\n' "$rc"
else
  print_mismatched=$((print_mismatched + 1))
  printf '::error::FAIL print-check print-identities-conflicting-roots (expected non-zero exit + conflicting roots + no pins, got exit %d)\n' "$rc"
  printf '%s\n' "$output" | sed 's/^/     /'
fi

echo "----"
total_checks=$((total + print_total))
matched_checks=$((matched + print_matched))
mismatched_checks=$((mismatched + print_mismatched))
printf 'summary: %d arms + %d print checks = %d checks, %d as expected, %d mismatched\n' \
  "$total" "$print_total" "$total_checks" "$matched_checks" "$mismatched_checks"
if [ "$mismatched_checks" -ne 0 ]; then
  exit 1
fi
exit 0
