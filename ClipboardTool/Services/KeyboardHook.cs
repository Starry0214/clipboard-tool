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
    private const int VK_SHIFT = 0x10;

    private delegate IntPtr LowLevelKeyboardProc(int nCode, IntPtr wParam, IntPtr lParam);

    private readonly LowLevelKeyboardProc _proc;
    private IntPtr _hookId;
    private uint _mods;
    private uint _vk;
    // 组合键按下后尚未松开（自动重复的按下只吞掉不触发，防止长按导致悬浮窗闪开/闪关）
    private bool _chordKeyDown;
    // 组合键被吞后，随后的 Win 松开也要吞掉（防系统看到裸 Win 松开弹开始菜单/判定组合键）
    private bool _winConsumed;

    public event Action? HotkeyPressed;

    public KeyboardHook() => _proc = HookCallback;

    public void Start()
    {
        using var curProcess = Process.GetCurrentProcess();
        using var curModule = curProcess.MainModule!;
        _hookId = SetWindowsHookEx(WH_KEYBOARD_LL, _proc, GetModuleHandle(curModule.ModuleName), 0);
    }

    /// <summary>设置要拦截的组合键（mods 含 MOD_WIN 时启用拦截）。</summary>
    public void Configure(uint mods, uint vk)
    {
        _mods = mods;
        _vk = vk;
        _chordKeyDown = false;
        _winConsumed = false;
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

            // 组合键已吞掉后，把随后的 Win 松开也吞掉：系统永远不会看到“裸 Win 松开”，
            // 不会弹开始菜单，也不会把 Win+V 的任何残腿判定为完整组合键
            if ((msg == WM_KEYUP || msg == WM_SYSKEYUP)
                && (vkCode == VK_LWIN || vkCode == VK_RWIN) && _winConsumed)
            {
                _winConsumed = false;
                return (IntPtr)1;
            }

            var isDown = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
            var isUp = msg == WM_KEYUP || msg == WM_SYSKEYUP;
            if (vkCode == _vk && (isDown || isUp))
            {
                if (isUp)
                {
                    _chordKeyDown = false;
                    if (ModsMatch())
                        return (IntPtr)1; // 组合键抬起也吞掉（防系统按松开事件触发 Win+V）
                }
                else if (ModsMatch())
                {
                    if (!_chordKeyDown)
                    {
                        _chordKeyDown = true;
                        HotkeyPressed?.Invoke();
                        // 注入一次 Shift 按下/松开：让系统认为这是组合键（Win+Shift 无默认动作），
                        // 兜底避免 Win 松开时被判定为单独按下而弹出开始菜单
                        keybd_event(VK_SHIFT, 0, 0, UIntPtr.Zero);
                        keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
                        _winConsumed = true;
                    }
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