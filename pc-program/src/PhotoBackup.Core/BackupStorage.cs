using System.Buffers;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace PhotoBackup.Core;

/// <summary>Skipped: 어느 저장 위치든 이미 백업되어 있음. Deleted: PC에서 지운 파일이라 전체 백업에서 받지 않음.</summary>
public enum StoreOutcome { Saved, Skipped, Deleted }

/// <summary>Full: 전체 백업(PC에서 지운 파일은 받지 않음). Selective: 선택 백업(지운 파일도 다시 받고 삭제 기록에서 뺌).</summary>
public enum BackupMode { Full, Selective }

/// <param name="RelativePath">지금 저장 위치 기준 경로(예: 아빠 폰/2026/12/IMG_0001.jpg). 다른 저장 위치에 있으면 전체 경로. Deleted면 빈 값.</param>
public sealed record StoreResult(StoreOutcome Outcome, string RelativePath);

public sealed record FileReceivedEventArgs(string DeviceName, string RelativePath, StoreOutcome Outcome, DateTimeOffset At);

/// <summary>저장 위치가 없거나 접근할 수 없음.</summary>
public sealed class StorageUnavailableException(string code, string message) : Exception(message)
{
    public string Code { get; } = code;
}

/// <summary>받은 파일이 올바르지 않음(손상 등).</summary>
public sealed class UploadRejectedException(string code, int status, string message) : Exception(message)
{
    public string Code { get; } = code;
    public int Status { get; } = status;
}

/// <summary>
/// 받은 파일을 "저장 위치\기기 이름\연도\월"에 저장한다.
/// 기존 파일은 덮어쓰거나 지우지 않는다. 지우는 것은 이 프로그램이 만든 임시 파일뿐이다.
/// </summary>
public sealed class BackupStorage
{
    /// <summary>전송 중인 파일을 두는 숨김 폴더. 정식 이름으로 바꾸기 전까지 여기에 있다.</summary>
    public const string TempFolderName = ".photobackup-temp";

    const int MaxFileNameLength = 150;

    readonly SettingsStore _settings;
    readonly BackupIndex _index;
    readonly TimeProvider _time;

    public BackupStorage(SettingsStore settings, BackupIndex index, TimeProvider time)
    {
        _settings = settings;
        _index = index;
        _time = time;
    }

    public BackupIndex Index => _index;

    /// <summary>
    /// 기기 번호로 지금 등록 정보를 다시 읽는다. 요청을 인증한 뒤 받기 전에 이름이 바뀌었을 수 있으므로,
    /// 폴더를 정할 때는 이것으로 최신 이름을 쓴다. 등록이 해제되었으면 null.
    /// </summary>
    public Func<string, RegisteredDevice?>? ResolveDevice { get; set; }

    /// <summary>
    /// 백업을 시작하기 전에 이 기기의 모든 저장 위치를 검사해 기록을 실제 파일과 맞춘다.
    /// </summary>
    public Task<ScanResult> ScanAsync(RegisteredDevice device, CancellationToken ct)
    {
        if (CheckReady() is { } problem)
            throw new StorageUnavailableException(problem.Code, problem.Message);
        return _index.For(device.Id).ScanAsync(() => (ResolveDevice?.Invoke(device.Id) ?? device).Name, _settings.SaveLocation, ct);
    }

    /// <summary>파일을 저장했거나 이미 있어 건너뛰었을 때. 통신 스레드에서 온다.</summary>
    public event EventHandler<FileReceivedEventArgs>? FileReceived;

    /// <summary>1970년 이후 밀리초 값이 날짜로 바꿀 수 있는 범위(서기 1~9999년)인지.</summary>
    public static bool IsValidTimestamp(long ms) =>
        ms >= DateTimeOffset.MinValue.ToUnixTimeMilliseconds() && ms <= DateTimeOffset.MaxValue.ToUnixTimeMilliseconds();

    /// <summary>예전 형식의 임시 파일(32자리 16진수.part). 이어받기에 쓰지 않으므로 바로 지운다.</summary>
    static readonly Regex OldTempFilePattern = new(@"^[0-9a-f]{32}\.part$", RegexOptions.CultureInvariant);
    /// <summary>이어받기용 임시 파일(파일 내용의 SHA-256 64자리.part).</summary>
    static readonly Regex ResumableTempFilePattern = new(@"^[0-9A-F]{64}\.part$", RegexOptions.CultureInvariant);

    /// <summary>전송이 끊긴 미완성 파일을 이어받기용으로 남겨 두는 기간. 지나면 정리한다.</summary>
    public static readonly TimeSpan PartialKeepTime = TimeSpan.FromDays(7);

    /// <summary>
    /// 전송이 끊겨 남은 미완성 임시 파일을 정리한다. 프로그램을 시작할 때 한 번 부른다.
    /// 저장 위치\기기 이름\.photobackup-temp 안에서 이 프로그램이 만든 이름의 파일만 지운다.
    /// 이어받을 수 있는 파일은 마지막으로 받은 뒤 7일이 지난 것만 지운다.
    /// 백업된 사진·동영상과 다른 파일은 절대 건드리지 않는다. 지운 개수를 돌려준다.
    /// </summary>
    public int CleanupTempFiles()
    {
        if (CheckReady() is not null)
            return 0;
        var removed = 0;
        try
        {
            foreach (var deviceDir in Directory.EnumerateDirectories(_settings.SaveLocation!))
            {
                var tempDir = Path.Combine(deviceDir, TempFolderName);
                if (!Directory.Exists(tempDir))
                    continue;
                foreach (var file in Directory.EnumerateFiles(tempDir))
                {
                    var name = Path.GetFileName(file);
                    var expired = ResumableTempFilePattern.IsMatch(name)
                        && _time.GetUtcNow().UtcDateTime - File.GetLastWriteTimeUtc(file) > PartialKeepTime;
                    if (!OldTempFilePattern.IsMatch(name) && !expired)
                        continue;
                    try
                    {
                        File.Delete(file);
                        removed++;
                    }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
            }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        return removed;
    }

    /// <summary>이어받기: 이 기기가 보내다 끊긴 파일을 PC가 얼마나 받아 두었는지(바이트). 없으면 0.</summary>
    public long PartialLength(RegisteredDevice device, string sha256)
    {
        if (CheckReady() is not null || sha256.Length != 64 || !sha256.All(Uri.IsHexDigit))
            return 0;
        var path = Path.Combine(_settings.SaveLocation!, device.Name, TempFolderName, sha256.ToUpperInvariant() + ".part");
        try
        {
            return File.Exists(path) ? new FileInfo(path).Length : 0;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            return 0;
        }
    }

    readonly System.Collections.Concurrent.ConcurrentDictionary<string, (string Code, string Message, DateTimeOffset At)> _lastErrors = new();

    /// <summary>
    /// 백업 전체를 멈추게 한 오류(용량 부족 등)를 기기별로 잠시 기억한다.
    /// 큰 파일을 받다가 거절하면 휴대폰에는 '연결 끊김'으로만 보이므로, 휴대폰이 /me로 다시 물어 진짜 이유를 알게 한다.
    /// </summary>
    public void RememberError(RegisteredDevice device, string code, string message) =>
        _lastErrors[device.Id] = (code, message, _time.GetUtcNow());

    /// <summary>문제가 풀렸음을 확인했을 때(파일을 저장했거나 새로 검사를 시작할 때) 기억한 오류를 지운다.</summary>
    public void ClearError(RegisteredDevice device) => _lastErrors.TryRemove(device.Id, out _);

    /// <summary>
    /// 같은 기기가 같은 내용을 보내는 요청은 한 번에 하나만 처리한다(임시 파일을 서로 망가뜨리지 않게).
    /// 휴대폰은 파일을 하나씩 보내므로, 같은 파일의 새 요청이 오면 예전 요청은 끊긴 연결(와이파이 끊김 등)이 남은 것이다.
    /// 그래서 새 요청이 예전 요청을 끝내게 하고, 예전 요청이 완전히 정리된 뒤에 받는다.
    /// </summary>
    readonly System.Collections.Concurrent.ConcurrentDictionary<string, Receiving> _receiving = new();

    sealed class Receiving(CancellationToken requestAborted)
    {
        public readonly CancellationTokenSource Cts = CancellationTokenSource.CreateLinkedTokenSource(requestAborted);
        public readonly TaskCompletionSource Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }

    /// <summary>기기 이름을 바꾸는 중인 기기. 그동안은 그 기기의 파일을 받지 않는다(폴더를 옮기는 중이므로).</summary>
    readonly System.Collections.Concurrent.ConcurrentDictionary<string, byte> _blocked = new();

    /// <summary>이 기기의 파일을 받는 중이 아니면 받기를 잠시 막고 true. 받는 중이면 false.</summary>
    internal bool TryBlock(string deviceId)
    {
        if (!_blocked.TryAdd(deviceId, 0))
            return false;
        if (_receiving.Keys.Any(k => k.StartsWith(deviceId + ":", StringComparison.Ordinal)))
        {
            _blocked.TryRemove(deviceId, out _);
            return false;
        }
        return true;
    }

    internal void Unblock(string deviceId) => _blocked.TryRemove(deviceId, out _);

    /// <summary>예전 요청이 정리되기를 기다리는 최대 시간. 넘으면 upload_busy.</summary>
    internal static TimeSpan SupersedeWait = TimeSpan.FromSeconds(15);

    /// <summary>이 시간 동안 휴대폰에서 한 바이트도 오지 않으면 받기를 멈춘다(받은 데까지는 남긴다).</summary>
    internal static TimeSpan ReceiveIdleTimeout = TimeSpan.FromMinutes(2);

    /// <summary>최근 2분 안의 오류. 없으면 null.</summary>
    public (string Code, string Message)? RecentError(RegisteredDevice device) =>
        _lastErrors.TryGetValue(device.Id, out var e) && _time.GetUtcNow() - e.At < TimeSpan.FromMinutes(2)
            ? (e.Code, e.Message)
            : null;

    /// <summary>저장할 수 있는 상태면 null, 아니면 안내 문구.</summary>
    public (string Code, string Message)? CheckReady()
    {
        var root = _settings.SaveLocation;
        if (root is null)
            return ("no_save_location", "PC 프로그램에서 저장 위치를 먼저 지정해 주세요.");
        if (!Directory.Exists(root))
            return ("save_location_unavailable", "PC의 저장 위치에 접근할 수 없습니다. 외장 드라이브라면 PC에 연결되어 있는지 확인하세요.");
        return null;
    }

    public async Task<StoreResult> StoreAsync(
        RegisteredDevice device,
        string originalName,
        DateTimeOffset takenAt,
        DateTimeOffset? modifiedAt,
        string expectedSha256,
        long contentLength,
        Stream body,
        BackupMode mode,
        CancellationToken ct,
        long offset = 0)
    {
        if (CheckReady() is { } problem)
            throw new StorageUnavailableException(problem.Code, problem.Message);

        // 받기·검증·옮기기가 끝날 때까지 같은 (기기, 내용)의 요청은 하나만 처리한다.
        var receivingKey = device.Id + ":" + expectedSha256.ToUpperInvariant();
        var mine = new Receiving(ct);
        for (var tries = 0; !_receiving.TryAdd(receivingKey, mine); tries++)
        {
            if (tries >= 3 || !_receiving.TryGetValue(receivingKey, out var old))
            {
                if (tries >= 3)
                    throw new UploadRejectedException("upload_busy", 409, "같은 파일을 이미 받는 중입니다. 잠시 후 다시 시도해 주세요.");
                continue;
            }
            // 예전 요청(끊긴 연결)을 멈추게 하고 정리될 때까지 기다린다. 옮기는 중이면 그 일은 끝까지 마친다.
            old.Cts.Cancel();
            await Task.WhenAny(old.Done.Task, Task.Delay(SupersedeWait, ct));
            ct.ThrowIfCancellationRequested();
            if (!old.Done.Task.IsCompleted)
                throw new UploadRejectedException("upload_busy", 409, "같은 파일을 이미 받는 중입니다. 잠시 후 다시 시도해 주세요.");
        }
        try
        {
            if (_blocked.ContainsKey(device.Id))
                throw new UploadRejectedException("device_busy", 409, "PC에서 이 기기의 이름을 바꾸는 중입니다. 잠시 후 다시 시도해 주세요.");
            // 이 시점부터 끝날 때까지는 이름이 바뀌지 않는다(이름 변경은 받는 중인 기기를 막지 못하고 거절된다). 최신 이름으로 저장한다.
            if (ResolveDevice is { } resolve)
                device = resolve(device.Id)
                    ?? throw new UploadRejectedException("unauthorized", 401, "이 휴대폰은 PC에서 등록이 해제되었습니다. 다시 연결해 주세요.");
            var result = await StoreCoreAsync(device, originalName, takenAt, modifiedAt, expectedSha256, contentLength, body, mode, mine.Cts.Token, offset);
            if (result.Outcome != StoreOutcome.Deleted)
                ClearError(device); // 저장(또는 확인)에 성공했으니 예전 오류는 더 이상 이유가 아니다.
            return result;
        }
        finally
        {
            _receiving.TryRemove(new KeyValuePair<string, Receiving>(receivingKey, mine));
            mine.Done.TrySetResult();
            mine.Cts.Dispose();
        }
    }

    async Task<StoreResult> StoreCoreAsync(
        RegisteredDevice device,
        string originalName,
        DateTimeOffset takenAt,
        DateTimeOffset? modifiedAt,
        string expectedSha256,
        long contentLength,
        Stream body,
        BackupMode mode,
        CancellationToken ct,
        long offset)
    {
        var root = _settings.SaveLocation!;
        var deviceDir = Path.Combine(root, device.Name);
        var local = takenAt.ToLocalTime();
        var targetDir = Path.Combine(deviceDir, local.Year.ToString("D4"), local.Month.ToString("D2"));
        var tempDir = Path.Combine(deviceDir, TempFolderName);
        // 이 요청이 기기 폴더·임시 폴더를 새로 만들었는지 기억해 두었다가, 저장하지 않고 끝나면 빈 폴더를 치운다.
        var createdDeviceDir = !Directory.Exists(deviceDir);
        var createdTempDir = !Directory.Exists(tempDir);
        var tempInfo = Directory.CreateDirectory(tempDir);
        tempInfo.Attributes |= FileAttributes.Hidden;
        var saved = false;

        // 임시 파일 이름을 내용의 해시로 정해, 끊긴 전송을 다음에 이어서 받을 수 있게 한다.
        var temp = Path.Combine(tempDir, expectedSha256.ToUpperInvariant() + ".part");
        // 끝까지 받았거나 받은 내용을 쓸 수 없으면 true(임시 파일을 지운다). 도중에 끊기면 false(이어받기용으로 남긴다).
        var discardTemp = false;
        // 다 받고 내용까지 확인했는지. 그 뒤 저장 단계에서 실패하면(쓰기 권한 없음 등) 다 받은 임시 파일을 남겨 다시 받지 않게 한다.
        var verified = false;
        try
        {
            long written;
            string actualHash;
            try
            {
                (written, actualHash) = await ReceiveAsync(body, temp, offset, ct);
            }
            catch (Exception e) when (IsDiskFull(e))
            {
                discardTemp = true; // 공간이 부족한 디스크에 미완성 파일을 남기지 않는다.
                throw;
            }
            discardTemp = true;

            if (written != offset + contentLength)
                throw new UploadRejectedException("incomplete", 400, "파일을 끝까지 받지 못했습니다. 다시 시도해 주세요.");
            if (!actualHash.Equals(expectedSha256, StringComparison.OrdinalIgnoreCase))
                throw new UploadRejectedException("hash_mismatch", 422, "전송 중 파일이 손상되었습니다. 다시 시도해 주세요.");
            verified = true;

            // 어느 저장 위치에든 이미 있으면 다시 저장하지 않는다(같은 사진이 두 곳에 생기지 않게).
            var index = _index.For(device.Id);
            var known = await index.GetAsync(actualHash, ct);
            if (known.State == HashState.BackedUp && (File.Exists(known.Where) || !known.Reachable))
                return Done(device, root, known.Where!, StoreOutcome.Skipped);
            if (known.State == HashState.Deleted && mode == BackupMode.Full)
                return Done(device, root, null, StoreOutcome.Deleted);

            // 실제로 저장할 때만 연·월 폴더를 만든다(건너뛸 파일 때문에 빈 폴더가 생기지 않게).
            Directory.CreateDirectory(targetDir);
            var safeName = SafeFileName(originalName);
            var stem = Path.GetFileNameWithoutExtension(safeName);
            var ext = Path.GetExtension(safeName);

            for (var i = 0; i < 100_000; i++)
            {
                var candidate = Path.Combine(targetDir, i == 0 ? safeName : $"{stem} ({i}){ext}");
                if (File.Exists(candidate))
                {
                    // 같은 이름에 같은 내용이면 이미 백업된 것. 내용이 다르면 번호를 붙여 둘 다 보관한다.
                    if (new FileInfo(candidate).Length == written && await HashExistingAsync(candidate, ct) == actualHash)
                    {
                        await index.RecordAsync(root, device.Name, candidate, actualHash);
                        return Done(device, root, candidate, StoreOutcome.Skipped);
                    }
                    continue;
                }

                try
                {
                    File.Move(temp, candidate, overwrite: false);
                    saved = true;
                    // 수정 시각은 옮긴 뒤에 맞춘다(임시 파일에 옛 시각을 붙이면 '7일 지난 미완성 파일'로 오해해 지울 수 있다).
                    if (modifiedAt is { } m)
                    {
                        try { File.SetLastWriteTimeUtc(candidate, m.UtcDateTime); }
                        catch (IOException) { }
                        catch (UnauthorizedAccessException) { }
                    }
                    await index.RecordAsync(root, device.Name, candidate, actualHash);
                    return Done(device, root, candidate, StoreOutcome.Saved);
                }
                catch (IOException) when (File.Exists(candidate))
                {
                    i--; // 같은 순간 다른 전송이 같은 이름을 차지했다. 이 이름을 다시 검사한다.
                }
            }
            throw new IOException("저장할 파일 이름을 정하지 못했습니다.");
        }
        catch (Exception e) when (verified && !IsDiskFull(e)
            && e is UnauthorizedAccessException or IOException or OperationCanceledException)
        {
            discardTemp = false; // 다 받은 내용은 남겨 둔다. 다음에 휴대폰은 나머지 0바이트만 보내면 된다.
            throw;
        }
        finally
        {
            try
            {
                if (discardTemp && File.Exists(temp))
                    File.Delete(temp);
                // 건너뛴 파일 때문에 새 저장 위치에 빈 폴더가 남지 않게 한다. 이 요청이 만든 빈 폴더만 지운다.
                if (!saved && createdTempDir && Directory.Exists(tempDir) && !Directory.EnumerateFileSystemEntries(tempDir).Any())
                    Directory.Delete(tempDir);
                if (!saved && createdDeviceDir && Directory.Exists(deviceDir) && !Directory.EnumerateFileSystemEntries(deviceDir).Any())
                    Directory.Delete(deviceDir);
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
    }

    StoreResult Done(RegisteredDevice device, string root, string? fullPath, StoreOutcome outcome)
    {
        var relative = DisplayPath(root, fullPath);
        FileReceived?.Invoke(this, new FileReceivedEventArgs(device.Name, relative, outcome, _time.GetUtcNow()));
        return new StoreResult(outcome, relative);
    }

    /// <summary>지금 저장 위치 안이면 "아빠 폰/2026/12/a.jpg", 다른 저장 위치면 전체 경로.</summary>
    static string DisplayPath(string root, string? fullPath)
    {
        if (fullPath is null)
            return "";
        var rootWithSep = Path.TrimEndingDirectorySeparator(Path.GetFullPath(root)) + Path.DirectorySeparatorChar;
        var full = Path.GetFullPath(fullPath);
        return full.StartsWith(rootWithSep, StringComparison.OrdinalIgnoreCase)
            ? full[rootWithSep.Length..].Replace('\\', '/')
            : full;
    }

    /// <summary>
    /// 받은 내용을 임시 파일에 쓰며 해시를 계산한다. offset이 0보다 크면 이미 받아 둔 앞부분 뒤에 이어 쓴다.
    /// 반환하는 크기와 해시는 파일 전체 기준이다.
    /// </summary>
    static async Task<(long Written, string Sha256)> ReceiveAsync(Stream body, string path, long offset, CancellationToken ct)
    {
        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var buffer = ArrayPool<byte>.Shared.Rent(1 << 17);
        long written = 0;
        try
        {
            FileStream file;
            try
            {
                file = new FileStream(path, offset > 0 ? FileMode.Open : FileMode.Create, FileAccess.ReadWrite, FileShare.None, bufferSize: 1, useAsync: true); // 버퍼 없이 바로 써서, 끊겨도 받은 데까지 정확히 남는다.
            }
            catch (FileNotFoundException)
            {
                throw new UploadRejectedException("offset_mismatch", 409, "이어받을 파일이 PC에 없습니다. 처음부터 다시 보냅니다.");
            }
            catch (IOException e) when ((e.HResult & 0xFFFF) is 0x20 or 0x21) // 공유 위반·잠금 위반
            {
                throw new UploadRejectedException("upload_busy", 409, "같은 파일을 이미 받는 중입니다. 잠시 후 다시 시도해 주세요.");
            }
            await using var _ = file;
            if (offset > 0)
            {
                if (file.Length != offset)
                    throw new UploadRejectedException("offset_mismatch", 409, "이어받을 위치가 맞지 않습니다. 처음부터 다시 보냅니다.");
                // 이미 받아 둔 앞부분을 해시에 넣는다.
                int r;
                while ((r = await file.ReadAsync(buffer.AsMemory(0, buffer.Length), ct)) > 0)
                {
                    sha.AppendData(buffer, 0, r);
                    written += r;
                }
                file.Seek(0, SeekOrigin.End);
            }
            // 연결이 반쯤 끊겨(와이파이 끊김) 데이터가 오지 않으면 오래 기다리지 않고 멈춘다. 받은 데까지는 남는다.
            using var idle = CancellationTokenSource.CreateLinkedTokenSource(ct);
            int read;
            while (true)
            {
                idle.CancelAfter(ReceiveIdleTimeout);
                read = await body.ReadAsync(buffer.AsMemory(0, buffer.Length), idle.Token);
                if (read <= 0)
                    break;
                sha.AppendData(buffer, 0, read);
                await file.WriteAsync(buffer.AsMemory(0, read), ct);
                written += read;
            }
            await file.FlushAsync(ct);
            file.Flush(flushToDisk: true); // 정식 이름으로 옮기기 전에 디스크까지 확실히 쓴다.
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(buffer);
        }
        return (written, Convert.ToHexString(sha.GetHashAndReset()));
    }

    /// <summary>이미 있는 백업 파일의 해시. 다른 프로그램이 잠그고 있으면 그 파일만 실패로 알린다.</summary>
    static async Task<string> HashExistingAsync(string path, CancellationToken ct)
    {
        try
        {
            return await HashFileAsync(path, ct);
        }
        catch (IOException e) when (!IsDiskFull(e) && e is not FileNotFoundException)
        {
            throw new UploadRejectedException("file_busy", 409,
                "PC에 있는 같은 이름의 파일을 다른 프로그램이 사용 중입니다. 잠시 후 다시 시도해 주세요.");
        }
    }

    public static async Task<string> HashFileAsync(string path, CancellationToken ct)
    {
        await using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1 << 16, useAsync: true);
        return Convert.ToHexString(await SHA256.HashDataAsync(file, ct));
    }

    /// <summary>휴대폰이 보낸 파일 이름을 윈도우에서 안전한 이름으로 바꾼다. 폴더 경로는 버린다.</summary>
    public static string SafeFileName(string? name)
    {
        var s = (name ?? "").Replace('\\', '/');
        s = s[(s.LastIndexOf('/') + 1)..].Normalize(NormalizationForm.FormC);

        var invalid = Path.GetInvalidFileNameChars();
        var sb = new StringBuilder(s.Length);
        foreach (var c in s)
            sb.Append(invalid.Contains(c) || char.IsControl(c) ? '_' : c);
        s = sb.ToString().Trim().TrimEnd('.', ' ');

        if (s.Length == 0 || s.Trim('.').Length == 0)
            s = "file";

        var stem = Path.GetFileNameWithoutExtension(s);
        var ext = Path.GetExtension(s);
        if (ext.Length > 16)
        {
            stem = s;
            ext = "";
        }
        if (IsReservedName(stem.Split('.')[0]))
            stem = "_" + stem;
        if (stem.Length + ext.Length > MaxFileNameLength)
            stem = stem[..(MaxFileNameLength - ext.Length)];
        if (stem.Length == 0)
            stem = "file";
        return stem + ext;
    }

    static bool IsReservedName(string stem)
    {
        var t = stem.TrimEnd().ToUpperInvariant();
        return t is "CON" or "PRN" or "AUX" or "NUL"
            || (t.Length == 4 && (t.StartsWith("COM") || t.StartsWith("LPT")) && t[3] is >= '1' and <= '9');
    }

    /// <summary>디스크가 가득 차서 난 오류인지.</summary>
    public static bool IsDiskFull(Exception ex)
    {
        for (var e = ex; e is not null; e = e.InnerException)
        {
            var code = e.HResult & 0xFFFF;
            if (e is IOException && code is 0x70 or 0x27) // ERROR_DISK_FULL, ERROR_HANDLE_DISK_FULL
                return true;
        }
        return false;
    }
}
