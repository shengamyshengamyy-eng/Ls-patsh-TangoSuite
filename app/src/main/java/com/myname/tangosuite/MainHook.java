package com.myname.tangosuite;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }

        // Never hook our own module package
        if (ModuleConfig.MODULE_PKG.equals(lpparam.packageName)) {
            return;
        }

        // Rooted LSPosed compatibility: hook system_server ONLY for FLAG_SECURE
        if ("android".equals(lpparam.packageName)) {
            if (ModuleConfig.ENABLE_DISABLE_FLAG_SECURE) {
                DisableSecureHook.hookSystemServer(lpparam.classLoader);
            }
            return;
        }

        XposedBridge.log(ModuleConfig.TAG + "Loaded inside package: " + lpparam.packageName);

        if (ModuleConfig.ENABLE_DISABLE_FLAG_SECURE) {
            DisableSecureHook.hookApp(lpparam.classLoader);
        }

        CallAudioHook.hookApp();
    }
}
