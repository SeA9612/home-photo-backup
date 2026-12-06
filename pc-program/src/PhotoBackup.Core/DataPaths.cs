namespace PhotoBackup.Core;

/// <summary>
/// PC 프로그램의 데이터(설정, 등록 기기, 인증서)를 두는 폴더.
/// 백업 저장 위치와는 별개다.
/// </summary>
public sealed class DataPaths
{
    public DataPaths(string root)
    {
        Root = Path.GetFullPath(root);
        Directory.CreateDirectory(Root);
    }

    public string Root { get; }

    public string SettingsFile => Path.Combine(Root, "settings.json");
    public string DevicesFile => Path.Combine(Root, "devices.json");
    public string CertificateFile => Path.Combine(Root, "server-cert.pfx");

    /// <summary>
    /// 기본값은 %LOCALAPPDATA%\PhotoBackup.
    /// 시험할 때는 PHOTOBACKUP_DATA_DIR 환경 변수로 바꿀 수 있다.
    /// </summary>
    public static DataPaths Default()
    {
        var overrideDir = Environment.GetEnvironmentVariable("PHOTOBACKUP_DATA_DIR");
        var root = string.IsNullOrWhiteSpace(overrideDir)
            ? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PhotoBackup")
            : overrideDir;
        return new DataPaths(root);
    }
}
