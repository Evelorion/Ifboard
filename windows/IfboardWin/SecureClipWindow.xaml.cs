using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Threading;
using IfboardWin.Services;
using Microsoft.Win32;

namespace IfboardWin;

internal partial class SecureClipWindow : Window
{
    [DllImport("user32.dll")] private static extern bool SetWindowDisplayAffinity(IntPtr window, uint affinity);
    private static SecureClipWindow? active;
    private static readonly SecureClipStore Vault = SecureClipStore.Local;
    private readonly ClipPanelWindow.PrivateTarget target;
    private readonly ClipPrivacy policy;
    private bool unlocked, dialog, closed;
    private readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromSeconds(60) };
    private sealed class Row(PrivateClip entry, bool mask)
    {
        public PrivateClip Entry => entry;
        public string Label => mask ? "••••••••" : entry.Text[..Math.Min(entry.Text.Length, 180)].ReplaceLineEndings(" ");
        public string Meta => (entry.Pinned ? "已固定   ·   " : "") +
            DateTimeOffset.FromUnixTimeMilliseconds(entry.Timestamp).LocalDateTime.ToString("MM-dd  HH:mm:ss") +
            $"   ·   {entry.Text.Length} 字符";
    }

    public static void Dismiss() => active?.Close();

    public static void Toggle(IntPtr hwnd, int? pin = null)
    {
        if (active != null) { Dismiss(); return; }
        if (Vault.Options is not { } options) return;
        active = new(ClipPanelWindow.PrivateTarget.From(hwnd), options, pin);
        active.Show();
        active?.Activate();
    }

    private static bool capturing, pasting;

    internal static async Task PasteLatestShortcutAsync(IntPtr hwnd)
    {
        if (pasting || active != null || Vault.PolicyError || Vault.Options is not { } options) return;
        try
        {
            var source = ClipPanelWindow.PrivateTarget.From(hwnd);
            if (!source.Matches() || Elevation.BlocksInput(source.Pid))
            {
                Warn("当前窗口无法接收私密粘贴。");
                return;
            }
            if (options.Hello)
            {
                active = new(source, options, null, pasteOnly: true);
                active.Show();
                active?.Activate();
                return;
            }
            await PasteLatestAsync(source, options);
        }
        catch { Warn("无法开始私密粘贴。"); }
    }

    private static async Task PasteLatestAsync(ClipPanelWindow.PrivateTarget source, ClipPrivacy options)
    {
        if (pasting) return;
        pasting = true;
        try
        {
            bool Current() => source.Matches() && ReferenceEquals(options, Vault.Options) && !Vault.PolicyError;
            bool Busy() => capturing || ClipboardSyncService.SavingText ||
                !ClipPanelWindow.PrivateTarget.PasteKeysReleased();
            // Wait for a preceding Ctrl+C and for physical key-up. Never synthesize
            // key releases, restore another window or read the public clipboard.
            await Task.Delay(35);
            for (int i = 0; i < 200 && Current() && Busy(); i++) await Task.Delay(10);
            if (!Current() || Busy() || !Features.ClipboardEnabled())
            {
                Warn("按键未松开、复制尚未完成或窗口已变化，未粘贴。");
                return;
            }
            var text = Vault.LatestText();
            if (text == null) { Warn("安全剪贴板暂无文字。"); return; }
            if (!Current() || Busy() || !source.Type(text)) Warn("输入框已变化或输入未完成。");
        }
        catch { Warn("读取安全文字失败，未使用系统剪贴板。"); }
        finally { pasting = false; }
    }

    internal static async Task CaptureShortcutAsync(IntPtr hwnd)
    {
        if (capturing || active != null || Vault.PolicyError || Vault.Options is not { } options) return;
        try
        {
            var source = ClipPanelWindow.PrivateTarget.From(hwnd);
            if (!source.Matches() || Elevation.BlocksInput(source.Pid))
            {
                Warn("无法读取当前窗口的选区，未执行普通复制。");
                return;
            }
            if (options.Hello)
            {
                // Use the same protected Hello owner, without loading or showing history.
                active = new(source, options, null, captureOnly: true);
                active.Show();
                active?.Activate();
                return;
            }
            await CaptureAsync(source, options, restore: false, confirm: false);
        }
        catch { Warn("无法开始安全摘录，未执行普通复制。"); }
    }

    internal SecureClipWindow(ClipPanelWindow.PrivateTarget original, ClipPrivacy options, int? pin,
        bool captureOnly = false, bool pasteOnly = false)
    {
        target = original;
        policy = options;
        InitializeComponent();
        if (captureOnly || pasteOnly)
        {
            Title = pasteOnly ? "Ifboard · 私密粘贴" : "Ifboard · 安全摘录";
            Body.Visibility = Visibility.Hidden;
            MinWidth = Width = 360;
            MinHeight = Height = 100;
        }
        Paste.IsEnabled = Capture.IsEnabled = target.Window != 0;
        SourceInitialized += (_, _) => Protect(this);
        Loaded += async (_, _) =>
        {
            if (policy.Hello && !await ClipboardConsent.Verify(this))
            {
                Warn("Windows Hello 验证未通过，安全历史未打开。");
                if (!closed) Close();
                return;
            }
            if (closed) return;
            if (!ReferenceEquals(Vault.Options, policy)) { Close(); return; }
            if (pasteOnly)
            {
                Close();
                for (int i = 0; i < 30 && !target.Matches(); i++) await Task.Delay(10);
                await PasteLatestAsync(target, policy);
                return;
            }
            if (captureOnly)
            {
                Close();
                await CaptureAsync(target, policy, restore: true, confirm: false);
                return;
            }
            Activate();
            if (!IsActive) { Close(); return; }
            unlocked = true;
            Body.IsEnabled = true;
            Vault.Changed += Changed;
            Refresh();
            if (pin is int index)
            {
                var match = Rows.Items.Cast<Row>().Where(r => r.Entry.Pinned).ElementAtOrDefault(index);
                if (match == null) Status.Text = $"没有第 {index + 1} 个固定条目";
                else { Rows.SelectedItem = match; await PasteAsync(); return; }
            }
            Query.Focus();
            timer.Start();
        };
        timer.Tick += (_, _) => Close();
        PreviewMouseDown += (_, _) => ResetTimer();
        Deactivated += (_, _) => { if (unlocked && !dialog && !closed) Close(); };
        Closing += (_, _) => closed = true;
        Closed += (_, _) =>
        {
            closed = true;
            unlocked = false;
            timer.Stop();
            Vault.Changed -= Changed;
            Rows.ItemsSource = null;
            Query.Clear();
            Detail.Text = "";
            active = null;
        };
    }

    private static void Protect(Window window)
    {
        var hwnd = new WindowInteropHelper(window).Handle;
        if (!SetWindowDisplayAffinity(hwnd, 0x11)) SetWindowDisplayAffinity(hwnd, 1);
    }

    private void ResetTimer() { timer.Stop(); if (unlocked && !dialog) timer.Start(); }

    private static void Warn(string message) =>
        (Application.Current as App)?.ShowTrayNotification("安全剪贴板", message, true);

    private void Changed() => Dispatcher.BeginInvoke(() =>
    {
        if (!unlocked) return;
        if (!ReferenceEquals(Vault.Options, policy)) Close();
        else Refresh();
    });

    private void Refresh()
    {
        if (!unlocked) return;
        try
        {
            var selected = (Rows.SelectedItem as Row)?.Entry.Text;
            string query = Query.Text.Trim();
            var rows = Vault.Snapshot().Where(e => e.Text.Contains(query, StringComparison.OrdinalIgnoreCase))
                .Select(e => new Row(e, policy.Mask)).ToList();
            Rows.ItemsSource = rows;
            Rows.SelectedItem = rows.Find(r => r.Entry.Text == selected) ?? rows.FirstOrDefault();
            Empty.Text = query == "" ? "还没有记录。选中文字后按 Alt+V，再点「安全摘录」。" : "没有匹配的记录";
            Empty.Visibility = rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            Status.Text = $"{rows.Count} 条  ·  输入搜索，Esc 关闭";
        }
        catch
        {
            Rows.ItemsSource = null;
            Status.Text = "无法解密，请检查 Windows 账户或存储。";
        }
    }

    private void QueryChanged(object sender, TextChangedEventArgs e) => Refresh();
    private void SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        Preview.Visibility = Visibility.Collapsed;
        Detail.Text = "";
        Pin.Content = Rows.SelectedItem is Row { Entry.Pinned: true } ? "取消固定" : "固定";
    }

    private void Reveal_Click(object sender, RoutedEventArgs e)
    {
        if (Rows.SelectedItem is not Row row) return;
        bool reveal = Preview.Visibility != Visibility.Visible;
        Detail.Text = reveal ? row.Entry.Text : "";
        Preview.Visibility = reveal ? Visibility.Visible : Visibility.Collapsed;
    }

    private void Modify(Action change)
    {
        try { change(); }
        catch { Status.Text = "保存失败，原记录已保留。"; }
    }

    private void Pin_Click(object sender, RoutedEventArgs e)
    {
        if (Rows.SelectedItem is Row row) Modify(() => Vault.Pin(row.Entry));
    }
    private void Remove_Click(object sender, RoutedEventArgs e)
    {
        if (Rows.SelectedItem is Row row) Modify(() => Vault.Remove(row.Entry));
    }
    private void Clear_Click(object sender, RoutedEventArgs e)
    {
        WithDialog(() =>
        {
            if (MessageBox.Show(this, "永久删除所有未固定的加密记录？", "清空安全历史",
                MessageBoxButton.OKCancel, MessageBoxImage.Warning) == MessageBoxResult.OK)
                Modify(Vault.ClearRecent);
        });
    }

    private async void KeyPressed(object sender, KeyEventArgs e)
    {
        if (!unlocked) return;
        ResetTimer();
        if (e.Key == Key.Escape) { Close(); e.Handled = true; }
        if (e.Key == Key.Enter && Keyboard.FocusedElement is not Button)
        {
            e.Handled = true;
            await PasteAsync();
        }
        if (e.Key is Key.Up or Key.Down && Query.IsKeyboardFocused && Rows.Items.Count > 0)
        {
            Rows.SelectedIndex = Math.Clamp(Rows.SelectedIndex + (e.Key == Key.Up ? -1 : 1), 0, Rows.Items.Count - 1);
            Rows.ScrollIntoView(Rows.SelectedItem);
            e.Handled = true;
        }
    }

    private async void Paste_Click(object sender, RoutedEventArgs e) => await PasteAsync();
    private async void RowDoubleClick(object sender, MouseButtonEventArgs e)
    {
        if (ItemsControl.ContainerFromElement(Rows, e.OriginalSource as DependencyObject) is ListBoxItem) await PasteAsync();
    }

    private async Task PasteAsync()
    {
        if (!unlocked || Rows.SelectedItem is not Row row || target.Window == 0) return;
        Close();
        try
        {
            if (await target.Restore() && ReferenceEquals(policy, Vault.Options) && target.Type(row.Entry.Text)) return;
        }
        catch { }
        Warn("原输入框不可用或输入未完成。未写入系统剪贴板。");
    }

    private async void Capture_Click(object sender, RoutedEventArgs e)
    {
        if (!unlocked) return;
        Close();
        await CaptureAsync(target, policy, restore: true, confirm: true);
    }

    private static async Task CaptureAsync(ClipPanelWindow.PrivateTarget target, ClipPrivacy policy,
        bool restore, bool confirm)
    {
        if (capturing) return;
        capturing = true;
        try
        {
            if (restore ? await target.Restore() : target.Matches())
            {
                System.Windows.Automation.AutomationElement? source = null;
                var text = await ReadSelectionAsync(() => target.Selection(e => source = e),
                    () => target.Matches() && ReferenceEquals(policy, Vault.Options));
                if (text == null && source != null && !confirm && policy.CanFallback &&
                    Application.Current is App app && await app.TryNativeCopyAsync(target, source, policy)) return;
                if (text != null)
                {
                    if (confirm && MessageBox.Show($"将选中的 {text.Length} 个字符加密保存到本机？", "安全摘录",
                        MessageBoxButton.OKCancel, MessageBoxImage.Question) != MessageBoxResult.OK) return;
                    if (!ReferenceEquals(policy, Vault.Options) || !Features.ClipboardEnabled() || Vault.PolicyError)
                    {
                        Warn("剪贴板设置已变更，未保存摘录。");
                        return;
                    }
                    Vault.Save(text, selected: true);
                    (Application.Current as App)?.ShowTrayNotification("安全摘录", "已加密保存，未写入系统剪贴板。");
                    return;
                }
            }
        }
        catch (TimeoutException) { Warn("读取选区超时，未执行普通复制。"); return; }
        catch { Warn("安全摘录失败，未执行普通复制。"); return; }
        finally { capturing = false; }
        Warn("未执行普通复制。请确认已选中文字、应用支持读取选区且不是密码框。");
    }

    internal static async Task<string?> ReadSelectionAsync(Func<string?> read, Func<bool> stillCurrent)
    {
        if (!stillCurrent()) return null;
        var text = await Task.Run(read).WaitAsync(TimeSpan.FromSeconds(3));
        return stillCurrent() && SecureClipStore.Valid(text) ? text : null;
    }

    private void WithDialog(Action action)
    {
        dialog = true;
        timer.Stop();
        Preview.Visibility = Visibility.Collapsed;
        Detail.Text = "";
        try { action(); }
        catch { Status.Text = "操作失败，请检查文件、口令或存储空间。"; }
        finally
        {
            dialog = false;
            if (!closed && !IsActive) Close();
            else ResetTimer();
        }
    }

    private string? Password(bool confirm)
    {
        var form = new StackPanel { Margin = new Thickness(24) };
        var input = new PasswordBox { Padding = new Thickness(8), MaxLength = 512 };
        var repeat = new PasswordBox { Padding = new Thickness(8), MaxLength = 512 };
        var message = new TextBlock { Text = confirm ? "备份口令（至少 8 个字符）" : "输入备份口令", Margin = new Thickness(0,0,0,8) };
        form.Children.Add(message);
        form.Children.Add(input);
        if (confirm)
        {
            form.Children.Add(new TextBlock { Text = "再次输入口令", Margin = new Thickness(0,12,0,8) });
            form.Children.Add(repeat);
        }
        var ok = new Button { Content = "确定", IsDefault = true, Margin = new Thickness(0,16,0,0), Padding = new Thickness(12,6,12,6) };
        form.Children.Add(ok);
        var prompt = new Window { Title = "加密备份", Owner = this, WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Content = form, Width = 380, SizeToContent = SizeToContent.Height, ResizeMode = ResizeMode.NoResize };
        prompt.SourceInitialized += (_, _) => Protect(prompt);
        prompt.Loaded += (_, _) => input.Focus();
        ok.Click += (_, _) =>
        {
            if (input.Password.Length < 8 || (confirm && input.Password != repeat.Password))
                message.Text = "口令太短或两次输入不一致";
            else prompt.DialogResult = true;
        };
        return prompt.ShowDialog() == true ? input.Password : null;
    }

    private void Export_Click(object sender, RoutedEventArgs e) => WithDialog(() =>
    {
        var file = new SaveFileDialog { FileName = $"Ifboard-{DateTime.Now:yyyyMMdd-HHmm}.fcsc", Filter = "加密备份|*.fcsc" };
        if (file.ShowDialog(this) == true && Password(true) is { } password)
        {
            SecureClipStore.AtomicWrite(file.FileName, Vault.Export(password));
            Status.Text = "加密备份已保存";
        }
    });

    private void Import_Click(object sender, RoutedEventArgs e) => WithDialog(() =>
    {
        var file = new OpenFileDialog { Filter = "加密备份|*.fcsc" };
        if (file.ShowDialog(this) == true && Password(false) is { } password)
        {
            var count = Vault.Import(SecureClipStore.ReadBounded(file.FileName), password);
            Dispatcher.BeginInvoke(() => Status.Text = $"已导入 {count} 条新记录");
        }
    });
}
