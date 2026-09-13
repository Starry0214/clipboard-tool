package de.robv.android.xposed;

/**
 * 编译期存根：运行时由宿主（LSPatch）提供真实实现。
 */
public final class AndroidAppHelper {

    private AndroidAppHelper() {
    }

    public static android.app.Application currentApplication() {
        throw new UnsupportedOperationException("stub");
    }
}