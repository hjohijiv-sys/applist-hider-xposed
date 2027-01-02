#!/usr/bin/env python3
"""Semantic bytecode comparison for AppList Hider refactor phases 2, 3, and 4."""
import re
import sys
from pathlib import Path

INSTANCE_HOOKS = {"hookComputerEngine", "hookAppsFilter", "hookAppHibernationService", "hookUsageStatsService", "hookRevokePermission", "hookEnableSuspendHidden", "hookUninstall", "hookClearUserData", "hookKillExtras", "hookSharedUidKillProcessFiltering", "hookAppOps", "hookNetworkPolicyManagerService", "hookActivityManagerService", "hookActivityTaskManagerService", "filterRecentTasksResult", "filterListResult", "hookListMethods", "hookLookupMethods", "hookResolveInfoMethods", "hookPackagesForUidMethods"}
INSTANCE_TO_STATIC_HELPERS = {"extractPackageName", "hookListMethods", "filterListResult", "filteredCopy", "getInfoPackageName", "hookLookupMethods", "hookResolveInfoMethods", "hookPackagesForUidMethods", "filterPackageNamesForUid"}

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
    "hookComputerEngine": "ComputerEngineHook",
    "hookAppsFilter": "AppsFilterHook",
    "extractPackageName": "AppsFilterHook",
    "hookListMethods": "ListLookupHooks",
    "filterListResult": "ListLookupHooks",
    "filteredCopy": "ListLookupHooks",
    "getInfoPackageName": "ListLookupHooks",
    "hookLookupMethods": "ListLookupHooks",
    "hookResolveInfoMethods": "ListLookupHooks",
    "hookPackagesForUidMethods": "ListLookupHooks",
    "filterPackageNamesForUid": "ListLookupHooks",
    "hookAppHibernationService": "AppHibernationHook",
    "hookUsageStatsService": "UsageStatsHook",
    "hookRevokePermission": "RevokePermissionHook",
    "hookEnableSuspendHidden": "EnableSuspendHiddenHook",
    "hookUninstall": "UninstallHook",
    "hookClearUserData": "ClearUserDataHook",
    "hookKillExtras": "KillExtrasHook",
    "hookSharedUidKillProcessFiltering": "KillExtrasHook",
    "hookAppOps": "AppOpsHook",
    "hookAppOpsReadDiagnostics": "AppOpsHook",
    "hookNetworkPolicyManagerService": "NetworkPolicyHook",
    "hookActivityManagerService": "ActivityManagerHook",
    "hookActivityTaskManagerService": "ActivityTaskManagerHook",
    "hiddenPackageOfTask": "ActivityTaskManagerHook",
    "filterRecentTasksResult": "ActivityTaskManagerHook",
}
ACCESS_RELAXED = {"getPackageManagerService", "logIsolatedResolveErrorOnce", "getSystemContext", "runAppHibernationFailClosedSelfTestIfRequested", "setEnforcementBlockedResult", "resolveCrashTargetProcess", "isEnforcementHiddenPackage", "firstHiddenPackageForUid", "maybeInjectFailClosedTest", "extractUninstallPackageName", "notifyUninstallFailure", "notifyClearUserDataFailure", "isUnsupportedKillUidSignatureTestEnabled", "maybeInjectPermissionChangeKillFailClosedTest", "maybeInjectSharedUidKillRegistrationTest", "maybeInjectSharedUidKillCleanupTest", "restoreSharedUidKillDepth", "isSharedUidKillCleanupTestEnabled", "isSharedUidKillFollowupTestEnabled", "isSharedUidKillFilteringActive", "processContainsHiddenPackage", "firstHiddenPackageForKillUid", "decideAppOpsWrite", "logProtectedAppOpsWrite", "hasExpectedSetUidModeSignature", "hasExpectedSetModeSignature", "firstEnforcementHiddenPackageForUid", "resolveAppOpsResetUserIds", "captureAppOpsServiceForReconciliation", "hookAppOpsBootCompleted", "isProtectedAppOpCode", "describeAppOpsMode", "logAppOpsReadTrace", "hookAppOpsReadDiagnostics", "reconcileHiddenNetworkPolicies", "enforceHiddenNetworkPolicyWrite", "runNetworkPolicyFailClosedSelfTestIfRequested"} | set(MOVED)
EXPECTED_ADDED = {
    "com.personal.applisthider.ArgExtractors",
    "com.personal.applisthider.ProcessNames",
    "com.personal.applisthider.UidResolution",
    "com.personal.applisthider.CallerExemptions",
    "com.personal.applisthider.AppHibernationHook",
    "com.personal.applisthider.UsageStatsHook",
    "com.personal.applisthider.RevokePermissionHook",
    "com.personal.applisthider.EnableSuspendHiddenHook",
    "com.personal.applisthider.UninstallHook",
    "com.personal.applisthider.ClearUserDataHook",
    "com.personal.applisthider.KillExtrasHook",
    "com.personal.applisthider.AppOpsHook",
    "com.personal.applisthider.NetworkPolicyHook",
    "com.personal.applisthider.ActivityManagerHook",
    "com.personal.applisthider.ActivityTaskManagerHook",
    "com.personal.applisthider.ListLookupHooks",
    "com.personal.applisthider.AppsFilterHook",
    "com.personal.applisthider.ComputerEngineHook",
}


CLASS_DECLARATION_RE = re.compile(
    r"^(?:(?:public|protected|private|abstract|final|static|strictfp)\s+)*"
    r"(?:class|interface|enum)\s+[\w.$]+(?:\s+.*)?$"
)


def parse_dump(path):
    chunks = re.split(r"(?m)^===== (.+?) =====\n", Path(path).read_text())
    classes = {}
    for index in range(1, len(chunks), 2):
        class_name = chunks[index]
        lines = chunks[index + 1].splitlines()
        class_header, fields, methods = None, [], {}
        current, body, in_methods = None, [], False

        def save_method():
            if current is not None:
                methods[current] = "\n".join(body)

        for line in lines:
            stripped = line.strip()
            if CLASS_DECLARATION_RE.match(stripped):
                class_header = stripped
                continue
            is_method = bool(
                not re.match(r"^\s*\d+:", line)
                and (
                    re.match(r"^\s{2,}.*\([^;]*\)(?:\s+throws\s+[^;]+)?;\s*$", line)
                    or re.match(r"^\s{2,}static \{\};\s*$", line)
                )
            )
            if is_method:
                save_method()
                current, body, in_methods = stripped, [line], True
            elif in_methods:
                body.append(line)
            elif stripped and not stripped.startswith("Compiled from"):
                fields.append(normalize_field(stripped))
        save_method()
        if class_header is None:
            fail("missing class/interface declaration for " + class_name)
        classes[class_name] = {
            "header": class_header, "fields": fields, "methods": methods
        }
    return classes

MOVED_CONSTANT_FIELDS = {
    "PARCELED_LIST_SLICE": {
        "source": "com.personal.applisthider.HiderModule",
        "destination": "com.personal.applisthider.ActivityTaskManagerHook",
        "declaration": 'private static final java.lang.String PARCELED_LIST_SLICE = "android.content.pm.ParceledListSlice";',
    },
}


ACCESS_RELAXED_FIELDS = {
    "TAG", "PER_USER_RANGE", "SYSTEM_APP_ID", "ISOLATED_APP_ID_MIN",
    "ISOLATED_APP_ID_MAX", "SETTINGS_PACKAGE", "SYSTEMUI_PACKAGE",
    "APP_HIBERNATION_FAIL_CLOSED_TEST_MARKER", "appHibernationFailClosedTestRunning",
    "activityManagerService", "systemContext",
    "loggedSystemUiIdentityError", "loggedUidPackageResolveError",
    "loggedNullAppsFilterUid",
    "SUSPEND_HIDDEN_PACKAGES_EXTRA", "SHARED_UID_KILL_EXTRA",
    "PREVIOUS_KILL_DEPTH_EXTRA", "SHARED_UID_KILL_REGISTRATION_TEST_EXTRA", "inSharedUidKill",
    "LOG_ONLY", "appOpsProtectionInitialized", "networkPolicyServiceForReconciliation",
    "networkPolicyReconciliationRunning", "networkPolicyFailClosedSelfTestRunning",
}


def field_name(line):
    match = re.search(r"\b([A-Za-z_$][\w$]*)\s*(?:=.*)?;$", line)
    return match.group(1) if match else None


def validate_moved_constant_fields(baseline, candidate):
    for name, spec in MOVED_CONSTANT_FIELDS.items():
        source_before = [
            line for line in baseline[spec["source"]]["fields"]
            if field_name(line) == name
        ]
        source_after = [
            line for line in candidate[spec["source"]]["fields"]
            if field_name(line) == name
        ]
        destination_after = [
            line for line in candidate[spec["destination"]]["fields"]
            if field_name(line) == name
        ]
        if source_before != [spec["declaration"]]:
            fail(f"baseline moved constant inventory/value changed: {name}: {source_before}")
        if source_after:
            fail(f"moved constant remains in source class: {name}")
        if destination_after != [spec["declaration"]]:
            fail(f"moved constant declaration/value changed in destination: {name}: {destination_after}")
        occurrences = [
            class_name
            for class_name, data in candidate.items()
            for line in data["fields"]
            if field_name(line) == name
        ]
        if occurrences != [spec["destination"]]:
            fail(f"moved constant must exist exactly once in destination: {name}: {occurrences}")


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


def normalized_instructions(method_body, local_slot_delta=0, normalize_extracted_hook_constructor=False, apply_class_renames=False):
    raw, offsets, exception_rows = [], [], []
    in_exception_table = False
    active_switch = None

    for line in method_body.splitlines():
        if "Exception table:" in line:
            in_exception_table = True
            continue
        match = re.match(r"^\s*(\d+):\s+([a-z][a-z0-9_]*)\s*(.*?)\s*$", line)
        if match:
            if active_switch is not None:
                fail("unterminated switch table in bytecode dump")
            in_exception_table = False
            offsets.append(int(match.group(1)))
            opcode, operand = match.group(2), match.group(3)
            entry = [opcode, operand, []]
            raw.append(entry)
            if opcode in {"tableswitch", "lookupswitch"}:
                active_switch = entry
            continue

        if active_switch is not None:
            stripped = line.strip()
            if stripped == "}":
                active_switch = None
                continue
            case = re.fullmatch(r"(default|-?\d+):\s*(-?\d+)", stripped)
            if case:
                active_switch[2].append((case.group(1), int(case.group(2))))
            elif stripped and not stripped.startswith("//"):
                fail("unrecognized switch-table line: " + stripped)
            continue

        if in_exception_table:
            row = re.match(r"^\s*(\d+)\s+(\d+)\s+(\d+)\s+(.*)$", line)
            if row:
                exception_rows.append((int(row.group(1)), int(row.group(2)), int(row.group(3)), row.group(4).strip()))

    if active_switch is not None:
        fail("unterminated switch table in bytecode dump")

    normalized = []
    normalized_source_indices = []
    for source_index, (offset, (opcode, operand, switch_cases)) in enumerate(zip(offsets, raw)):
        if opcode == "ldc_w":
            opcode = "ldc"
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
        # javap aligns invokeinterface operands to constant-pool column width;
        # changing pool indices can add padding spaces without changing bytecode.
        if opcode == "invokeinterface":
            operand = re.sub(r",\s+", ", ", operand)
            # javap pads the operand before its // comment based on the
            # constant-pool index width; normalize that display-only spacing.
            operand = re.sub(r"\s+//", " //", operand)
        for helper in set(MOVED) | ACCESS_RELAXED:
            operand = re.sub(
                r"(?:com/personal/applisthider/(?:HiderModule|ComputerEngineHook|AppsFilterHook|AppHibernationHook|UsageStatsHook|RevokePermissionHook|EnableSuspendHiddenHook|UninstallHook|ClearUserDataHook|KillExtrasHook|AppOpsHook|NetworkPolicyHook|ActivityManagerHook|ActivityTaskManagerHook|ListLookupHooks|ArgExtractors|ProcessNames|UidResolution|CallerExemptions)\.)?"
                + re.escape(helper) + r"(?=:)",
                "EXTRACTED." + helper,
                operand,
            )
        for field in ACCESS_RELAXED_FIELDS | set(MOVED_CONSTANT_FIELDS):
            operand = re.sub(
                r"com/personal/applisthider/(?:HiderModule|ActivityTaskManagerHook)\."
                + re.escape(field) + r"(?=:)",
                field,
                operand,
            )
        if apply_class_renames:
            operand = replace_class_names_once(operand)
        if opcode == "invokevirtual" and any(
                "EXTRACTED." + helper + ":" in operand
                for helper in INSTANCE_TO_STATIC_HELPERS
        ):
            # These extracted support methods are static. Their baseline
            # anonymous callbacks invoked them through captured this$0.
            receiver_index = next(
                (index for index in range(len(normalized) - 1)
                 if normalized[index][:2] == ("aload", "0")
                 and normalized[index + 1][0] == "getfield"
                 and "this$0:" in normalized[index + 1][1]),
                None,
            )
            if receiver_index is not None:
                # Anonymous callbacks load their captured outer instance via
                # aload_0; getfield this$0. Remove both instructions.
                del normalized[receiver_index:receiver_index + 2]
                del normalized_source_indices[receiver_index:receiver_index + 2]
            else:
                # Calls originating inside HiderModule itself (not an
                # anonymous callback) use the method's own receiver directly.
                # The extracted helper is static, so remove that standalone
                # receiver load as well. This is the filterListResult ->
                # filteredCopy path.
                receiver_index = next(
                    (index for index in range(len(normalized) - 1, -1, -1)
                     if normalized[index][:2] == ("aload", "0")),
                    None,
                )
                if receiver_index is None:
                    fail("expected HiderModule receiver before extracted static helper")
                normalized.pop(receiver_index)
                normalized_source_indices.pop(receiver_index)
            opcode = "invokestatic"
        if opcode == "invokevirtual" and any(
                "EXTRACTED." + helper + ":" in operand
                for helper in INSTANCE_HOOKS
        ):
            # The receiver precedes the method arguments on the operand stack.
            # Locate it from the descriptor rather than assuming every hook
            # receives two arguments (NetworkPolicy receives only LoadPackageParam).
            descriptor = re.search(r":\((.*?)\)", operand)
            if descriptor is None:
                fail("could not parse extracted hook invocation descriptor")
            parameters = descriptor.group(1)
            argument_count = 0
            position = 0
            while position < len(parameters):
                while position < len(parameters) and parameters[position] == "[":
                    position += 1
                if position >= len(parameters):
                    fail("invalid extracted hook invocation descriptor")
                if parameters[position] == "L":
                    end = parameters.find(";", position)
                    if end < 0:
                        fail("invalid object parameter in extracted hook descriptor")
                    position = end + 1
                elif parameters[position] in "BCDFIJSZ":
                    position += 1
                else:
                    fail("invalid parameter type in extracted hook descriptor")
                argument_count += 1
            if ("EXTRACTED.filterRecentTasksResult:" in operand
                    or "EXTRACTED.filterListResult:" in operand):
                # These baseline callbacks invoke extracted instance methods
                # through their captured HiderModule (aload_0; getfield this$0).
                # The candidate static calls have no receiver expression.
                if not apply_class_renames:
                    # The captured outer receiver is loaded before the
                    # callback arguments are assembled; those arguments may
                    # themselves span multiple bytecode instructions. Find
                    # the exact synthetic this$0 load instead of estimating
                    # its position from the descriptor's parameter count.
                    receiver_index = next(
                        (index for index in range(len(normalized) - 1)
                         if normalized[index][:2] == ("aload", "0")
                         and normalized[index + 1][0] == "getfield"
                         and "this$0:" in normalized[index + 1][1]),
                        None,
                    )
                    if receiver_index is None:
                        fail("expected captured HiderModule receiver in baseline filterRecentTasksResult")
                    del normalized[receiver_index:receiver_index + 2]
                    del normalized_source_indices[receiver_index:receiver_index + 2]
            else:
                receiver_index = len(normalized) - argument_count - 1
                if receiver_index < 0 or normalized[receiver_index][:2] != ("aload", "0"):
                    fail("expected instance receiver before extracted hook call")
                normalized.pop(receiver_index)
                normalized_source_indices.pop(receiver_index)
            opcode = "invokestatic"
        if (normalize_extracted_hook_constructor and opcode == "invokespecial"
                and re.search(r'HiderModule\$(?:1|4|5|6|7|8|9|10|11|12|13|14|15|16|17|18|19|23|24|25|26|27|28)\."<init>":', operand)
                and ("(Lcom/personal/applisthider/HiderModule;Ljava/util/Set;" in operand
                     or "(Lcom/personal/applisthider/HiderModule;ZLjava/util/Set;Ljava/lang/String;ZZ)V" in operand
                     or "(Lcom/personal/applisthider/HiderModule;ZLjava/lang/String;ZLjava/lang/reflect/Method;Ljava/util/Set;)V" in operand
                     or "(Lcom/personal/applisthider/HiderModule;Ljava/util/Set;)V" in operand
                     or "(Lcom/personal/applisthider/HiderModule;ZLjava/util/Set;)V" in operand
                     or re.search(
                         r'HiderModule\$(?:13|14|15|16)\."<init>":\(Lcom/personal/applisthider/HiderModule;\)V',
                         operand,
                     ) is not None
                     or 'HiderModule$19."<init>":(Lcom/personal/applisthider/HiderModule;)V' in operand
                     or (apply_class_renames
                         and ("(ZLjava/util/Set;Ljava/lang/String;ZZ)V" in operand
                              or "(ZLjava/util/Set;)V" in operand
                              or "(Ljava/util/Set;)V" in operand
                              or 'HiderModule$19."<init>":()V' in operand)))):
            # RevokePermission also captures the reflected Method argument.
            if 'HiderModule$8."<init>":' in operand:
                # Exact KillExtras capture order: isKillUid, name,
                # supported signature, reflected Method, hidden set.
                captured_loads = [("iload", "14"), ("aload", "13"), ("iload", "17"),
                                  ("aload", "12"), ("aload", "2")]
            elif 'HiderModule$4."<init>":' in operand:
                # ActivityManager captures isCrash and the hidden set.
                captured_loads = [("iload", "16"), ("aload", "2")]
            elif 'HiderModule$17."<init>":' in operand or 'HiderModule$18."<init>":' in operand:
                # AppOps hooks capture only the hidden set after extraction.
                captured_loads = [("aload", "1")] if apply_class_renames else [("aload", "2")]
            elif re.search(r'HiderModule\$(?:13|14|15|16)\."<init>":', operand):
                # NetworkPolicy callbacks capture only the enclosing HiderModule
                # in the baseline; the extracted static hook has no outer capture.
                captured_loads = []
            elif 'HiderModule$19."<init>":' in operand:
                # The AppOps boot-completed callback has no captured values.
                captured_loads = []
            elif 'HiderModule$24."<init>":' in operand:
                # Exact EnableSuspendHidden capture order:
                # boolean isAppEnabled, Set hidden, String name,
                # boolean isComponentEnabled, boolean isSuspended.
                # Candidate local slots are shifted by +1 below to match baseline.
                captured_loads = [("iload", "15"), ("aload", "2"), ("aload", "13"),
                                  ("iload", "16"), ("iload", "17")]
            elif 'HiderModule$1."<init>":' in operand:
                captured_loads = ([ ("aload", "1") ] if apply_class_renames else [("aload", "2")])
            elif 'HiderModule$25."<init>":' in operand:
                captured_loads = ([("aload", "1"), ("aload", "7")] if apply_class_renames
                                  else [("aload", "2"), ("aload", "8")])
            elif 'HiderModule$26."<init>":' in operand:
                captured_loads = ([("aload", "1"), ("aload", "7")] if apply_class_renames
                                  else [("aload", "2"), ("aload", "8")])
            elif 'HiderModule$27."<init>":' in operand or 'HiderModule$28."<init>":' in operand:
                captured_loads = ([("aload", "1")] if apply_class_renames else [("aload", "2")])
            else:
                captured_method = "Ljava/lang/reflect/Method;" in operand
                captured_loads = [("aload", "2"), ("aload", "17")] if captured_method else [("aload", "2")]
            if apply_class_renames:
                normalized_pairs = [(entry[0], entry[1]) for entry in normalized]
                if captured_loads and not any(
                        normalized_pairs[index:index + len(captured_loads)] == captured_loads
                        for index in range(len(normalized_pairs) - len(captured_loads) + 1)):
                    fail("unexpected extracted anonymous constructor argument sequence")
            else:
                outer_index = len(normalized) - len(captured_loads) - 1
                if outer_index < 0 or normalized[outer_index][:2] != ("aload", "0"):
                    fail("unexpected baseline captured-outer constructor argument sequence")
                normalized.pop(outer_index)
                normalized_source_indices.pop(outer_index)
            # The baseline anonymous constructor captures the outer HiderModule
            # before its hook-specific captures. Remove that first descriptor
            # parameter regardless of the type of the next captured argument.
            operand = re.sub(
                r"\(Lcom/personal/applisthider/HiderModule;",
                "(",
                operand,
                count=1,
            )

        if opcode in {"tableswitch", "lookupswitch"}:
            if not switch_cases or not any(key == "default" for key, _ in switch_cases):
                fail("incomplete switch table at bytecode offset " + str(offset))
            mapped_cases = []
            operand = "SWITCH_PENDING"
        normalized.append((opcode, operand.strip(), switch_cases))
        normalized_source_indices.append(source_index)

    # Build branch-target indices after normalization. Removed receiver and
    # captured-outer loads must not leave stale instruction indices behind.
    normalized_offset_to_index = {}
    next_normalized_index = None
    retained_by_source = {
        source_index: normalized_index
        for normalized_index, source_index in enumerate(normalized_source_indices)
    }
    for source_index in range(len(offsets) - 1, -1, -1):
        if source_index in retained_by_source:
            next_normalized_index = retained_by_source[source_index]
        if next_normalized_index is not None:
            normalized_offset_to_index[offsets[source_index]] = next_normalized_index
    normalized_with_branches = []
    for opcode, operand, raw_cases in normalized:
        if opcode in {"tableswitch", "lookupswitch"}:
            mapped = []
            for key, target in raw_cases:
                if target not in normalized_offset_to_index:
                    fail("switch target does not point to an instruction: " + str(target))
                mapped.append(key + "->I" + str(normalized_offset_to_index[target]))
            operand = "SWITCH[" + ",".join(mapped) + "]"
        elif opcode.startswith(("if", "goto", "goto_w", "jsr", "jsr_w")):
            target = re.search(r"(-?\d+)$", operand)
            if target:
                value = int(target.group(1))
                if value not in normalized_offset_to_index:
                    fail("branch target does not point to an instruction: " + str(value))
                operand = operand[:target.start(1)] + "I" + str(normalized_offset_to_index[value])
        normalized_with_branches.append((opcode, operand))

    normalized_exceptions = [
        (normalized_offset_to_index.get(start, "?"), normalized_offset_to_index.get(end, "?"),
         normalized_offset_to_index.get(target, "?"), kind)
        for start, end, target, kind in exception_rows
    ]
    return normalized_with_branches, normalized_exceptions


def normalized_class_header(header, apply_class_renames=False, class_name=None):
    if header is None:
        fail("missing class declaration")
    if class_name == "com.personal.applisthider.HiderModule$HiddenPackageLookup":
        header = header.replace("private static final class", "static final class", 1)
    if class_name == "com.personal.applisthider.HiderModule$AppOpsVerdict":
        header = header.replace("private static final class", "static final class", 1)
        header = header.replace("private static enum", "static enum", 1)
    return replace_class_names_once(header) if apply_class_renames else header

def fail(message):
    print("FAIL:", message, file=sys.stderr)
    raise SystemExit(1)


baseline = parse_dump(sys.argv[1])
candidate = parse_dump(sys.argv[2])

# Moving AppHibernation, UsageStats, RevokePermission, EnableSuspendHidden, Uninstall,
# ClearUserData, and KillExtras hooks out of HiderModule removes baseline classes
# $12, $11, $23, $24, $6, $7, $8, $9, and $10 respectively. Restore remaining identities.
class_renames = {
    "com.personal.applisthider.UsageStatsHook$1":
        "com.personal.applisthider.HiderModule$11",
    "com.personal.applisthider.AppHibernationHook$1":
        "com.personal.applisthider.HiderModule$12",
    "com.personal.applisthider.RevokePermissionHook$1":
        "com.personal.applisthider.HiderModule$23",
    "com.personal.applisthider.EnableSuspendHiddenHook$1":
        "com.personal.applisthider.HiderModule$24",
    "com.personal.applisthider.UninstallHook$1":
        "com.personal.applisthider.HiderModule$6",
    "com.personal.applisthider.ClearUserDataHook$1":
        "com.personal.applisthider.HiderModule$7",
    "com.personal.applisthider.KillExtrasHook$1":
        "com.personal.applisthider.HiderModule$8",
    "com.personal.applisthider.KillExtrasHook$2":
        "com.personal.applisthider.HiderModule$9",
    "com.personal.applisthider.KillExtrasHook$3":
        "com.personal.applisthider.HiderModule$10",
    "com.personal.applisthider.AppOpsHook$1":
        "com.personal.applisthider.HiderModule$17",
    "com.personal.applisthider.AppOpsHook$2":
        "com.personal.applisthider.HiderModule$18",
    "com.personal.applisthider.AppOpsHook$3":
        "com.personal.applisthider.HiderModule$19",
    "com.personal.applisthider.AppOpsHook$4":
        "com.personal.applisthider.HiderModule$20",
    "com.personal.applisthider.NetworkPolicyHook$1":
        "com.personal.applisthider.HiderModule$13",
    "com.personal.applisthider.NetworkPolicyHook$2":
        "com.personal.applisthider.HiderModule$14",
    "com.personal.applisthider.NetworkPolicyHook$3":
        "com.personal.applisthider.HiderModule$15",
    "com.personal.applisthider.NetworkPolicyHook$4":
        "com.personal.applisthider.HiderModule$16",
    "com.personal.applisthider.ActivityManagerHook$1":
        "com.personal.applisthider.HiderModule$4",
    "com.personal.applisthider.ActivityTaskManagerHook$1":
        "com.personal.applisthider.HiderModule$5",
    "com.personal.applisthider.AppsFilterHook$1":
        "com.personal.applisthider.HiderModule$1",
    "com.personal.applisthider.ListLookupHooks$1":
        "com.personal.applisthider.HiderModule$25",
    "com.personal.applisthider.ListLookupHooks$2":
        "com.personal.applisthider.HiderModule$26",
    "com.personal.applisthider.ListLookupHooks$3":
        "com.personal.applisthider.HiderModule$27",
    "com.personal.applisthider.ListLookupHooks$4":
        "com.personal.applisthider.HiderModule$28",
}
# Anonymous-class identities are normalized back to the baseline.
# AppsFilterHook takes baseline HiderModule$1. The remaining HiderModule
# classes shift down by one: candidate $1/$2 map to baseline $2/$3,
# candidate $3/$4 map to baseline $21/$22, and candidate $5-$8 map to
# baseline $25-$28. NetworkPolicy callbacks remain mapped explicitly above.
for current_number, baseline_number in ((1, 2), (2, 3), (3, 21), (4, 22),
                                        (5, 25), (6, 26), (7, 27), (8, 28)):
    class_renames[
        "com.personal.applisthider.HiderModule$" + str(current_number)
    ] = "com.personal.applisthider.HiderModule$" + str(baseline_number)
# Keep the manually maintained policy internally consistent. This makes an
# incomplete MOVED/EXPECTED_ADDED update fail closed instead of silently passing.
expected_helper_classes = {
    "com.personal.applisthider." + owner for owner in MOVED.values()
}
if EXPECTED_ADDED != expected_helper_classes:
    fail("EXPECTED_ADDED does not match the helper owners declared in MOVED")
if not set(MOVED).issubset(ACCESS_RELAXED):
    fail("ACCESS_RELAXED must include every method declared in MOVED")
if len(set(MOVED.values())) != len(EXPECTED_ADDED):
    fail("MOVED contains an unexpected helper-owner mapping")

# Apply the mapping simultaneously because target names such as HiderModule$11
# and $12 are also source names whose candidate classes must move to later IDs.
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
validate_moved_constant_fields(baseline, candidate)
for class_name in sorted(baseline):
    before, after = baseline[class_name], candidate[class_name]
    if normalized_class_header(before["header"], class_name=class_name) != normalized_class_header(
            after["header"], apply_class_renames=True, class_name=class_name):
        fail("class declaration (modifiers/extends/implements) changed in " + class_name)
    if class_name in {outer + "$1", outer + "$4", outer + "$5", outer + "$6", outer + "$7", outer + "$8", outer + "$9", outer + "$10", outer + "$11", outer + "$12", outer + "$17", outer + "$18", outer + "$19", outer + "$13", outer + "$14", outer + "$15", outer + "$16", outer + "$23", outer + "$24", outer + "$25", outer + "$26", outer + "$27", outer + "$28"}:
        before_fields = [field for field in before["fields"] if "this$0" not in field]
        if before_fields != after["fields"]:
            fail("captured-field change in moved anonymous hook " + class_name)
        constructor_name = class_name.rsplit(".", 1)[1]
        before_constructors = [sig for sig in before["methods"] if method_name(sig) == constructor_name]
        after_constructors = [
            sig for sig in after["methods"]
            if method_name(normalized_signature(sig, apply_class_renames=True)) == constructor_name
        ]
        if len(before_constructors) != 1 or len(after_constructors) != 1:
            fail("moved anonymous hook constructor inventory changed: " + class_name)
        if class_name in {outer + "$1", outer + "$4", outer + "$17", outer + "$18", outer + "$19", outer + "$13", outer + "$14", outer + "$15", outer + "$16", outer + "$25", outer + "$26", outer + "$27", outer + "$28"}:
            expected_before = before_constructors[0]
            expected_after = after_constructors[0]
            before_parameters = re.search(r"\((.*)\);$", expected_before)
            after_parameters = re.search(r"\((.*)\);$", expected_after)
            if before_parameters is None or after_parameters is None:
                fail("moved hook constructor signature could not be parsed")
            before_types = ([item.strip() for item in before_parameters.group(1).split(",")]
                            if before_parameters.group(1).strip() else [])
            after_types = ([item.strip() for item in after_parameters.group(1).split(",")]
                           if after_parameters.group(1).strip() else [])
            if not before_types or before_types[0] != "com.personal.applisthider.HiderModule":
                fail("moved hook baseline constructor is missing captured outer parameter")
            if before_types[1:] != after_types:
                fail("moved hook captured constructor parameter types/order changed")
        if class_name == outer + "$24":
            expected_before = before_constructors[0]
            expected_after = after_constructors[0]
            before_parameters = re.search(r"\((.*)\);$", expected_before)
            after_parameters = re.search(r"\((.*)\);$", expected_after)
            if before_parameters is None or after_parameters is None:
                fail("EnableSuspendHidden constructor signature could not be parsed")
            before_types = [item.strip() for item in before_parameters.group(1).split(",")]
            after_types = [item.strip() for item in after_parameters.group(1).split(",")]
            if not before_types or before_types[0] != "com.personal.applisthider.HiderModule":
                fail("EnableSuspendHidden baseline constructor is missing captured outer parameter")
            if before_types[1:] != after_types:
                fail("EnableSuspendHidden captured constructor parameter types/order changed")
        before_methods = {
            normalized_signature(sig): body for sig, body in before["methods"].items()
            if method_name(sig) != constructor_name
        }
        after_methods = {
            normalized_signature(sig, apply_class_renames=True): body
            for sig, body in after["methods"].items()
            if method_name(normalized_signature(sig, apply_class_renames=True)) != constructor_name
        }
        if set(before_methods) != set(after_methods):
            fail("moved anonymous hook method inventory changed: " + class_name)
        for signature in before_methods:
            if normalized_instructions(before_methods[signature]) != normalized_instructions(
                    after_methods[signature], apply_class_renames=True):
                fail("moved anonymous hook method body changed in " + class_name + ": " + signature)
        continue
    before_fields = [
        field for field in before["fields"]
        if field_name(field) not in MOVED_CONSTANT_FIELDS
    ]
    after_fields = [
        field for field in after["fields"]
        if field_name(field) not in MOVED_CONSTANT_FIELDS
    ]
    if before_fields != after_fields:
        fail(f"field/class declaration change in {class_name}")
    before_methods = {normalized_signature(sig): body for sig, body in before["methods"].items()}
    after_methods = {normalized_signature(sig, apply_class_renames=True): body for sig, body in after["methods"].items()}

    if class_name in EXPECTED_ADDED:
        if before_methods:
            fail(f"new class unexpectedly existed in baseline: {class_name}")
        if after["header"] is None:
            fail(f"new helper class declaration missing: {class_name}")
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
        before_normalized = normalized_instructions(before_methods[signature])
        after_normalized = normalized_instructions(after_methods[signature], apply_class_renames=True)
        if before_normalized != after_normalized:
            limit = min(len(before_normalized[0]), len(after_normalized[0]))
            mismatch = next((i for i in range(limit)
                             if before_normalized[0][i] != after_normalized[0][i]), limit)
            fail(f"instruction/exception-table change in {class_name}: {signature}; "
                 f"first_instruction_mismatch={mismatch}; "
                 f"baseline={before_normalized[0][mismatch:mismatch+3]}; "
                 f"candidate={after_normalized[0][mismatch:mismatch+3]}; "
                 f"baseline_exceptions={before_normalized[1]}; "
                 f"candidate_exceptions={after_normalized[1]}")

for helper, owner in MOVED.items():
    old_matches = [body for sig, body in baseline[outer]["methods"].items() if method_name(sig) == helper]
    new_class = "com.personal.applisthider." + owner
    new_matches = [body for sig, body in candidate[new_class]["methods"].items() if method_name(sig) == helper]
    if len(old_matches) != 1 or len(new_matches) != 1:
        fail(f"expected exactly one moved method {helper}")
    # Extracted hook methods were instance methods and become static; the phase
    # 2/3 support helpers were already static and retain their local slots.
    local_slot_delta = 1 if helper in (INSTANCE_HOOKS | INSTANCE_TO_STATIC_HELPERS) else 0
    before_normalized = normalized_instructions(
        old_matches[0],
        normalize_extracted_hook_constructor=(helper in INSTANCE_HOOKS),
    )
    after_normalized = normalized_instructions(
        new_matches[0],
        local_slot_delta=local_slot_delta,
        normalize_extracted_hook_constructor=(helper in INSTANCE_HOOKS),
        apply_class_renames=True,
    )
    if before_normalized != after_normalized:
        before_instructions, before_exceptions = before_normalized
        after_instructions, after_exceptions = after_normalized
        limit = min(len(before_instructions), len(after_instructions))
        mismatch = next(
            (index for index in range(limit)
             if before_instructions[index] != after_instructions[index]),
            limit,
        )
        fail(
            f"moved method body changed: {helper}; "
            f"first_instruction_mismatch={mismatch}; "
            f"baseline_length={len(before_instructions)}; "
            f"candidate_length={len(after_instructions)}; "
            f"baseline={before_instructions[mismatch:mismatch+4]}; "
            f"candidate={after_instructions[mismatch:mismatch+4]}; "
            f"baseline_exceptions={before_exceptions}; "
            f"candidate_exceptions={after_exceptions}"
        )

for class_name in EXPECTED_ADDED:
    allowed_fields = [
        spec["declaration"]
        for spec in MOVED_CONSTANT_FIELDS.values()
        if spec["destination"] == class_name
    ]
    if candidate[class_name]["fields"] != allowed_fields:
        fail(
            f"new helper class has unexpected fields/state: {class_name}: "
            f"{candidate[class_name]['fields']}; allowed={allowed_fields}"
        )
    simple_name = class_name.rsplit(".", 1)[1]
    expected_names = {helper for helper, owner in MOVED.items() if owner == simple_name} | {simple_name}
    actual_names = {method_name(signature) for signature in candidate[class_name]["methods"]}
    if actual_names != expected_names:
        fail(f"unexpected helper methods in {class_name}: {sorted(actual_names)}")

print("PASS: phase 2+3+4 bytecode semantics preserved.")
print("- Class declarations, fields, method inventories, and all non-constructor methods of the moved anonymous hook were checked.")
print("- Switch keys/default targets, branch targets, and exception tables are included in instruction comparison.")
print("- Only approved stateless support helper classes were added; extracted methods match the baseline.")
print("- Manual extraction allowlists passed consistency checks.")
