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

        // A native copy is allowed only for an explicitly non-password control.
        // Preserve the UIA identity as multiple editors can share one HWND.
        public AutomationElement? CopySource()
        {
            if (!Matches()) return null;
            var element = AutomationElement.FocusedElement;
            if (element == null || element.Current.ProcessId != Pid || element.Current.IsPassword) return null;
            // Some non-editable controls omit the property instead of reporting false.
            var type = element.Current.ControlType;
            if (element.GetCurrentPropertyValue(AutomationElement.IsPasswordProperty, true) is not false &&
                type != ControlType.ListItem && type != ControlType.TreeItem && type != ControlType.List &&
                type != ControlType.Image && type != ControlType.Document && type != ControlType.Text) return null;
            return Matches() ? element : null;
        }

        public bool SameSource(AutomationElement original) =>
            CopySource() is { } current && Automation.Compare(original, current);

        public string? Selection(Action<AutomationElement> unavailable)
        {
            if (!Matches()) return null;
            var element = AutomationElement.FocusedElement;
            if (element == null || element.Current.ProcessId != Pid || element.Current.IsPassword) return null;
            string? text = null;
            if (element.TryGetCurrentPattern(TextPattern.Pattern, out var pattern))
            {
                var ranges = ((TextPattern)pattern).GetSelection();
                if (ranges.Length > 1) return null;
                if (ranges.Length == 1) text = ranges[0].GetText(100001);
            }
            if (string.IsNullOrEmpty(text)) unavailable(element);
            return Matches() && SecureClipStore.Valid(text) ? text : null;
        }

        public static bool PasteKeysReleased() =>
            KeysReleased() && GetAsyncKeyState(0x11) >= 0 && GetAsyncKeyState('V') >= 0;

        public static bool KeysReleased() =>
            new[] { 0x43, 0x10, 0x12, 0x5B, 0x5C }.All(k => GetAsyncKeyState(k) >= 0);

        public bool ReplayCopy()
        {
            if (!KeysReleased() || !Matches()) return false;
            bool held = GetAsyncKeyState(0x11) < 0;
            INPUT[] keys = held ? [Key('C', false), Key('C', true)] :
                [Key(0x11, false), Key('C', false), Key('C', true), Key(0x11, true)];
            var sent = SendInput((uint)keys.Length, keys, Marshal.SizeOf<INPUT>());
            if (sent > 0 && sent < keys.Length)
            {
                Send(Key('C', true));
                if (!held) Send(Key(0x11, true));
            }
            return sent == keys.Length;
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
