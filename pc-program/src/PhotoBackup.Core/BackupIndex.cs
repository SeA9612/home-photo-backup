using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace PhotoBackup.Core;

public enum HashState { New, BackedUp, Deleted }

/// <param name="Where">BackedUp일 때 그 파일이 있는 전체 경로(접근할 수 있는 위치를 먼저).</param>
/// <param name="Root">BackedUp일 때 그 파일이 있는 저장 위치.</param>
/// <param name="Reachable">BackedUp일 때 그 저장 위치에 지금 접근할 수 있는지(외장 드라이브 분리 등이면 false).</param>
public sealed record HashStatus(string Sha256, HashState State, string? Where, string? Root = null, bool Reachable = true);

/// <param name="Files">이 위치에 있다고 기록된 파일 수.</param>
public sealed record LocationSummary(string Root, string Folder, int Files, bool Reachable);

/// <param name="Locations">기록된 저장 위치 수.</param>
/// <param name="Unreachable">접근할 수 없거나 판단을 보류해 검사하지 않은 위치 수(기록은 그대로 둔다).</param>
/// <param name="Hashed">내용이 새로 바뀌었거나 처음 보아 해시를 계산한 파일 수.</param>
/// <param name="NewlyDeleted">이번 검사에서 삭제로 기록한 파일(내용) 수.</param>
public sealed record ScanResult(int Locations, int Unreachable, int Files, int Hashed, int NewlyDeleted);

/// <summary>
/// 기기별 백업 기록. 지금까지 쓴 모든 저장 위치에 어떤 내용(SHA-256)의 파일이 있는지와, PC에서 지운 파일의 기록을 둔다.
/// 프로그램 데이터 폴더에 저장하므로 저장 위치를 바꿔도 유지된다.
/// 이 클래스는 기록만 다루며, 백업된 파일을 만들거나 옮기거나 지우지 않는다.
/// </summary>
public sealed class BackupIndex
{
    readonly string _dir;
    readonly ConcurrentDictionary<string, Lazy<DeviceIndex>> _devices = new();

    public BackupIndex(DataPaths paths)
    {
        _dir = Path.Combine(paths.Root, "index");
        Directory.CreateDirectory(_dir);
    }

    public DeviceIndex For(string deviceId) =>
        _devices.GetOrAdd(deviceId, id => new Lazy<DeviceIndex>(() => new DeviceIndex(Path.Combine(_dir, SafeId(id))))).Value;

    static string SafeId(string id) =>
        string.Concat(id.Where(c => char.IsAsciiLetterOrDigit(c) || c is '-' or '_'));
}

public sealed class DeviceIndex
{
    static readonly JsonSerializerOptions Json = new()
    {
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    /// <summary>로그가 이만큼 쌓이면 시작할 때 한 파일로 합친다.</summary>
    const int CompactAfterLines = 5_000;

    readonly string _snapshotPath;
    readonly string _backupPath;
    readonly string _logPath;
    readonly SemaphoreSlim _gate = new(1, 1);

    readonly List<LocationRecord> _locations = [];
    readonly HashSet<string> _deleted = new(StringComparer.OrdinalIgnoreCase);
    /// <summary>
    /// 휴대폰 파일 정보(번호·크기·수정 시각 등으로 만든 키) → 그 파일 내용의 SHA-256.
    /// 해시 목록은 PC에만 둔다. 휴대폰은 바뀌지 않은 파일의 해시를 다시 계산하지 않으려고 이 표를 묻는다.
    /// </summary>
    readonly Dictionary<string, string> _phoneKeys = new(StringComparer.Ordinal);
    /// <summary>해시 → 그 내용의 파일이 있는 곳. _locations에서 만든 찾아보기용 표.</summary>
    readonly Dictionary<string, List<(LocationRecord Loc, string Rel)>> _byHash = new(StringComparer.OrdinalIgnoreCase);

    internal DeviceIndex(string basePath)
    {
        _snapshotPath = basePath + ".json";
        _backupPath = basePath + ".json.bak";
        _logPath = basePath + ".log";
        Load();
    }

    /// <summary>기록을 읽다가 문제가 있었으면 그 안내. PC 화면에 보여 줄 수 있다.</summary>
    public string? LoadWarning { get; private set; }

    // ---------- 조회 ----------

    public async Task<IReadOnlyList<HashStatus>> CheckAsync(IEnumerable<string> hashes, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            var reach = new Dictionary<LocationRecord, bool>();
            return hashes.Select(h => Status(h, reach)).ToList();
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<HashStatus> GetAsync(string sha256, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            return Status(sha256, []);
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <param name="reach">한 번의 요청 안에서 위치별 접근 가능 여부를 한 번만 확인하려고 쓰는 표.</param>
    HashStatus Status(string sha, Dictionary<LocationRecord, bool> reach)
    {
        if (_byHash.TryGetValue(sha, out var places) && places.Count > 0)
        {
            bool Ok(LocationRecord l)
            {
                // 드라이브가 연결되어 있고 기기 폴더도 있어야 지금 찾을 수 있는 것으로 본다.
                if (!reach.TryGetValue(l, out var r))
                    reach[l] = r = IsReachable(l) && Directory.Exists(Path.Combine(l.Root, l.Folder));
                return r;
            }
            // 지금 접근할 수 있는 위치를 먼저 알려 준다.
            var (loc, rel) = places.FirstOrDefault(p => Ok(p.Loc)) is { Loc: not null } found ? found : places[0];
            return new HashStatus(sha, HashState.BackedUp, Path.Combine(loc.Root, loc.Folder, rel), loc.Root, Ok(loc));
        }
        return new HashStatus(sha, _deleted.Contains(sha) ? HashState.Deleted : HashState.New, null);
    }

    /// <summary>휴대폰 파일 키로 기억해 둔 해시를 찾는다. 모르는 키는 null.</summary>
    public async Task<IReadOnlyList<string?>> LookupKeysAsync(IEnumerable<string> keys, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            return keys.Select(k => _phoneKeys.TryGetValue(k, out var h) ? h : null).ToList();
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>휴대폰이 계산해 보낸 (파일 키, 해시)를 기억한다.</summary>
    public async Task RememberKeysAsync(IEnumerable<(string Key, string Sha256)> pairs, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            var lines = new List<LogLine>();
            foreach (var (k, h) in pairs)
            {
                var sha = h.ToUpperInvariant();
                if (_phoneKeys.TryGetValue(k, out var old) && old == sha)
                    continue;
                _phoneKeys[k] = sha;
                lines.Add(new LogLine("key", "", "", k, 0, 0, sha));
            }
            if (lines.Count > 0)
                AppendLog(lines);
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>시험·화면 표시용: 기록된 저장 위치 목록.</summary>
    public async Task<IReadOnlyList<string>> LocationsAsync()
    {
        await _gate.WaitAsync();
        try
        {
            return _locations.Select(l => Path.Combine(l.Root, l.Folder)).ToList();
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>화면 표시용: 기록된 저장 위치마다 기기 폴더 이름, 기록된 파일 수, 지금 접근할 수 있는지.</summary>
    public async Task<IReadOnlyList<LocationSummary>> SummaryAsync()
    {
        List<(string Root, string Folder, int Files, string? VolumeId)> copy;
        await _gate.WaitAsync();
        try
        {
            copy = _locations.Select(l => (l.Root, l.Folder, l.Files.Count, l.VolumeId)).ToList();
        }
        finally
        {
            _gate.Release();
        }
        // 끊긴 네트워크 경로는 확인에 몇 초 걸릴 수 있으므로 다른 스레드에서 확인한다.
        return await Task.Run(() => copy.Select(l => new LocationSummary(l.Root, l.Folder, l.Files, IsReachable(l.Root, l.VolumeId))).ToList());
    }

    /// <summary>
    /// root를 저장 위치로 쓸 수 있는 상태인지: 폴더가 있고, 기록된 드라이브(볼륨)와 같은 드라이브인지.
    /// 기록이 없으면 폴더가 있는지만 본다.
    /// </summary>
    public async Task<bool> IsRootReachableAsync(string root)
    {
        List<string?> volumes;
        await _gate.WaitAsync();
        try
        {
            var normalized = NormalizeRoot(root);
            volumes = _locations.Where(l => string.Equals(l.Root, normalized, StringComparison.OrdinalIgnoreCase))
                .Select(l => l.VolumeId).ToList();
        }
        finally
        {
            _gate.Release();
        }
        return await Task.Run(() => Directory.Exists(root) && volumes.All(v => IsReachable(root, v)));
    }

    // ---------- 기록 ----------

    /// <summary>
    /// 기기 이름을 바꿔 root 안의 기기 폴더 이름이 바뀌었을 때 기록도 맞춘다(파일 기록은 그대로, 폴더 이름만).
    /// 다른 저장 위치의 기록은 예전 폴더 이름 그대로 둔다(그 위치의 폴더는 바꾸지 않았으므로).
    /// </summary>
    public async Task RenameFolderAsync(string root, string oldFolder, string newFolder)
    {
        await _gate.WaitAsync();
        try
        {
            var normalized = NormalizeRoot(root);
            var old = _locations.FirstOrDefault(l =>
                string.Equals(l.Root, normalized, StringComparison.OrdinalIgnoreCase) &&
                string.Equals(l.Folder, oldFolder, StringComparison.OrdinalIgnoreCase));
            if (old is null)
                return;
            var target = _locations.FirstOrDefault(l => l != old &&
                string.Equals(l.Root, normalized, StringComparison.OrdinalIgnoreCase) &&
                string.Equals(l.Folder, newFolder, StringComparison.OrdinalIgnoreCase));
            if (target is null)
            {
                old.Folder = newFolder;
            }
            else
            {
                foreach (var (rel, rec) in old.Files)
                    target.Files[rel] = rec;
                target.VolumeId ??= old.VolumeId;
                _locations.Remove(old);
            }
            RebuildLookup();
            WriteSnapshot();
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// 저장 위치 기록 지우기: root에 있다고 기록된 파일 목록만 지운다. <b>파일은 건드리지 않는다.</b> 삭제 기록은 유지한다.
    /// 지운 뒤에는 그 위치에만 있던 내용을 '처음 보는 것'으로 본다. 지금 저장 위치이면 다음 검사 때 기록을 다시 만든다.
    /// </summary>
    /// <param name="keepFolders">
    /// true면(지금 저장 위치) 위치 항목은 남기고 파일 목록만 비운다. 그래야 예전 이름의 기기 폴더도 다음 검사에서 다시 읽는다.
    /// </param>
    /// <returns>지운 위치(기기 폴더) 수.</returns>
    public async Task<int> ForgetLocationAsync(string root, bool keepFolders = false)
    {
        await _gate.WaitAsync();
        try
        {
            var normalized = NormalizeRoot(root);
            bool Match(LocationRecord l) => string.Equals(l.Root, normalized, StringComparison.OrdinalIgnoreCase);
            int removed;
            if (keepFolders)
            {
                removed = 0;
                foreach (var l in _locations.Where(Match))
                {
                    l.Files = new Dictionary<string, FileRecord>(StringComparer.OrdinalIgnoreCase);
                    removed++;
                }
            }
            else
            {
                removed = _locations.RemoveAll(Match);
            }
            if (removed > 0)
            {
                RebuildLookup();
                WriteSnapshot();
            }
            return removed;
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// 저장 위치를 이 기기의 기록에 올린다(파일은 다음 검사 때 읽는다).
    /// 저장 위치를 바꾸거나 프로그램을 시작할 때 불러, 백업한 적 없는 기기도 예전 위치의 파일을 중복으로 알아보게 한다.
    /// </summary>
    public Task RegisterLocationAsync(string root, string folder) => Task.Run(() => RegisterLocation(root, folder));

    /// <inheritdoc cref="RegisterLocationAsync"/>
    public void RegisterLocation(string root, string folder)
    {
        _gate.Wait();
        try
        {
            var before = _locations.Count;
            var loc = GetOrAddLocation(root, folder);
            var changed = _locations.Count != before;
            if (loc.VolumeId is null && TryGetVolumeId(loc.Root) is { } vol && Directory.Exists(loc.Root))
            {
                loc.VolumeId = vol;
                changed = true;
            }
            if (changed)
                WriteSnapshot();
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// 파일을 저장했거나 이미 있음을 확인했을 때 기록한다. 그 내용은 이제 PC에 있으므로 삭제 기록에서도 뺀다.
    /// </summary>
    public async Task RecordAsync(string root, string folder, string fullPath, string sha256)
    {
        var info = new FileInfo(fullPath);
        var deviceDir = Path.Combine(root, folder);
        var rel = Path.GetRelativePath(deviceDir, fullPath);
        var record = new FileRecord(info.Length, info.LastWriteTimeUtc.Ticks, sha256.ToUpperInvariant());

        await _gate.WaitAsync();
        try
        {
            var loc = GetOrAddLocation(root, folder);
            loc.VolumeId ??= TryGetVolumeId(loc.Root);
            Put(loc, rel, record);
            _deleted.Remove(record.Sha);
            AppendLog([new LogLine("add", loc.Root, loc.Folder, rel, record.Size, record.Mtime, record.Sha, loc.VolumeId)]);
        }
        finally
        {
            _gate.Release();
        }
    }

    // ---------- 검사 ----------

    /// <summary>
    /// 이 기기가 쓴 모든 저장 위치(지금 저장 위치 포함)의 기기 폴더를 검사해 기록을 실제 파일에 맞춘다.
    /// - 크기와 수정 시각이 기록과 같으면 해시를 다시 계산하지 않는다.
    /// - 직접 넣거나 옮긴 파일도 내용으로 알아보고 기록한다.
    /// - 전에 있던 내용이 이제 어느 위치에도 없으면 삭제로 기록한다.
    /// - 접근할 수 없는 위치(분리된 외장 드라이브, 다른 드라이브가 같은 문자로 잡힌 경우, 검사 도중 빠진 경우)와
    ///   기기 폴더가 통째로 없어진 위치는 판단을 보류하고 기록을 그대로 둔다. 거기 있던 파일은 삭제로 보지 않는다.
    /// - 도중에 취소되면 그때까지 새로 계산한 해시만 기록에 더하고(삭제 판정은 하지 않음) 끝낸다.
    /// </summary>
    public Task<ScanResult> ScanAsync(string folder, string? currentRoot, CancellationToken ct = default) =>
        ScanAsync(() => folder, currentRoot, ct);

    /// <param name="folder">기기 폴더 이름. 기록 잠금을 잡은 뒤에 읽는다(그 사이 기기 이름이 바뀌었을 수 있으므로).</param>
    public async Task<ScanResult> ScanAsync(Func<string> folderProvider, string? currentRoot, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct);
        try
        {
            var folder = folderProvider();
            if (currentRoot is not null)
            {
                var cur = GetOrAddLocation(currentRoot, folder);
                if (cur.VolumeId is null && Directory.Exists(cur.Root))
                    cur.VolumeId = TryGetVolumeId(cur.Root);
            }

            var before = new HashSet<string>(_byHash.Where(p => p.Value.Count > 0).Select(p => p.Key), StringComparer.OrdinalIgnoreCase);
            int unreachable = 0, files = 0, hashed = 0;

            // 모든 위치를 끝까지 검사한 뒤에 한꺼번에 반영한다.
            var updates = new List<(LocationRecord Loc, Dictionary<string, FileRecord> Files)>();
            var partial = new List<(LocationRecord Loc, Dictionary<string, FileRecord> NewlyHashed)>();
            try
            {
                foreach (var loc in _locations)
                {
                    var newlyHashed = new Dictionary<string, FileRecord>(StringComparer.OrdinalIgnoreCase);
                    partial.Add((loc, newlyHashed));
                    var scanned = await ScanLocationAsync(loc, newlyHashed, ct);
                    if (scanned is null)
                    {
                        unreachable++;
                        files += loc.Files.Count;
                        continue;
                    }
                    updates.Add((loc, scanned));
                    files += scanned.Count;
                    hashed += newlyHashed.Count;
                }
            }
            catch (OperationCanceledException)
            {
                // 오래 걸린 첫 검사가 끊겨도 다음 검사가 이어서 빨라지도록, 새로 계산한 것만 더한다.
                if (partial.Any(p => p.NewlyHashed.Count > 0))
                {
                    foreach (var (loc, newly) in partial)
                    {
                        foreach (var (rel, rec) in newly)
                            Put(loc, rel, rec);
                    }
                    WriteSnapshot();
                }
                throw;
            }

            foreach (var (loc, scannedFiles) in updates)
                loc.Files = scannedFiles;

            RebuildLookup();
            var newlyDeleted = 0;
            foreach (var sha in before)
            {
                if (!_byHash.ContainsKey(sha) && _deleted.Add(sha))
                    newlyDeleted++;
            }
            WriteSnapshot();
            return new ScanResult(_locations.Count, unreachable, files, hashed, newlyDeleted);
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// 위치 하나를 검사한다. 판단할 수 없으면 null(기록을 바꾸지 않는다).
    /// newlyHashed에는 이번에 새로 해시를 계산한 파일을 채운다(취소될 때 살리려고).
    /// </summary>
    static async Task<Dictionary<string, FileRecord>?> ScanLocationAsync(
        LocationRecord loc, Dictionary<string, FileRecord> newlyHashed, CancellationToken ct)
    {
        if (!IsReachable(loc))
            return null;

        var deviceDir = Path.Combine(loc.Root, loc.Folder);
        var result = new Dictionary<string, FileRecord>(StringComparer.OrdinalIgnoreCase);
        if (!Directory.Exists(deviceDir))
        {
            // 기록이 있는데 기기 폴더가 통째로 없다: 폴더 이름을 바꿨거나 드라이브가 막 빠졌을 수 있다.
            // 한꺼번에 삭제로 기록하지 않고 판단을 보류한다.
            return loc.Files.Count == 0 ? result : null;
        }

        List<string> paths;
        try
        {
            var options = new EnumerationOptions
            {
                RecurseSubdirectories = true,
                IgnoreInaccessible = false,
                AttributesToSkip = 0,
                ReturnSpecialDirectories = false,
            };
            paths = Directory.EnumerateFiles(deviceDir, "*", options).ToList();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return null; // 검사 도중 드라이브가 빠지는 등. 이 위치는 이번에 판단하지 않는다.
        }

        var tempPrefix = Path.Combine(deviceDir, BackupStorage.TempFolderName) + Path.DirectorySeparatorChar;
        var suspicious = false;
        foreach (var path in paths)
        {
            ct.ThrowIfCancellationRequested();
            if (path.StartsWith(tempPrefix, StringComparison.OrdinalIgnoreCase))
                continue;

            var rel = Path.GetRelativePath(deviceDir, path);
            loc.Files.TryGetValue(rel, out var old);
            FileInfo info;
            try
            {
                info = new FileInfo(path);
                if (!info.Exists)
                {
                    // 목록에는 있었는데 사라졌다. 지운 것일 수도, 드라이브가 빠진 것일 수도 있다. 끝에서 다시 확인한다.
                    suspicious = true;
                    continue;
                }
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                suspicious = true;
                if (old is not null)
                    result[rel] = old;
                continue;
            }

            var mtime = info.LastWriteTimeUtc.Ticks;
            if (old is not null && old.Size == info.Length && old.Mtime == mtime)
            {
                result[rel] = old;
                continue;
            }

            try
            {
                var sha = await BackupStorage.HashFileAsync(path, ct);
                result[rel] = newlyHashed[rel] = new FileRecord(info.Length, mtime, sha);
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                // 다른 프로그램이 쓰고 있는 파일 등. 전에 기록이 있으면 그대로 둔다.
                suspicious = true;
                if (old is not null)
                    result[rel] = old;
            }
        }

        // 검사를 마친 시점에 위치가 여전히 같은 드라이브로 접근 가능해야 결과를 믿는다.
        if ((suspicious || paths.Count > 0) && (!IsReachable(loc) || !Directory.Exists(deviceDir)))
            return null;
        return result;
    }

    /// <summary>
    /// 저장 위치에 지금 접근할 수 있는지. 처음 기록할 때의 드라이브(볼륨 일련번호)와 다르면
    /// 같은 문자로 잡힌 다른 드라이브이므로 접근할 수 없는 것으로 본다.
    /// </summary>
    static bool IsReachable(LocationRecord loc) => IsReachable(loc.Root, loc.VolumeId);

    static bool IsReachable(string root, string? volumeId)
    {
        if (!Directory.Exists(root))
            return false;
        if (volumeId is null)
            return true;
        var now = TryGetVolumeId(root);
        return now is null || now == volumeId;
    }

    // ---------- 드라이브 식별 ----------

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool GetVolumeInformationW(
        string rootPathName, StringBuilder? volumeNameBuffer, int volumeNameSize, out uint volumeSerialNumber,
        out uint maximumComponentLength, out uint fileSystemFlags, StringBuilder? fileSystemNameBuffer, int nFileSystemNameSize);

    /// <summary>드라이브의 볼륨 일련번호. 알 수 없으면 null(네트워크 경로 등).</summary>
    static string? TryGetVolumeId(string root)
    {
        if (!OperatingSystem.IsWindows())
            return null;
        try
        {
            var drive = Path.GetPathRoot(Path.GetFullPath(root));
            if (string.IsNullOrEmpty(drive))
                return null;
            if (!drive.EndsWith(Path.DirectorySeparatorChar))
                drive += Path.DirectorySeparatorChar;
            return GetVolumeInformationW(drive, null, 0, out var serial, out _, out _, null, 0)
                ? serial.ToString("X8")
                : null;
        }
        catch (Exception e) when (e is ArgumentException or IOException or NotSupportedException)
        {
            return null;
        }
    }

    // ---------- 내부 ----------

    LocationRecord GetOrAddLocation(string root, string folder)
    {
        var normalized = NormalizeRoot(root);
        var loc = _locations.FirstOrDefault(l =>
            string.Equals(l.Root, normalized, StringComparison.OrdinalIgnoreCase) &&
            string.Equals(l.Folder, folder, StringComparison.OrdinalIgnoreCase));
        if (loc is null)
        {
            loc = new LocationRecord(normalized, folder);
            _locations.Add(loc);
        }
        return loc;
    }

    static string NormalizeRoot(string root)
    {
        var full = Path.GetFullPath(root);
        var trimmed = full.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        return trimmed.EndsWith(':') ? trimmed + Path.DirectorySeparatorChar : trimmed; // "D:\"는 그대로 둔다.
    }

    void Put(LocationRecord loc, string rel, FileRecord record)
    {
        if (loc.Files.TryGetValue(rel, out var old))
            RemoveFromLookup(old.Sha, loc, rel);
        loc.Files[rel] = record;
        if (!_byHash.TryGetValue(record.Sha, out var list))
            _byHash[record.Sha] = list = [];
        list.Add((loc, rel));
    }

    void RemoveFromLookup(string sha, LocationRecord loc, string rel)
    {
        if (_byHash.TryGetValue(sha, out var list))
        {
            list.RemoveAll(p => p.Loc == loc && string.Equals(p.Rel, rel, StringComparison.OrdinalIgnoreCase));
            if (list.Count == 0)
                _byHash.Remove(sha);
        }
    }

    void RebuildLookup()
    {
        _byHash.Clear();
        foreach (var loc in _locations)
        {
            foreach (var (rel, rec) in loc.Files)
            {
                if (!_byHash.TryGetValue(rec.Sha, out var list))
                    _byHash[rec.Sha] = list = [];
                list.Add((loc, rel));
            }
        }
    }

    void Load()
    {
        if (!TryLoadSnapshot(_snapshotPath))
        {
            // 본 파일이 깨졌으면 직전 판을 쓴다.
            if (File.Exists(_snapshotPath))
            {
                try { File.Copy(_snapshotPath, $"{_snapshotPath}.broken-{DateTime.Now:yyyyMMdd-HHmmss}", overwrite: true); }
                catch (IOException) { }
            }
            _locations.Clear();
            _deleted.Clear();
            if (File.Exists(_backupPath) && TryLoadSnapshot(_backupPath))
            {
                LoadWarning = "백업 기록 파일이 손상되어 직전 기록으로 복구했습니다.";
            }
            else if (File.Exists(_snapshotPath) || File.Exists(_backupPath))
            {
                _locations.Clear();
                _deleted.Clear();
                LoadWarning = "백업 기록 파일이 손상되었습니다. 저장된 사진은 다음 백업 때 다시 검사하지만, PC에서 지운 파일의 기록은 복구하지 못했습니다.";
            }
        }

        var lines = 0;
        var torn = false;
        if (File.Exists(_logPath))
        {
            try
            {
                var bytes = File.ReadAllBytes(_logPath);
                torn = bytes.Length > 0 && bytes[^1] != (byte)'\n';
                foreach (var line in Encoding.UTF8.GetString(bytes).Split('\n'))
                {
                    if (line.Length == 0)
                        continue;
                    lines++;
                    LogLine? entry;
                    try
                    {
                        entry = JsonSerializer.Deserialize<LogLine>(line, Json);
                    }
                    catch (JsonException)
                    {
                        continue; // 쓰는 도중 꺼져 잘린 줄
                    }
                    if (entry is { Op: "key" })
                    {
                        _phoneKeys[entry.P] = entry.H;
                    }
                    else if (entry is { Op: "add" })
                    {
                        var loc = GetOrAddLocation(entry.Root, entry.Folder);
                        loc.VolumeId ??= entry.Vol;
                        loc.Files[entry.P] = new FileRecord(entry.S, entry.T, entry.H);
                        _deleted.Remove(entry.H);
                    }
                }
            }
            catch (IOException)
            {
                LoadWarning ??= "백업 기록의 일부를 읽지 못했습니다. 다음 백업 때 다시 검사합니다.";
            }
        }

        RebuildLookup();
        // 잘린 줄이 있으면 다음 기록이 그 뒤에 붙어 깨지지 않도록 바로 한 파일로 합친다.
        if (lines >= CompactAfterLines || torn)
            WriteSnapshot();
    }

    bool TryLoadSnapshot(string path)
    {
        if (!File.Exists(path))
            return path == _snapshotPath; // 처음 실행: 기록 없음은 정상
        try
        {
            var snap = JsonSerializer.Deserialize<IndexFile>(File.ReadAllBytes(path), Json);
            if (snap is null)
                return false;
            foreach (var l in snap.Locations)
            {
                var loc = new LocationRecord(l.Root, l.Folder) { VolumeId = l.Vol };
                foreach (var f in l.Files)
                    loc.Files[f.P] = new FileRecord(f.S, f.T, f.H);
                _locations.Add(loc);
            }
            foreach (var d in snap.Deleted)
                _deleted.Add(d);
            foreach (var (k, h) in snap.Keys)
                _phoneKeys[k] = h;
            return true;
        }
        catch (Exception e) when (e is JsonException or IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }

    /// <summary>
    /// 전체 기록을 한 파일로 쓰고 로그를 비운다. 디스크까지 확실히 쓴 뒤 바꿔치기하고, 직전 판은 .bak으로 남긴다.
    /// </summary>
    void WriteSnapshot()
    {
        var snap = new IndexFile
        {
            Locations = _locations.Select(l => new LocationDto
            {
                Root = l.Root,
                Folder = l.Folder,
                Vol = l.VolumeId,
                Files = l.Files.Select(f => new FileDto { P = f.Key, S = f.Value.Size, T = f.Value.Mtime, H = f.Value.Sha }).ToList(),
            }).ToList(),
            Deleted = _deleted.Order(StringComparer.Ordinal).ToList(),
            Keys = new Dictionary<string, string>(_phoneKeys),
        };
        var tmp = _snapshotPath + ".tmp";
        using (var stream = new FileStream(tmp, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            JsonSerializer.Serialize(stream, snap, Json);
            stream.Flush(flushToDisk: true);
        }
        if (File.Exists(_snapshotPath))
            File.Replace(tmp, _snapshotPath, _backupPath, ignoreMetadataErrors: true);
        else
            File.Move(tmp, _snapshotPath);
        if (File.Exists(_logPath))
            File.Delete(_logPath);
    }

    void AppendLog(IEnumerable<LogLine> lines)
    {
        using var stream = new FileStream(_logPath, FileMode.Append, FileAccess.Write, FileShare.Read);
        foreach (var line in lines)
        {
            stream.Write(JsonSerializer.SerializeToUtf8Bytes(line, Json));
            stream.WriteByte((byte)'\n');
        }
        stream.Flush(flushToDisk: true);
    }

    sealed class LocationRecord(string root, string folder)
    {
        public string Root { get; } = root;
        public string Folder { get; set; } = folder;
        /// <summary>처음 기록할 때의 드라이브 볼륨 일련번호. 같은 문자로 다른 드라이브가 잡혔는지 알아보는 데 쓴다.</summary>
        public string? VolumeId { get; set; }
        /// <summary>기기 폴더 기준 경로 → 파일 기록.</summary>
        public Dictionary<string, FileRecord> Files { get; set; } = new(StringComparer.OrdinalIgnoreCase);
    }

    sealed record FileRecord(long Size, long Mtime, string Sha);

    sealed record LogLine(string Op, string Root, string Folder, string P, long S, long T, string H, string? Vol = null);

    sealed class IndexFile
    {
        public int SchemaVersion { get; set; } = 1;
        public List<LocationDto> Locations { get; set; } = [];
        public List<string> Deleted { get; set; } = [];
        public Dictionary<string, string> Keys { get; set; } = [];
    }

    sealed class LocationDto
    {
        public string Root { get; set; } = "";
        public string Folder { get; set; } = "";
        public string? Vol { get; set; }
        public List<FileDto> Files { get; set; } = [];
    }

    sealed class FileDto
    {
        public string P { get; set; } = "";
        public long S { get; set; }
        public long T { get; set; }
        public string H { get; set; } = "";
    }
}
