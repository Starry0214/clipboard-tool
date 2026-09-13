package de.robv.android.xposed;

/**
 * 编译期存根：运行时由宿主（LSPatch）提供真实实现。
 */
public interface IXposedHookLoadPackage {

    void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam lpp) throws Throwable;

    class LoadPackageParam {
    }
}