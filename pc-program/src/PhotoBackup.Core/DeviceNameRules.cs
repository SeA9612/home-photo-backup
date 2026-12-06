using System.Text;

namespace PhotoBackup.Core;

/// <summary>
/// 기기 이름은 PC의 폴더 이름으로도 쓰이므로 윈도우 폴더 이름 규칙을 따른다.
/// 규칙은 통신규약.md 5항과 같다.
/// </summary>
public static class DeviceNameRules
{
    public const int MaxLength = 30;

    static readonly char[] InvalidChars = ['\\', '/', ':', '*', '?', '"', '<', '>', '|'];

    static readonly HashSet<string> ReservedNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    };

    public static bool TryNormalize(string? input, out string normalized, out string error)
    {
        normalized = (input ?? "").Trim().Normalize(NormalizationForm.FormC);
        error = "";

        if (normalized.Length == 0)
            error = "기기 이름을 입력해 주세요.";
        else if (normalized.Length > MaxLength)
            error = $"기기 이름은 {MaxLength}자 이하로 입력해 주세요.";
        else if (normalized.Any(c => char.IsControl(c) || InvalidChars.Contains(c)))
            error = "기기 이름에 \\ / : * ? \" < > | 는 쓸 수 없습니다.";
        else if (normalized.EndsWith('.'))
            error = "기기 이름은 점(.)으로 끝날 수 없습니다.";
        else if (ReservedNames.Contains(normalized.Split('.')[0].TrimEnd()))
            error = "윈도우에서 쓸 수 없는 이름입니다. 다른 이름을 입력해 주세요.";

        return error.Length == 0;
    }

    /// <summary>대소문자만 다른 이름은 같은 이름으로 본다.</summary>
    public static bool SameName(string a, string b) => string.Equals(a, b, StringComparison.OrdinalIgnoreCase);
}
