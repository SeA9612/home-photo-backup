namespace PhotoBackup.Core;

public enum RenameResultCode { Success, NotFound, InvalidName, NameTaken, Busy, FolderExists, FolderInUse, LocationUnavailable }

public sealed record RenameResult(RenameResultCode Code, string Message, RegisteredDevice? Device = null);

/// <summary>
/// 기기 이름 변경과 등록 해제. PC 화면과 휴대폰 앱(통신규약의 /me/name, DELETE /me)이 함께 쓴다.
/// 백업 파일은 지우거나 고치지 않는다. 이름을 바꾸면 지금 저장 위치의 기기 폴더 이름만 바꾼다(설계안 3항).
/// </summary>
public sealed class DeviceManager(SettingsStore settings, DeviceRegistry devices, BackupIndex index, BackupStorage storage)
{
    readonly SemaphoreSlim _gate = new(1, 1);

    public async Task<RenameResult> RenameAsync(string deviceId, string? input)
    {
        if (!DeviceNameRules.TryNormalize(input, out var name, out var error))
            return new(RenameResultCode.InvalidName, error);

        await _gate.WaitAsync();
        try
        {
            var device = devices.Find(deviceId);
            if (device is null)
                return new(RenameResultCode.NotFound, "등록된 기기를 찾을 수 없습니다.");
            if (device.Name == name)
                return new(RenameResultCode.Success, "", device);
            if (devices.IsNameTaken(name, deviceId))
                return new(RenameResultCode.NameTaken, $"'{name}' 이름은 이미 다른 기기가 쓰고 있습니다. 다른 이름을 입력해 주세요.");

            var root = settings.SaveLocation;
            // 저장 위치가 빠져 있거나 다른 드라이브가 같은 문자로 잡혀 있으면 폴더를 옮길 수 없다.
            // 기록만 새 이름으로 바꾸면 나중에 예전 폴더의 사진을 지운 것으로 잘못 볼 수 있으므로 거절한다.
            if (root is not null && !await index.For(deviceId).IsRootReachableAsync(root))
                return new(RenameResultCode.LocationUnavailable,
                    "PC의 저장 위치에 접근할 수 없어 이름을 바꾸지 못했습니다. 외장 드라이브라면 연결한 뒤 다시 시도해 주세요.");
            if (await FolderUsedByOtherDeviceAsync(deviceId, name))
                return new(RenameResultCode.FolderExists,
                    $"예전에 다른 기기가 '{name}' 폴더에 백업한 기록이 있어 이 이름은 쓸 수 없습니다. 다른 이름을 입력해 주세요.");
            if (!storage.TryBlock(deviceId))
                return new(RenameResultCode.Busy, "이 기기가 지금 백업 중입니다. 백업이 끝난 뒤 다시 시도해 주세요.");

            try
            {
                string? oldDir = null, newDir = null;
                var caseOnly = DeviceNameRules.SameName(device.Name, name);
                if (root is not null)
                {
                    oldDir = Path.Combine(root, device.Name);
                    newDir = Path.Combine(root, name);
                    if (!caseOnly && Directory.Exists(newDir))
                        return new(RenameResultCode.FolderExists,
                            $"저장 위치에 '{name}' 폴더가 이미 있습니다. 다른 이름을 쓰거나 그 폴더를 먼저 정리해 주세요.");
                }

                // 순서가 중요하다: 이름 → 폴더 → 기록. 도중에 프로그램이 꺼져도 예전 폴더의 기록은 남아 있어
                // 다음 검사에서 사진을 지운 것으로 보지 않는다(폴더가 없으면 판단을 보류하고, 옮겨진 폴더는 새 이름으로 다시 읽는다).
                if (!devices.Rename(deviceId, name))
                    return new(RenameResultCode.NameTaken, $"'{name}' 이름은 이미 다른 기기가 쓰고 있습니다.");

                if (oldDir is not null && Directory.Exists(oldDir))
                {
                    try
                    {
                        MoveDirectory(oldDir, newDir!, caseOnly);
                    }
                    catch (Exception e) when (e is IOException or UnauthorizedAccessException)
                    {
                        devices.Rename(deviceId, device.Name);
                        return new(RenameResultCode.FolderInUse,
                            "PC에서 기기 폴더를 사용 중이라 이름을 바꾸지 못했습니다. 탐색기나 사진 보기 프로그램을 닫고 다시 시도해 주세요.");
                    }
                }

                // 지금 저장 위치의 기록을 새 폴더 이름에 맞춘다. 다른 저장 위치는 예전 폴더 이름 그대로 기록에 남는다.
                if (root is not null)
                {
                    await index.For(deviceId).RenameFolderAsync(root, device.Name, name);
                    await index.For(deviceId).RegisterLocationAsync(root, name);
                }
                return new(RenameResultCode.Success, "", devices.Find(deviceId));
            }
            finally
            {
                storage.Unblock(deviceId);
            }
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>다른 기기(해제한 기기 포함)의 기록에 이 이름의 기기 폴더가 있는지. 있으면 나중에 두 기기의 파일이 한 폴더에 섞인다.</summary>
    async Task<bool> FolderUsedByOtherDeviceAsync(string deviceId, string name)
    {
        foreach (var id in devices.AllIds())
        {
            if (id == deviceId)
                continue;
            foreach (var l in await index.For(id).SummaryAsync())
            {
                if (DeviceNameRules.SameName(l.Folder, name))
                    return true;
            }
        }
        return false;
    }

    /// <summary>등록을 해제한다. 그 기기는 더 이상 연결할 수 없다. 백업 파일과 기록(삭제 기록 포함)은 그대로 둔다.</summary>
    public async Task<bool> UnregisterAsync(string deviceId)
    {
        // 이름 변경과 겹치지 않게 한다.
        await _gate.WaitAsync();
        try
        {
            return devices.Remove(deviceId);
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// 저장 위치 기록 지우기(모든 기기). 파일은 건드리지 않고 그 위치의 파일 목록만 지운다. 삭제 기록은 유지한다.
    /// </summary>
    public async Task<int> ForgetLocationAsync(string root)
    {
        // 지금 저장 위치이면 기기 폴더 항목은 남기고 파일 목록만 비워, 다음 검사에서 (예전 이름의 폴더까지) 다시 읽게 한다.
        var current = settings.SaveLocation is { } cur &&
            string.Equals(Path.TrimEndingDirectorySeparator(Path.GetFullPath(cur)), Path.TrimEndingDirectorySeparator(Path.GetFullPath(root)), StringComparison.OrdinalIgnoreCase);
        var removed = 0;
        foreach (var id in devices.AllIds())
            removed += await index.For(id).ForgetLocationAsync(root, keepFolders: current);
        return removed;
    }

    /// <summary>모든 기기의 기록에 있는 저장 위치(루트) 목록과 위치마다 기록된 파일 수.</summary>
    public async Task<IReadOnlyList<(string Root, int Files, bool Reachable)>> RecordedLocationsAsync()
    {
        var all = new List<LocationSummary>();
        foreach (var id in devices.AllIds())
            all.AddRange(await index.For(id).SummaryAsync());
        return all
            .GroupBy(l => l.Root, StringComparer.OrdinalIgnoreCase)
            .Select(g => (g.First().Root, g.Sum(l => l.Files), g.Any(l => l.Reachable)))
            .OrderBy(x => x.Item1, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    static void MoveDirectory(string from, string to, bool caseOnly)
    {
        if (!caseOnly)
        {
            Directory.Move(from, to);
            return;
        }
        // 대소문자만 바꿀 때는 잠깐 다른 이름을 거친다.
        var temp = from + ".rename-" + Guid.NewGuid().ToString("N")[..6];
        Directory.Move(from, temp);
        try
        {
            Directory.Move(temp, to);
        }
        catch
        {
            Directory.Move(temp, from); // 원래 이름으로 되돌린다.
            throw;
        }
    }
}
