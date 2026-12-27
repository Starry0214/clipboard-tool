using System.Diagnostics;
using System.Runtime.InteropServices;

namespace ClipboardTool;

/// <summary>
/// 低级键盘钩子（WH_KEYBOARD_LL）：用于拦截系统硬绑定的 Win 组合键（如 Win+V）。
/// 按下匹配的组合键时触发事件并吞掉按键，阻止系统响应。
/// </summary>
public sealed class KeyboardHook : IDisposable
{
    private const int WH_KEYBOARD_LL = 13;
    private const int WM_KEYDOWN = 0x0100;
    private const int WM_KEYUP = 0x0101;
    private const int WM_SYSKEYDOWN = 0x0104;
    private const int WM_SYSKEYUP = 0x0105;

    private const int VK_LWIN = 0x5B;
    private const int VK_RWIN = 0x5C;
    private const int VK_CONTROL = 0x11;
    private const int VK_MENU = 0x12;
    private const int VK_F13 = 0x7C; // 幽灵键：无系统动作/IME 不响应，标准扫描码 0x64，用于消耗 Win 按下防开始菜单（不用 F24——部分 OEM 键盘保留给显示类功能，注入它偶发触发系统手势灰屏）
    private const int VK_SHIFT = 0x10;

    private delegate IntPtr LowLevelKeyboardProc(int nCode, IntPtr wParam, IntPtr lParam);

    private readonly LowLevelKeyboardProc _proc;
    private IntPtr _hookId;
    private uint _mods;
    private uint _vk;
    // 组合键按下后尚未松开（自动重复的按下只吞掉不触发，防止长按导致悬浮窗闪开/闪关）
    private bool _chordKeyDown;
    // 上一次匹配的组合键 keydown 时刻（Environment.TickCount64）：用于超时解除“按住”锁存，
    // keyup 丢失（被其他低级钩子/提权窗口吞掉）时不会永久卡住导致 Win+V 呼不出。
    private long _lastChordDownTick;
    private int _lastInstallError;

    public event Action? HotkeyPressed;

    public KeyboardHook() => _proc = HookCallback;

    public void Start()
    {
        Install(replaceExisting: false);
        if (_hookId != IntPtr.Zero)
            Log.Info("低级键盘钩子已安装");
    }

    /// <summary>重新安装低级钩子（Windows 可能在回调超时后静默摘钩，定时调用可自愈）。
    /// 新钩子装好后再摘旧钩子，避免中间出现无钩子空窗。</summary>
    public void Refresh()
    {
        if (_vk == 0)
            return;
        Install(replaceExisting: true);
    }

    private void Install(bool replaceExisting)
    {
        try
        {
            using var curProcess = Process.GetCurrentProcess();
            using var curModule = curProcess.MainModule!;
            var hook = SetWindowsHookEx(WH_KEYBOARD_LL, _proc, GetModuleHandle(curModule.ModuleName), 0);
            if (hook == IntPtr.Zero)
            {
                var err = Marshal.GetLastWin32Error();
                if (_lastInstallError != err)
                {
                    _lastInstallError = err;
                    Log.Error($"低级键盘钩子安装失败 win32={err}");
                }
                return;
            }
            if (_lastInstallError != 0)
            {
                Log.Info("低级键盘钩子已重新安装成功");
                _lastInstallError = 0;
            }
            var old = _hookId;
            _hookId = hook;
            if (old != IntPtr.Zero && replaceExisting)
                UnhookWindowsHookEx(old);
        }
        catch (Exception ex)
        {
            Log.Error("低级键盘钩子安装异常", ex);
        }
    }

    /// <summary>设置要拦截的组合键（mods 含 MOD_WIN 时启用拦截）。</summary>
    public void Configure(uint mods, uint vk)
    {
        _mods = mods;
        _vk = vk;
        _chordKeyDown = false;
        _lastChordDownTick = 0;
    }

    public void Stop()
    {
        if (_hookId != IntPtr.Zero)
        {
            UnhookWindowsHookEx(_hookId);
            _hookId = IntPtr.Zero;
        }
    }

    private IntPtr HookCallback(int nCode, IntPtr wParam, IntPtr lParam)
    {
        if (nCode >= 0 && _vk != 0)
        {
            var msg = (int)wParam;
            var vkCode = Marshal.ReadInt32(lParam);

            // 重要：Win 键的按下/松开必须原样放行，绝不能吞（吞掉 Win 松开=系统认为 Win 永远按下，
            // 之后所有按键都会变成 Win 组合键——卡 Win 键回归）。Win+V 被消耗后防弹开始菜单，
            // 靠下方注入一次的 F13 幽灵键（Win+F13 无任何默认动作）让系统认为 Win 已用于组合键。
            var isDown = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
            var isUp = msg == WM_KEYUP || msg == WM_SYSKEYUP;
            if (vkCode == _vk && (isDown || isUp))
            {
                if (isUp)
                {
                    _chordKeyDown = false;
                    if (ModsMatch())
                        return (IntPtr)1; // Win 仍按住时的组合键抬起也吞掉
                }
                else if (ModsMatch())
                {
                    var now = Environment.TickCount64;
                    // 自动重复判定改用“距上次 keydown 的间隔”，不再只靠 V 抬起解锁：
                    // 按住时系统连发 keydown（几十毫秒一次）会刷新 _lastChordDownTick，不会重复触发；
                    // keyup 丢失时超过 1.5s 未再收到 keydown 自动解除锁存，下一次真实按下照常触发。
                    if (_chordKeyDown && now - _lastChordDownTick < 1500)
                    {
                        _lastChordDownTick = now;
                        return (IntPtr)1;
                    }
                    _chordKeyDown = true;
                    _lastChordDownTick = now;
                    try
                    {
                        HotkeyPressed?.Invoke();
                    }
                    catch (Exception ex)
                    {
                        Log.Error("热键回调异常", ex);
                    }
                    // 注入一次 F13 幽灵键按下/松开：让系统认为这是组合键（Win+F13 无任何默认动作），
                    // 避免 Win 松开时被判定为单独按下而弹出开始菜单；F24 曾有带入灰色系统手势的嫌疑故弃用
                    keybd_event(VK_F13, 0, 0, UIntPtr.Zero);
                    keybd_event(VK_F13, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
                    // 长按自动重复的按下：只吞掉不触发（防止悬浮窗反复开/关）
                    return (IntPtr)1;
                }
            }
        }
        return CallNextHookEx(_hookId, nCode, wParam, lParam);
    }

    private bool ModsMatch()
    {
        bool win = IsDown(VK_LWIN) || IsDown(VK_RWIN);
        bool ctrl = IsDown(VK_CONTROL);
        bool alt = IsDown(VK_MENU);
        bool shift = IsDown(VK_SHIFT);
        return ((_mods & NativeMethods.MOD_WIN) != 0) == win
            && ((_mods & NativeMethods.MOD_CONTROL) != 0) == ctrl
            && ((_mods & NativeMethods.MOD_ALT) != 0) == alt
            && ((_mods & NativeMethods.MOD_SHIFT) != 0) == shift;
    }

    private static bool IsDown(int vk) => (GetAsyncKeyState(vk) & 0x8000) != 0;

    public void Dispose() => Stop();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SetWindowsHookEx(int idHook, LowLevelKeyboardProc lpfn, IntPtr hMod, uint dwThreadId);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool UnhookWindowsHookEx(IntPtr hhk);

    [DllImport("user32.dll")]
    private static extern IntPtr CallNextHookEx(IntPtr hhk, int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr GetModuleHandle(string lpModuleName);

    [DllImport("user32.dll")]
    private static extern short GetAsyncKeyState(int vKey);

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

    private const uint KEYEVENTF_KEYUP = 0x0002;
}
