using System.IO;
using System.Security.Cryptography;
using System.Text;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public sealed class SecureClipTests : IDisposable
{
    private readonly string dir = Directory.CreateTempSubdirectory("Ifboard-test-").FullName;
    private readonly SecureClipStore store;
    public SecureClipTests()
    {
        store = new(dir);
        store.Configure(new());
    }
    [Fact]
    public void CompatibilityRequiresOptInAndActiveProtection()
    {
        var policy = new ClipPrivacy(NativeFallback: true);
        var copy = Chord.Parse("Ctrl+C");
        bool Allowed(ClipPrivacy p) => App.CanForwardCopy(p, p, true, true, copy);
        Assert.True(Allowed(policy));
        Assert.False(Allowed(new()));
        Assert.False(Allowed(policy with { AutoCapture = false }));
        Assert.False(Allowed(policy with { Clear = false }));
        Assert.False(App.CanForwardCopy(policy, policy with { }, true, true, copy));
        Assert.False(App.CanForwardCopy(policy, policy, false, true, copy));
        Assert.False(App.CanForwardCopy(policy, policy, true, false, copy));
        Assert.False(App.CanForwardCopy(policy, policy, true, true, Chord.Parse("Ctrl+Alt+C")));
        store.Configure(policy);
        store.Initialize();
        Assert.True(store.Options!.CanFallback);
    }

    [Fact]
    public async Task ForwardOnlyOnceAndRestoreOnFailure()
    {
        var actions = new List<string>();
        bool Release() { actions.Add("release"); return true; }
        bool Copy() { actions.Add("copy"); return true; }
        void Restore() => actions.Add("restore");
        Assert.False(await App.ForwardOnceAsync(() => false, Copy, Restore));
        Assert.Empty(actions);
        Assert.True(await App.ForwardOnceAsync(Release, Copy, Restore));
        Assert.Equal(new[] { "release", "copy", "restore" }, actions);
        actions.Clear();
        await Assert.ThrowsAsync<InvalidOperationException>(() =>
            App.ForwardOnceAsync(Release, () => throw new InvalidOperationException(), Restore));
        Assert.Equal(new[] { "release", "restore" }, actions);
    }

    [Fact]
    public void LatestTextIgnoresPinOrderAndTracksRepeatedCopies()
    {
        Assert.Null(store.LatestText());
        store.Save("first", selected: true);
        store.Pin(Assert.Single(store.Snapshot()));
        store.Save("second");
        Assert.Equal("first", store.Snapshot()[0].Text);
        Assert.Equal("second", store.LatestText());
        store.Save("first");
        Assert.Equal("first", store.LatestText());
        Assert.Equal(2, store.Snapshot().Count);
        store.Configure(null);
        Assert.Throws<InvalidOperationException>(() => store.LatestText());
    }

    public void Dispose() => Directory.Delete(dir, recursive: true);

    [Fact]
    public async Task SelectionNeverCrossesFocusOrPolicyChanges()
    {
        Assert.Null(await SecureClipWindow.ReadSelectionAsync(() => throw new Exception(), () => false));
        var current = true;
        Assert.Null(await SecureClipWindow.ReadSelectionAsync(() =>
        {
            current = false;
            return "synthetic selection";
        }, () => current));
        Assert.Null(await SecureClipWindow.ReadSelectionAsync(() => null, () => true));
        Assert.Null(await SecureClipWindow.ReadSelectionAsync(() => "  ", () => true));
    }

    [Fact]
    public async Task DirectSelectionIsEncryptedWithoutAutomaticCapture()
    {
        store.Configure(new(AutoCapture: false));
        var marker = "摘录 " + Guid.NewGuid();
        var selected = await SecureClipWindow.ReadSelectionAsync(() => marker, () => true);
        Assert.Equal(marker, selected);
        store.Save(selected!, selected: true);
        var row = Assert.Single(store.Snapshot());
        Assert.Equal("process_text", row.Source);
        Assert.Equal(marker, row.Text);
        Assert.Equal(-1, File.ReadAllBytes(Path.Combine(dir, "history.bin")).AsSpan().IndexOf(Encoding.UTF8.GetBytes(marker)));
    }

    [Fact]
    public void ProtectedSnapshotSurvivesRestartWithoutPlaintext()
    {
        var marker = Guid.NewGuid().ToString("N");
        store.Save(marker);
        var entry = Assert.Single(store.Snapshot());
        store.Pin(entry);
        store.Save(marker, true);
        var second = new SecureClipStore(dir);
        second.Initialize();
        Assert.True(second.Options is { Mask: true, Clear: true, AutoCapture: true });
        var restored = Assert.Single(second.Snapshot());
        Assert.True(restored.Pinned);
        Assert.Equal(marker, restored.Text);
        Assert.Equal("process_text", restored.Source);
        foreach (var path in Directory.GetFiles(dir))
            Assert.Equal(-1, File.ReadAllBytes(path).AsSpan().IndexOf(Encoding.UTF8.GetBytes(marker)));
    }

    [Fact]
    public void CorruptVaultNeverOverwritten()
    {
        store.Save("original");
        var file = Path.Combine(dir, "history.bin");
        var data = File.ReadAllBytes(file);
        data[^1] ^= 1;
        File.WriteAllBytes(file, data);
        Assert.ThrowsAny<CryptographicException>(() => store.Save("new"));
        Assert.Equal(data, File.ReadAllBytes(file));
    }

    [Fact]
    public void CorruptPolicyNeverRevertsToOrdinaryClipboard()
    {
        File.WriteAllBytes(Path.Combine(dir, "protection.bin"), [0, 1, 2]);
        store.Initialize();
        Assert.True(store.Enabled && store.PolicyError);
        Assert.False(store.Options!.AutoCapture);
        Assert.Throws<InvalidOperationException>(() => store.Snapshot());
    }

    [Fact]
    public void ClearingRequiresSameSequenceAndSamePolicy()
    {
        var policy = new ClipPrivacy();
        Assert.True(ClipboardSyncService.MayClear(policy, policy, 10, 10));
        Assert.False(ClipboardSyncService.MayClear(policy, policy, 10, 11));
        Assert.False(ClipboardSyncService.MayClear(policy, null, 10, 10));
        Assert.False(ClipboardSyncService.MayClear(policy, policy with { }, 10, 10));
        Assert.False(ClipboardSyncService.MayClear(policy, policy, 0, 0));
        var compatible = new ClipPrivacy(Clear: false);
        Assert.False(ClipboardSyncService.MayClear(compatible, compatible, 10, 10));
    }

    [Fact]
    public void KeepPinnedOnExpiryAndClear()
    {
        var rows = new List<PrivateClip> { new("old","share",1,false), new("pin","share",1,true), new("new","share",864000000,false) };
        Assert.Equal(1, SecureClipStore.Prune(rows,864000000));
        Assert.Equal(2, rows.Count);
        store.Save("pinned");
        store.Pin(store.Snapshot()[0]);
        store.Save("recent");
        store.ClearRecent();
        var kept = Assert.Single(store.Snapshot());
        Assert.Equal("pinned", kept.Text);
        store.Remove(kept);
        Assert.Empty(store.Snapshot());
    }

    [Fact]
    public void WrongPasswordOrChangedBackupCannotModifyVault()
    {
        store.Save("测试🥝");
        var backup = store.Export("本地测试口令1234");
        store.ClearRecent();
        store.Save("keep");
        Assert.ThrowsAny<CryptographicException>(() => store.Import(backup, "wrong-password"));
        backup[^1] ^= 1;
        Assert.ThrowsAny<CryptographicException>(() => store.Import(backup, "本地测试口令1234"));
        Assert.Equal("keep", Assert.Single(store.Snapshot()).Text);
        backup[^1] ^= 1;
        Assert.Equal(1, store.Import(backup, "本地测试口令1234"));
        Assert.Equal(0, store.Import(backup, "本地测试口令1234"));
        Assert.Equal(2, store.Snapshot().Count);
    }

    [Fact]
    public void InvalidTextAndBadBackupAreRejected()
    {
        foreach (var text in new[] { "  ", "\0", new string('x',100001) })
            Assert.Throws<InvalidDataException>(() => store.Save(text));
        Assert.Throws<InvalidDataException>(() => store.Import([1,2,3], "not-a-password"));
        Assert.Empty(store.Snapshot());
    }

    [Fact]
    public void PanelLoadsLockedWithNoPrivateText()
    {
        Exception? error = null;
        var thread = new Thread(() =>
        {
            try
            {
                var app = new App();
                app.InitializeComponent();
                var window = new SecureClipWindow(default, new(), null);
                Assert.False(window.Body.IsEnabled);
                Assert.Empty(window.Rows.Items.Cast<object>());
                Assert.Empty(window.Detail.Text);
                window.Close();
                app.Shutdown();
            }
            catch (Exception e) { error = e; }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.IsBackground = true;
        thread.Start();
        Assert.True(thread.Join(TimeSpan.FromSeconds(10)));
        Assert.Null(error);
    }

    [Fact]
    public void AndroidInterop()
    {
        const string password = "Ifboard-测试-1234";
        const string sample = "安全摘录 😀\nsecond line";
        // Produced by Android SecureClipboardExportCrypto.encrypt with the synthetic sample above.
        var backup = Convert.FromBase64String("RkNTQy1FWFBPUlQBKJwryKeFiuVT9bVO60mrL8k+756mID4eBIyUnT/jE05PVsyel+2d9StyDEKUIlAvvT8DNUZkisbefAgDkwp44L0NT62IRt3qbV6JAUeO0V8UX5Nkt0kHXoXrbcL/3kktIHlelwX13rlo3DyYLeRk4Ot7LU9WboODTRgfGTexEzqqBnhRY0csnln7WfLSw+8GM3n6Ey7fmiX8NMPEM1nBhvG3yd5MOFklnr5HRPaXVaqIKWm49P7tsYVeJ3geW/7Q6bm6VeImXm6Fog==");
        Assert.Equal(1, store.Import(backup,password));
        var item = Assert.Single(store.Snapshot());
        Assert.Equal(sample, item.Text);
        Assert.True(item.Pinned);
        Assert.Equal("process_text", item.Source);
    }
}
