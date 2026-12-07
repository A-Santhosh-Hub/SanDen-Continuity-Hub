using System.Collections.Concurrent;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using SanDen.Desktop.Models;

namespace SanDen.Desktop.Services;

public sealed partial class ContinuityHubService
{
    private readonly ConcurrentDictionary<string, PeerDevice> _knownPeers = new(StringComparer.OrdinalIgnoreCase);
    private readonly SemaphoreSlim _meshSyncLock = new(1, 1);
    private readonly SemaphoreSlim _connectionSlots = new(48, 48);
    private readonly ConcurrentDictionary<string, long> _syncCursors = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, int> _syncRounds = new(StringComparer.OrdinalIgnoreCase);
    private TcpListener? _meshListener;

    /// <summary>Maximum size of a single incoming upload (W-M1). Large videos still fit.</summary>
    private const long MaxUploadBytes = 64L * 1024 * 1024 * 1024;

    public int LocalHttpPort { get; private set; }
    public string LocalPeerUrl { get; private set; } = "";

    private async Task RunEmbeddedMeshServerAsync(CancellationToken ct)
    {
        int[] candidatePorts = [DefaultPort, 54323, 54324, 54325, 54326, 54327, 54328, 54329, 54330];
        TcpListener? listener = null;
        int boundPort = 0;

        foreach (var port in candidatePorts)
        {
            try
            {
                var l = new TcpListener(IPAddress.Any, port);
                l.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                l.Start();
                listener = l;
                boundPort = port;
                break;
            }
            catch { }
        }

        if (listener == null) return;
        _meshListener = listener;
        LocalHttpPort = boundPort;
        var lanIp = GetActiveLocalIPv4Addresses().FirstOrDefault()?.ToString() ?? "127.0.0.1";
        LocalPeerUrl = $"http://{lanIp}:{boundPort}";

        try
        {
            while (!ct.IsCancellationRequested)
            {
                var client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                // SECURITY FIX (W-M2): bounded number of concurrent connections.
                if (!_connectionSlots.Wait(0))
                {
                    try { client.Close(); } catch { }
                    continue;
                }
                _ = Task.Run(async () =>
                {
                    try { await HandleIncomingPeerConnectionAsync(client, ct).ConfigureAwait(false); }
                    finally { _connectionSlots.Release(); }
                }, ct);
            }
        }
        catch { }
        finally
        {
            try { listener.Stop(); } catch { }
        }
    }

    private async Task HandleIncomingPeerConnectionAsync(TcpClient client, CancellationToken ct)
    {
        using (client)
        {
            // SECURITY FIX (W-M2): ReceiveTimeout does not apply to async reads, so every
            // request gets a real cancellation deadline: 15 s to send headers, then an
            // idle-based deadline that is extended while data keeps flowing (uploads).
            using var reqCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            reqCts.CancelAfter(15_000);
            ct = reqCts.Token;
            try
            {
                client.ReceiveTimeout = 30_000;
                client.SendTimeout = 120_000;
                await using var stream = client.GetStream();

                var headerBytes = await ReadHttpHeaderBlockAsync(stream, ct).ConfigureAwait(false);
                if (headerBytes.Length == 0) return;
                // Headers received: long transfers are allowed, but a connection that makes
                // no progress for 60 s is cancelled by the idle watchdog.
                reqCts.CancelAfter(Timeout.Infinite);
                using var idleWatch = new IdleWatchdog(reqCts, 60_000);

                var headerText = Encoding.UTF8.GetString(headerBytes);
                var lines = headerText.Split(["\r\n"], StringSplitOptions.None);
                if (lines.Length == 0) return;

                var reqParts = lines[0].Split(' ');
                if (reqParts.Length < 2) return;
                var method = reqParts[0].ToUpperInvariant();
                var rawTarget = reqParts[1];
                int qIdx = rawTarget.IndexOf('?', StringComparison.Ordinal);
                var path = qIdx >= 0 ? rawTarget[..qIdx] : rawTarget;
                var query = qIdx >= 0 ? rawTarget[(qIdx + 1)..] : "";

                var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                for (int i = 1; i < lines.Length; i++)
                {
                    if (string.IsNullOrEmpty(lines[i])) break;
                    int c = lines[i].IndexOf(':', StringComparison.Ordinal);
                    if (c > 0)
                    {
                        headers[lines[i][..c].Trim()] = lines[i][(c + 1)..].Trim();
                    }
                }

                // Origin CSRF protection
                if (headers.TryGetValue("Origin", out var origin) && !IsTrustedOrigin(origin, headers.GetValueOrDefault("Host")))
                {
                    await WriteJsonResponseAsync(stream, 403, "Forbidden", """{"error":"Untrusted origin"}""", ct).ConfigureAwait(false);
                    return;
                }

                // SECURITY FIX (W-M6): DNS-rebinding guard — Host must be an IP literal / localhost.
                if (!PairingAuth.IsAcceptableHostHeader(headers.GetValueOrDefault("Host")))
                {
                    await WriteJsonResponseAsync(stream, 403, "Forbidden", """{"error":"Invalid Host header"}""", ct).ConfigureAwait(false);
                    return;
                }

                // SECURITY FIX (W-C1): authentication is MANDATORY for every endpoint except the
                // minimal /api/info. Only HMAC-signed requests from paired devices are accepted.
                bool authed = PairingAuth.VerifyAuthHeader(headers.GetValueOrDefault(PairingAuth.AuthHeader), method, path);
                bool isInfo = method == "GET" && path.Equals("/api/info", StringComparison.Ordinal);
                if (!authed && !isInfo)
                {
                    await WriteJsonResponseAsync(stream, 401, "Unauthorized", """{"error":"Pairing key required"}""", ct).ConfigureAwait(false);
                    return;
                }

                var remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address;
                if (remoteIp != null && remoteIp.IsIPv4MappedToIPv6) remoteIp = remoteIp.MapToIPv4();

                switch (method, path)
                {
                    case ("GET", "/api/info"):
                    {
                        // FIX (W-L5): unauthenticated callers only learn what is needed to pair.
                        var challenge = ParseQueryParam(query, "challenge");
                        var proof = PairingAuth.IsValidChallenge(challenge) ? PairingAuth.ComputeProof(challenge, PcId) : null;
                        string infoJson = authed
                            ? JsonSerializer.Serialize(new
                            {
                                deviceId = PcId,
                                deviceName = PcName,
                                deviceType = "PC",
                                url = LocalPeerUrl,
                                vaultMode = Store.HiddenVaultMode ? "HIDDEN_VAULT" : "ZERO_COPY_LOCAL",
                                batteryPct = -1,
                                vaultFileCount = Store.KnownHashCount,
                                peerCount = _knownPeers.Count,
                                activePeerUrl = _getActiveBaseUrl?.Invoke() ?? "",
                                authRequired = true,
                                authProtocol = 1,
                                proof
                            })
                            : JsonSerializer.Serialize(new
                            {
                                deviceId = PcId,
                                deviceName = PcName,
                                deviceType = "PC",
                                authRequired = true,
                                authProtocol = 1,
                                proof
                            });
                        await WriteJsonResponseAsync(stream, 200, "OK", infoJson, ct).ConfigureAwait(false);
                        break;
                    }

                    case ("GET", "/api/channels"):
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(Store.GetChannels()), ct).ConfigureAwait(false);
                        break;

                    case ("GET", "/api/peers"):
                    {
                        var peerArr = _knownPeers.Values
                            .Where(p => !string.IsNullOrWhiteSpace(p.Url) && !p.Id.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                            .Select(p =>
                            {
                                var shareUrl = p.Url;
                                if (p.IsUsb && !string.IsNullOrWhiteSpace(p.Ip) && p.Ip != "127.0.0.1")
                                {
                                    shareUrl = $"http://{p.Ip}:{p.Port}";
                                }
                                return new
                                {
                                    id = p.Id,
                                    name = p.Name,
                                    ip = p.Ip,
                                    port = p.Port,
                                    url = shareUrl,
                                    deviceType = p.DeviceType,
                                    lastSeenMs = new DateTimeOffset(DateTime.SpecifyKind(p.LastSeen, DateTimeKind.Utc)).ToUnixTimeMilliseconds()
                                };
                            })
                            .ToList();
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(peerArr), ct).ConfigureAwait(false);
                        break;
                    }

                    case ("GET", "/api/messages"):
                    {
                        var ch = ParseQueryParam(query, "channel");
                        if (string.IsNullOrWhiteSpace(ch)) ch = "General";
                        var reqId = ParseQueryParam(query, "requesterId");
                        var msgs = Store.GetMessagesForChannel(ch, reqId).TakeLast(100).Select(ToWireMessage).ToList();
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(msgs), ct).ConfigureAwait(false);
                        break;
                    }

                    case ("GET", "/api/sync/pull"):
                    {
                        long.TryParse(ParseQueryParam(query, "since"), out var since);
                        var reqId = ParseQueryParam(query, "requesterId");
                        var pullObj = new
                        {
                            deviceId = PcId,
                            deviceName = PcName,
                            serverTimeMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                            channels = Store.GetChannels(),
                            messages = Store.GetMessagesSince(since, reqId).Select(ToWireMessage).ToList()
                        };
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(pullObj), ct).ConfigureAwait(false);
                        break;
                    }

                    case ("GET", "/api/files/has"):
                    {
                        var sha = ParseQueryParam(query, "sha256").Trim().ToLowerInvariant();
                        var existing = Store.ResolveExistingFile(sha);
                        if (!string.IsNullOrEmpty(existing) && File.Exists(existing))
                        {
                            var fi = new FileInfo(existing);
                            var hasJson = JsonSerializer.Serialize(new { exists = true, fileName = fi.Name, fileSize = fi.Length, sha256 = sha });
                            await WriteJsonResponseAsync(stream, 200, "OK", hasJson, ct).ConfigureAwait(false);
                        }
                        else
                        {
                            await WriteJsonResponseAsync(stream, 200, "OK", """{"exists":false}""", ct).ConfigureAwait(false);
                        }
                        break;
                    }

                    case ("GET", "/api/blob"):
                    {
                        var sha = ParseQueryParam(query, "sha256").Trim().ToLowerInvariant();
                        var filePath = Store.ResolveExistingFile(sha);
                        if (string.IsNullOrEmpty(filePath) || !File.Exists(filePath))
                        {
                            await WriteJsonResponseAsync(stream, 404, "Not Found", """{"error":"Blob not found"}""", ct).ConfigureAwait(false);
                        }
                        else
                        {
                            await StreamFileResponseAsync(stream, filePath, idleWatch, ct).ConfigureAwait(false);
                        }
                        break;
                    }

                    case ("GET", "/api/messages/download"):
                    {
                        long.TryParse(ParseQueryParam(query, "id"), out var msgId);
                        var msg = Store.GetMessageById(msgId);
                        var filePath = msg != null ? Store.ResolveExistingFile(msg.FileHash, msg.FileSize) : null;
                        if (string.IsNullOrEmpty(filePath) || !File.Exists(filePath))
                        {
                            await WriteJsonResponseAsync(stream, 404, "Not Found", """{"error":"File not found"}""", ct).ConfigureAwait(false);
                        }
                        else
                        {
                            await StreamFileResponseAsync(stream, filePath, idleWatch, ct).ConfigureAwait(false);
                        }
                        break;
                    }

                    case ("POST", "/api/peers/announce"):
                    {
                        var body = await ReadBodyBytesAsync(stream, headers, 32_000, ct).ConfigureAwait(false);
                        if (body.Length > 0)
                        {
                            using var doc = JsonDocument.Parse(body);
                            var r = doc.RootElement;
                            var url = r.TryGetProperty("url", out var uEl) ? uEl.GetString() ?? "" : "";
                            // SECURITY FIX (W-H1): an announced URL must point at the announcing machine.
                            var norm = NormalizeUrl(url);
                            if (!string.IsNullOrEmpty(norm) && remoteIp != null &&
                                Uri.TryCreate(norm, UriKind.Absolute, out var annUri) &&
                                (annUri.Host == remoteIp.ToString() || IPAddress.IsLoopback(remoteIp)))
                            {
                                _ = ProbeDeviceInfoAsync(norm, isUsb: IPAddress.IsLoopback(remoteIp), CancellationToken.None);
                            }
                        }
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(new { status = "ok", deviceId = PcId }), ct).ConfigureAwait(false);
                        break;
                    }

                    case ("POST", "/api/messages"):
                    {
                        var body = await ReadBodyBytesAsync(stream, headers, 2_000_000, ct).ConfigureAwait(false);
                        if (body.Length == 0)
                        {
                            await WriteJsonResponseAsync(stream, 400, "Bad Request", """{"error":"Empty body"}""", ct).ConfigureAwait(false);
                            break;
                        }
                        using var doc = JsonDocument.Parse(body);
                        var r = doc.RootElement;
                        var ch = r.TryGetProperty("channel", out var chEl) ? chEl.GetString() ?? "General" : "General";
                        var sender = r.TryGetProperty("sender", out var sEl) ? sEl.GetString() ?? "Peer" : "Peer";
                        var originId = r.TryGetProperty("originId", out var oEl) ? oEl.GetString() ?? "" : "";
                        var reqTarget = r.TryGetProperty("targetPeerId", out var tEl) ? tEl.GetString() ?? "" : "";
                        var msgUid = r.TryGetProperty("msgUid", out var muEl) ? muEl.GetString() ?? "" : "";
                        var type = r.TryGetProperty("type", out var tyEl) ? tyEl.GetString() ?? "TEXT" : "TEXT";
                        var text = r.TryGetProperty("textContent", out var txEl) ? txEl.GetString() ?? "" : "";

                        if (!string.IsNullOrWhiteSpace(reqTarget) && !reqTarget.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                        {
                            await WriteJsonResponseAsync(stream, 200, "OK", """{"status":"ignored_other_target"}""", ct).ConfigureAwait(false);
                            break;
                        }

                        bool existedBefore = !string.IsNullOrWhiteSpace(msgUid) && Store.GetMessageByUid(msgUid) != null;
                        var stored = Store.MergeOrUpdate(new StoredMeshMessage
                        {
                            MsgUid = msgUid,
                            Channel = string.IsNullOrWhiteSpace(ch) ? "General" : ch,
                            Sender = string.IsNullOrWhiteSpace(sender) ? "Peer" : sender,
                            TargetPeerId = string.IsNullOrWhiteSpace(reqTarget) ? "" : ResolveIncomingThreadPeerId(originId, sender),
                            Type = type,
                            TextContent = text,
                            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                        }, originId);

                        var vm = ToViewModel(stored);
                        LiveMessagePushed?.Invoke(vm);
                        TryRaiseIncomingNotification(stored, existedBefore);
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(ToWireMessage(stored)), ct).ConfigureAwait(false);
                        break;
                    }

                    case ("POST", "/api/messages/link"):
                    {
                        var body = await ReadBodyBytesAsync(stream, headers, 64_000, ct).ConfigureAwait(false);
                        if (body.Length == 0)
                        {
                            await WriteJsonResponseAsync(stream, 400, "Bad Request", """{"error":"Empty body"}""", ct).ConfigureAwait(false);
                            break;
                        }
                        using var doc = JsonDocument.Parse(body);
                        var r = doc.RootElement;
                        var ch = r.TryGetProperty("channel", out var chEl) ? chEl.GetString() ?? "General" : "General";
                        var sender = r.TryGetProperty("sender", out var sEl) ? sEl.GetString() ?? "Peer" : "Peer";
                        var originId = r.TryGetProperty("originId", out var oEl) ? oEl.GetString() ?? "" : "";
                        var reqTarget = r.TryGetProperty("targetPeerId", out var tEl) ? tEl.GetString() ?? "" : "";
                        var msgUid = r.TryGetProperty("msgUid", out var muEl) ? muEl.GetString() ?? "" : "";
                        var fileHash = r.TryGetProperty("fileHash", out var fhEl) ? (fhEl.GetString() ?? "").Trim().ToLowerInvariant() : "";
                        var fileName = r.TryGetProperty("fileName", out var fnEl) ? fnEl.GetString() ?? "file" : "file";
                        var fileSize = r.TryGetProperty("fileSize", out var fsEl) && fsEl.TryGetInt64(out var fsv) ? fsv : 0L;
                        var mime = SanitizeMimeType(r.TryGetProperty("mimeType", out var mEl) ? mEl.GetString() ?? "" : "");

                        if (!string.IsNullOrWhiteSpace(reqTarget) && !reqTarget.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                        {
                            await WriteJsonResponseAsync(stream, 200, "OK", """{"status":"ignored_other_target"}""", ct).ConfigureAwait(false);
                            break;
                        }

                        var existingLocal = Store.ResolveExistingFile(fileHash, fileSize);
                        if (string.IsNullOrEmpty(existingLocal))
                        {
                            await WriteJsonResponseAsync(stream, 404, "Not Found", """{"error":"Blob missing locally"}""", ct).ConfigureAwait(false);
                            break;
                        }

                        var fi = new FileInfo(existingLocal);
                        bool existedBefore = !string.IsNullOrWhiteSpace(msgUid) && Store.GetMessageByUid(msgUid) != null;
                        var stored = Store.MergeOrUpdate(new StoredMeshMessage
                        {
                            MsgUid = msgUid,
                            Channel = string.IsNullOrWhiteSpace(ch) ? "General" : ch,
                            Sender = string.IsNullOrWhiteSpace(sender) ? "Peer" : sender,
                            TargetPeerId = string.IsNullOrWhiteSpace(reqTarget) ? "" : ResolveIncomingThreadPeerId(originId, sender),
                            Type = "FILE",
                            FileName = fi.Name,
                            FileSize = fi.Length,
                            FileHash = fileHash,
                            MimeType = mime,
                            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                        }, originId);

                        LiveMessagePushed?.Invoke(ToViewModel(stored));
                        TryRaiseIncomingNotification(stored, existedBefore);
                        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(ToWireMessage(stored)), ct).ConfigureAwait(false);
                        break;
                    }

                    case ("POST", "/api/upload"):
                    {
                        await HandleIncomingUploadAsync(stream, headers, idleWatch, remoteIp, ct).ConfigureAwait(false);
                        break;
                    }

                    default:
                        await WriteJsonResponseAsync(stream, 404, "Not Found", """{"error":"Not found"}""", ct).ConfigureAwait(false);
                        break;
                }
            }
            catch { }
        }
    }

    private async Task HandleIncomingUploadAsync(NetworkStream stream, Dictionary<string, string> headers, IdleWatchdog idleWatch, IPAddress? remoteIp, CancellationToken ct)
    {
        // SECURITY FIX (W-M1): Content-Length is mandatory and bounded.
        if (!long.TryParse(headers.GetValueOrDefault("Content-Length"), out var contentLength) || contentLength <= 0)
        {
            await WriteJsonResponseAsync(stream, 411, "Length Required", """{"error":"Content-Length required"}""", ct).ConfigureAwait(false);
            return;
        }
        if (contentLength > MaxUploadBytes)
        {
            await WriteJsonResponseAsync(stream, 413, "Payload Too Large", """{"error":"File too large"}""", ct).ConfigureAwait(false);
            return;
        }
        var safeName = SanitizeIncomingFileName(SafeUnescape(headers.GetValueOrDefault("X-File-Name") ?? ""));

        var ch = SafeUnescape(headers.GetValueOrDefault("X-Channel") ?? "General");
        if (string.IsNullOrWhiteSpace(ch)) ch = "General";
        if (ch.Length > 40) ch = ch[..40];
        var sender = SafeUnescape(headers.GetValueOrDefault("X-Sender-Name") ?? "Peer");
        var originId = headers.GetValueOrDefault("X-Origin-Id") ?? "";
        var reqTarget = headers.GetValueOrDefault("X-Target-Peer-Id") ?? "";
        var msgUid = headers.GetValueOrDefault("X-Msg-Uid") ?? "";
        var headerHash = (headers.GetValueOrDefault("X-File-Hash") ?? "").Trim().ToLowerInvariant();

        if (!string.IsNullOrWhiteSpace(reqTarget) && !reqTarget.Equals(PcId, StringComparison.OrdinalIgnoreCase))
        {
            await DrainStreamAsync(stream, contentLength, ct).ConfigureAwait(false);
            await WriteJsonResponseAsync(stream, 200, "OK", """{"status":"ignored_other_target"}""", ct).ConfigureAwait(false);
            return;
        }

        if (!string.IsNullOrWhiteSpace(msgUid) && Store.GetMessageByUid(msgUid) is { } existingMsg)
        {
            await DrainStreamAsync(stream, contentLength, ct).ConfigureAwait(false);
            await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(ToWireMessage(existingMsg)), ct).ConfigureAwait(false);
            return;
        }

        if (!string.IsNullOrEmpty(headerHash) && Store.ResolveExistingFile(headerHash, contentLength) is { } preExisting)
        {
            await DrainStreamAsync(stream, contentLength, ct).ConfigureAwait(false);
            var fiPre = new FileInfo(preExisting);
            var storedPre = Store.MergeOrUpdate(new StoredMeshMessage
            {
                MsgUid = msgUid,
                Channel = ch,
                Sender = sender,
                TargetPeerId = string.IsNullOrWhiteSpace(reqTarget) ? "" : ResolveIncomingThreadPeerId(originId, sender),
                Type = "FILE",
                FileName = fiPre.Name,
                FileSize = fiPre.Length,
                FileHash = headerHash,
                Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            }, originId);
            LiveMessagePushed?.Invoke(ToViewModel(storedPre));
            await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(ToWireMessage(storedPre)), ct).ConfigureAwait(false);
            return;
        }

        var receiveDir = Store.ActiveReceiveDirectory;
        try
        {
            var root = Path.GetPathRoot(Path.GetFullPath(receiveDir));
            if (!string.IsNullOrEmpty(root) && new DriveInfo(root).AvailableFreeSpace < contentLength + 256L * 1024 * 1024)
            {
                await DrainStreamAsync(stream, Math.Min(contentLength, 1024 * 1024), ct).ConfigureAwait(false);
                await WriteJsonResponseAsync(stream, 507, "Insufficient Storage", """{"error":"Low storage"}""", ct).ConfigureAwait(false);
                return;
            }
        }
        catch { }

        var partPath = Path.Combine(receiveDir, $".{Guid.NewGuid():N}.part");
        string actualHash;
        long received = 0;
        try
        {
            using (var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                await using (var fs = new FileStream(partPath, FileMode.CreateNew, FileAccess.Write, FileShare.None, 262144, useAsync: true))
                {
                    var buf = new byte[262144];
                    long remaining = contentLength;
                    while (remaining > 0)
                    {
                        int toRead = (int)Math.Min(buf.Length, remaining);
                        int n = await stream.ReadAsync(buf.AsMemory(0, toRead), ct).ConfigureAwait(false);
                        if (n <= 0) break;
                        idleWatch.Touch();
                        sha.AppendData(buf, 0, n);
                        await fs.WriteAsync(buf.AsMemory(0, n), ct).ConfigureAwait(false);
                        remaining -= n;
                        received += n;
                    }
                }
                actualHash = Convert.ToHexStringLower(sha.GetHashAndReset());
            }

            // SECURITY FIX (W-M1): a truncated upload is discarded, never saved as complete.
            if (received != contentLength)
            {
                try { File.Delete(partPath); } catch { }
                return;
            }
            if (!string.IsNullOrEmpty(headerHash) && !headerHash.Equals(actualHash, StringComparison.OrdinalIgnoreCase))
            {
                try { File.Delete(partPath); } catch { }
                await WriteJsonResponseAsync(stream, 422, "Unprocessable Entity", """{"error":"SHA-256 mismatch"}""", ct).ConfigureAwait(false);
                return;
            }
        }
        catch
        {
            try { File.Delete(partPath); } catch { }
            throw;
        }

        var dup = Store.ResolveExistingFile(actualHash);
        string finalPath;
        if (!string.IsNullOrEmpty(dup))
        {
            try { File.Delete(partPath); } catch { }
            finalPath = dup;
        }
        else
        {
            var destPath = ResolveCollisionFreePath(Path.Combine(receiveDir, safeName));
            File.Move(partPath, destPath);
            ApplyMarkOfTheWeb(destPath, remoteIp != null ? $"http://{remoteIp}/" : null);
            Store.RegisterLocalFile(actualHash, destPath);
            finalPath = destPath;
        }

        var fi = new FileInfo(finalPath);
        bool existedBefore = !string.IsNullOrWhiteSpace(msgUid) && Store.GetMessageByUid(msgUid) != null;
        var stored = Store.MergeOrUpdate(new StoredMeshMessage
        {
            MsgUid = msgUid,
            Channel = ch,
            Sender = sender,
            TargetPeerId = string.IsNullOrWhiteSpace(reqTarget) ? "" : ResolveIncomingThreadPeerId(originId, sender),
            Type = "FILE",
            FileName = fi.Name,
            FileSize = fi.Length,
            FileHash = actualHash,
            Timestamp = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
        }, originId);

        LiveMessagePushed?.Invoke(ToViewModel(stored));
        TryRaiseIncomingNotification(stored, existedBefore);
        await WriteJsonResponseAsync(stream, 200, "OK", JsonSerializer.Serialize(ToWireMessage(stored)), ct).ConfigureAwait(false);
    }

    public async Task<int> SyncMeshNowAsync(string activeChannel, CancellationToken ct = default)
    {
        return await SyncAllPeersOnceAsync(activeChannel, manualTrigger: true, ct).ConfigureAwait(false);
    }

    private async Task<int> SyncAllPeersOnceAsync(string activeChannel, bool manualTrigger, CancellationToken ct)
    {
        if (!await _meshSyncLock.WaitAsync(0, ct).ConfigureAwait(false))
            return 0;

        int syncedUpdates = 0;
        try
        {
            var peers = _knownPeers.Values
                .Where(p => !string.IsNullOrWhiteSpace(p.Url) && !p.Id.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                .ToList();

            using var sem = new SemaphoreSlim(6);
            var tasks = peers.Select(peer => Task.Run(async () =>
            {
                await sem.WaitAsync(ct).ConfigureAwait(false);
                try
                {
                    int delta = await SyncSinglePeerAsync(peer, activeChannel, ct).ConfigureAwait(false);
                    if (delta > 0) Interlocked.Add(ref syncedUpdates, delta);
                }
                finally
                {
                    sem.Release();
                }
            }, ct));
            await Task.WhenAll(tasks).ConfigureAwait(false);

            ChannelsUpdated?.Invoke(Store.GetChannels());
            var mergedChannelMsgs = Store.GetLocalMessagesForChannel(activeChannel).Select(ToViewModel).ToList();
            MessagesFetched?.Invoke(mergedChannelMsgs);

            if (manualTrigger)
            {
                ToastRequested?.Invoke(
                    syncedUpdates > 0
                        ? $"Mesh synced {syncedUpdates} missed update(s) across {peers.Count} peer(s)."
                        : $"All {peers.Count} peer(s) are already up to date (0 duplicates).",
                    false);
            }
        }
        finally
        {
            _meshSyncLock.Release();
        }
        return syncedUpdates;
    }

    private async Task<int> SyncSinglePeerAsync(PeerDevice peer, string activeChannel, CancellationToken ct)
    {
        int updates = 0;
        try
        {
            // 1) Pull missed channels & messages from peer
            bool pulled = false;
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(2800);
                // PERF FIX (W-P1): incremental pull using the peer's own clock as cursor
                // (2-minute overlap); a full pull still runs every 20th round.
                var round = _syncRounds.AddOrUpdate(peer.Id, 1, (_, v) => v + 1);
                long since = 0;
                if (round % 20 != 1 && _syncCursors.TryGetValue(peer.Id, out var cursor))
                    since = Math.Max(0, cursor - 120_000);
                var json = await _http.GetStringAsync($"{peer.Url}/api/sync/pull?since={since}&requesterId={Uri.EscapeDataString(PcId)}", cts.Token).ConfigureAwait(false);
                using var doc = JsonDocument.Parse(json);
                if (doc.RootElement.TryGetProperty("serverTimeMs", out var stEl) && stEl.TryGetInt64(out var serverNow))
                    _syncCursors[peer.Id] = serverNow;
                if (doc.RootElement.TryGetProperty("channels", out var chArr) && chArr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var chEl in chArr.EnumerateArray())
                    {
                        var chName = chEl.GetString();
                        if (!string.IsNullOrWhiteSpace(chName)) Store.AddChannel(chName);
                    }
                }
                if (doc.RootElement.TryGetProperty("messages", out var msgArr) && msgArr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var el in msgArr.EnumerateArray())
                    {
                        var parsed = ParseMessageElement(el);
                        if (parsed == null) continue;
                        if (!string.IsNullOrEmpty(parsed.TargetPeerId))
                        {
                            if (parsed.TargetPeerId.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                            {
                                parsed.TargetPeerId = peer.Id;
                            }
                            else if (!parsed.TargetPeerId.Equals(peer.Id, StringComparison.OrdinalIgnoreCase))
                            {
                                continue;
                            }
                        }
                        bool existed = !string.IsNullOrWhiteSpace(parsed.MsgUid) && Store.GetMessageByUid(parsed.MsgUid) != null;
                        if (!existed &&
                            parsed.Type.Equals("FILE", StringComparison.OrdinalIgnoreCase) &&
                            !string.IsNullOrWhiteSpace(parsed.FileHash) &&
                            parsed.FileSize > 0 &&
                            parsed.FileSize <= 25L * 1024 * 1024 &&
                            string.IsNullOrEmpty(Store.ResolveExistingFile(parsed.FileHash, parsed.FileSize)))
                        {
                            _ = await DownloadFileAsync(
                                peer.Url,
                                $"/api/blob?sha256={Uri.EscapeDataString(parsed.FileHash)}",
                                parsed.FileName,
                                useThumbCache: false,
                                fileHash: parsed.FileHash,
                                expectedSize: parsed.FileSize,
                                ct: ct).ConfigureAwait(false);
                        }
                        var merged = Store.MergeOrUpdate(ToStoredMessage(parsed), peer.Id);
                        if (!existed)
                        {
                            updates++;
                            LiveMessagePushed?.Invoke(ToViewModel(merged));
                            TryRaiseIncomingNotification(merged, existedBefore: false);
                        }
                    }
                }
                pulled = true;
            }
            catch { }

            if (!pulled)
            {
                // Fallback for older phones without /api/sync/pull
                pulled = await TryFetchMessagesFallbackAsync(peer.Url, activeChannel, peer.Id, ct).ConfigureAwait(false);
            }

            if (!pulled)
            {
                MarkPeerFailureByUrl(peer.Url);
                return 0;
            }

            peer.LastSeen = DateTime.UtcNow;
            peer.ConsecutiveFailures = 0;

            // 2) Push missed All-Group (or targeted-to-this-peer) messages from local Store to this peer
            var localMsgs = Store.GetMessagesSince(0, peer.Id);
            foreach (var m in localMsgs)
            {
                if (ct.IsCancellationRequested) break;
                if (m.SyncedPeers.Contains(peer.Id, StringComparer.OrdinalIgnoreCase)) continue;
                if (!string.IsNullOrEmpty(m.TargetPeerId) && !m.TargetPeerId.Equals(peer.Id, StringComparison.OrdinalIgnoreCase)) continue;

                if (m.Type.Equals("FILE", StringComparison.OrdinalIgnoreCase))
                {
                    var localFile = Store.ResolveExistingFile(m.FileHash, m.FileSize);
                    if (localFile != null && File.Exists(localFile))
                    {
                        bool pushed = await PushOrLinkExistingFileToPeerAsync(peer.Url, m, localFile, ct).ConfigureAwait(false);
                        if (pushed)
                        {
                            Store.MergeOrUpdate(m, peer.Id);
                            updates++;
                        }
                    }
                }
                else if (!string.IsNullOrWhiteSpace(m.TextContent))
                {
                    bool ok = await PushStoredTextToPeerAsync(peer.Url, m, ct).ConfigureAwait(false);
                    if (ok)
                    {
                        Store.MergeOrUpdate(m, peer.Id);
                        updates++;
                    }
                }
            }
        }
        catch { }
        return updates;
    }

    private async Task<bool> TryFetchMessagesFallbackAsync(string peerUrl, string activeChannel, string peerId, CancellationToken ct)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(2200);
            var ch = string.IsNullOrWhiteSpace(activeChannel) ? "General" : activeChannel;
            var json = await _http.GetStringAsync(
                $"{peerUrl}/api/messages?channel={Uri.EscapeDataString(ch)}&requesterId={Uri.EscapeDataString(PcId)}",
                cts.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != JsonValueKind.Array) return false;

            foreach (var el in doc.RootElement.EnumerateArray())
            {
                var vm = ParseMessageElement(el);
                if (vm == null) continue;
                if (!string.IsNullOrEmpty(vm.TargetPeerId))
                {
                    if (vm.TargetPeerId.Equals(PcId, StringComparison.OrdinalIgnoreCase))
                        vm.TargetPeerId = peerId;
                    else if (!vm.TargetPeerId.Equals(peerId, StringComparison.OrdinalIgnoreCase))
                        continue;
                }
                Store.MergeOrUpdate(ToStoredMessage(vm), peerId);
            }
            return true;
        }
        catch
        {
            return false;
        }
    }

    private string ResolveIncomingThreadPeerId(string originId, string sender)
    {
        if (!string.IsNullOrWhiteSpace(originId)) return originId.Trim();
        if (!string.IsNullOrWhiteSpace(sender))
        {
            var matched = _knownPeers.Values.FirstOrDefault(p => p.Name.Equals(sender.Trim(), StringComparison.OrdinalIgnoreCase));
            if (matched != null && !string.IsNullOrWhiteSpace(matched.Id)) return matched.Id;
            return sender.Trim();
        }
        return "unknown_peer";
    }

    private async Task<bool> PushStoredTextToPeerAsync(string peerUrl, StoredMeshMessage m, CancellationToken ct)
    {
        try
        {
            var payload = new
            {
                channel = m.Channel,
                sender = (m.Sender.Equals("LAPTOP", StringComparison.OrdinalIgnoreCase) || m.Sender.Equals(PcName, StringComparison.OrdinalIgnoreCase)) ? PcName : m.Sender,
                originId = PcId,
                targetPeerId = m.TargetPeerId,
                msgUid = m.MsgUid,
                type = m.Type,
                textContent = m.TextContent
            };
            using var content = new StringContent(JsonSerializer.Serialize(payload), Encoding.UTF8, "application/json");
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(3500);
            using var resp = await _http.PostAsync($"{peerUrl}/api/messages", content, cts.Token).ConfigureAwait(false);
            return resp.IsSuccessStatusCode;
        }
        catch { return false; }
    }

    private async Task<bool> PushOrLinkExistingFileToPeerAsync(string peerUrl, StoredMeshMessage m, string filePath, CancellationToken ct)
    {
        try
        {
            var hash = string.IsNullOrEmpty(m.FileHash) ? Store.ComputeOrGetSha256(filePath) : m.FileHash;
            if (!string.IsNullOrEmpty(hash) && await PeerHasHashAsync(peerUrl, hash, ct).ConfigureAwait(false))
            {
                return await SendFileLinkToPeerAsync(peerUrl, m.Channel, m.FileName, new FileInfo(filePath).Length, hash, m.MimeType, m.MsgUid, m.TargetPeerId, ct).ConfigureAwait(false);
            }
            var fi = new FileInfo(filePath);
            await using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read, 262144, useAsync: true);
            using var req = new HttpRequestMessage(HttpMethod.Post, $"{peerUrl}/api/upload") { Content = new StreamContent(fs, 262144) };
            req.Content.Headers.ContentLength = fi.Length;
            req.Headers.TryAddWithoutValidation("X-File-Name", Uri.EscapeDataString(fi.Name));
            req.Headers.TryAddWithoutValidation("X-Channel", Uri.EscapeDataString(m.Channel));
            req.Headers.TryAddWithoutValidation("X-Sender-Name", Uri.EscapeDataString(PcName));
            req.Headers.TryAddWithoutValidation("X-Origin-Id", PcId);
            if (!string.IsNullOrEmpty(m.TargetPeerId)) req.Headers.TryAddWithoutValidation("X-Target-Peer-Id", m.TargetPeerId);
            req.Headers.TryAddWithoutValidation("X-Msg-Uid", m.MsgUid);
            if (!string.IsNullOrEmpty(hash)) req.Headers.TryAddWithoutValidation("X-File-Hash", hash);
            using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            return resp.IsSuccessStatusCode;
        }
        catch { return false; }
    }

    private async Task<bool> PeerHasHashAsync(string peerUrl, string sha256, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(sha256)) return false;
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(2000);
            var json = await _http.GetStringAsync($"{peerUrl}/api/files/has?sha256={Uri.EscapeDataString(sha256)}", cts.Token).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(json);
            return doc.RootElement.TryGetProperty("exists", out var exEl) && exEl.GetBoolean();
        }
        catch { return false; }
    }

    private async Task<bool> SendFileLinkToPeerAsync(string peerUrl, string channel, string fileName, long fileSize, string fileHash, string mimeType, string msgUid, string targetPeerId, CancellationToken ct)
    {
        try
        {
            var payload = JsonSerializer.Serialize(new
            {
                channel = string.IsNullOrWhiteSpace(channel) ? "General" : channel,
                sender = PcName,
                originId = PcId,
                targetPeerId = targetPeerId ?? "",
                msgUid,
                fileName,
                fileSize,
                fileHash,
                mimeType
            });
            using var content = new StringContent(payload, Encoding.UTF8, "application/json");
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(3500);
            using var resp = await _http.PostAsync($"{peerUrl}/api/messages/link", content, cts.Token).ConfigureAwait(false);
            return resp.IsSuccessStatusCode;
        }
        catch { return false; }
    }

    public async Task<string?> DownloadBlobFromAnyPeerAsync(string fileHash, string fileName, long expectedSize, TransferProgressItem? progressItem = null, Action<Action>? uiInvoke = null, CancellationToken ct = default)
    {
        if (!string.IsNullOrWhiteSpace(fileHash))
        {
            var local = Store.ResolveExistingFile(fileHash, expectedSize);
            if (!string.IsNullOrEmpty(local))
            {
                if (progressItem != null && uiInvoke != null)
                {
                    uiInvoke(() =>
                    {
                        progressItem.Progress = 1.0;
                        progressItem.IsCompleted = true;
                        progressItem.SavedPath = local;
                        progressItem.StatusText = "Already on disk (Deduplicated)";
                    });
                }
                return local;
            }
        }

        foreach (var peer in _knownPeers.Values.Where(p => !string.IsNullOrWhiteSpace(p.Url)))
        {
            if (await PeerHasHashAsync(peer.Url, fileHash, ct).ConfigureAwait(false))
            {
                var path = await DownloadFileAsync(peer.Url, $"/api/blob?sha256={Uri.EscapeDataString(fileHash)}", fileName, progressItem, uiInvoke, useThumbCache: false, fileHash: fileHash, expectedSize: expectedSize, ct: ct).ConfigureAwait(false);
                if (!string.IsNullOrEmpty(path)) return path;
            }
        }
        return null;
    }

    public List<SyncMessageViewModel> GetLocalChannelMessages(string channel) =>
        Store.GetLocalMessagesForChannel(channel).Select(ToViewModel).ToList();

    private SyncMessageViewModel ToViewModel(StoredMeshMessage s)
    {
        var resolved = s.Type.Equals("FILE", StringComparison.OrdinalIgnoreCase)
            ? Store.ResolveExistingFile(s.FileHash, s.FileSize)
            : null;
        return new SyncMessageViewModel
        {
            Id = s.Id,
            MsgUid = s.MsgUid,
            Channel = s.Channel,
            Sender = s.Sender,
            TargetPeerId = s.TargetPeerId,
            Type = s.Type,
            TextContent = s.TextContent,
            FileName = s.FileName,
            FileSize = s.FileSize,
            FileHash = s.FileHash,
            MimeType = s.MimeType,
            Timestamp = s.Timestamp,
            LocalCachedPath = resolved,
            IsZeroCopyOrigin = Store.IsZeroCopyOriginPath(resolved),
            SyncedPeerCount = s.SyncedPeers.Count
        };
    }

    private static StoredMeshMessage ToStoredMessage(SyncMessageViewModel vm) => new()
    {
        Id = vm.Id,
        MsgUid = vm.MsgUid,
        Channel = vm.Channel,
        Sender = vm.Sender,
        TargetPeerId = vm.TargetPeerId,
        Type = vm.Type,
        TextContent = vm.TextContent,
        FileName = vm.FileName,
        FileSize = vm.FileSize,
        FileHash = vm.FileHash,
        MimeType = vm.MimeType,
        Timestamp = vm.Timestamp
    };

    private static object ToWireMessage(StoredMeshMessage m) => new
    {
        id = m.Id,
        msgUid = m.MsgUid,
        channel = m.Channel,
        sender = m.Sender,
        targetPeerId = m.TargetPeerId,
        type = m.Type,
        textContent = m.TextContent,
        fileName = m.FileName,
        fileSize = m.FileSize,
        fileHash = m.FileHash,
        mimeType = m.MimeType,
        timestamp = m.Timestamp
    };

    private static string ResolveCollisionFreePath(string desiredPath)
    {
        if (!File.Exists(desiredPath)) return desiredPath;
        var dir = Path.GetDirectoryName(desiredPath) ?? "";
        var name = Path.GetFileNameWithoutExtension(desiredPath);
        var ext = Path.GetExtension(desiredPath);
        for (int i = 1; i <= 9999; i++)
        {
            var candidate = Path.Combine(dir, $"{name}_{i}{ext}");
            if (!File.Exists(candidate)) return candidate;
        }
        return Path.Combine(dir, $"{name}_{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}{ext}");
    }

    private static bool IsTrustedOrigin(string origin, string? hostHeader)
    {
        if (!Uri.TryCreate(origin, UriKind.Absolute, out var uri)) return false;
        var host = uri.Host.ToLowerInvariant();
        var expected = (hostHeader ?? "").Split(':')[0].ToLowerInvariant();
        return host == "localhost" || host == "127.0.0.1" || (!string.IsNullOrEmpty(expected) && host == expected);
    }

    private static string SafeUnescape(string s)
    {
        try { return Uri.UnescapeDataString(s); } catch { return s; }
    }

    private static readonly HashSet<string> ReservedWindowsNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    };

    /// <summary>
    /// SECURITY FIX: one sanitiser for every file name that comes from the network —
    /// last path segment only, no control/reserved characters, no ADS (':'),
    /// no device names, no trailing dots/spaces, max 200 chars.
    /// </summary>
    internal static string SanitizeIncomingFileName(string? raw)
    {
        var name = (raw ?? "").Replace('\\', '/');
        name = name[(name.LastIndexOf('/') + 1)..];
        var sb = new StringBuilder(name.Length);
        foreach (var ch in name)
        {
            if (ch < 32 || ch == 127 || "<>:\"|?*".IndexOf(ch) >= 0) sb.Append('_');
            else sb.Append(ch);
        }
        name = sb.ToString().Trim().TrimEnd('.', ' ');
        if (name.Length > 200)
        {
            var ext = Path.GetExtension(name);
            if (ext.Length > 20) ext = "";
            name = name[..(200 - ext.Length)] + ext;
        }
        var stem = name.Split('.')[0];
        if (string.IsNullOrWhiteSpace(name) || name == "." || name == ".." || ReservedWindowsNames.Contains(stem))
        {
            name = $"peer_{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}" + (string.IsNullOrEmpty(stem) ? "" : "_" + name);
            name = name.Replace(':', '_');
        }
        return name;
    }

    /// <summary>SECURITY FIX (A-H6 equivalent): only well-formed type/subtype MIME values are kept.</summary>
    internal static string SanitizeMimeType(string? raw)
    {
        var m = (raw ?? "").Trim().ToLowerInvariant();
        if (m.Length == 0 || m.Length > 100) return "";
        int slash = m.IndexOf('/');
        if (slash <= 0 || slash != m.LastIndexOf('/') || slash == m.Length - 1) return "";
        foreach (var ch in m)
        {
            if (!(char.IsAsciiLetterOrDigit(ch) || "!#$&^_.+-/".IndexOf(ch) >= 0)) return "";
        }
        return m;
    }

    /// <summary>Cancels a request when no data has moved for <c>idleMs</c> (slow-loris protection).</summary>
    internal sealed class IdleWatchdog : IDisposable
    {
        private readonly Timer _timer;
        private readonly CancellationTokenSource _cts;
        private readonly int _idleMs;
        private long _lastTouch = Environment.TickCount64;

        public IdleWatchdog(CancellationTokenSource cts, int idleMs)
        {
            _cts = cts;
            _idleMs = idleMs;
            _timer = new Timer(_ =>
            {
                if (Environment.TickCount64 - Interlocked.Read(ref _lastTouch) > _idleMs)
                {
                    try { _cts.Cancel(); } catch { }
                }
            }, null, 5_000, 5_000);
        }

        public void Touch() => Interlocked.Exchange(ref _lastTouch, Environment.TickCount64);

        public void Dispose() => _timer.Dispose();
    }

    private static string ParseQueryParam(string query, string key)
    {
        if (string.IsNullOrEmpty(query)) return "";
        foreach (var part in query.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var eq = part.IndexOf('=', StringComparison.Ordinal);
            if (eq > 0 && part[..eq].Equals(key, StringComparison.OrdinalIgnoreCase))
            {
                return Uri.UnescapeDataString(part[(eq + 1)..]);
            }
        }
        return "";
    }

    /// <summary>
    /// PERF FIX (W-P4): headers are read in chunks with <see cref="NetworkStream.Socket"/> peeking
    /// instead of one awaited byte at a time. Peek lets us stop exactly at the end of the
    /// header block so the body stays in the socket for the handlers. Max 32 KB.
    /// </summary>
    private static async Task<byte[]> ReadHttpHeaderBlockAsync(NetworkStream stream, CancellationToken ct)
    {
        var ms = new MemoryStream();
        var peekBuf = new byte[4096];
        var sock = stream.Socket;
        while (ms.Length < 32_768)
        {
            // Wait until at least one byte is available (honours cancellation).
            int peeked = await sock.ReceiveAsync(peekBuf.AsMemory(), SocketFlags.Peek, ct).ConfigureAwait(false);
            if (peeked <= 0) break;

            // Find the end of the header block within what is already buffered.
            var existing = ms.GetBuffer();
            int existingLen = (int)ms.Length;
            int take = peeked;
            for (int i = 0; i < peeked; i++)
            {
                // Check the 4 bytes ending at position i, spanning the previous data if needed.
                byte b3 = peekBuf[i];
                byte b2 = i >= 1 ? peekBuf[i - 1] : existingLen >= 1 ? existing[existingLen - 1] : (byte)0;
                byte b1 = i >= 2 ? peekBuf[i - 2] : existingLen + i >= 2 ? existing[existingLen + i - 2] : (byte)0;
                byte b0 = i >= 3 ? peekBuf[i - 3] : existingLen + i >= 3 ? existing[existingLen + i - 3] : (byte)0;
                if (b0 == '\r' && b1 == '\n' && b2 == '\r' && b3 == '\n')
                {
                    take = i + 1;
                    break;
                }
            }
            take = (int)Math.Min(take, 32_768 - ms.Length);
            int read = await stream.ReadAsync(peekBuf.AsMemory(0, take), ct).ConfigureAwait(false);
            if (read <= 0) break;
            ms.Write(peekBuf, 0, read);
            var all = ms.GetBuffer();
            int len = (int)ms.Length;
            if (len >= 4 && all[len - 4] == '\r' && all[len - 3] == '\n' && all[len - 2] == '\r' && all[len - 1] == '\n')
                break;
        }
        return ms.ToArray();
    }

    private static async Task<byte[]> ReadBodyBytesAsync(NetworkStream stream, Dictionary<string, string> headers, int maxBytes, CancellationToken ct)
    {
        if (!int.TryParse(headers.GetValueOrDefault("Content-Length"), out int len) || len <= 0 || len > maxBytes)
            return [];
        var buf = new byte[len];
        int read = 0;
        while (read < len)
        {
            int n = await stream.ReadAsync(buf.AsMemory(read, len - read), ct).ConfigureAwait(false);
            if (n <= 0) break;
            read += n;
        }
        // FIX: a truncated body is rejected instead of being parsed as a partial JSON document.
        return read == len ? buf : [];
    }

    private static async Task DrainStreamAsync(NetworkStream stream, long contentLength, CancellationToken ct)
    {
        if (contentLength <= 0) return;
        var buf = new byte[65536];
        long rem = contentLength;
        while (rem > 0)
        {
            int n = await stream.ReadAsync(buf.AsMemory(0, (int)Math.Min(buf.Length, rem)), ct).ConfigureAwait(false);
            if (n <= 0) break;
            rem -= n;
        }
    }

    private static async Task WriteJsonResponseAsync(NetworkStream stream, int code, string status, string json, CancellationToken ct)
    {
        var body = Encoding.UTF8.GetBytes(json);
        var hdr = Encoding.UTF8.GetBytes($"HTTP/1.1 {code} {status}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {body.Length}\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n");
        await stream.WriteAsync(hdr, ct).ConfigureAwait(false);
        await stream.WriteAsync(body, ct).ConfigureAwait(false);
        await stream.FlushAsync(ct).ConfigureAwait(false);
    }

    private static async Task StreamFileResponseAsync(NetworkStream stream, string filePath, IdleWatchdog idleWatch, CancellationToken ct)
    {
        var fi = new FileInfo(filePath);
        var safeFileName = new string(fi.Name.Select(ch => ch < 32 || ch == 127 || ch == '"' || ch == '\\' ? '_' : ch).ToArray());
        var hdr = Encoding.UTF8.GetBytes($"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {fi.Length}\r\nContent-Disposition: attachment; filename=\"{safeFileName}\"\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n");
        await stream.WriteAsync(hdr, ct).ConfigureAwait(false);
        await using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read, 262144, useAsync: true);
        var buf = new byte[262144];
        while (true)
        {
            int n = await fs.ReadAsync(buf, ct).ConfigureAwait(false);
            if (n <= 0) break;
            await stream.WriteAsync(buf.AsMemory(0, n), ct).ConfigureAwait(false);
            idleWatch.Touch();
        }
        await stream.FlushAsync(ct).ConfigureAwait(false);
    }
}
