using System.Collections.Concurrent;
using System.ComponentModel;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace SanDen.Desktop.Services;

/// <summary>
/// SECURITY FIX (A-C1 / W-C1 / A-H1 / W-H1 / A-H2 / W-H2 / A-L5):
/// Mandatory pairing key shared by every device of the same user.
///
/// Protocol "SanDen Auth v1" (must stay byte-identical with the Android
/// implementation in com.sanden.data.transfer.PairingAuth):
///   * Key normalisation: upper-case, keep only [A-Z0-9]; at least 12 chars.
///   * Signed request header:
///       X-SanDen-Auth: v1:{unixMs}:{nonceHex32}:{hex(HMAC-SHA256(key,
///           "SANDEN-AUTH-1\n" + METHOD + "\n" + path + "\n" + unixMs + "\n" + nonce))}
///     path = request path WITHOUT the query string. The raw key is never sent
///     between devices, so an attacker who announces a fake peer cannot harvest it.
///   * Replay protection: timestamp must be within ±10 minutes and the nonce is
///     remembered for 20 minutes.
///   * Peer proof: GET /api/info?challenge={hex} returns
///       "proof": hex(HMAC(key, "SANDEN-PROOF-1\n" + challenge + "\n" + deviceId)).
///     A peer is only trusted (and only receives signed requests) after a valid proof.
/// </summary>
public static class PairingAuth
{
    public const string AuthHeader = "X-SanDen-Auth";
    private const string KeyAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private const long MaxClockSkewMs = 10 * 60 * 1000;
    private const long NonceTtlMs = 20 * 60 * 1000;
    public const int MinKeyLength = 12;

    private static readonly object KeyLock = new();
    private static string? _cachedKey;
    private static readonly ConcurrentDictionary<string, long> SeenNonces = new(StringComparer.Ordinal);
    private static int _nonceInsertCount;

    private static string AppDataDir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "SanDen");

    private static string ProtectedKeyFile => Path.Combine(AppDataDir, "pairing_key.dat");
    private static string LegacyPlainKeyFile => Path.Combine(AppDataDir, "passkey.txt");

    public static event Action? KeyChanged;

    public static string NormalizeKey(string? raw)
    {
        if (string.IsNullOrEmpty(raw)) return "";
        var sb = new StringBuilder(raw.Length);
        foreach (var ch in raw.ToUpperInvariant())
        {
            if (ch is >= 'A' and <= 'Z' or >= '0' and <= '9') sb.Append(ch);
        }
        return sb.ToString();
    }

    public static bool IsValidKey(string? raw) => NormalizeKey(raw).Length >= MinKeyLength;

    /// <summary>Formats a normalised key as XXXX-XXXX-… for display.</summary>
    public static string FormatForDisplay(string key)
    {
        var n = NormalizeKey(key);
        var sb = new StringBuilder();
        for (int i = 0; i < n.Length; i++)
        {
            if (i > 0 && i % 4 == 0) sb.Append('-');
            sb.Append(n[i]);
        }
        return sb.ToString();
    }

    public static string GenerateKey()
    {
        var bytes = RandomNumberGenerator.GetBytes(24);
        var sb = new StringBuilder(24);
        foreach (var b in bytes) sb.Append(KeyAlphabet[b & 31]);
        return sb.ToString();
    }

    /// <summary>
    /// Returns the current pairing key, creating a random one on first run.
    /// Never returns an empty key: "empty = open" is no longer possible.
    /// </summary>
    public static string GetKey()
    {
        lock (KeyLock)
        {
            if (!string.IsNullOrEmpty(_cachedKey)) return _cachedKey;

            var env = NormalizeKey(Environment.GetEnvironmentVariable("SANDEN_PASSKEY"));
            if (env.Length >= MinKeyLength)
            {
                _cachedKey = env;
                return env;
            }

            try
            {
                if (File.Exists(ProtectedKeyFile))
                {
                    var plain = Dpapi.Unprotect(File.ReadAllBytes(ProtectedKeyFile));
                    var stored = NormalizeKey(Encoding.UTF8.GetString(plain));
                    if (stored.Length >= MinKeyLength)
                    {
                        _cachedKey = stored;
                        return stored;
                    }
                }
            }
            catch { }

            // Migrate an old plain-text passkey.txt (W-M4), then remove the plain-text copy.
            string key = "";
            try
            {
                if (File.Exists(LegacyPlainKeyFile))
                {
                    key = NormalizeKey(File.ReadAllText(LegacyPlainKeyFile));
                }
            }
            catch { }
            if (key.Length < MinKeyLength) key = GenerateKey();

            SaveProtectedLocked(key);
            try { if (File.Exists(LegacyPlainKeyFile)) File.Delete(LegacyPlainKeyFile); } catch { }
            _cachedKey = key;
            return key;
        }
    }

    /// <summary>Replaces the pairing key (e.g. pasted from the phone). Returns false if too short.</summary>
    public static bool SetKey(string raw)
    {
        var key = NormalizeKey(raw);
        if (key.Length < MinKeyLength) return false;
        lock (KeyLock)
        {
            SaveProtectedLocked(key);
            _cachedKey = key;
        }
        SeenNonces.Clear();
        KeyChanged?.Invoke();
        return true;
    }

    private static void SaveProtectedLocked(string key)
    {
        try
        {
            Directory.CreateDirectory(AppDataDir);
            var tmp = ProtectedKeyFile + ".tmp";
            File.WriteAllBytes(tmp, Dpapi.Protect(Encoding.UTF8.GetBytes(key)));
            File.Move(tmp, ProtectedKeyFile, overwrite: true);
        }
        catch { }
    }

    private static byte[] KeyBytes() => Encoding.UTF8.GetBytes(GetKey());

    private static string HmacHex(string message)
    {
        using var h = new HMACSHA256(KeyBytes());
        return Convert.ToHexStringLower(h.ComputeHash(Encoding.UTF8.GetBytes(message)));
    }

    public static string BuildAuthHeader(string method, string path)
    {
        long ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var nonce = Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(16));
        var sig = HmacHex($"SANDEN-AUTH-1\n{method.ToUpperInvariant()}\n{path}\n{ts}\n{nonce}");
        return $"v1:{ts}:{nonce}:{sig}";
    }

    /// <summary>Verifies an X-SanDen-Auth header (constant time, replay-protected).</summary>
    public static bool VerifyAuthHeader(string? header, string method, string path)
    {
        if (string.IsNullOrWhiteSpace(header)) return false;
        var parts = header.Trim().Split(':');
        if (parts.Length != 4 || parts[0] != "v1") return false;
        if (!long.TryParse(parts[1], out var ts)) return false;
        var nonce = parts[2];
        if (nonce.Length < 16 || nonce.Length > 64 || !IsHex(nonce)) return false;
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (Math.Abs(now - ts) > MaxClockSkewMs) return false;

        var expected = HmacHex($"SANDEN-AUTH-1\n{method.ToUpperInvariant()}\n{path}\n{ts}\n{nonce}");
        var a = Encoding.ASCII.GetBytes(expected);
        var b = Encoding.ASCII.GetBytes(parts[3].ToLowerInvariant());
        if (a.Length != b.Length || !CryptographicOperations.FixedTimeEquals(a, b)) return false;

        if (!SeenNonces.TryAdd(nonce, now)) return false; // replay
        if (Interlocked.Increment(ref _nonceInsertCount) % 256 == 0)
        {
            foreach (var kv in SeenNonces)
            {
                if (now - kv.Value > NonceTtlMs) SeenNonces.TryRemove(kv.Key, out _);
            }
        }
        return true;
    }

    public static string NewChallenge() => Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(16));

    public static string ComputeProof(string challenge, string deviceId)
        => HmacHex($"SANDEN-PROOF-1\n{challenge}\n{deviceId}");

    public static bool VerifyProof(string challenge, string deviceId, string? proof)
    {
        if (string.IsNullOrEmpty(proof)) return false;
        var a = Encoding.ASCII.GetBytes(ComputeProof(challenge, deviceId));
        var b = Encoding.ASCII.GetBytes(proof.Trim().ToLowerInvariant());
        return a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);
    }

    public static bool IsValidChallenge(string? c) => !string.IsNullOrEmpty(c) && c.Length is >= 16 and <= 64 && IsHex(c);

    private static bool IsHex(string s)
    {
        foreach (var ch in s)
        {
            if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F'))) return false;
        }
        return true;
    }

    /// <summary>
    /// SSRF guard (A-H1 / W-H1): peers may only live on loopback (ADB bridge) or
    /// private / link-local IPv4 addresses. Host names and public IPs are refused.
    /// </summary>
    public static bool IsAllowedPeerHost(string host)
    {
        if (!IPAddress.TryParse(host, out var ip) || ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = ip.GetAddressBytes();
        return b[0] == 10 ||
               b[0] == 127 ||
               (b[0] == 172 && b[1] >= 16 && b[1] <= 31) ||
               (b[0] == 192 && b[1] == 168) ||
               (b[0] == 169 && b[1] == 254) ||
               (b[0] == 100 && b[1] >= 64 && b[1] <= 127); // CGNAT / hotspot ranges
    }

    /// <summary>DNS-rebinding guard (A-M1 / W-M6): Host header must be an IP literal or localhost.</summary>
    public static bool IsAcceptableHostHeader(string? hostHeader)
    {
        if (string.IsNullOrWhiteSpace(hostHeader)) return true; // HTTP/1.0 style clients
        var h = hostHeader.Trim();
        if (h.StartsWith('['))
        {
            var end = h.IndexOf(']');
            return end > 0 && IPAddress.TryParse(h[1..end], out _);
        }
        var colon = h.LastIndexOf(':');
        if (colon > 0) h = h[..colon];
        return h.Equals("localhost", StringComparison.OrdinalIgnoreCase) || IPAddress.TryParse(h, out _);
    }

    /// <summary>Minimal DPAPI (CurrentUser) wrapper so no extra NuGet package is required.</summary>
    private static class Dpapi
    {
        [StructLayout(LayoutKind.Sequential)]
        private struct DATA_BLOB
        {
            public int cbData;
            public IntPtr pbData;
        }

        [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        private static extern bool CryptProtectData(ref DATA_BLOB pDataIn, string? szDataDescr, IntPtr pOptionalEntropy,
            IntPtr pvReserved, IntPtr pPromptStruct, int dwFlags, ref DATA_BLOB pDataOut);

        [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        private static extern bool CryptUnprotectData(ref DATA_BLOB pDataIn, IntPtr ppszDataDescr, IntPtr pOptionalEntropy,
            IntPtr pvReserved, IntPtr pPromptStruct, int dwFlags, ref DATA_BLOB pDataOut);

        [DllImport("kernel32.dll")]
        private static extern IntPtr LocalFree(IntPtr hMem);

        private const int CRYPTPROTECT_UI_FORBIDDEN = 0x1;

        public static byte[] Protect(byte[] data) => Run(data, protect: true);
        public static byte[] Unprotect(byte[] data) => Run(data, protect: false);

        private static byte[] Run(byte[] data, bool protect)
        {
            var input = new DATA_BLOB { cbData = data.Length, pbData = Marshal.AllocHGlobal(Math.Max(1, data.Length)) };
            var output = new DATA_BLOB();
            try
            {
                Marshal.Copy(data, 0, input.pbData, data.Length);
                bool ok = protect
                    ? CryptProtectData(ref input, "SanDen pairing key", IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, CRYPTPROTECT_UI_FORBIDDEN, ref output)
                    : CryptUnprotectData(ref input, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, CRYPTPROTECT_UI_FORBIDDEN, ref output);
                if (!ok) throw new Win32Exception(Marshal.GetLastWin32Error());
                var result = new byte[output.cbData];
                Marshal.Copy(output.pbData, result, 0, output.cbData);
                return result;
            }
            finally
            {
                Marshal.FreeHGlobal(input.pbData);
                if (output.pbData != IntPtr.Zero) LocalFree(output.pbData);
            }
        }
    }
}

/// <summary>
/// Signs outgoing requests ONLY for peers that have proven they hold the pairing key.
/// Unverified hosts receive no credentials at all (fixes passkey leak to announced URLs).
/// </summary>
public sealed class PeerSigningHandler : DelegatingHandler
{
    private readonly Func<Uri, bool> _isVerified;

    public PeerSigningHandler(HttpMessageHandler inner, Func<Uri, bool> isVerified) : base(inner)
    {
        _isVerified = isVerified;
    }

    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var uri = request.RequestUri;
        if (uri != null && _isVerified(uri))
        {
            request.Headers.Remove(PairingAuth.AuthHeader);
            request.Headers.TryAddWithoutValidation(PairingAuth.AuthHeader,
                PairingAuth.BuildAuthHeader(request.Method.Method, uri.AbsolutePath));
        }
        return base.SendAsync(request, cancellationToken);
    }
}
