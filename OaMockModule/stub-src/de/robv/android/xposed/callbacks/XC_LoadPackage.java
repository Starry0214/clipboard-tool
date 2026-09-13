package de.robv.android.xposed.callbacks;

/**
 * 编译期存根：运行时由宿主（LSPatch）提供真实实现。
 */
public abstract class XC_LoadPackage {

    public static class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public android.content.pm.ApplicationInfo appInfo;
        public boolean isFirstApplication;
        public de.robv.android.xposed.IXposedHookLoadPackage.LoadPackageParam original;
    }
}