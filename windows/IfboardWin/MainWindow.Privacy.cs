using System.Windows;
using System.Windows.Interop;
using IfboardWin.Services;
using Windows.Security.Credentials.UI;

namespace IfboardWin;

internal static class ClipboardConsent
{
    public static async Task<bool> Verify(Window owner)
    {
        try
        {
            if (await UserConsentVerifier.CheckAvailabilityAsync() != UserConsentVerifierAvailability.Available)
                return false;
            var hwnd = new WindowInteropHelper(owner).Handle;
            return hwnd != 0 && await UserConsentVerifierInterop.RequestVerificationForWindowAsync(
                hwnd, "验证身份以使用 Ifboard 安全剪贴板") == UserConsentVerificationResult.Verified;
        }
        catch { return false; }
    }
}

public partial class MainWindow
{
    private bool changingPrivacy;

    private void RefreshPrivacy()
    {
        var store = SecureClipStore.Local;
        var policy = store.Options ?? new ClipPrivacy();
        PrivateEnabled.IsChecked = store.Enabled;
        PrivateCapture.IsChecked = policy.AutoCapture;
        PrivateClear.IsChecked = policy.Clear;
        PrivateMask.IsChecked = policy.Mask;
        PrivateHello.IsChecked = policy.Hello;
        PrivateExpire.IsChecked = policy.Expire;
        PrivateMask.IsEnabled = PrivateHello.IsEnabled = PrivateExpire.IsEnabled =
            PrivateCapture.IsEnabled = store.Enabled && !changingPrivacy;
        PrivateClear.IsEnabled = PrivateCapture.IsEnabled && policy.AutoCapture;
        PrivateEnabled.IsEnabled = !changingPrivacy;
        RefreshPrivateCopy(AppSettingsService.Load());
    }

    private async void Privacy_Click(object sender, RoutedEventArgs args)
    {
        if (_isBindingUi || !IsLoaded || changingPrivacy) return;
        var store = SecureClipStore.Local;
        var old = store.Options;
        ClipPrivacy? next = PrivateEnabled.IsChecked == true ? new(
            PrivateClear.IsChecked == true, PrivateMask.IsChecked == true, PrivateHello.IsChecked == true,
            PrivateCapture.IsChecked == true, PrivateExpire.IsChecked == true,
            PrivateFallback.IsChecked == true && PrivateClear.IsChecked == true && PrivateCapture.IsChecked == true) : null;
        changingPrivacy = true;
        RefreshPrivacy();
        try
        {
            if (next?.CanFallback == true && old?.CanFallback != true && MessageBox.Show(this,
                "摘录失败时将尝试系统复制，其他应用、Win+V 和云同步可能保留内容。转存失败或内容不受支持时不会清空。确定开启？",
                "Ctrl+C 兼容模式", MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No) != MessageBoxResult.Yes) return;
            if (old == null && MessageBox.Show(this,
                "开启后仅自动转存文字。加密成功后默认清空系统剪贴板，改用 Alt+V 私密粘贴。\n\n" +
                "Windows 自带的历史和云同步不受 Ifboard 控制。敏感内容建议选中文字后按 Alt+V，使用安全摘录。",
                "开启安全剪贴板", MessageBoxButton.OKCancel, MessageBoxImage.Information) != MessageBoxResult.OK) return;
            if ((old?.Hello == true || next?.Hello == true) && !await ClipboardConsent.Verify(this))
            {
                ShowToast("Windows Hello 不可用或未通过验证，设置未更改");
                return;
            }
            if (next?.Expire == true && old?.Expire != true && MessageBox.Show(this,
                "清除超过 7 天的未固定记录？此操作无法撤销。", "自动清理",
                MessageBoxButton.OKCancel, MessageBoxImage.Warning) != MessageBoxResult.OK) return;
            var app = Application.Current as App;
            app?.CloseClipPanelIfOpen();
            store.Configure(next);
            if (next?.Expire == true) store.ExpireOld();
            app?.RefreshFeatureEntries();
            ShowToast(next == null ? "已恢复普通剪贴板，加密历史仍保留在本机" : "安全剪贴板设置已保存");
        }
        catch { ShowToast("无法应用设置，请检查本机存储"); }
        finally
        {
            changingPrivacy = false;
            RefreshClipboardSyncUi();
        }
    }
}
