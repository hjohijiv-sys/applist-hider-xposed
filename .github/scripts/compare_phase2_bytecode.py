#!/usr/bin/env python3
"""Semantic bytecode comparison for AppList Hider refactor phases 2 and 3."""
import re
import sys
from pathlib import Path

MOVED = {
    "firstStringArg": "ArgExtractors",
    "firstIntArg": "ArgExtractors",
    "lastIntArg": "ArgExtractors",
    "secondIntArg": "ArgExtractors",
    "processNameIs": "ProcessNames",
    "processName": "ProcessNames",
    "resolveIsolatedOwnerUid": "ProcessNames",
    "extractUid": "UidResolution",
    "getInfoUid": "UidResolution",
    "extractUidField": "UidResolution",
    "isPackageNotFoundException": "UidResolution",
    "resolvePackageUid": "UidResolution",
    "resolvePackagesForUid": "UidResolution",
    "isCallerExemptByUid": "CallerExemptions",
    "isVisibilityDiagnosticBypassEnabled": "CallerExemptions",
    "isSystemUiCaller": "CallerExemptions",
    "isSelfCallerForPackage": "CallerExemptions",
    "isExclusiveSharedUidProcess": "CallerExemptions",
    "getActivityManagerService": "CallerExemptions",
    "hookAppHibernationService": "AppHibernationHook",
}
ACCESS_RELAXED = {"getPackageManagerService", "logIsolatedResolveErrorOnce", "getSystemContext", "runAppHibernationFailClosedSelfTestIfRequested"} | set(MOVED)
EXPECTED_ADDED = {
    "com.personal.applisthider.ArgExtractors",
    "com.personal.applisthider.ProcessNames",
    "com.personal.applisthider.UidResolution",
    "com.personal.applisthider.CallerExemptions",
    "com.personal.applisthider.AppHibernationHook",
}


def parse_dump(path):
    chunks = re.split(r"(?m)^===== (.+?) =====\n", Path(path).read_text())
    classes = {}
    for index in range(1, len(chunks), 2):
        class_name = chunks[index]
        lines = chunks[index + 1].splitlines()
        fields, methods = [], {}
        current, body, in_methods = None, [], False

        def save_method():
            if current is not None:
                methods[current] = "\n".join(body)

        for line in lines:
            is_method = bool(
                not re.match(r"^\s*\d+:", line)
                and (
                    re.match(r"^\s{2,}.*\([^;]*\);\s*$", line)
                    or re.match(r"^\s{2,}static \{\};\s*$", line)
                )
            )
            if is_method:
                save_method()
                current, body, in_methods = line.strip(), [line], True
            elif in_methods:
                body.append(line)
            elif (line.strip()
                  and not line.strip().startswith("Compiled from")
                  and not re.match(r"^(?:public |protected |private |abstract |final )*(?:class|interface|enum) ", line.strip())):
                fields.append(normalize_field(line.strip()))
        save_method()
        classes[class_name] = {"fields": fields, "methods": methods}
    return classes


ACCESS_RELAXED_FIELDS = {
    "TAG", "PER_USER_RANGE", "SYSTEM_APP_ID", "ISOLATED_APP_ID_MIN",
    "ISOLATED_APP_ID_MAX", "SETTINGS_PACKAGE", "SYSTEMUI_PACKAGE",
    "APP_HIBERNATION_FAIL_CLOSED_TEST_MARKER", "appHibernationFailClosedTestRunning",
    "activityManagerService", "systemContext",
    "loggedSystemUiIdentityError", "loggedUidPackageResolveError",
}


def normalize_field(line):
    name_match = re.search(r"\b([A-Za-z_$][\w$]*)\s*(?:=.*)?;$", line)
    if name_match and name_match.group(1) in ACCESS_RELAXED_FIELDS:
        return line.replace("private static", "static", 1)
    return line


def method_name(signature):
    match = re.search(r"([\w$]+)\s*\(", signature)
    return match.group(1) if match else signature


def replace_class_names_once(value):
    replacements = {}
    for current_name, baseline_name in class_renames.items():
        replacements[current_name] = baseline_name
        replacements[current_name.replace(".", "/")] = baseline_name.replace(".", "/")
    pattern = re.compile("|".join(
        re.escape(name) for name in sorted(replacements, key=len, reverse=True)
    ))
    return pattern.sub(lambda match: replacements[match.group(0)], value)


def normalized_signature(signature, apply_class_renames=False):
    if apply_class_renames:
        signature = replace_class_names_once(signature)
    if method_name(signature) in ACCESS_RELAXED:
        return signature.replace("private static", "static", 1)
    return signature


def normalized_instructions(method_body, local_slot_delta=0, normalize_hibernation_constructor=False, apply_class_renames=False):
    raw, offsets = [], []
    exception_rows = []
    in_exception_table = False

    for line in method_body.splitlines():
        if "Exception table:" in line:
            in_exception_table = True
            continue
        match = re.match(r"^\s*(\d+):\s+([a-z][a-z0-9_]*)\s*(.*?)\s*$", line)
        if match:
            in_exception_table = False
            offsets.append(int(match.group(1)))
            raw.append([match.group(2), match.group(3)])
            continue
        if in_exception_table:
            row = re.match(r"^\s*(\d+)\s+(\d+)\s+(\d+)\s+(.*)$", line)
            if row:
                exception_rows.append((int(row.group(1)), int(row.group(2)), int(row.group(3)), row.group(4).strip()))

    normalized_offset_to_index = {}
    normalized = []
    for offset, (opcode, operand) in zip(offsets, raw):
        normalized_offset_to_index[offset] = len(normalized)
        if opcode == "ldc_w":
            opcode = "ldc"
        # javac selects compact local-variable opcodes (aload_0..aload_3)
        # differently after removing the instance receiver. Canonicalize
        # compact and indexed forms before comparing their slot identities.
        compact = re.fullmatch(r"(aload|astore|iload|istore|lload|lstore|fload|fstore|dload|dstore)_(\d+)", opcode)
        if compact:
            opcode, operand = compact.group(1), compact.group(2)
        if opcode in {"aload", "astore", "iload", "istore", "lload", "lstore", "fload", "fstore", "dload", "dstore", "ret"} and operand.isdigit():
            operand = str(int(operand) + local_slot_delta)
        elif opcode == "iinc":
            parts = operand.split(",")
            if len(parts) == 2 and parts[0].strip().isdigit():
                operand = str(int(parts[0].strip()) + local_slot_delta) + "," + parts[1].strip()
        operand = re.sub(r"#\d+\s*", "", operand)
        for helper in set(MOVED) | ACCESS_RELAXED:
            operand = re.sub(
                r"(?:com/personal/applisthider/(?:HiderModule|AppHibernationHook|ArgExtractors|ProcessNames|UidResolution|CallerExemptions)\.)?"
                + re.escape(helper) + r"(?=:)",
                "EXTRACTED." + helper,
                operand,
            )
        for field in ACCESS_RELAXED_FIELDS:
            operand = re.sub(
                r"com/personal/applisthider/HiderModule\." + re.escape(field) + r"(?=:)",
                field,
                operand,
            )
        if apply_class_renames:
            operand = replace_class_names_once(operand)
        if opcode == "invokevirtual" and "EXTRACTED.hookAppHibernationService:" in operand:
            # The extracted hook became static, so its former receiver load
            # (HiderModule.this) is no longer part of the call. Remove only
            # that receiver; keep the argument loads and call position intact.
            # This method has two explicit arguments; the receiver is the
            # third stack-load immediately before the invocation.
            if len(normalized) >= 3 and normalized[-3] == ("aload", "0"):
                normalized.pop(-3)
            else:
                fail("expected instance receiver before extracted AppHibernation hook call")
            opcode = "invokestatic"
        if (normalize_hibernation_constructor and opcode == "invokespecial"
                and 'HiderModule$12."<init>":' in operand
                and "(Lcom/personal/applisthider/HiderModule;Ljava/util/Set;)V" in operand):
            # The original anonymous class captured HiderModule.this as its
            # synthetic first constructor argument. After extraction it is a
            # top-level nested class and captures only the Set argument.
            # Remove precisely that synthetic outer-instance load/parameter.
            if len(normalized) < 2 or normalized[-2] != ("aload", "0") or normalized[-1] != ("aload", "2"):
                fail("unexpected captured-outer constructor argument sequence")
            normalized.pop(-2)
            operand = operand.replace(
                "(Lcom/personal/applisthider/HiderModule;Ljava/util/Set;)V",
                "(Ljava/util/Set;)V",
            )
        normalized.append((opcode, operand.strip()))

    # Resolve branches and exception ranges against normalized instruction
    # positions. This accounts for the one synthetic outer-instance load
    # removed when comparing the extracted anonymous-class constructor call.
    normalized_with_branches = []
    for opcode, operand in normalized:
        if opcode.startswith(("if", "goto", "goto_w", "jsr", "jsr_w")):
            target = re.search(r"(-?\d+)$", operand)
            if target:
                value = int(target.group(1))
                operand = operand[:target.start(1)] + "I" + str(normalized_offset_to_index.get(value, "?"))
        normalized_with_branches.append((opcode, operand))

    normalized_exceptions = [
        (normalized_offset_to_index.get(start, "?"), normalized_offset_to_index.get(end, "?"),
         normalized_offset_to_index.get(target, "?"), kind)
        for start, end, target, kind in exception_rows
    ]
    return normalized_with_branches, normalized_exceptions


def fail(message):
    print("FAIL:", message, file=sys.stderr)
    raise SystemExit(1)


baseline = parse_dump(sys.argv[1])
candidate = parse_dump(sys.argv[2])

# Moving the anonymous hibernation hook out of HiderModule renumbers the
# remaining HiderModule$N classes. Restore their baseline identities.
class_renames = {
    "com.personal.applisthider.AppHibernationHook$1":
        "com.personal.applisthider.HiderModule$12",
}
for old_number in range(13, 29):
    class_renames[
        "com.personal.applisthider.HiderModule$" + str(old_number - 1)
    ] = "com.personal.applisthider.HiderModule$" + str(old_number)
# Apply the mapping simultaneously: targets such as HiderModule$12 are
# also source names whose candidate classes must first move to HiderModule$13.
renamed_classes = {
    current_name: candidate.pop(current_name)
    for current_name in class_renames
    if current_name in candidate
}
for current_name, class_data in renamed_classes.items():
    baseline_name = class_renames[current_name]
    if baseline_name in candidate:
        fail("synthetic class rename collision: " + current_name)
    candidate[baseline_name] = class_data

if set(candidate) - set(baseline) != EXPECTED_ADDED:
    fail(f"unexpected added classes: {sorted(set(candidate) - set(baseline))}")
if set(baseline) - set(candidate):
    fail(f"removed classes: {sorted(set(baseline) - set(candidate))}")

outer = "com.personal.applisthider.HiderModule"
for class_name in sorted(baseline):
    before, after = baseline[class_name], candidate[class_name]
    if class_name == outer + "$12":
        before_fields = [field for field in before["fields"] if "this$0" not in field]
        if before_fields != after["fields"]:
            fail("captured-field change in moved AppHibernation anonymous hook")
        before_methods = {
            normalized_signature(sig): body for sig, body in before["methods"].items()
            if method_name(sig) == "beforeHookedMethod"
        }
        after_methods = {
            normalized_signature(sig, apply_class_renames=True): body for sig, body in after["methods"].items()
            if method_name(sig) == "beforeHookedMethod"
        }
        if set(before_methods) != set(after_methods):
            fail("moved AppHibernation anonymous hook method inventory changed")
        for signature in before_methods:
            if normalized_instructions(before_methods[signature]) != normalized_instructions(after_methods[signature], apply_class_renames=True):
                fail("AppHibernation anonymous hook body changed")
        continue
    if before["fields"] != after["fields"]:
        fail(f"field/class declaration change in {class_name}")
    before_methods = {normalized_signature(sig): body for sig, body in before["methods"].items()}
    after_methods = {normalized_signature(sig, apply_class_renames=True): body for sig, body in after["methods"].items()}

    if class_name in EXPECTED_ADDED:
        if before_methods:
            fail(f"new class unexpectedly existed in baseline: {class_name}")
        continue

    expected_signatures = {
        signature for signature in before_methods
        if not (class_name == outer and method_name(signature) in MOVED)
    }
    if set(after_methods) != expected_signatures:
        fail(f"method inventory changed in {class_name}: "
             f"missing={sorted(expected_signatures-set(after_methods))}, "
             f"extra={sorted(set(after_methods)-expected_signatures)}")

    for signature in expected_signatures:
        if normalized_instructions(before_methods[signature]) != normalized_instructions(after_methods[signature], apply_class_renames=True):
            fail(f"instruction/exception-table change in {class_name}: {signature}")

for helper, owner in MOVED.items():
    old_matches = [body for sig, body in baseline[outer]["methods"].items() if method_name(sig) == helper]
    new_class = "com.personal.applisthider." + owner
    new_matches = [body for sig, body in candidate[new_class]["methods"].items() if method_name(sig) == helper]
    if len(old_matches) != 1 or len(new_matches) != 1:
        fail(f"expected exactly one moved method {helper}")
    # Only AppHibernationHook changed from an instance method to static.
    # The phase 2/3 support helpers were already static, so their local slots
    # must remain unchanged after extraction.
    local_slot_delta = 1 if helper == "hookAppHibernationService" else 0
    if normalized_instructions(old_matches[0], normalize_hibernation_constructor=(helper == "hookAppHibernationService")) != normalized_instructions(new_matches[0], local_slot_delta=local_slot_delta, normalize_hibernation_constructor=(helper == "hookAppHibernationService"), apply_class_renames=True):
        fail(f"moved method body changed: {helper}")

for class_name in EXPECTED_ADDED:
    if candidate[class_name]["fields"]:
        fail(f"new helper class has fields/state: {class_name}: {candidate[class_name]['fields']}")
    simple_name = class_name.rsplit(".", 1)[1]
    expected_names = {helper for helper, owner in MOVED.items() if owner == simple_name} | {simple_name}
    actual_names = {method_name(signature) for signature in candidate[class_name]["methods"]}
    if actual_names != expected_names:
        fail(f"unexpected helper methods in {class_name}: {sorted(actual_names)}")

print("PASS: phase 2+3 bytecode semantics preserved.")
print("- Existing classes and fields unchanged; only approved stateless support helper classes added.")
print("- All phase 2 and phase 3 extracted method bodies and exception tables match the baseline.")
print("- All remaining method instruction sequences and exception tables match after constant-pool/offset normalization and approved helper-owner changes.")
