using System.IO;
using System.Security.Cryptography;
using System.Text.Json;

namespace SanDen.Desktop.Services;

public sealed class StoredMeshMessage
{
    public long Id { get; set; }
    public string MsgUid { get; set; } = "";
    public string Channel { get; set; } = "General";
    public string Sender { get; set; } = "PHONE";
    public string TargetPeerId { get; set; } = "";
    public string Type { get; set; } = "TEXT";
    public string TextContent { get; set; } = "";
    public string FileName { get; set; } = "";
    public long FileSize { get; set; }
    public string FileHash { get; set; } = "";
    public string MimeType { get; set; } = "";
    public long Timestamp { get; set; }
    public List<string> SyncedPeers { get; set; } = [];
}

internal sealed class HashIndexData
{
    public Dictionary<string, string> HashToPath { get; set; } = new(StringComparer.OrdinalIgnoreCase);
    public Dictionary<string, string> PathStatToHash { get; set; } = new(StringComparer.OrdinalIgnoreCase);
}

internal sealed class MeshStoreData
{
    public bool HiddenVaultMode { get; set; }
    public long NextLocalId { get; set; } = 10_000;
    public HashSet<string> Channels { get; set; } = new(StringComparer.OrdinalIgnoreCase) { "General" };
    public List<StoredMeshMessage> Messages { get; set; } = [];
}

/// <summary>
/// Thread-safe persistent SHA-256 content index and idempotent mesh message store
/// so large videos are never duplicated on disk and offline peers catch up cleanly.
/// </summary>
public sealed class MeshStoreService
{
    private static readonly JsonSerializerOptions JsonOpts = new() { WriteIndented = false };
    private readonly object _sync = new();
    private readonly string _appDataDir;
    private readonly string _hashIndexPath;
    private readonly string _meshStorePath;
    private readonly string _saveDir;
    private readonly string _hiddenVaultDir;
    private HashIndexData _hashData = new();
    private MeshStoreData _meshData = new();
    private bool _dirty;
    private readonly Dictionary<string, StoredMeshMessage> _byUid = new(StringComparer.OrdinalIgnoreCase);
    private readonly Timer _flushTimer;
    private int _flushScheduled;

    public string SaveDirectory => _saveDir;
    public string HiddenVaultDirectory => _hiddenVaultDir;

    public bool HiddenVaultMode
    {
        get { lock (_sync) return _meshData.HiddenVaultMode; }
        set
        {
            lock (_sync)
            {
                if (_meshData.HiddenVaultMode != value)
                {
                    _meshData.HiddenVaultMode = value;
                    EnsureHiddenVaultAttributes();
                    MarkDirtyLocked();
                }
            }
        }
    }

    public string ActiveReceiveDirectory
    {
        get
        {
            lock (_sync)
            {
                if (_meshData.HiddenVaultMode)
                {
                    EnsureHiddenVaultAttributes();
                    return _hiddenVaultDir;
                }
                Directory.CreateDirectory(_saveDir);
                return _saveDir;
            }
        }
    }

    public MeshStoreService(string saveDirectory)
    {
        _saveDir = saveDirectory;
        _hiddenVaultDir = Path.Combine(saveDirectory, ".Vault");
        _appDataDir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "SanDen");
        _hashIndexPath = Path.Combine(_appDataDir, "hash_index.json");
        _meshStorePath = Path.Combine(_appDataDir, "mesh_store.json");

        Directory.CreateDirectory(_appDataDir);
        Directory.CreateDirectory(_saveDir);
        _flushTimer = new Timer(_ => Flush(), null, Timeout.Infinite, Timeout.Infinite);
        LoadFromDisk();
    }

    /// <summary>
    /// PERF FIX (W-P2): the message store used to be serialised to disk inside the lock on
    /// every single change. Changes now mark the store dirty and are flushed at most every
    /// 1.5 s, with the file write done outside the lock.
    /// </summary>
    private void MarkDirtyLocked()
    {
        _dirty = true;
        if (Interlocked.Exchange(ref _flushScheduled, 1) == 0)
        {
            _flushTimer.Change(1500, Timeout.Infinite);
        }
    }

    /// <summary>Writes pending changes to disk now (also called on app exit).</summary>
    public void Flush()
    {
        string? json = null;
        lock (_sync)
        {
            Interlocked.Exchange(ref _flushScheduled, 0);
            if (_dirty)
            {
                json = JsonSerializer.Serialize(_meshData, JsonOpts);
                _dirty = false;
            }
        }
        if (json == null) return;
        lock (_fileWriteLock)
        {
            try
            {
                var tmp = _meshStorePath + ".tmp";
                File.WriteAllText(tmp, json);
                File.Move(tmp, _meshStorePath, overwrite: true);
            }
            catch
            {
                lock (_sync) { _dirty = true; }
            }
        }
    }

    private readonly object _fileWriteLock = new();

    private void RebuildUidIndexLocked()
    {
        _byUid.Clear();
        foreach (var m in _meshData.Messages)
        {
            if (!string.IsNullOrWhiteSpace(m.MsgUid)) _byUid[m.MsgUid] = m;
        }
    }

    public int KnownHashCount
    {
        get { lock (_sync) return _hashData.HashToPath.Count; }
    }

    private void EnsureHiddenVaultAttributes()
    {
        try
        {
            var di = Directory.CreateDirectory(_hiddenVaultDir);
            di.Attributes |= FileAttributes.Hidden;
        }
        catch { }
    }

    private void LoadFromDisk()
    {
        lock (_sync)
        {
            try
            {
                if (File.Exists(_hashIndexPath))
                {
                    var json = File.ReadAllText(_hashIndexPath);
                    _hashData = JsonSerializer.Deserialize<HashIndexData>(json) ?? new HashIndexData();
                }
            }
            catch { _hashData = new HashIndexData(); }

            try
            {
                if (File.Exists(_meshStorePath))
                {
                    var json = File.ReadAllText(_meshStorePath);
                    _meshData = JsonSerializer.Deserialize<MeshStoreData>(json) ?? new MeshStoreData();
                    _meshData.Channels ??= new HashSet<string>(StringComparer.OrdinalIgnoreCase) { "General" };
                    _meshData.Messages ??= [];
                    if (!_meshData.Channels.Contains("General")) _meshData.Channels.Add("General");

                    // Repair any duplicate MsgUids or cross-device colliding numeric Ids in existing store
                    bool repaired = false;
                    var seenUids = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                    var deduped = new List<StoredMeshMessage>(_meshData.Messages.Count);
                    foreach (var m in _meshData.Messages)
                    {
                        if (!string.IsNullOrWhiteSpace(m.MsgUid) && !seenUids.Add(m.MsgUid))
                        {
                            repaired = true;
                            continue;
                        }
                        deduped.Add(m);
                    }
                    long maxId = Math.Max(_meshData.NextLocalId, deduped.Select(m => m.Id).DefaultIfEmpty(10_000).Max());
                    var seenIds = new HashSet<long>();
                    foreach (var m in deduped)
                    {
                        if (m.Id <= 0 || !seenIds.Add(m.Id))
                        {
                            m.Id = ++maxId;
                            seenIds.Add(m.Id);
                            repaired = true;
                        }
                        if (string.IsNullOrWhiteSpace(m.MsgUid))
                        {
                            m.MsgUid = $"local_{m.Id}_{m.Timestamp}";
                            repaired = true;
                        }
                    }
                    _meshData.Messages = deduped;
                    if (maxId >= _meshData.NextLocalId)
                    {
                        _meshData.NextLocalId = maxId + 1;
                        repaired = true;
                    }
                    if (repaired) PersistMeshLocked();
                }
            }
            catch { _meshData = new MeshStoreData(); }
            RebuildUidIndexLocked();

            // FIX (W-L4): drop stale "path|size|mtime" entries so the index stops growing forever.
            try
            {
                var stale = new List<string>();
                foreach (var key in _hashData.PathStatToHash.Keys)
                {
                    var parts = key.Split('|');
                    if (parts.Length < 3) { stale.Add(key); continue; }
                    var path = string.Join('|', parts[..^2]);
                    var fi = new FileInfo(path);
                    if (!fi.Exists || BuildStatKey(fi.FullName, fi.Length, fi.LastWriteTimeUtc.Ticks) != key) stale.Add(key);
                }
                foreach (var k in stale) _hashData.PathStatToHash.Remove(k);
                var deadPaths = _hashData.HashToPath.Where(kv => !File.Exists(kv.Value)).Select(kv => kv.Key).ToList();
                foreach (var k in deadPaths) _hashData.HashToPath.Remove(k);
                if (stale.Count > 0 || deadPaths.Count > 0) PersistHashesLocked();
            }
            catch { }
        }
    }

    private void PersistHashesLocked()
    {
        try
        {
            var tmp = _hashIndexPath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_hashData, JsonOpts));
            File.Move(tmp, _hashIndexPath, overwrite: true);
        }
        catch { }
    }

    private void PersistMeshLocked()
    {
        try
        {
            var tmp = _meshStorePath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_meshData, JsonOpts));
            File.Move(tmp, _meshStorePath, overwrite: true);
            _dirty = false;
        }
        catch { }
    }

    public static string BuildStatKey(string path, long length, long ticksUtc)
        => $"{path}|{length}|{ticksUtc}";

    public string ComputeOrGetSha256(string filePath)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath)) return "";
        try
        {
            var fi = new FileInfo(filePath);
            var statKey = BuildStatKey(fi.FullName, fi.Length, fi.LastWriteTimeUtc.Ticks);
            lock (_sync)
            {
                if (_hashData.PathStatToHash.TryGetValue(statKey, out var cached) &&
                    !string.IsNullOrWhiteSpace(cached))
                {
                    RegisterHashLocked(cached, fi.FullName, save: false);
                    return cached;
                }
            }

            string hash;
            using (var fs = new FileStream(fi.FullName, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, 262144))
            using (var sha = SHA256.Create())
            {
                hash = Convert.ToHexStringLower(sha.ComputeHash(fs));
            }

            lock (_sync)
            {
                _hashData.PathStatToHash[statKey] = hash;
                RegisterHashLocked(hash, fi.FullName, save: true);
            }
            return hash;
        }
        catch
        {
            return "";
        }
    }

    public void RegisterLocalFile(string sha256, string filePath)
    {
        if (string.IsNullOrWhiteSpace(sha256) || string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath)) return;
        lock (_sync)
        {
            var fi = new FileInfo(filePath);
            var statKey = BuildStatKey(fi.FullName, fi.Length, fi.LastWriteTimeUtc.Ticks);
            _hashData.PathStatToHash[statKey] = sha256.Trim().ToLowerInvariant();
            RegisterHashLocked(sha256.Trim().ToLowerInvariant(), fi.FullName, save: true);
        }
    }

    private void RegisterHashLocked(string shaLower, string fullPath, bool save)
    {
        if (string.IsNullOrWhiteSpace(shaLower)) return;
        // Prefer preserving original non-Downloads source path (e.g. D:\RawFootage\clip.mp4) to avoid duplicate moves
        if (_hashData.HashToPath.TryGetValue(shaLower, out var existing) && File.Exists(existing))
        {
            bool existingInDownloads = existing.StartsWith(_saveDir, StringComparison.OrdinalIgnoreCase);
            bool newInDownloads = fullPath.StartsWith(_saveDir, StringComparison.OrdinalIgnoreCase);
            if (!existingInDownloads || newInDownloads)
            {
                if (save) PersistHashesLocked();
                return;
            }
        }
        _hashData.HashToPath[shaLower] = fullPath;
        if (save) PersistHashesLocked();
    }

    public bool IsZeroCopyOriginPath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return false;
        return !path.StartsWith(_saveDir, StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>
    /// PERF FIX (W-P3): index-only lookup for the UI thread — never enumerates or hashes files.
    /// </summary>
    public string? ResolveIndexedFile(string? sha256, long expectedSize = -1)
        => ResolveExistingFile(sha256, expectedSize, allowScan: false);

    public string? ResolveExistingFile(string? sha256, long expectedSize = -1, bool allowScan = true)
    {
        var key = (sha256 ?? "").Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(key)) return null;

        lock (_sync)
        {
            if (_hashData.HashToPath.TryGetValue(key, out var p) && File.Exists(p))
            {
                // SECURITY FIX (W-M3): the file must still be the exact version that was hashed
                // (path + length + last-write time). An edited original is never served
                // under its old hash.
                var fi = new FileInfo(p);
                var statKey = BuildStatKey(fi.FullName, fi.Length, fi.LastWriteTimeUtc.Ticks);
                bool unchanged = _hashData.PathStatToHash.TryGetValue(statKey, out var statHash) &&
                                 statHash.Equals(key, StringComparison.OrdinalIgnoreCase);
                if (unchanged && (expectedSize <= 0 || fi.Length == expectedSize))
                    return p;
                if (!unchanged)
                {
                    _hashData.HashToPath.Remove(key);
                    PersistHashesLocked();
                }
            }
        }

        // Lazy scan Downloads\SanDen & .Vault for matching size files not yet indexed.
        // SECURITY/PERF FIX (A-M3 / W-P3): only size-filtered lookups may hash files; a remote
        // "/api/files/has?sha256=<random>" can no longer make the PC hash a whole folder.
        if (expectedSize <= 0 || !allowScan) return null;
        foreach (var dir in new[] { _saveDir, _hiddenVaultDir })
        {
            if (!Directory.Exists(dir)) continue;
            try
            {
                foreach (var f in Directory.EnumerateFiles(dir))
                {
                    var fi = new FileInfo(f);
                    if (expectedSize > 0 && fi.Length != expectedSize) continue;
                    var h = ComputeOrGetSha256(f);
                    if (h.Equals(key, StringComparison.OrdinalIgnoreCase))
                        return f;
                }
            }
            catch { }
        }
        return null;
    }

    public string? ResolveUniqueNonDuplicateDestination(string safeName, string incomingHash, long expectedSize = -1)
    {
        if (!string.IsNullOrEmpty(incomingHash))
        {
            var existing = ResolveExistingFile(incomingHash, expectedSize);
            if (!string.IsNullOrEmpty(existing)) return existing;
        }
        return null;
    }

    public void AddChannel(string channel)
    {
        if (string.IsNullOrWhiteSpace(channel)) return;
        lock (_sync)
        {
            if (_meshData.Channels.Add(channel.Trim()))
                MarkDirtyLocked();
        }
    }

    public List<string> GetChannels()
    {
        lock (_sync) return _meshData.Channels.OrderBy(c => c.Equals("General", StringComparison.OrdinalIgnoreCase) ? "" : c).ToList();
    }

    public StoredMeshMessage MergeOrUpdate(StoredMeshMessage incoming, string? sourcePeerId = null)
    {
        lock (_sync)
        {
            _meshData.Channels.Add(string.IsNullOrWhiteSpace(incoming.Channel) ? "General" : incoming.Channel);

            StoredMeshMessage? match = null;
            if (!string.IsNullOrWhiteSpace(incoming.MsgUid))
            {
                _byUid.TryGetValue(incoming.MsgUid, out match);
            }
            if (match == null && string.IsNullOrWhiteSpace(incoming.MsgUid))
            {
                match = _meshData.Messages.FirstOrDefault(m =>
                    m.Channel.Equals(incoming.Channel, StringComparison.OrdinalIgnoreCase) &&
                    (m.TargetPeerId ?? "").Equals(incoming.TargetPeerId ?? "", StringComparison.OrdinalIgnoreCase) &&
                    m.Sender.Equals(incoming.Sender, StringComparison.OrdinalIgnoreCase) &&
                    Math.Abs(m.Timestamp - incoming.Timestamp) < 1500 &&
                    m.Type.Equals(incoming.Type, StringComparison.OrdinalIgnoreCase) &&
                    m.TextContent == incoming.TextContent &&
                    m.FileName == incoming.FileName);
            }

            if (match != null)
            {
                bool changed = false;
                if (string.IsNullOrEmpty(match.FileHash) && !string.IsNullOrEmpty(incoming.FileHash))
                {
                    match.FileHash = incoming.FileHash;
                    changed = true;
                }
                if (!string.IsNullOrWhiteSpace(sourcePeerId) && !match.SyncedPeers.Contains(sourcePeerId))
                {
                    match.SyncedPeers.Add(sourcePeerId);
                    changed = true;
                }
                if (changed) MarkDirtyLocked();
                return CloneSnapshotLocked(match);
            }

            // Always allocate a unique local monotonic Id so remote device Ids never collide
            incoming.Id = ++_meshData.NextLocalId;
            if (string.IsNullOrWhiteSpace(incoming.MsgUid))
            {
                incoming.MsgUid = $"local_{incoming.Id}_{incoming.Timestamp}";
            }
            if (!string.IsNullOrWhiteSpace(sourcePeerId) && !incoming.SyncedPeers.Contains(sourcePeerId))
            {
                incoming.SyncedPeers.Add(sourcePeerId);
            }

            _meshData.Messages.Add(incoming);
            _byUid[incoming.MsgUid] = incoming;
            if (_meshData.Messages.Count > 2500)
            {
                _meshData.Messages.RemoveRange(0, _meshData.Messages.Count - 2500);
                RebuildUidIndexLocked();
            }
            MarkDirtyLocked();
            return CloneSnapshotLocked(incoming);
        }
    }

    public void UpdateMessageFileHash(string msgUid, string fileHash)
    {
        if (string.IsNullOrWhiteSpace(msgUid) || string.IsNullOrWhiteSpace(fileHash)) return;
        lock (_sync)
        {
            _byUid.TryGetValue(msgUid, out var match);
            if (match != null && !fileHash.Equals(match.FileHash, StringComparison.OrdinalIgnoreCase))
            {
                match.FileHash = fileHash;
                MarkDirtyLocked();
            }
        }
    }

    public List<StoredMeshMessage> GetMessagesForChannel(string channel, string requesterId)
    {
        lock (_sync)
        {
            return _meshData.Messages
                .Where(m => m.Channel.Equals(channel, StringComparison.OrdinalIgnoreCase) &&
                            (string.IsNullOrEmpty(m.TargetPeerId) ||
                             (!string.IsNullOrEmpty(requesterId) && m.TargetPeerId.Equals(requesterId, StringComparison.OrdinalIgnoreCase))))
                .OrderBy(m => m.Timestamp)
                .Select(CloneSnapshotLocked)
                .ToList();
        }
    }

    public List<StoredMeshMessage> GetLocalMessagesForChannel(string channel)
    {
        lock (_sync)
        {
            return _meshData.Messages
                .Where(m => m.Channel.Equals(channel, StringComparison.OrdinalIgnoreCase))
                .OrderBy(m => m.Timestamp)
                .Select(CloneSnapshotLocked)
                .ToList();
        }
    }

    public List<StoredMeshMessage> GetMessagesSince(long sinceMs, string requesterId)
    {
        lock (_sync)
        {
            return _meshData.Messages
                .Where(m => m.Timestamp >= sinceMs &&
                            (string.IsNullOrEmpty(m.TargetPeerId) ||
                             (!string.IsNullOrEmpty(requesterId) && m.TargetPeerId.Equals(requesterId, StringComparison.OrdinalIgnoreCase))))
                .OrderBy(m => m.Timestamp)
                .TakeLast(500)
                .Select(CloneSnapshotLocked)
                .ToList();
        }
    }

    private static StoredMeshMessage CloneSnapshotLocked(StoredMeshMessage m) => new()
    {
        Id = m.Id,
        MsgUid = m.MsgUid,
        Channel = m.Channel,
        Sender = m.Sender,
        TargetPeerId = m.TargetPeerId,
        Type = m.Type,
        TextContent = m.TextContent,
        FileName = m.FileName,
        FileSize = m.FileSize,
        FileHash = m.FileHash,
        MimeType = m.MimeType,
        Timestamp = m.Timestamp,
        SyncedPeers = [.. m.SyncedPeers]
    };

    public StoredMeshMessage? GetMessageById(long id)
    {
        // FIX (W-L3): return a copy, never the live object that other threads mutate.
        lock (_sync)
        {
            var m = _meshData.Messages.FirstOrDefault(x => x.Id == id);
            return m == null ? null : CloneSnapshotLocked(m);
        }
    }

    public StoredMeshMessage? GetMessageByUid(string msgUid)
    {
        if (string.IsNullOrWhiteSpace(msgUid)) return null;
        lock (_sync) return _byUid.TryGetValue(msgUid, out var m) ? CloneSnapshotLocked(m) : null;
    }

    public StoredMeshMessage? FindByFileHash(string sha256)
    {
        if (string.IsNullOrWhiteSpace(sha256)) return null;
        lock (_sync) return _meshData.Messages.FirstOrDefault(m => m.FileHash.Equals(sha256, StringComparison.OrdinalIgnoreCase));
    }

    public List<string> GetAllKnownHashes()
    {
        lock (_sync) return _hashData.HashToPath.Where(kv => File.Exists(kv.Value)).Select(kv => kv.Key).ToList();
    }
}
