using System.Text.Encodings.Web;
using System.Text.Json;

namespace PhotoBackup.Core;

internal static class JsonFile
{
    static readonly JsonSerializerOptions Options = new()
    {
        WriteIndented = true,
        // 파일을 열어 봤을 때 한글이 그대로 보이게 한다.
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    /// <summary>
    /// 파일이 없으면 null. 내용이 깨졌으면 파일을 옆에 보관해 두고 null.
    /// </summary>
    public static T? Read<T>(string path) where T : class
    {
        if (!File.Exists(path))
            return null;

        try
        {
            return JsonSerializer.Deserialize<T>(File.ReadAllBytes(path), Options);
        }
        catch (JsonException)
        {
            var kept = $"{path}.broken-{DateTime.Now:yyyyMMdd-HHmmss}";
            File.Move(path, kept, overwrite: true);
            return null;
        }
    }

    /// <summary>임시 파일에 쓴 뒤 바꿔치기해서, 쓰는 도중 꺼져도 기존 파일이 깨지지 않게 한다.</summary>
    public static void Write<T>(string path, T value)
    {
        var tmp = path + ".tmp";
        File.WriteAllBytes(tmp, JsonSerializer.SerializeToUtf8Bytes(value, Options));
        File.Move(tmp, path, overwrite: true);
    }
}
