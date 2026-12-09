# applist-hider-xposed

Xposed/LSPosed module that applies an additional package-hiding layer inside
`system_server` on Android 12 (API 31), targeting the Moto G22.

## Hooks

- `AppsFilter#shouldFilterApplication`: returns `true` for a selected target
  `PackageSetting`. On the target Moto G22 build, the method signature was
  observed as `(int, SettingBase, PackageSetting, int)`; the module reads
  the target from argument 3 (zero-based index 2), not from the caller setting.
- `PackageManagerService$ComputerEngine`: this is the actual nested
  class name found in the target framework. The module also tries the top-level
  `ComputerEngine` name as a compatibility fallback.
- Installed-package/application list methods are hooked by method name and their
  returned `List` or `ParceledListSlice` contents are filtered.
- Direct `getPackageInfo` and `getApplicationInfo` lookup variants are
  hooked without assuming whether the flags parameter is `int` or `long`.

The hidden list is read at boot from
`/data/local/tmp/applist-hider/hidden.list` (one package name per line;
blank lines and lines beginning with `#` are ignored).

## Important limitations

- This is a selective filtering layer over PackageManager query paths. It does
  not remove packages from the real PMS registry or `/data/system/packages.xml`.
- It does not guarantee invisibility through every framework, shell, root, or
  privileged system interface. Additional query paths may need device-specific
  hooks after testing.
- A hidden package lookup is made to return `null` at the hooked internal
  lookup methods; this is not a literal `NameNotFoundException` thrown by this module.
- There is currently no UID allowlist implementation.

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
