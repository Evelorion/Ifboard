using System.Runtime.InteropServices;
using WinForms = System.Windows.Forms;

namespace IfboardWin.Services;

public sealed partial class ClipboardSyncService
{
    [DllImport("user32.dll")] private static extern bool OpenClipboard(IntPtr owner);
    [DllImport("user32.dll")] private static extern bool CloseClipboard();
    [DllImport("user32.dll")] private static extern bool EmptyClipboard();

    internal static bool SavingText => _monitorDebounce?.IsEnabled == true || pendingWrites > 0;
    private static int pendingWrites;
    internal static bool Monitoring => _monitor != null;
    private static readonly SemaphoreSlim CaptureQueue = new(1, 1);
    private static void CaptureWarning(string detail) =>
        (System.Windows.Application.Current as App)?.ShowTrayNotification("安全剪贴板", detail, true);

    internal static bool MayClear(ClipPrivacy policy, ClipPrivacy? current, uint saved, uint now) =>
        policy.Clear && policy.AutoCapture && ReferenceEquals(policy, current) && saved != 0 && saved == now;

    // Called on the STA dispatcher. The plaintext never enters the ordinary history or network queues.
    private static async Task CaptureSecureAsync(ClipPrivacy policy, uint sequence)
    {
        if (!policy.AutoCapture || sequence == 0) return;
        var vault = SecureClipStore.Local;
        pendingWrites++;
        try
        {
            string? text = null;
            for (int i = 0; i < 4; i++)
            {
                if (sequence != GetClipboardSequenceNumber() || !ReferenceEquals(policy, vault.Options)) return;
                try
                {
                    var obj = WinForms.Clipboard.GetDataObject();
                    if (obj == null || IsSensitiveClipboardObject(obj, strict: true) ||
                        obj.GetDataPresent(WinForms.DataFormats.FileDrop) ||
                        obj.GetDataPresent(WinForms.DataFormats.Bitmap) || obj.GetDataPresent("PNG") ||
                        !obj.GetDataPresent(WinForms.DataFormats.UnicodeText)) return;
                    text = obj.GetData(WinForms.DataFormats.UnicodeText) as string;
                    break;
                }
                catch (ExternalException) when (i < 3) { await Task.Delay(40); }
            }
            if (text == null || !SecureClipStore.Valid(text) || GetClipboardSequenceNumber() != sequence) return;
            if (!await CaptureQueue.WaitAsync(0))
            {
                // Bound the amount of pending plaintext. On overload keep the system copy untouched.
                if (!await CaptureQueue.WaitAsync(500)) { CaptureWarning("转存繁忙，未清空系统剪贴板。"); return; }
            }
            try
            {
                if (!ReferenceEquals(policy, vault.Options)) return;
                await Task.Run(() => vault.Save(text));
                for (int i = 0; i < 4; i++)
                {
                    if (_monitor == null || !MayClear(policy, vault.Options, sequence, GetClipboardSequenceNumber())) return;
                    if (OpenClipboard(_monitor.Handle))
                    {
                        try
                        {
                            // Hold the clipboard lock across the final sequence check and EmptyClipboard.
                            if (!MayClear(policy, vault.Options, sequence, GetClipboardSequenceNumber())) return;
                            if (EmptyClipboard()) return;
                        }
                        finally { CloseClipboard(); }
                    }
                    await Task.Delay(40);
                }
                CaptureWarning("已加密保存，但系统剪贴板未能清空。");
            }
            finally { CaptureQueue.Release(); }
        }
        catch { CaptureWarning("未能完成转存，请检查安全历史和系统剪贴板。"); }
        finally { pendingWrites--; }
    }
}
