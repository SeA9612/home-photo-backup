using System.Security.Cryptography;
using System.Text;

namespace PhotoBackup.Core;

public sealed class RegisteredDevice
{
    /// <summary>기기 고유 번호. 이름을 바꿔도 변하지 않는다.</summary>
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";

    /// <summary>토큰의 SHA-256. 토큰 원문은 저장하지 않는다.</summary>
    public string TokenHash { get; set; } = "";

    public DateTimeOffset RegisteredAt { get; set; }

    /// <summary>
    /// 등록을 해제한 기기. 백업 기록(삭제 기록 포함)을 잃지 않도록 목록에서 지우지 않고 표시만 한다.
    /// 같은 이름으로 다시 등록하면 이 기기를 되살려 기록을 이어 쓴다.
    /// </summary>
    public bool Removed { get; set; }

    public RegisteredDevice Copy() => (RegisteredDevice)MemberwiseClone();
}

/// <summary>등록된 휴대폰 목록. devices.json에 저장한다.</summary>
public sealed class DeviceRegistry
{
    readonly DataPaths _paths;
    readonly TimeProvider _time;
    readonly object _lock = new();
    readonly List<RegisteredDevice> _devices;

    public DeviceRegistry(DataPaths paths, TimeProvider time)
    {
        _paths = paths;
        _time = time;
        _devices = JsonFile.Read<List<RegisteredDevice>>(paths.DevicesFile) ?? [];
    }

    public event EventHandler? Changed;

    public IReadOnlyList<RegisteredDevice> List()
    {
        lock (_lock)
            return _devices.Where(d => !d.Removed).OrderBy(d => d.RegisteredAt).Select(d => d.Copy()).ToList();
    }

    /// <summary>
    /// 새 기기를 등록하고 토큰을 돌려준다. 이름이 이미 있으면 null.
    /// name은 DeviceNameRules로 정리된 값이어야 한다.
    /// </summary>
    public (RegisteredDevice Device, string Token)? TryAdd(string name)
    {
        RegisteredDevice device;
        string token;
        lock (_lock)
        {
            if (_devices.Any(d => !d.Removed && DeviceNameRules.SameName(d.Name, name)))
                return null;

            token = NewToken();
            // 예전에 해제한 같은 이름의 기기가 있으면 되살린다(백업 기록·삭제 기록을 이어 쓴다).
            var revived = _devices.FirstOrDefault(d => d.Removed && DeviceNameRules.SameName(d.Name, name));
            if (revived is not null)
            {
                revived.Removed = false;
                revived.Name = name;
                revived.TokenHash = HashToken(token);
                revived.RegisteredAt = _time.GetUtcNow();
                device = revived;
            }
            else
            {
                device = new RegisteredDevice
                {
                    Id = Guid.NewGuid().ToString("N"),
                    Name = name,
                    TokenHash = HashToken(token),
                    RegisteredAt = _time.GetUtcNow(),
                };
                _devices.Add(device);
            }
            Save();
            device = device.Copy();
        }
        Changed?.Invoke(this, EventArgs.Empty);
        return (device, token);
    }

    public RegisteredDevice? FindByToken(string? token)
    {
        if (string.IsNullOrEmpty(token))
            return null;

        var hash = Convert.FromHexString(HashToken(token));
        lock (_lock)
        {
            foreach (var d in _devices)
            {
                if (d.Removed || d.TokenHash.Length == 0)
                    continue;
                if (CryptographicOperations.FixedTimeEquals(hash, Convert.FromHexString(d.TokenHash)))
                    return d.Copy();
            }
        }
        return null;
    }

    /// <summary>해제한 기기를 포함한 모든 기기 번호(백업 기록을 다룰 때 쓴다).</summary>
    public IReadOnlyList<string> AllIds()
    {
        lock (_lock)
            return _devices.Select(d => d.Id).ToList();
    }

    public RegisteredDevice? Find(string id)
    {
        lock (_lock)
            return _devices.FirstOrDefault(d => d.Id == id && !d.Removed)?.Copy();
    }

    /// <summary>이름이 다른 등록 기기와 겹치는지(해제한 기기는 빼고, 자기 자신도 뺀다).</summary>
    public bool IsNameTaken(string name, string? exceptId = null)
    {
        lock (_lock)
            return _devices.Any(d => !d.Removed && d.Id != exceptId && DeviceNameRules.SameName(d.Name, name));
    }

    /// <summary>이름을 바꾼다. 이름 규칙 확인과 폴더 이름 변경은 DeviceManager가 먼저 한다.</summary>
    internal bool Rename(string id, string name)
    {
        lock (_lock)
        {
            var d = _devices.FirstOrDefault(x => x.Id == id && !x.Removed);
            if (d is null || _devices.Any(x => !x.Removed && x.Id != id && DeviceNameRules.SameName(x.Name, name)))
                return false;
            // 해제한 기기가 이 이름을 쓰고 있었으면, 나중에 같은 이름으로 등록할 때 엉뚱한 기록을 되살리지 않게 그 기기의 이름 뒤에 표시를 붙인다.
            foreach (var old in _devices.Where(x => x.Removed && DeviceNameRules.SameName(x.Name, name)))
                old.Name = $"{old.Name} (해제됨 {old.Id[..6]})";
            d.Name = name;
            Save();
        }
        Changed?.Invoke(this, EventArgs.Empty);
        return true;
    }

    /// <summary>등록을 해제한다. 토큰은 바로 무효가 되고, 백업 파일과 기록은 그대로 둔다.</summary>
    public bool Remove(string id)
    {
        lock (_lock)
        {
            var d = _devices.FirstOrDefault(x => x.Id == id && !x.Removed);
            if (d is null)
                return false;
            d.Removed = true;
            d.TokenHash = "";
            Save();
        }
        Changed?.Invoke(this, EventArgs.Empty);
        return true;
    }

    void Save() => JsonFile.Write(_paths.DevicesFile, _devices);

    static string NewToken() => System.Buffers.Text.Base64Url.EncodeToString(RandomNumberGenerator.GetBytes(32));

    static string HashToken(string token) => Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(token)));
}
