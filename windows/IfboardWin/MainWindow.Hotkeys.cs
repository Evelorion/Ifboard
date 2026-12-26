using System.Windows;
using IfboardWin.Models;
using IfboardWin.Services;
using IfboardWin.Theme;
using MessageBox = System.Windows.MessageBox;

namespace IfboardWin;

/// <summary>「快捷键」页：每一项都能录新的、关掉、恢复默认</summary>
public partial class MainWindow
{
    private List<(SettingRow Row, HotkeyBox Box)>? _hotkeyRows;

    private static App? Host => System.Windows.Application.Current as App;

    private List<(SettingRow Row, HotkeyBox Box)> HotkeyRows
    {
        get
        {
            if (_hotkeyRows != null) return _hotkeyRows;
            _hotkeyRows = [];
            foreach (var row in AllRows(PageShortcuts))
            {
                if (row.Content is not HotkeyBox box) continue;
                box.ChordPicked = SaveHotkey;
                box.RecordingChanged = on => Host?.SuspendHotkeys(on);
                _hotkeyRows.Add((row, box));
            }
            return _hotkeyRows;
        }
    }

    /// <summary>把每一项现在的按键、可不可用显示出来，别处提到按键的说明也跟着换</summary>
    internal void RefreshHotkeyUi()
    {
        var s = AppSettingsService.Load();
        RefreshPrivateCopy(s);
        foreach (var (row, box) in HotkeyRows)
        {
            SetRowAvailable(row, Hotkeys.Available(box.ActionId, s));
            var chord = Hotkeys.Get(box.Action, s, _rimePrefs);
            box.Show(chord, chord != null && Host?.IsHotkeyBlocked(box.ActionId) == true ? "被另一个程序占用，换一个才能用" : null);
        }
        HotkeyClipSection.Visibility = Descend(HotkeyClipSection).Any(r => r.Visibility == Visibility.Visible)
            ? Visibility.Visible : Visibility.Collapsed;

        var clip = Hotkeys.Get(Hotkeys.Find(Hotkeys.Clip)!, s);
        ClipPanelRow.Hint = (clip is { } c ? $"按 {c} 打开，再按一次收起。" : "")
                            + "列出最近复制的内容和固定的条目。按 Enter 粘贴，直接打字就能搜索。";
        var punct = _rimePrefs.AsciiPunctKey;
        AsciiPunctRow.Hint = "关闭时打出 ，。？；打开后默认打出 , . ?。"
                             + (punct.Length > 0 ? $"随时可按 {punct} 临时切换。" : "");
        var menu = _rimePrefs.MenuKey;
        KeepBothSchemasRow.Hint = (menu.Length > 0 ? $"打开后，按 {menu} 可以临时切换" : "打开后，可以在方案选单里临时切换（要先在「快捷键」里给方案选单设一个键）")
                                  + "：默认是全拼就留小鹤双拼，默认是其他方案就留全拼。";
        UpdateRowSeparators();
    }

    private void RefreshPrivateCopy(AppSettings s)
    {
        var action = Hotkeys.Find(Hotkeys.SecureCapture)!;
        var chord = Hotkeys.Get(action, s);
        var available = Hotkeys.Available(action.Id, s);
        var configured = chord is { } c && Hotkeys.OverridesCopy(action, c);
        var active = configured && Host?.HasRegisteredShortcut(action.Id, chord!.Value) == true;
        var policy = SecureClipStore.Local.Options;
        PrivateFallback.IsChecked = policy?.CanFallback == true;
        PrivateFallback.IsEnabled = !changingPrivacy && (PrivateFallback.IsChecked == true ||
            (active && policy is { Clear: true, AutoCapture: true }));
        PrivateCopy.IsChecked = configured;
        PrivateCopy.IsEnabled = !changingPrivacy && (available || configured);
        PrivateCopyRow.Hint = active
            ? policy?.CanFallback == true
                ? "已接管 Ctrl+C。优先安全摘录，兼容复制可能被 Win+V 记录。"
                : "已接管 Ctrl+C。只摘录可读取的选中文字，文件复制和终端中断可能失效。"
            : !available ? "未接管。需要开启剪贴板和安全剪贴板。"
            : configured ? "未接管，Ctrl+C 注册失败。请关闭占用程序后重新打开此开关。"
            : "未接管。开启后替换当前摘录快捷键。关闭后可在「快捷键」页重新指定。";
    }

    private void PrivateCopy_Click(object sender, RoutedEventArgs e)
    {
        if (_isBindingUi || changingPrivacy) return;
        try
        {
            var box = HotkeyRows.Single(pair => pair.Box.ActionId == Hotkeys.SecureCapture).Box;
            var next = PrivateCopy.IsChecked == true ? Chord.Parse("Ctrl+C") : null;
            if (SaveHotkey(box, next) is { } problem) ShowToast(problem);
        }
        finally { RefreshPrivateCopy(AppSettingsService.Load()); }
    }

    private string? SaveHotkey(HotkeyBox box, Chord? chord)
    {
        var action = box.Action;
        var s = AppSettingsService.Load();
        if (chord == Hotkeys.Get(action, s, _rimePrefs)) return null;
        string? freed = null;
        if (chord is { } c)
        {
            // 功能关着、页面上看不到的那些不该拦住别人，直接让出来
            foreach (var other in Hotkeys.All.Where(a => a.Global && a.Id != action.Id && !Hotkeys.Available(a.Id, s)))
            {
                if (Hotkeys.Get(other, s) != c) continue;
                Hotkeys.SetGlobal(s, other, null);
                freed = other.Name;
            }
            if (Hotkeys.Reject(action, c, s, _rimePrefs) is { } reason) return reason;
            if (action.Global && Host?.CanRegisterHotkey(c) == false) return $"{c} 已经被另一个程序占用，换一个吧";
            if (Hotkeys.OverridesPaste(action, c) && MessageBox.Show(this,
                "Ctrl+V 将直接输入最近保存的安全文字。即使刚复制文件、图片或复制失败，也可能输入之前的文字。确认接管吗？",
                "确认接管 Ctrl+V", MessageBoxButton.YesNo, MessageBoxImage.Warning,
                MessageBoxResult.No) != MessageBoxResult.Yes) return "未接管 Ctrl+V";
            if (Hotkeys.OverridesCopy(action, c) && MessageBox.Show(this,
                "安全剪贴板开启且控制中心运行时，Ctrl+C 将在所有应用中用于安全摘录。\n\n" +
                "普通复制、复制文件和图片、终端中断都可能失效。兼容模式开启时可能使用系统复制，其他应用和 Win+V 可能读取。\n\n" +
                "私密粘贴请用剪贴板面板。关闭此快捷键、退出控制中心或关闭安全剪贴板后，Ctrl+C 恢复原有用途。仍要接管吗？",
                "确认接管 Ctrl+C", MessageBoxButton.YesNo, MessageBoxImage.Warning,
                MessageBoxResult.No) != MessageBoxResult.Yes) return "已取消，原快捷键不变";
        }

        if (action.Global)
        {
            Hotkeys.SetGlobal(s, action, chord);
        }
        else
        {
            Hotkeys.SetRime(_rimePrefs, action.Id, chord?.ToString() ?? "");
            RimeControl_Changed(box, new RoutedEventArgs());
        }
        if (action.Global || freed != null)
        {
            AppSettingsService.Save(s);
            _settings.Hotkeys = s.Hotkeys;
            Host?.ApplyHotkeys(s, notify: false);
        }
        RefreshHotkeyUi();
        if (action.Global) ShowToast(chord == null ? "已关掉这个快捷键" : $"已改成 {chord}");
        if (chord is { } saved) box.SetMessage(freed != null ? $"原来给「{freed}」用的，它现在关着，已经让出来" : Caution(action, saved), error: false);
        return null;
    }

    /// <summary>能用，但会影响别的软件时提醒一句</summary>
    private static string? Caution(HotkeyAction action, Chord c)
    {
        if (action.Id == Hotkeys.Forget) return null; // 只在有候选词时生效
        if (HotkeyBox.AltGrChar(c) is { } ch) return $"你的键盘用这组键打「{ch}」，以后会打不出来";
        if (c.Ctrl && !c.Alt && !c.Shift && c.Vk is >= 'A' and <= 'Z' && c != Chord.Parse(action.Default))
            return $"别的软件里原来的 {c} 会用不了";
        return null;
    }

    private void ResetHotkeys_Click(object sender, RoutedEventArgs e)
    {
        if (MessageBox.Show(this, "把这一页的快捷键全部恢复成默认的？", "Ifboard", MessageBoxButton.OKCancel, MessageBoxImage.Question) != MessageBoxResult.OK) return;
        var s = AppSettingsService.Load();
        s.Hotkeys = null;
        AppSettingsService.Save(s);
        _settings.Hotkeys = null;
        var changed = false;
        foreach (var a in Hotkeys.All.Where(a => !a.Global && Hotkeys.GetRime(_rimePrefs, a.Id) != a.Default))
        {
            Hotkeys.SetRime(_rimePrefs, a.Id, a.Default);
            changed = true;
        }
        if (changed) RimeControl_Changed(sender, e);
        Host?.ApplyHotkeys(s, notify: false);
        RefreshHotkeyUi();
        ShowToast("已恢复默认快捷键");
    }
}
