package com.myname.tangosuite;

import android.app.Activity;
import android.os.Build;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Removes FLAG_SECURE restrictions inside target apps (non-root LSPatch Local Mode)
 * and inside system_server (rooted LSPosed Mode).
 */
public final class DisableSecureHook {

    private static final int FLAG_SECURE = WindowManager.LayoutParams.FLAG_SECURE;

    private DisableSecureHook() {}

    public static void hookApp(ClassLoader classLoader) {
        hookWindow();
        hookSurfaceView();
        hookWindowManagerGlobal(classLoader);
        hookRecentsScreenshot();
    }

    public static void hookSystemServer(ClassLoader classLoader) {
        try {
            Class<?> windowStateClass = XposedHelpers.findClass(
                    "com.android.server.wm.WindowState",
                    classLoader
            );
            XposedHelpers.findAndHookMethod(
                    windowStateClass,
                    "isSecureLocked",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(false);
                        }
                    }
            );
            XposedBridge.log(ModuleConfig.TAG + "Hooked WindowState.isSecureLocked");
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "WindowState.isSecureLocked hook failed: " + t.getMessage());
        }
    }

    private static void hookWindow() {
        try {
            XposedHelpers.findAndHookMethod(
                    Window.class,
                    "setFlags",
                    int.class,
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int flags = (int) param.args[0];
                            // Strip FLAG_SECURE from flags while preserving mask so
                            // setFlags(0, FLAG_SECURE) actively clears any existing flag.
                            param.args[0] = flags & ~FLAG_SECURE;
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "Window.setFlags hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(
                    Window.class,
                    "addFlags",
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int flags = (int) param.args[0];
                            param.args[0] = flags & ~FLAG_SECURE;
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "Window.addFlags hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(
                    Window.class,
                    "setAttributes",
                    WindowManager.LayoutParams.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) param.args[0];
                            if (lp != null) {
                                lp.flags &= ~FLAG_SECURE;
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "Window.setAttributes hook failed: " + t.getMessage());
        }
    }

    private static void hookSurfaceView() {
        try {
            XposedHelpers.findAndHookMethod(
                    SurfaceView.class,
                    "setSecure",
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.args[0] = false;
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "SurfaceView.setSecure hook failed: " + t.getMessage());
        }
    }

    private static void hookWindowManagerGlobal(ClassLoader classLoader) {
        try {
            Class<?> wmgClass = XposedHelpers.findClass(
                    "android.view.WindowManagerGlobal",
                    classLoader
            );

            XC_MethodHook stripSecureParamsHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null) {
                        return;
                    }
                    for (Object arg : param.args) {
                        if (arg instanceof WindowManager.LayoutParams) {
                            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) arg;
                            lp.flags &= ~FLAG_SECURE;
                        }
                    }
                }
            };

            XposedBridge.hookAllMethods(wmgClass, "addView", stripSecureParamsHook);
            XposedBridge.hookAllMethods(wmgClass, "updateViewLayout", stripSecureParamsHook);
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "WindowManagerGlobal hook failed: " + t.getMessage());
        }
    }

    private static void hookRecentsScreenshot() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    Activity.class,
                    "setRecentsScreenshotEnabled",
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.args[0] = true;
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "setRecentsScreenshotEnabled hook failed: " + t.getMessage());
        }
    }
}
