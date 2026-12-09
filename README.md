# applist-hider-xposed

Xposed/LSPosed module that applies an additional package-query filtering layer
inside `system_server` on Android 12 (API 31), targeting the Moto G22.

## Device-confirmed framework targets

- `AppsFilter#shouldFilterApplication(int, SettingBase, PackageSetting, int)`:
  the hidden target is the third parameter (`args[2]`), a `PackageSetting`.
- `PackageManagerService$ComputerEngine`: the actual nested class name
  found in the target framework. A top-level `ComputerEngine` fallback is retained.
- `getInstalledPackages`: filtered in `ComputerEngine`.
- `getInstalledApplications` and
  `getInstalledApplicationsListInternal`: filtered on the outer
  `PackageManagerService`, where the inspected framework implements them.
- `getPackageInfo`, `getPackageInfoInternal`,
  `getApplicationInfo` and `getApplicationInfoInternal` lookup variants:
  return `null` for selected package names.
- `queryIntentActivitiesInternal`: removes activity resolution results
  whose `activityInfo.packageName` is selected.
- `getPackagesForUid`: removes selected names from returned package-name arrays.

The hidden list is read at boot from
`/data/local/tmp/applist-hider/hidden.list` (one package name per line;
blank lines and lines beginning with `#` are ignored).

## Limitations

- This is selective filtering of PackageManager query paths. It does not remove
  packages from the actual PMS registry or `/data/system/packages.xml`.
- It does not guarantee invisibility through every framework, shell, root, or
  privileged system interface. More device-specific paths may remain.
- Hidden lookups return `null` from the hooked internal methods; this module does
  not explicitly throw `NameNotFoundException`.
- No UID allowlist is implemented.
- The module has been adapted to the signatures and class layout observed in
  the Android 12 framework dump. `PackageSetting` extends `PackageSettingBase`,
  which declares `public final String name`; the hook reads this inherited field
  through Xposed reflection. Runtime behavior still requires device testing.

## Setup

1. Install the APK.
2. Enable the module in LSPosed and include the `android` process in its scope.
3. Create/edit the hidden list as root.
4. Reboot so the module loads in `system_server`.

## Build

```sh
./gradlew assembleDebug
```

APK: `app/build/outputs/apk/debug/`.
