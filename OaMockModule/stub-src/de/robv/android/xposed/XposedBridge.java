package de.robv.android.xposed;

import java.lang.reflect.Member;
import java.util.Set;

/**
 * 编译期存根：运行时由宿主（LSPatch）提供真实实现。
 * hookAllMethods 真实返回 Set&lt;XC_MethodHook.Unhook&gt;（曾误写为 Unhook → NoSuchMethodError）。
 */
public final class XposedBridge {

    private XposedBridge() {
    }

    public static void log(String text) {
    }

    public static void log(Throwable t) {
    }

    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> clazz, String methodName, XC_MethodHook callback) {
        throw new UnsupportedOperationException("stub");
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        throw new UnsupportedOperationException("stub");
    }
}