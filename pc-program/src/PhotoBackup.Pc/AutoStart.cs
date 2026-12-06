using Microsoft.Win32;

namespace PhotoBackup.Pc;

/// <summary>
/// 윈도우에 로그인할 때 이 프로그램을 트레이로 자동 실행한다(현재 사용자 범위, 관리자 권한 불필요).
/// </summary>
static class AutoStart
{
    const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    const string ValueName = "PhotoBackupPC";
    public const string TrayArgument = "--tray";

    /// <summary>
    /// 시험용 데이터 폴더(PHOTOBACKUP_DATA_DIR)로 실행 중이면 윈도우 설정을 건드리지 않는다.
    /// </summary>
    public static bool Available =>
        string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable("PHOTOBACKUP_DATA_DIR"))
        && Environment.ProcessPath is not null;

    /// <returns>윈도우 설정을 바꿨으면(또는 바꿀 필요가 없으면) true, 실패하면 false.</returns>
    public static bool Apply(bool enabled)
    {
        if (!Available)
            return true;
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKey, writable: true);
            if (enabled)
                key.SetValue(ValueName, $"\"{Environment.ProcessPath}\" {TrayArgument}");
            else if (key.GetValue(ValueName) is not null)
                key.DeleteValue(ValueName, throwOnMissingValue: false);
            return true;
        }
        catch (Exception e) when (e is UnauthorizedAccessException or System.Security.SecurityException or System.IO.IOException)
        {
            // 설정을 바꾸지 못해도 프로그램은 계속 동작한다.
            return false;
        }
    }
}
