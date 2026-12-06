using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text.Json;

namespace PhotoBackup.Pc;

/// <summary>GitHub 릴리스의 PC 프로그램 파일. Sha256은 GitHub가 알려 주는 파일 지문(없으면 업데이트하지 않는다).</summary>
public sealed record UpdateAsset(string Name, string Url, long Size, string? Sha256);

/// <summary>최신 릴리스. Exe가 null이면 이 릴리스에 PC 프로그램 파일이 없다.</summary>
public sealed record UpdateInfo(string Version, string Notes, UpdateAsset? Exe);

/// <summary>
/// PC 프로그램 업데이트. 설계안 6항.
/// - "최신 정보 가져오기"를 누를 때만 GitHub에 접속한다(자동 확인 없음).
/// - 새 실행 파일을 같은 폴더에 임시 이름으로 받고 지문을 확인한 뒤, 실행 중인 파일 이름을 .old로 바꾸고 새 파일을 그 자리에 둔다.
///   (윈도우는 실행 중인 파일의 이름 바꾸기는 허락한다.) 그런 다음 새 프로그램을 켜고 지금 프로그램은 끝낸다.
/// - 백업 파일·저장 위치·설정(프로그램 데이터 폴더)은 건드리지 않는다. 지우는 것은 받다 만 임시 파일과 지난 실행 파일(.old)뿐이다.
/// </summary>
public static class Updater
{
    public const string Repo = "SeA9612/home-photo-backup";
    const string LatestUrl = $"https://api.github.com/repos/{Repo}/releases/latest";
    const string TempName = "PhotoBackupPC.update.tmp";
    const string OldName = "PhotoBackupPC.old.exe";
    /// <summary>새로 켜진 프로그램이 이전 프로그램(이 번호)이 끝날 때까지 기다리게 하는 인수.</summary>
    public const string WaitForArgument = "--wait-for";

    static readonly HttpClient Http = CreateClient();

    static HttpClient CreateClient()
    {
        var c = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
        c.DefaultRequestHeaders.UserAgent.ParseAdd("PhotoBackup-PC");
        return c;
    }

    /// <summary>
    /// 한 파일짜리 배포판으로 실행 중일 때만 스스로 업데이트할 수 있다. 실행 파일 이름은 상관없다
    /// (릴리스에서 받은 PhotoBackupPC-0.1.1.exe 그대로여도 되고, 업데이트하면 그 이름 그대로 새 버전이 된다).
    /// 개발 중 빌드(PhotoBackupPC.dll이 따로 있음)나 dotnet 명령으로 실행하면 false.
    /// </summary>
    public static bool CanSelfUpdate =>
        Environment.ProcessPath is { } exe
        && Path.GetExtension(exe).Equals(".exe", StringComparison.OrdinalIgnoreCase)
        && !Path.GetFileNameWithoutExtension(exe).Equals("dotnet", StringComparison.OrdinalIgnoreCase)
        // 지난 실행 파일(.old)이나 임시 파일 이름으로 실행 중이면 바꿔 넣을 자리가 겹친다.
        && !Path.GetFileName(exe).Equals(OldName, StringComparison.OrdinalIgnoreCase)
        && !Path.GetFileName(exe).Equals(TempName, StringComparison.OrdinalIgnoreCase)
        && !File.Exists(Path.Combine(Path.GetDirectoryName(exe)!, "PhotoBackupPC.dll")); // 개발 빌드는 DLL이 따로 있다

    /// <summary>"0.1.10"처럼 점으로 나눈 숫자를 차례로 비교한다. 숫자가 아닌 부분(예: -beta)은 무시한다.</summary>
    public static bool IsNewer(string remote, string local)
    {
        static int[] Parts(string v) =>
            v.Split('-', '+')[0].Split('.').Select(p => int.TryParse(p, out var n) ? n : 0).ToArray();
        var a = Parts(remote);
        var b = Parts(local);
        for (var i = 0; i < Math.Max(a.Length, b.Length); i++)
        {
            var x = i < a.Length ? a[i] : 0;
            var y = i < b.Length ? b[i] : 0;
            if (x != y)
                return x > y;
        }
        return false;
    }

    public static async Task<UpdateInfo> CheckAsync(CancellationToken ct = default)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(20));
        using var request = new HttpRequestMessage(HttpMethod.Get, LatestUrl);
        request.Headers.Accept.ParseAdd("application/vnd.github+json");
        HttpResponseMessage response;
        try
        {
            response = await Http.SendAsync(request, timeout.Token);
        }
        catch (Exception e) when (e is HttpRequestException or TaskCanceledException)
        {
            throw new UpdateException("최신 정보를 가져오지 못했습니다. 인터넷 연결을 확인해 주세요.", e);
        }
        using (response)
        {
            if (response.StatusCode == System.Net.HttpStatusCode.NotFound)
                throw new UpdateException("아직 배포된 버전이 없습니다.");
            if ((int)response.StatusCode is 403 or 429)
                throw new UpdateException("GitHub 요청이 너무 많습니다. 잠시 뒤 다시 시도해 주세요.");
            if (!response.IsSuccessStatusCode)
                throw new UpdateException($"GitHub 응답 오류 ({(int)response.StatusCode})");

            using var doc = JsonDocument.Parse(await response.Content.ReadAsStringAsync(timeout.Token));
            var root = doc.RootElement;
            UpdateAsset? exe = null;
            if (root.TryGetProperty("assets", out var assets))
            {
                foreach (var a in assets.EnumerateArray())
                {
                    var name = a.GetProperty("name").GetString() ?? "";
                    if (!name.StartsWith("PhotoBackupPC", StringComparison.OrdinalIgnoreCase)
                        || !name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
                        continue;
                    var digest = a.TryGetProperty("digest", out var d) ? d.GetString() : null;
                    exe = new UpdateAsset(
                        name,
                        a.GetProperty("browser_download_url").GetString() ?? "",
                        a.TryGetProperty("size", out var s) ? s.GetInt64() : -1,
                        digest is not null && digest.StartsWith("sha256:") ? digest["sha256:".Length..] : null);
                    break;
                }
            }
            var tag = root.GetProperty("tag_name").GetString() ?? "";
            var notes = root.TryGetProperty("body", out var b) ? b.GetString() ?? "" : "";
            return new UpdateInfo(tag.TrimStart('v', 'V'), notes.Trim(), exe);
        }
    }

    /// <summary>
    /// 새 실행 파일을 받아 지금 실행 파일과 바꾸고 새 프로그램을 켠다. 끝나면 호출한 쪽은 바로 프로그램을 끝내야 한다.
    /// </summary>
    public static async Task DownloadAndSwapAsync(UpdateAsset asset, IProgress<(long Received, long Total)> progress, CancellationToken ct)
    {
        if (!CanSelfUpdate || Environment.ProcessPath is not { } exe)
            throw new UpdateException("개발용으로 실행 중이라 자동 업데이트할 수 없습니다. GitHub에서 새 파일을 받아 바꿔 주세요.");
        if (asset.Sha256 is null)
            throw new UpdateException("GitHub에서 파일 지문을 받지 못해 안전하게 업데이트할 수 없습니다. 잠시 뒤 다시 시도하거나, GitHub에서 새 파일을 받아 바꿔 주세요.");
        var dir = Path.GetDirectoryName(exe)!;
        var temp = Path.Combine(dir, TempName);
        var old = Path.Combine(dir, OldName);

        try
        {
            await DownloadAsync(asset, temp, progress, ct);
        }
        catch (Exception e) when (e is not UpdateException)
        {
            TryDelete(temp);
            if (e is OperationCanceledException && ct.IsCancellationRequested)
                throw;
            if (e is OperationCanceledException)
                throw new UpdateException("다운로드가 멈췄습니다. 인터넷 연결을 확인하고 다시 시도해 주세요.", e);
            if (e is UnauthorizedAccessException)
                throw new UpdateException($"프로그램 폴더({dir})에 쓸 수 없어 업데이트하지 못했습니다. 쓸 수 있는 폴더로 옮기거나, GitHub에서 새 파일을 받아 바꿔 주세요.", e);
            throw new UpdateException("업데이트 파일을 받지 못했습니다. 인터넷 연결을 확인하고 다시 시도해 주세요.", e);
        }

        // 실행 중인 파일은 지울 수 없지만 이름은 바꿀 수 있다.
        try
        {
            TryDelete(old);
            File.Move(exe, old);
        }
        catch (Exception e)
        {
            TryDelete(temp);
            throw new UpdateException("실행 파일을 바꾸지 못했습니다. 다시 시도해 주세요.", e);
        }
        try
        {
            File.Move(temp, exe);
        }
        catch (Exception e)
        {
            TryMove(old, exe);
            TryDelete(temp);
            throw new UpdateException(File.Exists(exe)
                ? "실행 파일을 바꾸지 못했습니다. 다시 시도해 주세요."
                : $"실행 파일을 바꾸지 못했고 원래대로 되돌리지도 못했습니다. 프로그램 폴더의 {OldName} 이름을 {Path.GetFileName(exe)}(으)로 바꿔 주세요.", e);
        }

        try
        {
            var psi = new ProcessStartInfo(exe) { UseShellExecute = false, WorkingDirectory = dir };
            psi.ArgumentList.Add(WaitForArgument);
            psi.ArgumentList.Add(Environment.ProcessId.ToString());
            Process.Start(psi)?.Dispose();
        }
        catch (Exception e)
        {
            // 새 프로그램을 켜지 못했으면 원래대로 돌려놓는다.
            TryMove(exe, temp);
            var restored = TryMove(old, exe);
            TryDelete(temp);
            throw new UpdateException(restored
                ? "새 버전을 시작하지 못해 원래 버전으로 되돌렸습니다."
                : $"새 버전을 시작하지 못했고 원래대로 되돌리지도 못했습니다. 프로그램을 끝낸 뒤 프로그램 폴더의 {OldName} 이름을 {Path.GetFileName(exe)}(으)로 바꿔 주세요.", e);
        }
    }

    static async Task DownloadAsync(UpdateAsset asset, string target, IProgress<(long, long)> progress, CancellationToken ct)
    {
        if (!TryDelete(target))
            throw new UpdateException($"지난번에 받다 만 파일({TempName})을 지울 수 없습니다. 다른 프로그램이 쓰고 있는지 확인해 주세요.");
        HttpResponseMessage response;
        using (var connect = CancellationTokenSource.CreateLinkedTokenSource(ct))
        {
            // 서버가 응답하지 않으면 30초 뒤 끊는다(받기 시작한 뒤에는 아래의 '멈춤' 시간을 쓴다).
            connect.CancelAfter(TimeSpan.FromSeconds(30));
            response = await Http.GetAsync(asset.Url, HttpCompletionOption.ResponseHeadersRead, connect.Token);
        }
        using var _ = response;
        if (!response.IsSuccessStatusCode)
            throw new UpdateException($"다운로드 오류 ({(int)response.StatusCode})");
        var total = response.Content.Headers.ContentLength ?? asset.Size;
        await using var input = await response.Content.ReadAsStreamAsync(ct);
        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        long received = 0, lastReport = 0;
        await using (var output = new FileStream(target, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920, useAsync: true))
        {
            var buffer = new byte[81920];
            while (true)
            {
                // 받는 도중 연결이 멈추면 1분 뒤 끊는다.
                using var stall = CancellationTokenSource.CreateLinkedTokenSource(ct);
                stall.CancelAfter(TimeSpan.FromMinutes(1));
                var n = await input.ReadAsync(buffer, stall.Token);
                if (n == 0)
                    break;
                await output.WriteAsync(buffer.AsMemory(0, n), ct);
                sha.AppendData(buffer, 0, n);
                received += n;
                if (received - lastReport > 512 * 1024)
                {
                    lastReport = received;
                    progress.Report((received, total));
                }
            }
            await output.FlushAsync(ct);
        }
        progress.Report((received, total));
        if (asset.Size > 0 && received != asset.Size)
            throw new UpdateException("받은 파일 크기가 맞지 않습니다. 다시 시도해 주세요.");
        var hex = Convert.ToHexString(sha.GetHashAndReset());
        if (!hex.Equals(asset.Sha256, StringComparison.OrdinalIgnoreCase))
            throw new UpdateException("받은 파일이 GitHub의 파일과 다릅니다(지문 불일치). 다시 시도해 주세요.");
    }

    /// <summary>
    /// 업데이트로 새로 켜졌으면(--wait-for 번호) 이전 프로그램이 끝나기를 기다린다. 단일 실행 확인(Mutex) 전에 부른다.
    /// 업데이트로 켜졌으면 true.
    /// </summary>
    public static bool WaitForPrevious(string[] args)
    {
        var i = Array.FindIndex(args, a => a.Equals(WaitForArgument, StringComparison.OrdinalIgnoreCase));
        if (i < 0 || i + 1 >= args.Length || !int.TryParse(args[i + 1], out var pid))
            return false;
        try
        {
            using var previous = Process.GetProcessById(pid);
            previous.WaitForExit(TimeSpan.FromSeconds(30));
        }
        catch (ArgumentException) { } // 이미 끝났다.
        catch (InvalidOperationException) { }
        return true;
    }

    /// <summary>
    /// 프로그램이 정상으로 시작한 뒤 부른다: 지난 실행 파일(.old)과 받다 만 임시 파일을 지운다.
    /// (새 버전이 시작에 실패하면 되돌릴 수 있도록 .old는 시작이 끝난 뒤에야 지운다.)
    /// </summary>
    public static void CleanupAfterStart()
    {
        if (Environment.ProcessPath is not { } exe || Path.GetDirectoryName(exe) is not { } dir)
            return;
        // 지난 실행 파일(.old)이나 임시 파일을 직접 실행 중이면 자기 자신이므로 지우지 않는다.
        var self = Path.GetFileName(exe);
        if (self.Equals(OldName, StringComparison.OrdinalIgnoreCase) || self.Equals(TempName, StringComparison.OrdinalIgnoreCase))
            return;
        // 이전 프로그램이 완전히 닫히기까지 잠깐 걸릴 수 있어 몇 번 시도한다.
        for (var n = 0; n < 10 && File.Exists(Path.Combine(dir, OldName)); n++)
        {
            if (TryDelete(Path.Combine(dir, OldName)))
                break;
            Thread.Sleep(300);
        }
        TryDelete(Path.Combine(dir, TempName));
    }

    /// <summary>
    /// 업데이트로 켜진 새 버전이 시작하지 못했을 때 부른다: 이전 실행 파일(.old)을 원래 이름으로 되돌리고 다시 켠다.
    /// 되돌려 켰으면 true(호출한 쪽은 바로 끝내야 한다).
    /// </summary>
    public static bool RollBackFailedUpdate()
    {
        if (!CanSelfUpdate || Environment.ProcessPath is not { } exe || Path.GetDirectoryName(exe) is not { } dir)
            return false;
        var old = Path.Combine(dir, OldName);
        var temp = Path.Combine(dir, TempName);
        if (!File.Exists(old) || !TryDelete(temp))
            return false;
        try
        {
            File.Move(exe, temp); // 실행 중인 새 버전은 임시 이름으로 비켜 둔다(이전 버전이 켜지며 지운다).
        }
        catch (Exception)
        {
            return false;
        }
        if (!TryMove(old, exe))
        {
            TryMove(temp, exe);
            return false;
        }
        try
        {
            var psi = new ProcessStartInfo(exe) { UseShellExecute = false, WorkingDirectory = dir };
            psi.ArgumentList.Add(WaitForArgument);
            psi.ArgumentList.Add(Environment.ProcessId.ToString());
            Process.Start(psi)?.Dispose();
            return true;
        }
        catch (Exception)
        {
            return false; // 파일은 이전 버전으로 되돌려 두었으니 다음에 직접 켜면 이전 버전이 실행된다.
        }
    }

    static bool TryDelete(string path)
    {
        try
        {
            if (File.Exists(path))
                File.Delete(path);
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }

    static bool TryMove(string from, string to)
    {
        try
        {
            if (File.Exists(from) && !File.Exists(to))
                File.Move(from, to);
        }
        catch (Exception) { }
        return File.Exists(to) && !File.Exists(from);
    }
}

public sealed class UpdateException(string message, Exception? inner = null) : Exception(message, inner);
