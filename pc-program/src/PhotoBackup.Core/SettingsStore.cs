namespace PhotoBackup.Core;

public sealed class AppSettings
{
    public int SchemaVersion { get; set; } = 1;

    /// <summary>이 PC를 구별하는 고유 번호. 처음 실행할 때 만든다.</summary>
    public string ServerId { get; set; } = "";

    /// <summary>휴대폰 앱에 보이는 PC 이름.</summary>
    public string ServerName { get; set; } = "";

    /// <summary>백업 저장 위치. 아직 지정하지 않았으면 null.</summary>
    public string? SaveLocation { get; set; }

    /// <summary>윈도우 시작 시 자동 실행. null이면 아직 정하지 않음(처음 실행할 때 켬).</summary>
    public bool? AutoStart { get; set; }
}

public sealed class SettingsStore
{
    readonly DataPaths _paths;
    readonly object _lock = new();
    readonly AppSettings _settings;

    public SettingsStore(DataPaths paths)
    {
        _paths = paths;
        _settings = JsonFile.Read<AppSettings>(paths.SettingsFile) ?? new AppSettings();

        var changed = false;
        if (string.IsNullOrWhiteSpace(_settings.ServerId))
        {
            _settings.ServerId = Guid.NewGuid().ToString("N");
            changed = true;
        }
        if (string.IsNullOrWhiteSpace(_settings.ServerName))
        {
            _settings.ServerName = Environment.MachineName;
            changed = true;
        }
        if (changed)
            Save();
    }

    public event EventHandler? Changed;

    public string ServerId { get { lock (_lock) return _settings.ServerId; } }
    public string ServerName { get { lock (_lock) return _settings.ServerName; } }
    public string? SaveLocation { get { lock (_lock) return _settings.SaveLocation; } }

    /// <summary>
    /// 저장 위치를 바꾼다. 기존 위치의 파일은 건드리지 않는다.
    /// 예전 위치와 새 위치는 AppServices가 각 기기의 백업 기록에 올려, 중복 확인에 함께 쓴다.
    /// </summary>
    public void SetSaveLocation(string folder)
    {
        var full = Path.GetFullPath(folder);
        if (!Directory.Exists(full))
            throw new DirectoryNotFoundException($"폴더를 찾을 수 없습니다: {full}");

        lock (_lock)
        {
            _settings.SaveLocation = full;
            Save();
        }
        Changed?.Invoke(this, EventArgs.Empty);
    }

    public bool? AutoStart { get { lock (_lock) return _settings.AutoStart; } }

    public void SetAutoStart(bool value)
    {
        lock (_lock)
        {
            _settings.AutoStart = value;
            Save();
        }
    }

    void Save() => JsonFile.Write(_paths.SettingsFile, _settings);
}
