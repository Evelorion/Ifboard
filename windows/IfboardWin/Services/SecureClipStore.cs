using System.IO;
using System.Security.Cryptography;
using System.Text.Json;

namespace IfboardWin.Services;

internal sealed record ClipPrivacy(bool Clear = true, bool Mask = true, bool Hello = false,
    bool AutoCapture = true, bool Expire = false, bool NativeFallback = false)
{
    public bool CanFallback => NativeFallback && AutoCapture && Clear;
}

internal sealed record PrivateClip(string Text, string Source, long Timestamp, bool Pinned)
{
    public override string ToString() => $"PrivateClip({Timestamp})";
}

// Encrypted as a single authenticated snapshot. No stable plaintext hashes or search index.
internal sealed class SecureClipStore(string directory)
{
    internal const int MaxBytes = 16 * 1024 * 1024;
    private const int MaxRecords = 5000;
    private readonly object gate = new();
    private readonly string path = Path.Combine(directory, "history.bin");
    private readonly string policy = Path.Combine(directory, "protection.bin");
    private static readonly JsonSerializerOptions Json = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };
    private static readonly byte[] Entropy = "Ifboard.Windows.Clipboard.v1"u8.ToArray();
    private sealed record Backup(int Version, long ExportedAt, List<PrivateClip> Records);
    private static long Now => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    internal static SecureClipStore Local { get; } = new(Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Ifboard", "SecureClipboard"));
    private volatile ClipPrivacy? options;
    public ClipPrivacy? Options => options;
    public bool Enabled => options != null;
    internal bool PolicyError { get; private set; }
    public event Action? Changed;

    public void Initialize()
    {
        lock (gate)
        {
            try
            {
                var raw = ProtectedData.Unprotect(ReadBounded(policy, 4096), Entropy, DataProtectionScope.CurrentUser);
                options = JsonSerializer.Deserialize<ClipPrivacy>(raw, Json) ?? throw new InvalidDataException();
                PolicyError = false;
            }
            catch (Exception e) when (e is FileNotFoundException or DirectoryNotFoundException)
            {
                options = null;
                PolicyError = false;
            }
            catch
            {
                // A damaged policy must never restart ordinary history or sync.
                options = new(Hello: true, AutoCapture: false);
                PolicyError = true;
            }
        }
    }

    public void Configure(ClipPrivacy? value)
    {
        lock (gate)
        {
            if (value != null)
            {
                Directory.CreateDirectory(directory);
                AtomicWrite(policy, ProtectedData.Protect(JsonSerializer.SerializeToUtf8Bytes(value, Json),
                    Entropy, DataProtectionScope.CurrentUser));
            }
            else if (Directory.Exists(directory)) File.Delete(policy);
            options = value;
            PolicyError = false;
        }
        Changed?.Invoke();
    }

    internal static byte[] ReadBounded(string file, int max = MaxBytes + 8192)
    {
        using var s = File.OpenRead(file);
        if (s.Length is <= 0 || s.Length > max) throw new InvalidDataException();
        var bytes = new byte[(int)s.Length];
        s.ReadExactly(bytes);
        return bytes;
    }

    internal static void AtomicWrite(string file, byte[] data)
    {
        var tmp = file + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            using (var stream = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                stream.Write(data);
                stream.Flush(true);
            }
            File.Move(tmp, file, true);
        }
        finally { try { File.Delete(tmp); } catch (IOException) { } }
    }

    internal static bool Valid(string? text) =>
        text is { Length: > 0 and <= 100000 } && !string.IsNullOrWhiteSpace(text) && !text.Contains('\0');

    private static void Validate(List<PrivateClip>? rows)
    {
        if (rows == null || rows.Count > MaxRecords || rows.Any(r => r == null || !Valid(r.Text) ||
            r.Timestamp < 0 || r.Timestamp > 253402300799999L ||
            r.Source is not ("process_text" or "ime_selection" or "share" or "system_clipboard")))
            throw new InvalidDataException();
    }

    private static byte[] Seal(byte[] key, ReadOnlySpan<byte> header, byte[] plain)
    {
        try
        {
            if (plain.Length > MaxBytes) throw new InvalidDataException();
            var blob = new byte[header.Length + 12 + plain.Length + 16];
            header.CopyTo(blob);
            var nonce = blob.AsSpan(header.Length, 12);
            RandomNumberGenerator.Fill(nonce);
            using var aes = new AesGcm(key, 16);
            aes.Encrypt(nonce, plain, blob.AsSpan(header.Length + 12, plain.Length), blob.AsSpan(^16..), header);
            return blob;
        }
        finally { CryptographicOperations.ZeroMemory(plain); }
    }

    private static T Open<T>(byte[] key, ReadOnlySpan<byte> blob, int headerLength) where T : class
    {
        int length = blob.Length - headerLength - 28;
        if (length is <= 0 or > MaxBytes) throw new InvalidDataException();
        var plain = new byte[length];
        try
        {
            using var aes = new AesGcm(key, 16);
            aes.Decrypt(blob.Slice(headerLength, 12), blob.Slice(headerLength + 12, length),
                blob[^16..], plain, blob[..headerLength]);
            return JsonSerializer.Deserialize<T>(plain, Json) ?? throw new InvalidDataException();
        }
        finally { CryptographicOperations.ZeroMemory(plain); }
    }

    private List<PrivateClip> Read()
    {
        if (PolicyError || !Enabled) throw new InvalidOperationException();
        byte[] blob;
        try { blob = ReadBounded(path); }
        catch (FileNotFoundException) { return []; }
        if (blob.Length < 36 || !blob.AsSpan(0, 4).SequenceEqual("IFC1"u8)) throw new InvalidDataException();
        int n = BitConverter.ToInt32(blob, 4);
        if (n <= 0 || n > 4096 || n + 36 > blob.Length) throw new InvalidDataException();
        var key = ProtectedData.Unprotect(blob[8..(8 + n)], Entropy, DataProtectionScope.CurrentUser);
        try
        {
            var rows = Open<List<PrivateClip>>(key, blob, 8 + n);
            Validate(rows);
            return rows;
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    private void Write(List<PrivateClip> rows)
    {
        Validate(rows);
        var key = RandomNumberGenerator.GetBytes(32);
        try
        {
            var wrapped = ProtectedData.Protect(key, Entropy, DataProtectionScope.CurrentUser);
            byte[] header = [.. "IFC1"u8, .. BitConverter.GetBytes(wrapped.Length), .. wrapped];
            AtomicWrite(path, Seal(key, header, JsonSerializer.SerializeToUtf8Bytes(rows, Json)));
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    internal static int Prune(List<PrivateClip> rows, long now) =>
        rows.RemoveAll(r => !r.Pinned && r.Timestamp < now - 7L * 86400000);

    public void ExpireOld()
    {
        lock (gate)
        {
            if (options?.Expire != true) return;
            var rows = Read();
            if (Prune(rows, Now) == 0) return;
            Write(rows);
        }
        Changed?.Invoke();
    }

    public string? LatestText()
    {
        lock (gate)
        {
            var rows = Read();
            if (options!.Expire && Prune(rows, Now) > 0) Write(rows);
            // Save appends duplicates after removing the old copy. Prefer the last
            // insertion for equal timestamps, without applying the panel's pin order.
            rows.Reverse();
            return rows.MaxBy(r => r.Timestamp)?.Text;
        }
    }

    public List<PrivateClip> Snapshot()
    {
        lock (gate)
        {
            var rows = Read();
            if (options!.Expire && Prune(rows, Now) > 0) Write(rows);
            return rows.OrderByDescending(r => r.Pinned).ThenByDescending(r => r.Timestamp).ToList();
        }
    }

    private void Edit(Action<List<PrivateClip>> edit)
    {
        lock (gate)
        {
            var rows = Read();
            if (options!.Expire) Prune(rows, Now);
            edit(rows);
            Write(rows);
        }
        Changed?.Invoke();
    }

    public void Save(string text, bool selected = false)
    {
        if (!Valid(text)) throw new InvalidDataException();
        Edit(rows =>
        {
            var old = rows.Find(r => r.Text == text);
            if (old != null) rows.Remove(old);
            if (rows.Count >= MaxRecords) throw new InvalidDataException();
            rows.Add(new(text, selected ? "process_text" : "system_clipboard", Now, old?.Pinned ?? false));
        });
    }

    public void Remove(PrivateClip row) => Edit(rows => rows.Remove(row));
    public void ClearRecent() => Edit(rows => rows.RemoveAll(r => !r.Pinned));
    public void Pin(PrivateClip row) => Edit(rows =>
    {
        int i = rows.IndexOf(row);
        if (i >= 0) rows[i] = row with { Pinned = !row.Pinned };
    });

    // Android SecureClipboardExportCrypto v1: magic + version + salt as AAD, nonce, ciphertext, tag.
    private static ReadOnlySpan<byte> Magic => "FCSC-EXPORT\x01"u8;
    private static byte[] Derive(ReadOnlySpan<char> password, ReadOnlySpan<byte> salt) =>
        Rfc2898DeriveBytes.Pbkdf2(password, salt, 210000, HashAlgorithmName.SHA256, 32);

    public byte[] Export(string password)
    {
        if (password.Length < 8) throw new ArgumentException();
        var salt = RandomNumberGenerator.GetBytes(16);
        var key = Derive(password, salt);
        try
        {
            var payload = new Backup(1, Now, Snapshot());
            return Seal(key, [.. Magic, .. salt], JsonSerializer.SerializeToUtf8Bytes(payload, Json));
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    public int Import(byte[] blob, string password)
    {
        int offset = Magic.Length;
        if (blob.Length < offset + 44 || blob.Length > MaxBytes + offset + 44 || !blob.AsSpan().StartsWith(Magic))
            throw new InvalidDataException();
        var key = Derive(password, blob.AsSpan(offset, 16));
        try
        {
            var backup = Open<Backup>(key, blob, offset + 16);
            if (backup.Version != 1) throw new InvalidDataException();
            Validate(backup.Records);
            int count = 0;
            Edit(rows =>
            {
                var seen = rows.Select(r => r.Text).ToHashSet(StringComparer.Ordinal);
                foreach (var row in backup.Records)
                    if (seen.Add(row.Text)) { rows.Add(row); count++; }
            });
            return count;
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }
}
