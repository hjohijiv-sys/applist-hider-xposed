package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.*;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class NetworkPolicyHook {
    private NetworkPolicyHook() { }

    static void hookNetworkPolicyManagerService(XC_LoadPackage.LoadPackageParam lpparam) {
        HookStatusStore.begin("NetworkPolicy");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.net.NetworkPolicyManagerService", lpparam.classLoader);
            int publicSetterCount = 0;
            int threeArgCount = 0;
            int fourArgCount = 0;
            int rulesUpdateCount = 0;

            for (Method method : cls.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();

                if ("setUidPolicy".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 2 && p[0] == int.class && p[1] == int.class
                        && java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            enforceHiddenNetworkPolicyWrite(param, 1, "public-setUidPolicy");
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            networkPolicyServiceForReconciliation = param.thisObject;
                            if (!networkPolicyReconciliationRunning.get()) {
                                reconcileHiddenNetworkPolicies(param.thisObject,
                                        "public-setUidPolicy");
                            }
                        }
                    });
                    publicSetterCount++;
                } else if ("setUidPolicyUncheckedUL".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 3 && p[0] == int.class
                        && p[1] == int.class && p[2] == boolean.class) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            enforceHiddenNetworkPolicyWrite(
                                    param, 1, "internal-3-arg-setUidPolicyUncheckedUL");
                        }
                    });
                    threeArgCount++;
                } else if ("setUidPolicyUncheckedUL".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 4 && p[0] == int.class
                        && p[1] == int.class && p[2] == int.class
                        && p[3] == boolean.class) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            enforceHiddenNetworkPolicyWrite(
                                    param, 2, "internal-4-arg-setUidPolicyUncheckedUL");
                        }
                    });
                    fourArgCount++;
                } else if ("updateRulesForRestrictBackgroundUL".equals(method.getName())
                        && method.getReturnType() == void.class && p.length == 0) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            networkPolicyServiceForReconciliation = param.thisObject;
                            runNetworkPolicyFailClosedSelfTestIfRequested(param.thisObject);
                            reconcileHiddenNetworkPolicies(param.thisObject,
                                    "restrict-background-rules");
                        }
                    });
                    rulesUpdateCount++;
                }
            }

            boolean ok = publicSetterCount == 1 && threeArgCount > 0
                    && fourArgCount > 0 && rulesUpdateCount > 0;
            HookStatusStore.record("NetworkPolicy", ok,
                    "setUidPolicy(public)=" + publicSetterCount
                            + ", setUidPolicyUncheckedUL(3)=" + threeArgCount
                            + ", setUidPolicyUncheckedUL(4)=" + fourArgCount
                            + ", updateRulesForRestrictBackgroundUL=" + rulesUpdateCount
                            + ", failClosed=app-UID writes blocked while snapshot unavailable");
            XposedBridge.log(TAG + " NetworkPolicy hooks: public-setter=" + publicSetterCount
                    + ", internal-3-arg=" + threeArgCount
                    + ", internal-4-arg=" + fourArgCount
                    + ", rules-update=" + rulesUpdateCount);
        } catch (Throwable t) {
            HookStatusStore.record("NetworkPolicy", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook NetworkPolicyManagerService: " + t);
        }
    }
}
