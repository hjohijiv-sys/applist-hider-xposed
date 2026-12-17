# AppList Hider Xposed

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

## Hidden list

The hidden list is stored at:

```text
/data/system/applist-hider/hidden.list
```

It contains one package name per line. Blank lines and lines beginning with
`#` are ignored.

On the first load in `system_server`, the module creates the directory and
file if they do not exist. The directory is owner-only (0700) and the file is
owner-readable/writable (0600). Edit the file as root.

Once the module is running, `HiddenListWatcher` observes changes and reloads
the list automatically; editing the list does not require another reboot.
A reboot is still required after installing/enabling the module or changing
its LSPosed scope so the hooks load in `system_server`.

## Limitations

- This is selective filtering of PackageManager query paths. It does not remove
  packages from the actual PMS registry or `/data/system/packages.xml`.
- It does not guarantee invisibility through every framework, shell, root, or
  privileged system interface. More device-specific paths may remain.
- Hidden lookups return `null` from the hooked internal methods; this module does
  not explicitly throw `NameNotFoundException`.
- There is no general UID allowlist. Exemptions are limited to the explicit
  root, self, system (except Settings), SystemUI, and same-app isolated-process
  cases implemented in the module.
- The module has been adapted to the signatures and class layout observed in
  the Android 12 framework dump. Runtime behavior still requires device testing.

## Setup

1. Install the APK.
2. Enable the module in LSPosed and include the `android` process in its scope.
3. Add package names to `/data/system/applist-hider/hidden.list` as root.
4. Reboot once so the module loads in `system_server`.

Subsequent edits to `hidden.list` are picked up automatically.

## Build

The project uses JDK 11 and Gradle 7.6.4. It does not include a Gradle wrapper.
Run:

```sh
gradle :app:assembleDebug --no-daemon
```

APK: `app/build/outputs/apk/debug/`.
