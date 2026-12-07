using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using SanDen.Desktop.Models;

namespace SanDen.Desktop.Services;

public sealed partial class ContinuityHubService : IDisposable
{
    public const int DefaultPort = 54321;
    public const int DiscoveryUdpPort = 54322;

    public string SaveDirectory { get; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
        "Downloads",
        "SanDen"
    );

    public string ThumbCacheDirectory { get; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "SanDen",
        "ThumbCache"
    );

    public MeshStoreService Store { get; }
    public string PcName { get; } = string.IsNullOrWhiteSpace(Environment.MachineName) ? "Windows PC" : Environment.MachineName;
    public string PcId => $"pc_{PcName}";

    private readonly HttpClient _http;
    private readonly CancellationTokenSource _cts = new();
    private ClientWebSocket? _ws;
    private string _wsConnectedUrl = "";
    private readonly SemaphoreSlim _wsLock = new(1, 1);
    private Func<string>? _getActiveBaseUrl;
    private Func<string>? _getActiveChannel;
    private readonly HashSet<string> _notifiedMsgUids = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _notifyLock = new();
    private long _lastNetworkWakeTick;

    public event Action<PeerDevice>? PeerDiscoveredOrUpdated;
    public event Action<string>? PeerRemoved;
    public event Action<List<string>>? ChannelsUpdated;
    public event Action<List<SyncMessageViewModel>>? MessagesFetched;
    public event Action<SyncMessageViewModel>? LiveMessagePushed;
    public event Action<SyncMessageViewModel>? IncomingNotificationRequested;
    public event Action<List<VaultFileItem>>? VaultFilesFetched;
    public event Action<string, bool>? ToastRequested;

    public ContinuityHubService()
    {
        Directory.CreateDirectory(SaveDirectory);
        Directory.CreateDirectory(ThumbCacheDirectory);
        Store = new MeshStoreService(SaveDirectory);

        var handler = new SocketsHttpHandler
        {
            PooledConnectionLifetime = TimeSpan.FromMinutes(2),
            ConnectTimeout = TimeSpan.FromSeconds(3.5),
            AllowAutoRedirect = false // never follow a peer's redirect to another host (SSRF)
        };
        // SECURITY FIX (W-H1): the key is no longer a default header sent to every URL.
        // Requests are HMAC-signed only for peers that proved they hold the pairing key.
        _http = new HttpClient(new PeerSigningHandler(handler, IsVerifiedPeerUri))
        {
            Timeout = TimeSpan.FromMinutes(15)
        };
        _ = PairingAuth.GetKey(); // generate on first run
        // FIX (W-B2): a key change takes effect immediately; every peer must re-prove it.
        PairingAuth.KeyChanged += () =>
        {
            _verifiedAuthorities.Clear();
            TriggerNetworkWakeSync();
        };
    }

    private readonly ConcurrentDictionary<string, byte> _verifiedAuthorities = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, long> _keyMismatchToastTicks = new(StringComparer.OrdinalIgnoreCase);

    private static string AuthorityOf(Uri uri) => $"{uri.Host}:{uri.Port}";

    private bool IsVerifiedPeerUri(Uri uri) => _verifiedAuthorities.ContainsKey(AuthorityOf(uri));

    /// <summary>Current pairing key formatted for display in the Devices screen.</summary>
    public string PairingKeyForDisplay => PairingAuth.FormatForDisplay(PairingAuth.GetKey());

    public bool TrySetPairingKey(string raw) => PairingAuth.SetKey(raw);

    /// <summary>QR pairing payload: key + this PC's current LAN address + port.</summary>
    public string PairingQrPayload()
    {
        var ip = GetActiveLocalIPv4Addresses().FirstOrDefault()?.ToString() ?? "";
        var port = LocalHttpPort > 0 ? LocalHttpPort : DefaultPort;
        return PairingQr.BuildPayload(PairingAuth.GetKey(), ip, port, PcName);
    }

    public void StartBackgroundEngine(Func<string> getActiveBaseUrl, Func<string> getActiveChannel)
    {
        _getActiveBaseUrl = getActiveBaseUrl;
        _getActiveChannel = getActiveChannel;
        NetworkChange.NetworkAvailabilityChanged += OnNetworkAvailabilityChanged;
        NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
        _ = Task.Run(() => RunEmbeddedMeshServerAsync(_cts.Token));
        _ = Task.Run(() => RunUdpDiscoveryListenerAsync(_cts.Token));
        _ = Task.Run(() => RunPcAnnounceLoopAsync(getActiveBaseUrl, _cts.Token));
        _ = Task.Run(() => RunSyncAndWebSocketSupervisorAsync(getActiveBaseUrl, getActiveChannel, _cts.Token));
        _ = Task.Run(() => RunAutoDiscoveryAssistAsync(getActiveBaseUrl, _cts.Token));
    }

    private void OnNetworkAvailabilityChanged(object? sender, NetworkAvailabilityEventArgs e)
    {
        if (e.IsAvailable) TriggerNetworkWakeSync();
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        TriggerNetworkWakeSync();
    }

    public void TriggerNetworkWakeSync()
    {
        long now = Environment.TickCount64;
        if (now - _lastNetworkWakeTick < 2000) return;
        _lastNetworkWakeTick = now;

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(1200, _cts.Token).ConfigureAwait(false);
                var localIp = GetActiveLocalIPv4Addresses().FirstOrDefault()?.ToString() ?? "";
                if (LocalHttpPort > 0 && !string.IsNullOrEmpty(localIp))
                {
                    LocalPeerUrl = $"http://{localIp}:{LocalHttpPort}";
                }
                await ProbeArpNeighborsAsync(_cts.Token).ConfigureAwait(false);
                await GossipPeersFromMeshAsync(_cts.Token).ConfigureAwait(false);
                await ProbeLocalSubnetsAsync(_cts.Token).ConfigureAwait(false);
                var ch = _getActiveChannel?.Invoke() ?? "General";
                await SyncAllPeersOnceAsync(ch, manualTrigger: false, _cts.Token).ConfigureAwait(false);
            }
            catch { }
        }, _cts.Token);
    }

    internal void TryRaiseIncomingNotification(StoredMeshMessage stored, bool existedBefore)
    {
        if (existedBefore) return;
        if (string.IsNullOrWhiteSpace(stored.Sender) ||
            stored.Sender.Equals("LAPTOP", StringComparison.OrdinalIgnoreCase) ||
            stored.Sender.Equals("SELF", StringComparison.OrdinalIgnoreCase) ||
            stored.Sender.Equals(PcName, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }
        var uid = string.IsNullOrWhiteSpace(stored.MsgUid) ? $"id_{stored.Id}_{stored.Timestamp}" : stored.MsgUid;
        lock (_notifyLock)
        {
            if (!_notifiedMsgUids.Add(uid)) return;
            if (_notifiedMsgUids.Count > 1000) _notifiedMsgUids.Clear();
        }
        IncomingNotificationRequested?.Invoke(ToViewModel(stored));
    }

    public static string NormalizeUrl(string raw)
    {
        var s = (raw ?? "").Trim().TrimEnd('/');
        if (string.IsNullOrEmpty(s)) return "";
        if (!s.Contains("://", StringComparison.Ordinal))
        {
            s = "http://" + s;
        }
        if (Uri.TryCreate(s, UriKind.Absolute, out var uri) &&
            (uri.Scheme.Equals(Uri.UriSchemeHttp, StringComparison.OrdinalIgnoreCase) ||
             uri.Scheme.Equals(Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase)) &&
            uri.HostNameType != UriHostNameType.Unknown)
        {
            var port = (uri.IsDefaultPort || uri.Port <= 0) ? DefaultPort : uri.Port;
            return $"{uri.Scheme}://{uri.Host}:{port}";
        }
        return "";
    }

    private string LastPeerCacheFile { get; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "SanDen",
        "last_peer.txt"
    );

    private async Task RunAutoDiscoveryAssistAsync(Func<string> getActiveBaseUrl, CancellationToken ct)
    {
        // 1) Immediately probe cached last-known peer URL if available (< 50ms reconnect)
        try
        {
            if (File.Exists(LastPeerCacheFile))
            {
                var cachedUrl = NormalizeUrl(await File.ReadAllTextAsync(LastPeerCacheFile, ct).ConfigureAwait(false));
                if (!string.IsNullOrEmpty(cachedUrl))
                {
                    _ = ProbeDeviceInfoAsync(cachedUrl, cachedUrl.Contains("127.0.0.1"), ct);
                }
            }
        }
        catch { }

        // 2) Immediately probe active ARP neighbor cache entries & ADB bridge
        _ = Task.Run(() => ProbeArpNeighborsAsync(ct), ct);
        _ = Task.Run(() => TryDiscoverViaAdbHintOrBridgeAsync(silent: true, ct), ct);

        // 3) Wait briefly for UDP / ARP / cache hit, then ALWAYS run full /24 sweep so peers 1..5 are all found
        await Task.Delay(350, ct).ConfigureAwait(false);
        await ProbeLocalSubnetsAsync(ct).ConfigureAwait(false);
        await GossipPeersFromMeshAsync(ct).ConfigureAwait(false);

        // 4) Continuous self-healing discovery, gossip & stale-peer health loop
        int cycle = 0;
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(8000, ct).ConfigureAwait(false);
                cycle++;

                await GossipPeersFromMeshAsync(ct).ConfigureAwait(false);
                await ProbeArpNeighborsAsync(ct).ConfigureAwait(false);
                await CheckStalePeersAsync(ct).ConfigureAwait(false);

                // PERF FIX (W-P1): ADB every ~32 s (was 16 s), full /24 sweep every ~2 min (was 40 s).
                // A network change still triggers an immediate sweep via TriggerNetworkWakeSync().
                if (cycle % 4 == 0)
                {
                    await TryDiscoverViaAdbHintOrBridgeAsync(silent: true, ct).ConfigureAwait(false);
                }
                if (cycle % 15 == 0)
                {
                    await ProbeLocalSubnetsAsync(ct).ConfigureAwait(false);
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch { }
        }
    }

    private async Task ProbeArpNeighborsAsync(CancellationToken ct)
    {
        try
        {
            // SECURITY FIX (W-M5): absolute System32 path, no search-order hijack.
            var arpExe = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), "arp.exe");
            var arpOut = await RunProcessOutputAsync(arpExe, ["-a"], 1500, ct).ConfigureAwait(false);
            var ips = new HashSet<string>(StringComparer.Ordinal);
            foreach (var line in arpOut.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries))
            {
                var parts = line.Trim().Split(' ', StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length >= 2 && IPAddress.TryParse(parts[0], out var ip) && ip.AddressFamily == AddressFamily.InterNetwork)
                {
                    var b = ip.GetAddressBytes();
                    if (b[0] is 224 or 239 or 255 || b[3] == 255 || b[3] == 0) continue;
                    ips.Add(ip.ToString());
                }
            }

            var tasks = ips.Select(ip => FastProbeHostPortAsync(ip, DefaultPort, 500, ct));
            await Task.WhenAll(tasks).ConfigureAwait(false);
        }
        catch { }
    }

    private Task FastProbeHostAsync(string candidateIp, int timeoutMs, CancellationToken ct)
        => FastProbeHostPortAsync(candidateIp, DefaultPort, timeoutMs, ct);

    private async Task FastProbeHostPortAsync(string candidateIp, int port, int timeoutMs, CancellationToken ct)
    {
        if (port == LocalHttpPort && IsLocalMachineIp(candidateIp)) return;
        Socket? sock = null;
        try
        {
            sock = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            var connectTask = sock.ConnectAsync(candidateIp, port);
            var completed = await Task.WhenAny(connectTask, Task.Delay(timeoutMs, ct)).ConfigureAwait(false);
            if (completed == connectTask && sock.Connected)
            {
                try { sock.Close(); } catch { }
                await ProbeDeviceInfoAsync($"http://{candidateIp}:{port}", isUsb: candidateIp == "127.0.0.1" && port >= 54400, ct).ConfigureAwait(false);
            }
        }
        catch { }
        finally
        {
            var s = sock;
            if (s != null) _ = Task.Run(() => { try { s.Dispose(); } catch { } });
        }
    }

    private static bool IsLocalMachineIp(string ip)
    {
        if (ip == "127.0.0.1" || ip == "localhost") return true;
        return GetActiveLocalIPv4Addresses().Any(a => a.ToString().Equals(ip, StringComparison.Ordinal));
    }

    public async Task ProbeLocalSubnetsAsync(CancellationToken ct = default)
    {
        try
        {
            int[] altPorts = [DefaultPort, 54323, 54324, 54325];
            var localIps = GetActiveLocalIPv4Addresses().Take(2).ToList();
            var altTasks = new List<Task>();
            foreach (var p in altPorts)
            {
                altTasks.Add(FastProbeHostPortAsync("127.0.0.1", p, 350, ct));
                foreach (var lip in localIps)
                {
                    altTasks.Add(FastProbeHostPortAsync(lip.ToString(), p, 350, ct));
                }
            }
            _ = Task.WhenAll(altTasks);

            var scannedPrefixes = new HashSet<string>(StringComparer.Ordinal);
            foreach (var localIp in localIps)
            {
                var bytes = localIp.GetAddressBytes();
                if (bytes.Length != 4) continue;
                var prefix = $"{bytes[0]}.{bytes[1]}.{bytes[2]}.";
                if (!scannedPrefixes.Add(prefix)) continue;

                using var sem = new SemaphoreSlim(128);
                var tasks = new List<Task>(254);
                for (int host = 1; host <= 254; host++)
                {
                    if (host == bytes[3]) continue;
                    var candidateIp = prefix + host;
                    tasks.Add(Task.Run(async () =>
                    {
                        await sem.WaitAsync(ct).ConfigureAwait(false);
                        try
                        {
                            await FastProbeHostPortAsync(candidateIp, DefaultPort, 450, ct).ConfigureAwait(false);
                        }
                        finally
                        {
                            sem.Release();
                        }
                    }, ct));
                }
                await Task.WhenAll(tasks).ConfigureAwait(false);
            }
        }
        catch
        {
            // Ignore sweep cancellation
        }
    }

    public async Task<bool> TryDiscoverViaAdbHintOrBridgeAsync(bool silent = false, CancellationToken ct = default)
    {
        var adb = FindAdbExecutable();
        if (string.IsNullOrEmpty(adb))
        {
            if (!silent) ToastRequested?.Invoke("ADB not found on system PATH or Android SDK.", true);
            return false;
        }

        try
        {
            var devicesOut = await RunProcessOutputAsync(adb, ["devices"], 3500, ct).ConfigureAwait(false);
            // SECURITY FIX (W-M5): a crafted USB serial cannot inject extra adb arguments.
            var serials = devicesOut
                .Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries)
                .Skip(1)
                .Where(l => l.Contains("\tdevice"))
                .Select(l => l.Split('\t')[0].Trim())
                .Where(s => !string.IsNullOrEmpty(s) && s.Length <= 128 &&
                            s.All(ch => char.IsAsciiLetterOrDigit(ch) || ch is '.' or ':' or '-' or '_'))
                .ToList();

            if (serials.Count == 0)
            {
                if (!silent) ToastRequested?.Invoke("No authorized Android phone detected over USB.", true);
                return false;
            }

            bool connectedAny = false;
            for (int i = 0; i < serials.Count; i++)
            {
                var ser = serials[i];

                // First check if the USB-connected phone is also reachable directly via Wi-Fi IP (gives true Wi-Fi IP!)
                if (silent)
                {
                    var routeOut = await RunProcessOutputAsync(adb, ["-s", ser, "shell", "ip", "-4", "addr", "show", "wlan0"], 2000, ct).ConfigureAwait(false);
                    var wifiIp = ExtractInetIPv4(routeOut);
                    if (!string.IsNullOrEmpty(wifiIp))
                    {
                        var wifiPeer = await ProbeDeviceInfoAsync($"http://{wifiIp}:{DefaultPort}", isUsb: false, ct).ConfigureAwait(false);
                        if (wifiPeer != null)
                        {
                            connectedAny = true;
                            continue;
                        }
                    }
                }

                // Set up ADB TCP port forward bridge on dedicated USB range (never collide with local PC MeshServer on 54321)
                int localPort = 54400 + i;
                // FIX (W-L2): replace (not stack) the forward rule for this port.
                await RunProcessOutputAsync(adb, ["-s", ser, "forward", $"tcp:{localPort}", $"tcp:{DefaultPort}"], 3000, ct).ConfigureAwait(false);
                var usbUrl = $"http://127.0.0.1:{localPort}";
                var peer = await ProbeDeviceInfoAsync(usbUrl, isUsb: true, ct).ConfigureAwait(false);
                if (peer != null)
                {
                    connectedAny = true;
                    if (!silent) ToastRequested?.Invoke($"Connected to {peer.Name} via USB ADB Bridge.", false);
                }
            }
            if (!connectedAny && !silent)
            {
                ToastRequested?.Invoke("USB forward created, but SanDen Hub is not open on the phone yet.", true);
            }
            return connectedAny;
        }
        catch (Exception ex)
        {
            if (!silent) ToastRequested?.Invoke($"USB Bridge error: {ex.Message}", true);
            return false;
        }
    }

    private static string? ExtractInetIPv4(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        foreach (var line in text.Split(['\r', '\n']))
        {
            var trimmed = line.Trim();
            if (trimmed.StartsWith("inet ", StringComparison.Ordinal))
            {
                var parts = trimmed.Split(' ', StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length >= 2)
                {
                    var ipSlash = parts[1];
                    var slashIdx = ipSlash.IndexOf('/');
                    return slashIdx > 0 ? ipSlash[..slashIdx] : ipSlash;
                }
            }
        }
        return null;
    }

    public async Task<PeerDevice?> ProbeDeviceInfoAsync(string rawUrl, bool isUsb = false, CancellationToken ct = default)
    {
        var baseUrl = NormalizeUrl(rawUrl);
        if (string.IsNullOrEmpty(baseUrl) || IsSelfUrl(baseUrl)) return null;
        // SECURITY FIX (A-H1/W-H1): never contact host names or public Internet addresses.
        if (!Uri.TryCreate(baseUrl, UriKind.Absolute, out var probeUri) ||
            probeUri.Scheme != Uri.UriSchemeHttp ||
            !PairingAuth.IsAllowedPeerHost(probeUri.Host))
        {
            return null;
        }

        try
        {
            using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeoutCts.CancelAfter(2500);
            var challenge = PairingAuth.NewChallenge();
            using var resp = await _http.GetAsync($"{baseUrl}/api/info?challenge={challenge}", timeoutCts.Token).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                MarkPeerFailureByUrl(baseUrl);
                return null;
            }

            var json = await resp.Content.ReadAsStringAsync(timeoutCts.Token).ConfigureAwait(false);
            if (json.Length > 64_000) return null;
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;

            var uri = new Uri(baseUrl);
            var devId = root.TryGetProperty("deviceId", out var idEl) ? idEl.GetString() ?? "" : "";
            if (string.IsNullOrWhiteSpace(devId) || devId.Length > 128) return null;
            if (devId.Equals(PcId, StringComparison.OrdinalIgnoreCase)) return null;

            // SECURITY FIX (A-H2/W-H2): the peer must prove it holds the same pairing key.
            var proof = root.TryGetProperty("proof", out var prEl) ? prEl.GetString() : null;
            if (!PairingAuth.VerifyProof(challenge, devId, proof))
            {
                _verifiedAuthorities.TryRemove(AuthorityOf(uri), out _);
                ReportKeyMismatch(baseUrl, root);
                return null;
            }
            _verifiedAuthorities[AuthorityOf(uri)] = 1;
            var devType = root.TryGetProperty("deviceType", out var dtEl) ? dtEl.GetString() ?? "ANDROID" : "ANDROID";
            var devName = root.TryGetProperty("deviceName", out var nmEl) ? nmEl.GetString() ?? (devType == "PC" ? "Windows PC" : "Android Phone") : "Android Phone";
            var reportedUrl = root.TryGetProperty("url", out var urlEl) ? urlEl.GetString() ?? "" : "";

            string displayIp = uri.Host;
            int displayPort = uri.Port;
            if (isUsb && Uri.TryCreate(reportedUrl, UriKind.Absolute, out var repUri) && repUri.Host != "127.0.0.1")
            {
                displayIp = repUri.Host;
                displayPort = repUri.Port;
            }

            // Prefer direct LAN URL when the peer is already reachable on Wi-Fi so other mesh nodes can reach it too
            var effectiveUrl = baseUrl;
            bool effectiveUsb = isUsb || uri.Host == "127.0.0.1";
            if (effectiveUsb && _knownPeers.TryGetValue(devId, out var prevPeer) && !prevPeer.IsUsb && (DateTime.UtcNow - prevPeer.LastSeen).TotalSeconds < 20)
            {
                effectiveUrl = prevPeer.Url;
                effectiveUsb = false;
            }

            var peer = new PeerDevice
            {
                Id = devId,
                Name = devName,
                Ip = displayIp,
                Port = displayPort,
                Url = effectiveUrl,
                DeviceType = devType,
                IsUsb = effectiveUsb,
                BatteryPct = root.TryGetProperty("batteryPct", out var bEl) && bEl.TryGetInt32(out var bp) ? bp : -1,
                VaultUsedBytes = root.TryGetProperty("vaultUsedBytes", out var vuEl) && vuEl.TryGetInt64(out var vu) ? vu : 0L,
                VaultFileCount = root.TryGetProperty("vaultFileCount", out var vcEl) && vcEl.TryGetInt32(out var vc) ? vc : 0,
                StorageTotalBytes = root.TryGetProperty("storageTotalBytes", out var stEl) && stEl.TryGetInt64(out var st) ? st : 0L,
                StorageFreeBytes = root.TryGetProperty("storageFreeBytes", out var sfEl) && sfEl.TryGetInt64(out var sf) ? sf : 0L,
                LastSeen = DateTime.UtcNow,
                ConsecutiveFailures = 0
            };

            _knownPeers[peer.Id] = peer;

            if (devType.Equals("ANDROID", StringComparison.OrdinalIgnoreCase))
            {
                try
                {
                    Directory.CreateDirectory(Path.GetDirectoryName(LastPeerCacheFile)!);
                    File.WriteAllText(LastPeerCacheFile, effectiveUrl);
                }
                catch { }
            }

            PeerDiscoveredOrUpdated?.Invoke(peer);
            return peer;
        }
        catch
        {
            MarkPeerFailureByUrl(baseUrl);
            return null;
        }
    }

    private void ReportKeyMismatch(string baseUrl, JsonElement root)
    {
        // Only tell the user about real SanDen devices, at most once a minute per address.
        if (!root.TryGetProperty("deviceType", out _)) return;
        long now = Environment.TickCount64;
        var last = _keyMismatchToastTicks.GetOrAdd(baseUrl, 0);
        if (last != 0 && now - last < 60_000) return;
        _keyMismatchToastTicks[baseUrl] = now;
        var name = root.TryGetProperty("deviceName", out var nEl) ? nEl.GetString() ?? baseUrl : baseUrl;
        ToastRequested?.Invoke($"Found \"{name}\" but its pairing key is different. Copy the phone's pairing key into Devices → Pairing key.", true);
    }

    private bool IsSelfUrl(string rawUrl)
    {
        if (LocalHttpPort <= 0) return false;
        var norm = NormalizeUrl(rawUrl);
        if (string.IsNullOrEmpty(norm)) return false;
        if (!Uri.TryCreate(norm, UriKind.Absolute, out var uri)) return false;
        return uri.Port == LocalHttpPort && IsLocalMachineIp(uri.Host);
    }

    private void MarkPeerFailureByUrl(string rawUrl, int immediateRemoveThreshold = 3)
    {
        var norm = NormalizeUrl(rawUrl);
        if (string.IsNullOrEmpty(norm)) return;

        var matching = _knownPeers.Values
            .Where(p => p.Url.Equals(norm, StringComparison.OrdinalIgnoreCase))
            .ToList();

        foreach (var peer in matching)
        {
            peer.ConsecutiveFailures++;
            double ageSec = (DateTime.UtcNow - peer.LastSeen).TotalSeconds;
            if (peer.ConsecutiveFailures >= immediateRemoveThreshold || (peer.ConsecutiveFailures >= 2 && ageSec >= 8))
            {
                if (_knownPeers.TryRemove(peer.Id, out _))
                {
                    try
                    {
                        if (File.Exists(LastPeerCacheFile) && File.ReadAllText(LastPeerCacheFile).Trim().Equals(norm, StringComparison.OrdinalIgnoreCase))
                        {
                            var fallbackPeer = _knownPeers.Values.FirstOrDefault(x => x.DeviceType.Equals("ANDROID", StringComparison.OrdinalIgnoreCase));
                            if (fallbackPeer != null) File.WriteAllText(LastPeerCacheFile, fallbackPeer.Url);
                            else File.Delete(LastPeerCacheFile);
                        }
                    }
                    catch { }
                    PeerRemoved?.Invoke(peer.Id);
                }
            }
        }
    }

    private async Task GossipPeersFromMeshAsync(CancellationToken ct)
    {
        var snapshot = _knownPeers.Values
            .Where(p => !string.IsNullOrWhiteSpace(p.Url))
            .ToList();
        if (snapshot.Count == 0) return;

        var discoveredUrls = new ConcurrentDictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
        using var sem = new SemaphoreSlim(6);
        var queryTasks = snapshot.Select(async p =>
        {
            await sem.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(2200);
                var json = await _http.GetStringAsync($"{p.Url}/api/peers", cts.Token).ConfigureAwait(false);
                using var doc = JsonDocument.Parse(json);
                if (doc.RootElement.ValueKind != JsonValueKind.Array) return;
                foreach (var el in doc.RootElement.EnumerateArray())
                {
                    var peerId = el.TryGetProperty("id", out var idEl) ? idEl.GetString() ?? "" : "";
                    if (peerId.Equals(PcId, StringComparison.OrdinalIgnoreCase)) continue;
                    var peerUrl = el.TryGetProperty("url", out var uEl) ? uEl.GetString() ?? "" : "";
                    var normUrl = NormalizeUrl(peerUrl);
                    if (string.IsNullOrEmpty(normUrl) || IsSelfUrl(normUrl)) continue;
                    discoveredUrls[normUrl] = true;
                }
            }
            catch { }
            finally { sem.Release(); }
        });
        await Task.WhenAll(queryTasks).ConfigureAwait(false);

        if (discoveredUrls.IsEmpty) return;

        using var probeSem = new SemaphoreSlim(6);
        var probeTasks = discoveredUrls.Keys
            .Where(url =>
            {
                var existing = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(url, StringComparison.OrdinalIgnoreCase));
                return existing == null || (DateTime.UtcNow - existing.LastSeen).TotalSeconds >= 10;
            })
            .Select(async url =>
            {
                await probeSem.WaitAsync(ct).ConfigureAwait(false);
                try
                {
                    await ProbeDeviceInfoAsync(url, url.Contains("127.0.0.1"), ct).ConfigureAwait(false);
                }
                finally { probeSem.Release(); }
            });
        await Task.WhenAll(probeTasks).ConfigureAwait(false);
    }

    private async Task CheckStalePeersAsync(CancellationToken ct)
    {
        var stale = _knownPeers.Values
            .Where(p => (DateTime.UtcNow - p.LastSeen).TotalSeconds >= 10)
            .ToList();
        if (stale.Count == 0) return;

        using var sem = new SemaphoreSlim(6);
        var tasks = stale.Select(async p =>
        {
            await sem.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                var res = await ProbeDeviceInfoAsync(p.Url, p.IsUsb, ct).ConfigureAwait(false);
                if (res == null)
                {
                    MarkPeerFailureByUrl(p.Url, immediateRemoveThreshold: 2);
                }
            }
            finally { sem.Release(); }
        });
        await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private async Task RunUdpDiscoveryListenerAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            Socket? sock = null;
            try
            {
                sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                sock.EnableBroadcast = true;
                sock.Bind(new IPEndPoint(IPAddress.Any, DiscoveryUdpPort));

                var buffer = new byte[8192];
                EndPoint remoteEp = new IPEndPoint(IPAddress.Any, 0);

                while (!ct.IsCancellationRequested)
                {
                    var res = await sock.ReceiveFromAsync(buffer, SocketFlags.None, remoteEp, ct).ConfigureAwait(false);
                    if (res.ReceivedBytes <= 0) continue;

                    var json = Encoding.UTF8.GetString(buffer, 0, res.ReceivedBytes);
                    try
                    {
                        using var doc = JsonDocument.Parse(json);
                        var root = doc.RootElement;
                        if (!root.TryGetProperty("app", out var appEl) || appEl.GetString() != "SanDen") continue;
                        var devId = root.TryGetProperty("deviceId", out var didEl) ? didEl.GetString() ?? "" : "";
                        if (devId.Equals(PcId, StringComparison.OrdinalIgnoreCase)) continue;
                        var devType = root.TryGetProperty("deviceType", out var dtEl) ? dtEl.GetString() ?? "ANDROID" : "ANDROID";
                        if (!devType.Equals("ANDROID", StringComparison.OrdinalIgnoreCase) &&
                            !devType.Equals("PC", StringComparison.OrdinalIgnoreCase)) continue;

                        var rawPort = root.TryGetProperty("port", out var pEl) && pEl.TryGetInt32(out var pv) ? pv : DefaultPort;
                        var validPort = rawPort is > 0 and <= 65535 ? rawPort : DefaultPort;
                        var senderIp = res.RemoteEndPoint is IPEndPoint ipEp ? ipEp.Address.ToString() : "";

                        // SECURITY FIX (A-H1/W-H1): a beacon can only point at the machine that sent it.
                        // The URL inside the packet is ignored, so strangers cannot make us probe other hosts.
                        if (!string.IsNullOrEmpty(senderIp) && PairingAuth.IsAllowedPeerHost(senderIp))
                        {
                            var senderUrl = $"http://{senderIp}:{validPort}";
                            var existing = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(senderUrl, StringComparison.OrdinalIgnoreCase));
                            bool fresh = existing != null && (DateTime.UtcNow - existing.LastSeen).TotalSeconds < 10;
                            if (!fresh && !IsSelfUrl(senderUrl))
                            {
                                _ = ProbeDeviceInfoAsync(senderUrl, isUsb: false, ct);
                            }
                        }
                    }
                    catch
                    {
                        // Ignore malformed UDP packets
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch
            {
                // Transient socket/interface reset — recreate socket cleanly after delay
            }
            finally
            {
                try { sock?.Dispose(); } catch { }
            }

            try { await Task.Delay(2000, ct).ConfigureAwait(false); } catch { break; }
        }
    }

    private async Task RunPcAnnounceLoopAsync(Func<string> getActiveBaseUrl, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            Socket? udp = null;
            try
            {
                udp = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp)
                {
                    EnableBroadcast = true
                };

                while (!ct.IsCancellationRequested)
                {
                    try
                    {
                        if (LocalHttpPort <= 0)
                        {
                            await Task.Delay(350, ct).ConfigureAwait(false);
                            continue;
                        }
                        var localIp = GetActiveLocalIPv4Addresses().FirstOrDefault()?.ToString() ?? "";
                        if (!string.IsNullOrEmpty(localIp))
                        {
                            LocalPeerUrl = $"http://{localIp}:{LocalHttpPort}";
                        }
                        var myUrl = LocalPeerUrl;
                        // FIX (A-L6/W-L5): the broadcast beacon no longer carries the computer name.
                        var payloadObj = new
                        {
                            app = "SanDen",
                            deviceId = PcId,
                            deviceType = "PC",
                            ip = localIp,
                            port = LocalHttpPort,
                            url = myUrl
                        };
                        var raw = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(payloadObj));
                        var announceRaw = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new
                        {
                            payloadObj.app,
                            payloadObj.deviceId,
                            deviceName = PcName,
                            payloadObj.deviceType,
                            payloadObj.ip,
                            payloadObj.port,
                            payloadObj.url
                        }));

                        var broadcastTargets = GetBroadcastAddresses();
                        foreach (var bcast in broadcastTargets)
                        {
                            try
                            {
                                await udp.SendToAsync(raw, SocketFlags.None, new IPEndPoint(bcast, DiscoveryUdpPort), ct).ConfigureAwait(false);
                            }
                            catch { }
                        }

                        var announceTargets = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                        var activeUrl = NormalizeUrl(getActiveBaseUrl());
                        if (!string.IsNullOrEmpty(activeUrl) && !IsSelfUrl(activeUrl)) announceTargets.Add(activeUrl);
                        foreach (var kp in _knownPeers.Values)
                        {
                            var u = NormalizeUrl(kp.Url);
                            if (!string.IsNullOrEmpty(u) && !IsSelfUrl(u)) announceTargets.Add(u);
                        }

                        if (announceTargets.Count > 0)
                        {
                            using var sem = new SemaphoreSlim(6);
                            var announceTasks = announceTargets.Select(async peerUrl =>
                            {
                                await sem.WaitAsync(ct).ConfigureAwait(false);
                                try
                                {
                                    // The signed announce goes only to paired devices, so it may carry the PC name
                                    // (the public UDP beacon above does not).
                                    using var content = new ByteArrayContent(announceRaw);
                                    content.Headers.TryAddWithoutValidation("Content-Type", "application/json");
                                    using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                                    cts.CancelAfter(1800);
                                    await _http.PostAsync($"{peerUrl}/api/peers/announce", content, cts.Token).ConfigureAwait(false);
                                }
                                catch { }
                                finally { sem.Release(); }
                            });
                            await Task.WhenAll(announceTasks).ConfigureAwait(false);
                        }
                    }
                    catch { }

                    // PERF FIX (W-P1): announce every 5 s instead of every 3 s.
                    await Task.Delay(5000, ct).ConfigureAwait(false);
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch
            {
                try { await Task.Delay(2000, ct).ConfigureAwait(false); } catch { break; }
            }
            finally
            {
                try { udp?.Dispose(); } catch { }
            }
        }
    }

    private async Task RunSyncAndWebSocketSupervisorAsync(
        Func<string> getActiveBaseUrl,
        Func<string> getActiveChannel,
        CancellationToken ct)
    {
        // Immediately hydrate UI from persistent offline mesh store
        var initialCh = getActiveChannel();
        var cached = Store.GetLocalMessagesForChannel(initialCh).Select(ToViewModel).ToList();
        if (cached.Count > 0)
        {
            ChannelsUpdated?.Invoke(Store.GetChannels());
            MessagesFetched?.Invoke(cached);
        }

        // PERF FIX (W-P1): live updates arrive over the WebSocket; HTTP polling is only a
        // fallback. When the socket is open we poll far less often.
        int tick = 0;
        while (!ct.IsCancellationRequested)
        {
            var baseUrl = NormalizeUrl(getActiveBaseUrl());
            var channel = getActiveChannel();
            bool wsOpen = _ws != null && _ws.State == WebSocketState.Open && _wsConnectedUrl == baseUrl;
            if (!string.IsNullOrEmpty(baseUrl))
            {
                _ = EnsureWebSocketConnectedAsync(baseUrl, ct);
                if (!wsOpen || tick % 4 == 0)
                {
                    await FetchChannelsAsync(baseUrl, ct).ConfigureAwait(false);
                    await FetchMessagesAsync(baseUrl, channel, ct).ConfigureAwait(false);
                }

                if (!wsOpen || tick % 3 == 0)
                {
                    var probed = await ProbeDeviceInfoAsync(baseUrl, baseUrl.Contains("127.0.0.1"), ct).ConfigureAwait(false);
                    if (probed == null)
                    {
                        MarkPeerFailureByUrl(baseUrl, immediateRemoveThreshold: 2);
                    }
                    else if (tick % 6 == 0)
                    {
                        await FetchVaultFilesAsync(baseUrl, ct).ConfigureAwait(false);
                    }
                }
            }

            if (!_knownPeers.IsEmpty && (!wsOpen || tick % 3 == 0))
            {
                await SyncAllPeersOnceAsync(channel, manualTrigger: false, ct).ConfigureAwait(false);
            }
            tick++;
            await Task.Delay(2000, ct).ConfigureAwait(false);
        }
    }

    private async Task EnsureWebSocketConnectedAsync(string baseUrl, CancellationToken ct)
    {
        if (_ws != null && _ws.State == WebSocketState.Open && _wsConnectedUrl == baseUrl)
            return;

        if (!await _wsLock.WaitAsync(0, ct).ConfigureAwait(false))
            return;

        try
        {
            if (_ws != null && _ws.State == WebSocketState.Open && _wsConnectedUrl == baseUrl)
                return;

            try { _ws?.Dispose(); } catch { }
            _ws = new ClientWebSocket();
            var wsUri = new Uri(baseUrl.Replace("http://", "ws://").Replace("https://", "wss://") + "/ws");
            // Only verified peers get a signed upgrade request (no credentials to strangers).
            if (!Uri.TryCreate(baseUrl, UriKind.Absolute, out var httpUri) || !IsVerifiedPeerUri(httpUri)) return;
            _ws.Options.SetRequestHeader(PairingAuth.AuthHeader, PairingAuth.BuildAuthHeader("GET", "/ws"));
            using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            connectCts.CancelAfter(3000);
            await _ws.ConnectAsync(wsUri, connectCts.Token).ConfigureAwait(false);
            _wsConnectedUrl = baseUrl;

            _ = Task.Run(() => ReadWebSocketLoopAsync(_ws, ct), ct);
        }
        catch
        {
            // Will retry on next supervisor tick
        }
        finally
        {
            _wsLock.Release();
        }
    }

    private async Task ReadWebSocketLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var buf = new byte[32768];
        var sb = new StringBuilder();
        try
        {
            while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                var res = await ws.ReceiveAsync(buf, ct).ConfigureAwait(false);
                if (res.MessageType == WebSocketMessageType.Close) break;
                sb.Append(Encoding.UTF8.GetString(buf, 0, res.Count));
                // SECURITY FIX (W-M7): cap a single WebSocket message at ~2 MB.
                if (sb.Length > 2_000_000) break;
                if (res.EndOfMessage)
                {
                    var msgJson = sb.ToString();
                    sb.Clear();
                    var parsed = ParseSingleMessageJson(msgJson);
                    if (parsed != null)
                    {
                        var sourcePeerId = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(_wsConnectedUrl, StringComparison.OrdinalIgnoreCase))?.Id;
                        if (!string.IsNullOrEmpty(parsed.TargetPeerId))
                        {
                            if (parsed.TargetPeerId.Equals(PcId, StringComparison.OrdinalIgnoreCase) && !string.IsNullOrEmpty(sourcePeerId))
                            {
                                parsed.TargetPeerId = sourcePeerId;
                            }
                            else if (string.IsNullOrEmpty(sourcePeerId) || !parsed.TargetPeerId.Equals(sourcePeerId, StringComparison.OrdinalIgnoreCase))
                            {
                                continue;
                            }
                        }
                        bool existedBefore = !string.IsNullOrWhiteSpace(parsed.MsgUid) && Store.GetMessageByUid(parsed.MsgUid) != null;
                        var stored = Store.MergeOrUpdate(ToStoredMessage(parsed), sourcePeerId);
                        LiveMessagePushed?.Invoke(ToViewModel(stored));
                        TryRaiseIncomingNotification(stored, existedBefore);
                    }
                }
            }
        }
        catch
        {
            // Disconnected; supervisor reconnects automatically
        }
    }

    public async Task FetchChannelsAsync(string baseUrl, CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(2000);
            var json = await _http.GetStringAsync($"{baseUrl}/api/channels", cts.Token).ConfigureAwait(false);
            var list = JsonSerializer.Deserialize<List<string>>(json);
            if (list != null && list.Count > 0)
            {
                ChannelsUpdated?.Invoke(list);
            }
        }
        catch { }
    }

    public async Task<bool> CreateChannelAsync(string baseUrl, string channelName, CancellationToken ct = default)
    {
        var cleanUrl = NormalizeUrl(baseUrl);
        if (string.IsNullOrEmpty(cleanUrl) || string.IsNullOrWhiteSpace(channelName)) return false;
        try
        {
            var payload = JsonSerializer.Serialize(new { name = channelName.Trim() });
            using var content = new StringContent(payload, Encoding.UTF8, "application/json");
            using var resp = await _http.PostAsync($"{cleanUrl}/api/channels", content, ct).ConfigureAwait(false);
            if (resp.IsSuccessStatusCode)
            {
                await FetchChannelsAsync(cleanUrl, ct).ConfigureAwait(false);
                return true;
            }
        }
        catch { }
        return false;
    }

    public async Task FetchMessagesAsync(string baseUrl, string channel, CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(2500);
            var ch = string.IsNullOrWhiteSpace(channel) ? "General" : channel;
            var encodedCh = Uri.EscapeDataString(ch);
            var encodedReq = Uri.EscapeDataString(PcId);
            var json = await _http.GetStringAsync($"{baseUrl}/api/messages?channel={encodedCh}&requesterId={encodedReq}", cts.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != JsonValueKind.Array) return;

            var peerId = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(baseUrl, StringComparison.OrdinalIgnoreCase))?.Id ?? "";
            foreach (var el in doc.RootElement.EnumerateArray())
            {
                var vm = ParseMessageElement(el);
                if (vm != null)
                {
                    if (!string.IsNullOrEmpty(vm.TargetPeerId))
                    {
                        if (vm.TargetPeerId.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                        {
                            if (!string.IsNullOrEmpty(peerId))
                                vm.TargetPeerId = peerId;
                        }
                        else if (string.IsNullOrEmpty(peerId) || !vm.TargetPeerId.Equals(peerId, StringComparison.OrdinalIgnoreCase))
                        {
                            continue;
                        }
                    }
                    bool existedBefore = !string.IsNullOrWhiteSpace(vm.MsgUid) && Store.GetMessageByUid(vm.MsgUid) != null;
                    var stored = Store.MergeOrUpdate(ToStoredMessage(vm), string.IsNullOrEmpty(peerId) ? null : peerId);
                    if (!existedBefore)
                    {
                        LiveMessagePushed?.Invoke(ToViewModel(stored));
                    }
                    TryRaiseIncomingNotification(stored, existedBefore);
                }
            }
            var merged = Store.GetLocalMessagesForChannel(ch).Select(ToViewModel).ToList();
            MessagesFetched?.Invoke(merged);
        }
        catch { }
    }

    public async Task FetchVaultFilesAsync(string baseUrl, CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(3000);
            var json = await _http.GetStringAsync($"{baseUrl}/api/vault/files", cts.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != JsonValueKind.Array) return;

            var files = new List<VaultFileItem>();
            foreach (var el in doc.RootElement.EnumerateArray())
            {
                bool isDir = el.TryGetProperty("isDirectory", out var dEl) && dEl.GetBoolean();
                if (isDir) continue;
                files.Add(new VaultFileItem
                {
                    Id = el.TryGetProperty("id", out var idEl) && idEl.TryGetInt64(out var idv) ? idv : 0,
                    Name = el.TryGetProperty("name", out var nEl) ? nEl.GetString() ?? "file" : "file",
                    Size = el.TryGetProperty("size", out var sEl) && sEl.TryGetInt64(out var sv) ? sv : 0,
                    Category = el.TryGetProperty("category", out var cEl) ? cEl.GetString() ?? "OTHER" : "OTHER",
                    IsDirectory = false,
                    LastModified = el.TryGetProperty("lastModified", out var mEl) && mEl.TryGetInt64(out var mv) ? mv : 0
                });
            }

            var sorted = files.OrderByDescending(f => f.LastModified).ToList();
            VaultFilesFetched?.Invoke(sorted);
        }
        catch { }
    }

    public async Task<bool> SendMessageAsync(string baseUrl, string channel, string text, string type = "TEXT", string targetPeerId = "", CancellationToken ct = default)
    {
        var ch = string.IsNullOrWhiteSpace(channel) ? "General" : channel;
        if (string.IsNullOrWhiteSpace(text)) return false;

        var msgUid = $"{PcId}_{Guid.NewGuid():N}";
        var stored = Store.MergeOrUpdate(new StoredMeshMessage
        {
            MsgUid = msgUid,
            Channel = ch,
            Sender = PcName,
            TargetPeerId = targetPeerId ?? "",
            Type = type,
            TextContent = text,
            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        }, PcId);
        LiveMessagePushed?.Invoke(ToViewModel(stored));
        MessagesFetched?.Invoke(Store.GetLocalMessagesForChannel(ch).Select(ToViewModel).ToList());

        if (_knownPeers.IsEmpty)
        {
            await GossipPeersFromMeshAsync(ct).ConfigureAwait(false);
        }

        var targets = ResolveTargetUrls(baseUrl, targetPeerId);

        if (targets.Count == 0)
        {
            ToastRequested?.Invoke("Saved offline — will auto-sync when peers come online.", false);
            return true;
        }

        var payload = new
        {
            channel = ch,
            sender = PcName,
            originId = PcId,
            targetPeerId = targetPeerId ?? "",
            msgUid,
            type,
            textContent = text
        };
        var json = JsonSerializer.Serialize(payload);
        int okCount = 0;

        using var sem = new SemaphoreSlim(6);
        var sendTasks = targets.Select(async peerUrl =>
        {
            await sem.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                using var content = new StringContent(json, Encoding.UTF8, "application/json");
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(3500);
                using var resp = await _http.PostAsync($"{peerUrl}/api/messages", content, cts.Token).ConfigureAwait(false);
                if (resp.IsSuccessStatusCode)
                {
                    Interlocked.Increment(ref okCount);
                    var pid = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(peerUrl, StringComparison.OrdinalIgnoreCase))?.Id;
                    if (!string.IsNullOrEmpty(pid)) Store.MergeOrUpdate(stored, pid);
                }
            }
            catch { }
            finally { sem.Release(); }
        });
        await Task.WhenAll(sendTasks).ConfigureAwait(false);
        return okCount > 0;
    }

    private HashSet<string> ResolveTargetUrls(string baseUrl, string? targetPeerId)
    {
        var targets = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var cleanUrl = NormalizeUrl(baseUrl);
        if (string.IsNullOrEmpty(targetPeerId))
        {
            if (!string.IsNullOrEmpty(cleanUrl)) targets.Add(cleanUrl);
            foreach (var p in _knownPeers.Values)
            {
                var u = NormalizeUrl(p.Url);
                if (!string.IsNullOrEmpty(u)) targets.Add(u);
            }
            return targets;
        }

        var matchedPeer = _knownPeers.TryGetValue(targetPeerId, out var directPeer)
            ? directPeer
            : _knownPeers.Values.FirstOrDefault(p => p.Id.Equals(targetPeerId, StringComparison.OrdinalIgnoreCase));
        var targetUrl = NormalizeUrl(matchedPeer?.Url ?? "");
        if (!string.IsNullOrEmpty(targetUrl))
        {
            targets.Add(targetUrl);
        }
        else if (!string.IsNullOrEmpty(cleanUrl))
        {
            var basePeer = _knownPeers.Values.FirstOrDefault(p => NormalizeUrl(p.Url).Equals(cleanUrl, StringComparison.OrdinalIgnoreCase));
            if (basePeer != null && basePeer.Id.Equals(targetPeerId, StringComparison.OrdinalIgnoreCase))
            {
                targets.Add(cleanUrl);
            }
        }
        return targets;
    }

    public async Task<bool> UploadFileAsync(
        string baseUrl,
        string channel,
        string filePath,
        TransferProgressItem progressItem,
        Action<Action> uiInvoke,
        string targetPeerId = "",
        CancellationToken ct = default)
    {
        if (!File.Exists(filePath)) return false;

        var ch = string.IsNullOrWhiteSpace(channel) ? "General" : channel;
        var info = new FileInfo(filePath);
        long total = info.Length;
        string name = info.Name;
        string msgUid = $"{PcId}_{Guid.NewGuid():N}";

        // For files <= 16 MB compute SHA-256 upfront (~15 ms); for large videos insert bubble IMMEDIATELY first!
        string fileHash = "";
        if (total <= 16L * 1024 * 1024)
        {
            fileHash = Store.ComputeOrGetSha256(filePath);
            if (!string.IsNullOrEmpty(fileHash))
            {
                Store.RegisterLocalFile(fileHash, filePath);
            }
        }

        var stored = Store.MergeOrUpdate(new StoredMeshMessage
        {
            MsgUid = msgUid,
            Channel = ch,
            Sender = PcName,
            TargetPeerId = targetPeerId ?? "",
            Type = "FILE",
            FileName = name,
            FileSize = total,
            FileHash = fileHash,
            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        }, PcId);

        var immediateVm = ToViewModel(stored);
        immediateVm.LocalCachedPath = filePath;
        immediateVm.IsZeroCopyOrigin = true;
        LiveMessagePushed?.Invoke(immediateVm);
        MessagesFetched?.Invoke(Store.GetLocalMessagesForChannel(ch).Select(m =>
        {
            var vm = ToViewModel(m);
            if (vm.MsgUid.Equals(msgUid, StringComparison.OrdinalIgnoreCase) && string.IsNullOrEmpty(vm.LocalCachedPath))
            {
                vm.LocalCachedPath = filePath;
                vm.IsZeroCopyOrigin = true;
            }
            return vm;
        }).ToList());

        if (string.IsNullOrEmpty(fileHash))
        {
            uiInvoke(() => progressItem.StatusText = $"Indexing SHA-256 • {FileFormatHelper.FormatSize(total)}…");
            fileHash = await Task.Run(() => Store.ComputeOrGetSha256(filePath), ct).ConfigureAwait(false);
            if (!string.IsNullOrEmpty(fileHash))
            {
                Store.RegisterLocalFile(fileHash, filePath);
                Store.UpdateMessageFileHash(msgUid, fileHash);
                stored.FileHash = fileHash;
            }
        }

        if (_knownPeers.IsEmpty)
        {
            await GossipPeersFromMeshAsync(ct).ConfigureAwait(false);
        }

        var cleanUrl = NormalizeUrl(baseUrl);
        var targets = ResolveTargetUrls(baseUrl, targetPeerId);

        if (targets.Count == 0)
        {
            uiInvoke(() =>
            {
                progressItem.Progress = 1.0;
                progressItem.IsCompleted = true;
                progressItem.SavedPath = filePath;
                progressItem.StatusText = "Indexed (Zero-Copy) — ready to auto-sync";
            });
            return true;
        }

        int okCount = 0;
        int dedupLinkedCount = 0;

        using var sem = new SemaphoreSlim(4);
        var uploadTasks = targets.Select(async peerUrl =>
        {
            await sem.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                if (!string.IsNullOrEmpty(fileHash) && await PeerHasHashAsync(peerUrl, fileHash, ct).ConfigureAwait(false))
                {
                    bool linked = await SendFileLinkToPeerAsync(peerUrl, ch, name, total, fileHash, "", msgUid, targetPeerId ?? "", ct).ConfigureAwait(false);
                    if (linked)
                    {
                        Interlocked.Increment(ref okCount);
                        Interlocked.Increment(ref dedupLinkedCount);
                        var pidLink = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(peerUrl, StringComparison.OrdinalIgnoreCase))?.Id;
                        if (!string.IsNullOrEmpty(pidLink)) Store.MergeOrUpdate(stored, pidLink);
                        return;
                    }
                }

                await using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read, 262144, useAsync: true);
                var progressStream = new ProgressReadStream(fs, total, (sent, tot) =>
                {
                    double frac = tot > 0 ? (double)sent / tot : 1.0;
                    uiInvoke(() =>
                    {
                        if (frac >= progressItem.Progress)
                        {
                            progressItem.Progress = frac;
                            progressItem.StatusText = $"Uploading • {(int)(frac * 100)}% ({FileFormatHelper.FormatSize(sent)} / {FileFormatHelper.FormatSize(tot)})";
                        }
                    });
                });

                using var req = new HttpRequestMessage(HttpMethod.Post, $"{peerUrl}/api/upload")
                {
                    Content = new StreamContent(progressStream, 262144)
                };
                req.Content.Headers.ContentLength = total;
                req.Headers.TryAddWithoutValidation("X-File-Name", Uri.EscapeDataString(name));
                req.Headers.TryAddWithoutValidation("X-Channel", Uri.EscapeDataString(ch));
                req.Headers.TryAddWithoutValidation("X-Sender-Name", Uri.EscapeDataString(PcName));
                req.Headers.TryAddWithoutValidation("X-Origin-Id", PcId);
                if (!string.IsNullOrEmpty(targetPeerId))
                {
                    req.Headers.TryAddWithoutValidation("X-Target-Peer-Id", targetPeerId);
                }
                req.Headers.TryAddWithoutValidation("X-Msg-Uid", msgUid);
                if (!string.IsNullOrEmpty(fileHash))
                {
                    req.Headers.TryAddWithoutValidation("X-File-Hash", fileHash);
                }

                using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
                if (resp.IsSuccessStatusCode)
                {
                    Interlocked.Increment(ref okCount);
                    var pidUp = _knownPeers.Values.FirstOrDefault(p => p.Url.Equals(peerUrl, StringComparison.OrdinalIgnoreCase))?.Id;
                    if (!string.IsNullOrEmpty(pidUp)) Store.MergeOrUpdate(stored, pidUp);
                }
            }
            catch { }
            finally { sem.Release(); }
        });
        await Task.WhenAll(uploadTasks).ConfigureAwait(false);

        bool anyOk = okCount > 0;

        if (anyOk)
        {
            uiInvoke(() =>
            {
                progressItem.Progress = 1.0;
                progressItem.IsCompleted = true;
                progressItem.SavedPath = filePath;
                progressItem.StatusText = dedupLinkedCount == targets.Count
                    ? $"Deduplicated (0 B sent) • {FileFormatHelper.FormatSize(total)}"
                    : $"Shared Zero-Copy • {FileFormatHelper.FormatSize(total)}";
            });
            if (!string.IsNullOrEmpty(cleanUrl))
            {
                _ = FetchVaultFilesAsync(cleanUrl, ct);
            }
            MessagesFetched?.Invoke(Store.GetLocalMessagesForChannel(ch).Select(ToViewModel).ToList());
            return true;
        }

        uiInvoke(() =>
        {
            progressItem.IsFailed = true;
            progressItem.StatusText = "No reachable peer right now (saved for sync)";
        });
        return false;
    }

    public async Task<string?> DownloadFileAsync(
        string baseUrl,
        string endpointPathAndQuery,
        string fileName,
        TransferProgressItem? progressItem = null,
        Action<Action>? uiInvoke = null,
        bool useThumbCache = false,
        string fileHash = "",
        long expectedSize = -1,
        CancellationToken ct = default)
    {
        if (!useThumbCache && !string.IsNullOrWhiteSpace(fileHash))
        {
            var existingLocal = Store.ResolveExistingFile(fileHash, expectedSize);
            if (!string.IsNullOrEmpty(existingLocal) && File.Exists(existingLocal))
            {
                if (progressItem != null && uiInvoke != null)
                {
                    uiInvoke(() =>
                    {
                        progressItem.Progress = 1.0;
                        progressItem.IsCompleted = true;
                        progressItem.SavedPath = existingLocal;
                        progressItem.StatusText = Store.IsZeroCopyOriginPath(existingLocal)
                            ? "Already on disk (Zero-Copy Source)"
                            : "Already on disk (Deduplicated)";
                    });
                }
                return existingLocal;
            }
        }

        var cleanUrl = NormalizeUrl(baseUrl);
        if (string.IsNullOrEmpty(cleanUrl)) return null;

        var safeName = Path.GetFileName(fileName);
        if (string.IsNullOrWhiteSpace(safeName)) safeName = $"file_{DateTimeOffset.UtcNow.ToUnixTimeSeconds()}";
        var targetDir = useThumbCache ? ThumbCacheDirectory : Store.ActiveReceiveDirectory;
        var destPath = useThumbCache
            ? Path.Combine(targetDir, safeName)
            : ResolveCollisionFreePath(Path.Combine(targetDir, safeName));

        // FIX (W-M1 / A-B4 pattern): stream into a .part file, verify, then rename atomically.
        var partPath = destPath + ".part";
        try
        {
            if (useThumbCache && File.Exists(destPath) && new FileInfo(destPath).Length > 0)
                return destPath;

            using var resp = await _http.GetAsync($"{cleanUrl}{endpointPathAndQuery}", HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return null;

            long total = resp.Content.Headers.ContentLength ?? -1L;
            if (!useThumbCache && expectedSize > 0 && total >= 0 && total != expectedSize) return null;
            if (total > 0)
            {
                var root = Path.GetPathRoot(Path.GetFullPath(targetDir));
                if (!string.IsNullOrEmpty(root))
                {
                    var free = new DriveInfo(root).AvailableFreeSpace;
                    if (free < total + 64L * 1024 * 1024) throw new IOException("Not enough free disk space");
                }
            }
            await using var netStream = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
            using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            long readTotal = 0;
            await using (var fileOut = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None, 262144, useAsync: true))
            {
                var buf = new byte[262144];
                long lastTick = 0;
                while (true)
                {
                    int n = await netStream.ReadAsync(buf, ct).ConfigureAwait(false);
                    if (n <= 0) break;
                    if (!useThumbCache) sha.AppendData(buf, 0, n);
                    await fileOut.WriteAsync(buf.AsMemory(0, n), ct).ConfigureAwait(false);
                    readTotal += n;
                    if (total >= 0 && readTotal > total) throw new IOException("Peer sent more data than announced");
                    if (useThumbCache && readTotal > 32L * 1024 * 1024) throw new IOException("Thumbnail too large");

                    if (progressItem != null && uiInvoke != null)
                    {
                        long now = Environment.TickCount64;
                        if (now - lastTick >= 150 || readTotal == total)
                        {
                            lastTick = now;
                            double frac = total > 0 ? (double)readTotal / total : 0.5;
                            uiInvoke(() =>
                            {
                                progressItem.Progress = frac;
                                progressItem.StatusText = total > 0
                                    ? $"Downloading • {(int)(frac * 100)}% ({FileFormatHelper.FormatSize(readTotal)} / {FileFormatHelper.FormatSize(total)})"
                                    : $"Downloading • {FileFormatHelper.FormatSize(readTotal)}";
                            });
                        }
                    }
                }
            }

            // Truncated transfer → discard (never register a partial file as complete).
            if (total >= 0 && readTotal != total) throw new IOException("Download truncated");

            string finalPath = destPath;
            if (!useThumbCache)
            {
                var actualHash = Convert.ToHexStringLower(sha.GetHashAndReset());
                // SECURITY FIX (W-M1): the content must match the hash we asked for.
                if (!string.IsNullOrWhiteSpace(fileHash) &&
                    !actualHash.Equals(fileHash.Trim(), StringComparison.OrdinalIgnoreCase))
                {
                    throw new IOException("Downloaded content does not match the expected SHA-256");
                }
                var existingDup = Store.ResolveExistingFile(actualHash);
                if (!string.IsNullOrEmpty(existingDup) && !existingDup.Equals(destPath, StringComparison.OrdinalIgnoreCase))
                {
                    try { File.Delete(partPath); } catch { }
                    finalPath = existingDup;
                }
                else
                {
                    destPath = ResolveCollisionFreePath(destPath);
                    File.Move(partPath, destPath);
                    finalPath = destPath;
                    ApplyMarkOfTheWeb(destPath, cleanUrl);
                    Store.RegisterLocalFile(actualHash, destPath);
                }
            }
            else
            {
                File.Move(partPath, destPath, overwrite: true);
            }

            if (progressItem != null && uiInvoke != null)
            {
                uiInvoke(() =>
                {
                    progressItem.Progress = 1.0;
                    progressItem.IsCompleted = true;
                    progressItem.SavedPath = finalPath;
                    progressItem.StatusText = Store.HiddenVaultMode
                        ? $"Saved to Hidden Vault • {FileFormatHelper.FormatSize(readTotal)}"
                        : $"Saved to Downloads\\SanDen • {FileFormatHelper.FormatSize(readTotal)}";
                });
            }

            return finalPath;
        }
        catch
        {
            try { if (File.Exists(partPath)) File.Delete(partPath); } catch { }
            if (progressItem != null && uiInvoke != null)
            {
                uiInvoke(() =>
                {
                    progressItem.IsFailed = true;
                    progressItem.StatusText = "Download failed";
                });
            }
            return null;
        }
    }

    public async Task<(ImageSource? Thumb, string DurationText)> FetchServerThumbnailAsync(
        string baseUrl,
        string endpointPathAndQuery,
        string cacheKey,
        int decodeWidth = 420,
        CancellationToken ct = default)
    {
        var cleanUrl = NormalizeUrl(baseUrl);
        if (string.IsNullOrEmpty(cleanUrl)) return (null, "");

        var thumbJpg = Path.Combine(ThumbCacheDirectory, $"{cacheKey}_srv.jpg");
        var durMeta = Path.Combine(ThumbCacheDirectory, $"{cacheKey}_srv.dur");

        if (File.Exists(thumbJpg) && new FileInfo(thumbJpg).Length > 0)
        {
            var cachedDur = File.Exists(durMeta) ? File.ReadAllText(durMeta).Trim() : "";
            return (LoadThumbnailFrozen(thumbJpg, decodeWidth), cachedDur);
        }

        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(12000);
            using var resp = await _http.GetAsync($"{cleanUrl}{endpointPathAndQuery}", cts.Token).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return (null, "");

            string durText = "";
            if (resp.Headers.TryGetValues("X-Video-Duration-Ms", out var vals))
            {
                if (long.TryParse(vals.FirstOrDefault(), out var durMs) && durMs > 0)
                {
                    durText = FileFormatHelper.FormatDurationMs(durMs);
                }
            }

            var bytes = await resp.Content.ReadAsByteArrayAsync(cts.Token).ConfigureAwait(false);
            if (bytes.Length == 0) return (null, "");

            await File.WriteAllBytesAsync(thumbJpg, bytes, cts.Token).ConfigureAwait(false);
            if (!string.IsNullOrEmpty(durText))
            {
                await File.WriteAllTextAsync(durMeta, durText, cts.Token).ConfigureAwait(false);
            }

            return (LoadThumbnailFrozen(thumbJpg, decodeWidth), durText);
        }
        catch
        {
            return (null, "");
        }
    }

    public static BitmapImage? LoadThumbnailFrozen(string filePath, int decodeWidth = 240)
    {
        try
        {
            if (!File.Exists(filePath) || new FileInfo(filePath).Length == 0) return null;
            var bmp = new BitmapImage();
            bmp.BeginInit();
            bmp.CacheOption = BitmapCacheOption.OnLoad;
            bmp.DecodePixelWidth = decodeWidth;
            bmp.UriSource = new Uri(filePath, UriKind.Absolute);
            bmp.EndInit();
            bmp.Freeze();
            return bmp;
        }
        catch
        {
            return null;
        }
    }

    public BitmapSource? ExtractWindowsVideoThumbnail(string localVideoPath, string cacheKey, int width = 420, int height = 260)
    {
        if (string.IsNullOrEmpty(localVideoPath) || !File.Exists(localVideoPath)) return null;

        var cachedJpg = Path.Combine(ThumbCacheDirectory, $"{cacheKey}_win.jpg");
        if (File.Exists(cachedJpg) && new FileInfo(cachedJpg).Length > 0)
        {
            return LoadThumbnailFrozen(cachedJpg, width);
        }

        // Native Win32 IShellItemImageFactory extracts hardware-decoded video frames without external tools
        BitmapSource? result = null;
        var thread = new Thread(() =>
        {
            IntPtr hBmp = IntPtr.Zero;
            object? shellObj = null;
            try
            {
                var iid = typeof(IShellItemImageFactory).GUID;
                int hr = SHCreateItemFromParsingName(Path.GetFullPath(localVideoPath), IntPtr.Zero, ref iid, out shellObj);
                if (hr == 0 && shellObj is IShellItemImageFactory factory)
                {
                    hr = factory.GetImage(new SIZE(width, height), SIIGBF.ThumbnailOnly | SIIGBF.ResizeToFit, out hBmp);
                    if (hr != 0 || hBmp == IntPtr.Zero)
                    {
                        factory.GetImage(new SIZE(width, height), SIIGBF.ResizeToFit, out hBmp);
                    }
                    if (hBmp != IntPtr.Zero)
                    {
                        var bs = Imaging.CreateBitmapSourceFromHBitmap(
                            hBmp,
                            IntPtr.Zero,
                            Int32Rect.Empty,
                            BitmapSizeOptions.FromEmptyOptions());
                        bs.Freeze();
                        result = bs;
                        SaveFrozenBitmapToJpeg(bs, cachedJpg);
                    }
                }
            }
            catch { }
            finally
            {
                if (hBmp != IntPtr.Zero) DeleteObject(hBmp);
                if (shellObj != null && Marshal.IsComObject(shellObj)) Marshal.ReleaseComObject(shellObj);
            }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.IsBackground = true;
        thread.Start();
        thread.Join(3500);
        return result;
    }

    private static void SaveFrozenBitmapToJpeg(BitmapSource bmp, string destPath)
    {
        try
        {
            var enc = new JpegBitmapEncoder { QualityLevel = 84 };
            enc.Frames.Add(BitmapFrame.Create(bmp));
            using var fs = File.Create(destPath);
            enc.Save(fs);
        }
        catch { }
    }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern int SHCreateItemFromParsingName(
        [MarshalAs(UnmanagedType.LPWStr)] string pszPath,
        IntPtr pbc,
        ref Guid riid,
        [MarshalAs(UnmanagedType.Interface)] out object ppv);

    [DllImport("gdi32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool DeleteObject(IntPtr hObject);

    [StructLayout(LayoutKind.Sequential)]
    private struct SIZE
    {
        public int cx;
        public int cy;
        public SIZE(int cx, int cy) { this.cx = cx; this.cy = cy; }
    }

    [Flags]
    private enum SIIGBF
    {
        ResizeToFit = 0x00,
        BiggerSizeOk = 0x01,
        MemoryOnly = 0x02,
        IconOnly = 0x04,
        ThumbnailOnly = 0x08,
        InCacheOnly = 0x10
    }

    [ComImport]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    [Guid("bcc18b79-ba16-442f-80c4-8a59c30c463b")]
    private interface IShellItemImageFactory
    {
        [PreserveSig]
        int GetImage(SIZE size, SIIGBF flags, out IntPtr phbm);
    }

    private static SyncMessageViewModel? ParseSingleMessageJson(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            return ParseMessageElement(doc.RootElement);
        }
        catch
        {
            return null;
        }
    }

    private static SyncMessageViewModel? ParseMessageElement(JsonElement el)
    {
        if (el.ValueKind != JsonValueKind.Object) return null;
        if (!el.TryGetProperty("id", out var idEl) || !idEl.TryGetInt64(out var id)) return null;

        return new SyncMessageViewModel
        {
            Id = id,
            MsgUid = el.TryGetProperty("msgUid", out var muEl) ? muEl.GetString() ?? "" : "",
            Channel = el.TryGetProperty("channel", out var chEl) ? chEl.GetString() ?? "General" : "General",
            Sender = el.TryGetProperty("sender", out var sEl) ? sEl.GetString() ?? "PHONE" : "PHONE",
            TargetPeerId = el.TryGetProperty("targetPeerId", out var tpEl) ? tpEl.GetString() ?? "" : "",
            Type = el.TryGetProperty("type", out var tEl) ? tEl.GetString() ?? "TEXT" : "TEXT",
            TextContent = el.TryGetProperty("textContent", out var tcEl) ? tcEl.GetString() ?? "" : "",
            FileName = el.TryGetProperty("fileName", out var fnEl) ? fnEl.GetString() ?? "" : "",
            FileSize = el.TryGetProperty("fileSize", out var fsEl) && fsEl.TryGetInt64(out var fsv) ? fsv : 0,
            FileHash = el.TryGetProperty("fileHash", out var fhEl) ? fhEl.GetString() ?? "" : "",
            MimeType = SanitizeMimeType(el.TryGetProperty("mimeType", out var mEl) ? mEl.GetString() ?? "" : ""),
            Timestamp = el.TryGetProperty("timestamp", out var tsEl) && tsEl.TryGetInt64(out var tsv) ? tsv : 0
        };
    }

    public static List<IPAddress> GetActiveLocalIPv4Addresses()
    {
        var preferred = new List<(int Score, IPAddress Addr)>();
        var fallback = new List<IPAddress>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;

                var desc = $"{ni.Name} {ni.Description}".ToLowerInvariant();
                bool isVirtual = desc.Contains("virtual") || desc.Contains("hyper-v") || desc.Contains("vethernet") ||
                                 desc.Contains("wsl") || desc.Contains("vmware") || desc.Contains("vbox") ||
                                 desc.Contains("bluetooth") || desc.Contains("tap-") || desc.Contains("tun") ||
                                 desc.Contains("loopback");

                var props = ni.GetIPProperties();
                bool hasGateway = props.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork);
                int score = (ni.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ? 30 :
                             ni.NetworkInterfaceType == NetworkInterfaceType.Ethernet ? 25 : 10)
                            + (hasGateway ? 20 : 0);

                foreach (var ua in props.UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(ua.Address)) continue;
                    var s = ua.Address.ToString();
                    if (s.StartsWith("169.254.", StringComparison.Ordinal)) continue;
                    if (isVirtual)
                        fallback.Add(ua.Address);
                    else
                        preferred.Add((score, ua.Address));
                }
            }
        }
        catch { }

        if (preferred.Count > 0)
            return preferred.OrderByDescending(x => x.Score).Select(x => x.Addr).ToList();
        return fallback;
    }

    private static List<IPAddress> GetBroadcastAddresses()
    {
        var set = new HashSet<IPAddress> { IPAddress.Broadcast };
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;

                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork || ua.IPv4Mask == null) continue;
                    var ipBytes = ua.Address.GetAddressBytes();
                    var maskBytes = ua.IPv4Mask.GetAddressBytes();
                    if (ipBytes.Length == 4 && maskBytes.Length == 4)
                    {
                        var bcast = new byte[4];
                        for (int i = 0; i < 4; i++) bcast[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                        set.Add(new IPAddress(bcast));
                    }
                }
            }
        }
        catch { }
        return set.ToList();
    }

    public static string? FindAdbExecutable()
    {
        // SECURITY FIX (W-M5): prefer the real Android SDK locations over arbitrary PATH entries,
        // and never use relative PATH entries (current-directory plant).
        string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var candidates = new List<string>();
        foreach (var env in new[] { "ANDROID_HOME", "ANDROID_SDK_ROOT" })
        {
            var root = Environment.GetEnvironmentVariable(env);
            if (!string.IsNullOrWhiteSpace(root) && Path.IsPathFullyQualified(root))
                candidates.Add(Path.Combine(root, "platform-tools", "adb.exe"));
        }
        candidates.Add(Path.Combine(localAppData, "Android", "Sdk", "platform-tools", "adb.exe"));
        candidates.Add(Path.Combine(localAppData, "Microsoft", "WinGet", "Packages", "Google.PlatformTools_Microsoft.Winget.Source_8wekyb3d8bbwe", "platform-tools", "adb.exe"));
        var found = candidates.FirstOrDefault(File.Exists);
        if (found != null) return found;

        try
        {
            var pathEnv = Environment.GetEnvironmentVariable("PATH") ?? "";
            foreach (var dir in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
            {
                var d = dir.Trim().Trim('"');
                if (!Path.IsPathFullyQualified(d)) continue;
                var p = Path.Combine(d, "adb.exe");
                if (File.Exists(p)) return p;
            }
        }
        catch { }
        return null;
    }

    /// <summary>
    /// FIX (W-M5 / W-B3): arguments passed as a list (no injection), stderr drained (no
    /// pipe deadlock) and the process tree is killed when the timeout fires (no orphans).
    /// </summary>
    private static async Task<string> RunProcessOutputAsync(string fileName, IReadOnlyList<string> args, int timeoutMs, CancellationToken ct)
    {
        var psi = new ProcessStartInfo
        {
            FileName = fileName,
            CreateNoWindow = true,
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        using var proc = Process.Start(psi) ?? throw new InvalidOperationException("Failed to start process");
        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(timeoutMs);
        try
        {
            var stdoutTask = proc.StandardOutput.ReadToEndAsync(timeoutCts.Token);
            var stderrTask = proc.StandardError.ReadToEndAsync(timeoutCts.Token);
            var output = await stdoutTask.ConfigureAwait(false);
            try { await stderrTask.ConfigureAwait(false); } catch { }
            await proc.WaitForExitAsync(timeoutCts.Token).ConfigureAwait(false);
            return output;
        }
        catch (OperationCanceledException)
        {
            try { if (!proc.HasExited) proc.Kill(entireProcessTree: true); } catch { }
            throw;
        }
    }

    /// <summary>
    /// SECURITY FIX (W-C2): allow-list. Only passive document/media types open with a
    /// double-click. Everything else (executables, scripts, installers, shortcuts, disk
    /// images, macro documents, …) is only shown selected in Explorer.
    /// </summary>
    private static readonly HashSet<string> SafeDirectOpenExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        // images
        ".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp", ".heic", ".heif", ".tif", ".tiff", ".ico",
        // video
        ".mp4", ".mkv", ".mov", ".avi", ".wmv", ".webm", ".m4v", ".3gp", ".mpg", ".mpeg",
        // audio
        ".mp3", ".m4a", ".wav", ".flac", ".aac", ".ogg", ".opus", ".wma",
        // documents without macros
        ".pdf", ".txt", ".md", ".csv", ".log", ".rtf",
        ".docx", ".xlsx", ".pptx", ".doc", ".xls", ".ppt", ".odt", ".ods", ".odp",
        // archives open in Explorer's viewer, they do not execute
        ".zip"
    };

    public static bool IsSafeToOpenDirectly(string path)
        => SafeDirectOpenExtensions.Contains(Path.GetExtension(path) ?? "");

    public static void OpenFileOrFolder(string path)
    {
        if (string.IsNullOrWhiteSpace(path)) return;
        try
        {
            if (Uri.TryCreate(path, UriKind.Absolute, out var webUri) &&
                (webUri.Scheme == Uri.UriSchemeHttp || webUri.Scheme == Uri.UriSchemeHttps))
            {
                Process.Start(new ProcessStartInfo
                {
                    FileName = webUri.AbsoluteUri,
                    UseShellExecute = true
                });
                return;
            }

            if (!Path.IsPathRooted(path)) return;
            var fullPath = Path.GetFullPath(path);

            if (File.Exists(fullPath))
            {
                if (!IsSafeToOpenDirectly(fullPath))
                {
                    var explorer = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "explorer.exe");
                    // Windows paths cannot contain '"', so this quoting cannot be broken out of.
                    Process.Start(new ProcessStartInfo
                    {
                        FileName = explorer,
                        Arguments = $"/select,\"{fullPath}\"",
                        UseShellExecute = false
                    });
                    return;
                }
            }
            else if (!Directory.Exists(fullPath))
            {
                return;
            }

            Process.Start(new ProcessStartInfo
            {
                FileName = fullPath,
                UseShellExecute = true
            });
        }
        catch { }
    }

    /// <summary>
    /// SECURITY FIX (W-C2): tag every file received from the network with Mark-of-the-Web
    /// (Internet zone) so SmartScreen and Office Protected View apply.
    /// </summary>
    internal static void ApplyMarkOfTheWeb(string filePath, string? sourceUrl = null)
    {
        try
        {
            var content = "[ZoneTransfer]\r\nZoneId=3\r\n" +
                          (string.IsNullOrEmpty(sourceUrl) ? "" : $"HostUrl={sourceUrl.Replace("\r", "").Replace("\n", "")}\r\n");
            File.WriteAllText(filePath + ":Zone.Identifier", content);
        }
        catch { }
    }

    public void Dispose()
    {
        NetworkChange.NetworkAvailabilityChanged -= OnNetworkAvailabilityChanged;
        NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        _cts.Cancel();
        try { Store.Flush(); } catch { }
        try { _meshListener?.Stop(); } catch { }
        try { _ws?.Dispose(); } catch { }
        try { _http.Dispose(); } catch { }
        _cts.Dispose();
    }
}

internal sealed class ProgressReadStream : Stream
{
    private readonly Stream _inner;
    private readonly long _total;
    private readonly Action<long, long> _onProgress;
    private long _bytesRead;
    private long _lastEmitTick;

    public ProgressReadStream(Stream inner, long total, Action<long, long> onProgress)
    {
        _inner = inner;
        _total = total;
        _onProgress = onProgress;
    }

    public override bool CanRead => _inner.CanRead;
    public override bool CanSeek => false;
    public override bool CanWrite => false;
    public override long Length => _total;
    public override long Position { get => _bytesRead; set => throw new NotSupportedException(); }
    public override void Flush() => _inner.Flush();
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

    public override int Read(byte[] buffer, int offset, int count)
    {
        int n = _inner.Read(buffer, offset, count);
        Report(n);
        return n;
    }

    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
    {
        int n = await _inner.ReadAsync(buffer, cancellationToken).ConfigureAwait(false);
        Report(n);
        return n;
    }

    private void Report(int n)
    {
        if (n <= 0) return;
        _bytesRead += n;
        long now = Environment.TickCount64;
        if (now - _lastEmitTick >= 150 || _bytesRead == _total)
        {
            _lastEmitTick = now;
            _onProgress(_bytesRead, _total);
        }
    }
}
