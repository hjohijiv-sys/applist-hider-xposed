package com.personal.applisthider;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;

import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hooka APIs de consulta de pacotes dentro do system_server (processo "android")
 * para que packages na lista de ocultos sumam de listagens e consultas diretas,
 * sem alterar o registro real do PackageManagerService.
 *
 * Alvo: Android 12 (API 31). Específico para essa versão — assinaturas internas
 * mudam entre releases do AOSP/fabricante.
 */
public class HiderModule implements IXposedHookLoadPackage {

    private static final String TAG = "[AppListHider]";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // Só atua dentro do processo do system_server.
        if (!"android".equals(lpparam.packageName)) {
            return;
        }

        Set<String> hidden = HiddenListStore.load();
        XposedBridge.log(TAG + " carregado, " + hidden.size() + " package(s) na lista de ocultos");

        hookAppsFilter(lpparam, hidden);
        hookComputerEngine(lpparam, hidden);
    }

    /**
     * AppsFilter#shouldFilterApplication é o ponto central de package visibility
     * desde o Android 11. Retornar true aqui faz o PMS tratar o package como
     * filtrado/invisível para o chamador, para praticamente todas as APIs públicas.
     *
     * Assinatura em API 31 (pode variar por fabricante — ver fallback abaixo):
     * boolean shouldFilterApplication(int callingUid, Object callingSetting,
     *                                  Object targetPkgSetting, int userId)
     */
    private void hookAppsFilter(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        try {
            Class<?> appsFilterClass = XposedHelpers.findClass(
                    "com.android.server.pm.AppsFilter", lpparam.classLoader);

            for (Method m : appsFilterClass.getDeclaredMethods()) {
                if (!"shouldFilterApplication".equals(m.getName())) continue;

                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            boolean original = (boolean) param.getResult();
                            if (original) return; // já filtrado, nada a fazer

                            String targetPkgName = extractPackageName(param.args);
                            if (targetPkgName != null && hidden.contains(targetPkgName)) {
                                param.setResult(true);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " erro no hook AppsFilter: " + t);
                        }
                    }
                });
            }
            XposedBridge.log(TAG + " hook em AppsFilter instalado");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " falha ao hookar AppsFilter (API pode ter mudado): " + t);
        }
    }

    /**
     * Tenta extrair o packageName de um PackageSetting/AndroidPackage passado
     * como argumento. Os nomes internos de campo variam por build; tenta
     * alguns caminhos comuns via reflection antes de desistir.
     */
    private String extractPackageName(Object[] args) {
        for (Object arg : args) {
            if (arg == null) continue;
            try {
                Object name = XposedHelpers.callMethod(arg, "getPackageName");
                if (name instanceof String) return (String) name;
            } catch (Throwable ignored) {}
            try {
                Object name = XposedHelpers.getObjectField(arg, "name");
                if (name instanceof String) return (String) name;
            } catch (Throwable ignored) {}
            try {
                Object name = XposedHelpers.getObjectField(arg, "packageName");
                if (name instanceof String) return (String) name;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * Hooks de segurança adicionais diretamente em ComputerEngine, para o caso
     * de chamadas que não passam pelo AppsFilter (ex.: getPackageInfo direto).
     * Filtra listas retornadas e força NameNotFoundException-like em consultas
     * pontuais de package oculto.
     */
    private void hookComputerEngine(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        try {
            Class<?> computerEngineClass = XposedHelpers.findClass(
                    "com.android.server.pm.ComputerEngine", lpparam.classLoader);

            // getInstalledPackages(int flags, int userId) -> ParceledListSlice<PackageInfo>
            XposedHelpers.findAndHookMethod(computerEngineClass, "getInstalledPackages",
                    int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            filterParceledListSlicePackageInfo(param, hidden);
                        }
                    });

            // getInstalledApplications(int flags, int userId, int callingUid) -> ParceledListSlice<ApplicationInfo>
            try {
                XposedHelpers.findAndHookMethod(computerEngineClass, "getInstalledApplications",
                        int.class, int.class, int.class, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                filterParceledListSliceApplicationInfo(param, hidden);
                            }
                        });
            } catch (NoSuchMethodError e) {
                XposedBridge.log(TAG + " assinatura getInstalledApplications diferente, pulando: " + e);
            }

            // getPackageInfo(String packageName, long flags, int userId) -> PackageInfo
            try {
                XposedHelpers.findAndHookMethod(computerEngineClass, "getPackageInfo",
                        String.class, long.class, int.class, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                String pkg = (String) param.args[0];
                                if (hidden.contains(pkg)) {
                                    param.setResult(null);
                                }
                            }
                        });
            } catch (NoSuchMethodError e) {
                XposedBridge.log(TAG + " assinatura getPackageInfo diferente, pulando: " + e);
            }

            XposedBridge.log(TAG + " hooks em ComputerEngine instalados");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " falha ao hookar ComputerEngine (API pode ter mudado): " + t);
        }
    }

    @SuppressWarnings("unchecked")
    private void filterParceledListSlicePackageInfo(XC_MethodHook.MethodHookParam param, Set<String> hidden) {
        try {
            Object slice = param.getResult();
            if (slice == null) return;
            List<PackageInfo> list = (List<PackageInfo>) XposedHelpers.callMethod(slice, "getList");
            if (list == null) return;
            Iterator<PackageInfo> it = list.iterator();
            while (it.hasNext()) {
                PackageInfo pi = it.next();
                if (pi != null && pi.packageName != null && hidden.contains(pi.packageName)) {
                    it.remove();
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " erro ao filtrar getInstalledPackages: " + t);
        }
    }

    @SuppressWarnings("unchecked")
    private void filterParceledListSliceApplicationInfo(XC_MethodHook.MethodHookParam param, Set<String> hidden) {
        try {
            Object slice = param.getResult();
            if (slice == null) return;
            List<ApplicationInfo> list = (List<ApplicationInfo>) XposedHelpers.callMethod(slice, "getList");
            if (list == null) return;
            Iterator<ApplicationInfo> it = list.iterator();
            while (it.hasNext()) {
                ApplicationInfo ai = it.next();
                if (ai != null && ai.packageName != null && hidden.contains(ai.packageName)) {
                    it.remove();
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " erro ao filtrar getInstalledApplications: " + t);
        }
    }
}
