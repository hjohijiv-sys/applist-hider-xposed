# applist-hider-xposed

Módulo Xposed/LSPosed para ocultar apps selecionados do `PackageManagerService` no Android 12 (API 31), alvo: Moto G22.

## Como funciona

Hooka `system_server` (processo `android`), não o app chamador. Alvos:

- `com.android.server.pm.ComputerEngine` — métodos que resolvem/listam packages.
- `com.android.server.pm.AppsFilter#shouldFilterApplication` — ponto central de package visibility desde o Android 11.

Para qualquer chamador cujo UID não esteja na allowlist, packages na blacklist são removidos das listas e `getPackageInfo`/`getApplicationInfo` lançam `NameNotFoundException`.

## Importante

- Específico para API 31 (Android 12). As assinaturas internas do PMS mudam entre versões — não brancheado por SDK, pois é uso pessoal single-device.
- Requer módulo ativado para o processo `android` no LSPosed Manager (escopo system).
- Não mexe em `packages.xml`: o app continua instalado, só fica invisível via PackageManager API.
- Uso pessoal, sem suporte a múltiplos dispositivos/ROMs.

## Configuração

Lista de packages ocultos em `/data/local/tmp/applist-hider/hidden.list` (um package por linha), lida no boot do hook. Edite via `adb shell` com root.

## Build

```
./gradlew assembleDebug
```

APK em `app/build/outputs/apk/debug/`. Instale e ative no LSPosed Manager, escopo: `android` (system_server). Reboot necessário.
