using System.Runtime.InteropServices;
using System.Windows.Automation;
using IfboardWin.Services;

namespace IfboardWin;

public partial class ClipPanelWindow
{
    [StructLayout(LayoutKind.Sequential)]
    private struct ThreadFocus
    {
        public int Size, Flags;
        public IntPtr Active, Focus, Capture, Menu, Move, Caret;
        public RECT Bounds;
    }

    [DllImport("user32.dll")] private static extern bool GetGUIThreadInfo(uint thread, ref ThreadFocus info);

    internal readonly record struct PrivateTarget(IntPtr Window, uint Pid, IntPtr Focus)
    {
        public static PrivateTarget From(IntPtr hwnd)
        {
            var tid = GetWindowThreadProcessId(hwnd, out var pid);
            var info = new ThreadFocus { Size = Marshal.SizeOf<ThreadFocus>() };
            if (hwnd == 0 || tid == 0 || pid == Environment.ProcessId || !GetGUIThreadInfo(tid, ref info) ||
                info.Focus == 0 || info.Active != hwnd) return default;
            return new(hwnd, pid, info.Focus);
        }

        public bool Matches() => Window != 0 && GetForegroundWindow() == Window && From(Window) == this;

        public async Task<bool> Restore()
        {
            if (Window == 0 || Elevation.BlocksInput(Pid)) return false;
            if (GetForegroundWindow() != Window) SetForegroundWindow(Window);
            for (int i = 0; i < 30 && GetForegroundWindow() != Window; i++) await Task.Delay(10);
            await WaitModifiersReleasedAsync();
            return Matches();
        }

        public string? Selection()
        {
            if (!Matches()) return null;
            var element = AutomationElement.FocusedElement;
            if (element == null || element.Current.ProcessId != Pid || element.Current.IsPassword ||
                !element.TryGetCurrentPattern(TextPattern.Pattern, out var pattern)) return null;
            var ranges = ((TextPattern)pattern).GetSelection();
            var text = ranges.Length == 1 ? ranges[0].GetText(100001) : null;
            return Matches() && SecureClipStore.Valid(text) ? text : null;
        }

        public bool Type(string text)
        {
            if (!Matches() || !SecureClipStore.Valid(text)) return false;
            // Unicode input only. Never fall back to Ctrl+V or re-populate the public clipboard.
            var input = new INPUT[text.Length * 2];
            try
            {
                for (int i = 0; i < text.Length; i++)
                {
                    input[2 * i] = new INPUT { type = 1, ki = new KEYBDINPUT { wScan = text[i], dwFlags = 4 } };
                    input[2 * i + 1] = new INPUT { type = 1, ki = new KEYBDINPUT { wScan = text[i], dwFlags = 6 } };
                }
                return Matches() && SendInput((uint)input.Length, input, Marshal.SizeOf<INPUT>()) == input.Length;
            }
            finally { Array.Clear(input); }
        }
    }
}
