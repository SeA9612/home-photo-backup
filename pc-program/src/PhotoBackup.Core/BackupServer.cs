using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Connections;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;

namespace PhotoBackup.Core;

public sealed record InfoResponse(string ServerId, string Name, int Protocol, string Version, bool PairingOpen);
public sealed record PairRequest(string? Pin, string? DeviceName);
public sealed record PairResponse(string DeviceId, string DeviceName, string Token, string ServerId, string ServerName);
public sealed record LastError(string Code, string Message);
/// <param name="LastError">최근 2분 안에 백업을 멈추게 한 오류(용량 부족 등). 휴대폰이 연결이 끊긴 진짜 이유를 알 때 쓴다.</param>
public sealed record MeResponse(string DeviceId, string DeviceName, bool SaveLocationReady, string? SaveLocationMessage, LastError? LastError = null);
public sealed record UploadResponse(string Status, string Path);
/// <summary>휴대폰 파일 키(K)와, 휴대폰이 계산했으면 그 해시(H).</summary>
public sealed record CheckKey(string? K, string? H);
public sealed record CheckRequest(bool Rescan, List<string>? Hashes, List<CheckKey>? Items = null);
public sealed record PartialResponse(long Length);
public sealed record RenameRequest(string? Name);
public sealed record RenameResponse(string DeviceName);
/// <param name="Reachable">where가 있는 저장 위치에 지금 접근할 수 있는지(외장 드라이브 분리 등이면 false).</param>
/// <param name="H">파일 해시. 키만 보냈는데 PC가 모르는 키면 null(State = "unknown").</param>
public sealed record CheckItem(string? H, string State, string? Where, bool Reachable, string? K = null);
public sealed record CheckResponse(List<CheckItem> Results);
public sealed record ErrorResponse(string Error, string Message, int? RemainingAttempts = null);

/// <summary>앱과 통신하는 HTTPS 서버. 통신규약.md 4항.</summary>
public sealed class BackupServer : IAsyncDisposable
{
    public const int DefaultPort = 47821;
    public const int ProtocolVersion = 1;
    /// <summary>앱이 요청마다 보내는 통신 버전 머리글.</summary>
    public const string ProtocolHeader = "X-PhotoBackup-Protocol";
    /// <summary>/check 한 번에 받는 해시 수. 휴대폰은 이보다 작게 나눠 보낸다.</summary>
    public const int MaxCheckHashes = 2_000;
    const long MaxCheckBodyBytes = 512 * 1024;
    const int MaxKeyLength = 200;

    readonly WebApplication _app;

    BackupServer(WebApplication app, int port)
    {
        _app = app;
        Port = port;
    }

    public int Port { get; }

    public static async Task<BackupServer> StartAsync(
        int port,
        X509Certificate2 certificate,
        SettingsStore settings,
        DeviceRegistry devices,
        PairingService pairing,
        BackupStorage storage,
        SleepGuard sleepGuard,
        DeviceManager manager,
        string version)
    {
        var builder = WebApplication.CreateBuilder(new WebApplicationOptions
        {
            ContentRootPath = AppContext.BaseDirectory,
        });
        builder.Logging.ClearProviders();
        builder.Services.ConfigureHttpJsonOptions(o =>
            o.SerializerOptions.DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull);
        builder.WebHost.ConfigureKestrel(k =>
        {
            k.AddServerHeader = false;
            k.Limits.MaxRequestBodySize = 64 * 1024; // 일반 요청은 작다. 파일 전송(/upload)만 요청마다 제한을 푼다.
            k.ListenAnyIP(port, listen => listen.UseHttps(certificate));
        });

        var app = builder.Build();

        // 공유기 밖에서 온 연결은 바로 끊는다.
        app.Use(async (http, next) =>
        {
            var ip = http.Connection.RemoteIpAddress;
            if (ip is null || !NetworkRules.IsAllowedClient(ip))
            {
                http.Abort();
                return;
            }
            await next(http);
        });

        // 앱이 보낸 통신 버전이 다르면 어느 쪽을 업데이트해야 하는지 알려 준다(/info는 버전 확인용이라 항상 답한다).
        app.Use(async (http, next) =>
        {
            if (http.Request.Headers.TryGetValue(ProtocolHeader, out var value)
                && int.TryParse(value.ToString(), out var appProtocol)
                && appProtocol != ProtocolVersion
                && !http.Request.Path.StartsWithSegments("/api/v1/info"))
            {
                var message = appProtocol < ProtocolVersion
                    ? "휴대폰 앱이 PC 프로그램보다 오래된 버전입니다. 휴대폰 앱의 설정에서 업데이트해 주세요."
                    : "PC 프로그램이 휴대폰 앱보다 오래된 버전입니다. PC 프로그램의 설정에서 업데이트해 주세요.";
                http.Response.StatusCode = StatusCodes.Status426UpgradeRequired;
                await http.Response.WriteAsJsonAsync(new ErrorResponse("protocol_mismatch", message));
                return;
            }
            await next(http);
        });

        var api = app.MapGroup("/api/v1");

        api.MapGet("/info", () => new InfoResponse(
            settings.ServerId, settings.ServerName, ProtocolVersion, version, pairing.IsOpen));

        api.MapPost("/pair", async (HttpContext http) =>
        {
            PairRequest? request;
            try
            {
                request = await http.Request.ReadFromJsonAsync<PairRequest>();
            }
            catch (Exception e) when (e is JsonException or InvalidOperationException or BadHttpRequestException)
            {
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            }

            var r = pairing.TryPair(request?.Pin, request?.DeviceName);
            return r.Code switch
            {
                PairResultCode.Success => Results.Ok(new PairResponse(
                    r.Device!.Id, r.Device.Name, r.Token!, settings.ServerId, settings.ServerName)),
                PairResultCode.PairingClosed => Error(StatusCodes.Status403Forbidden, "pairing_closed", r.Message),
                PairResultCode.PinExpired => Error(StatusCodes.Status410Gone, "pin_expired", r.Message),
                PairResultCode.WrongPin => Error(StatusCodes.Status401Unauthorized, "wrong_pin", r.Message, r.RemainingAttempts),
                PairResultCode.TooManyAttempts => Error(StatusCodes.Status429TooManyRequests, "too_many_attempts", r.Message, 0),
                PairResultCode.InvalidName => Error(StatusCodes.Status400BadRequest, "invalid_name", r.Message),
                PairResultCode.NameTaken => Error(StatusCodes.Status409Conflict, "name_taken", r.Message),
                _ => Error(StatusCodes.Status500InternalServerError, "internal_error", "알 수 없는 오류입니다."),
            };
        });

        api.MapGet("/me", (HttpContext http) =>
        {
            var device = Authenticate(http, devices);
            if (device is null)
                return Unauthorized();
            var problem = storage.CheckReady();
            var last = storage.RecentError(device);
            return Results.Ok(new MeResponse(device.Id, device.Name, problem is null, problem?.Message,
                last is { } l ? new LastError(l.Code, l.Message) : null));
        });

        // 휴대폰에서 기기 이름 바꾸기. PC의 기기 폴더 이름도 바뀐다.
        api.MapPost("/me/name", async (HttpContext http) =>
        {
            var device = Authenticate(http, devices);
            if (device is null)
                return Unauthorized();
            RenameRequest? request;
            try
            {
                request = await http.Request.ReadFromJsonAsync<RenameRequest>(http.RequestAborted);
            }
            catch (Exception e) when (e is JsonException or InvalidOperationException or BadHttpRequestException)
            {
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            }
            var r = await manager.RenameAsync(device.Id, request?.Name);
            return r.Code switch
            {
                RenameResultCode.Success => Results.Ok(new RenameResponse(r.Device!.Name)),
                RenameResultCode.InvalidName => Error(StatusCodes.Status400BadRequest, "invalid_name", r.Message),
                RenameResultCode.NameTaken => Error(StatusCodes.Status409Conflict, "name_taken", r.Message),
                RenameResultCode.Busy => Error(StatusCodes.Status409Conflict, "device_busy", r.Message),
                RenameResultCode.FolderExists => Error(StatusCodes.Status409Conflict, "folder_exists", r.Message),
                RenameResultCode.FolderInUse => Error(StatusCodes.Status409Conflict, "folder_in_use", r.Message),
                RenameResultCode.LocationUnavailable => Error(StatusCodes.Status409Conflict, "save_location_unavailable", r.Message),
                RenameResultCode.NotFound => Unauthorized(),
                _ => Unauthorized(),
            };
        });

        // 휴대폰에서 PC 연결 해제. 백업 파일과 기록은 그대로 둔다.
        api.MapDelete("/me", async (HttpContext http) =>
        {
            var device = Authenticate(http, devices);
            if (device is null)
                return Unauthorized();
            await manager.UnregisterAsync(device.Id);
            return Results.NoContent();
        });

        // 이어받기: 보내다 끊긴 파일을 PC가 얼마나 받아 두었는지 알려 준다.
        api.MapGet("/partial", (HttpContext http) =>
        {
            var device = Authenticate(http, devices);
            if (device is null)
                return Unauthorized();
            var sha = http.Request.Query["sha"].ToString();
            if (sha.Length != 64 || !sha.All(Uri.IsHexDigit))
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            return Results.Ok(new PartialResponse(storage.PartialLength(device, sha)));
        });

        // 휴대폰이 보낼 파일들의 해시를 받아, 이미 백업된 것·PC에서 지운 것·처음 보는 것을 알려 준다.
        // rescan이면 먼저 이 기기의 모든 저장 위치를 검사한다(처음에는 오래 걸릴 수 있다).
        api.MapPost("/check", async (HttpContext http) =>
        {
            var device = Authenticate(http, devices);
            if (device is null)
                return Unauthorized();
            if (http.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit)
                limit.MaxRequestBodySize = MaxCheckBodyBytes;

            CheckRequest? request;
            try
            {
                request = await http.Request.ReadFromJsonAsync<CheckRequest>(http.RequestAborted);
            }
            catch (Exception e) when (e is JsonException or InvalidOperationException or BadHttpRequestException)
            {
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            }
            if (request is null)
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            var hashes = request.Hashes ?? [];
            var items = request.Items ?? [];
            static bool IsSha(string? h) => h is { Length: 64 } && h.All(Uri.IsHexDigit);
            if (hashes.Count + items.Count > MaxCheckHashes
                || hashes.Any(h => !IsSha(h))
                || items.Any(i => i is null || i.K is not { Length: > 0 and <= MaxKeyLength } || (i.H is not null && !IsSha(i.H))))
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");

            using var awake = sleepGuard.Hold();
            try
            {
                if (request.Rescan)
                {
                    storage.ClearError(device); // 새 백업을 시작했다. 지난 오류는 잊는다.
                    await storage.ScanAsync(device, http.RequestAborted);
                }
                var index = storage.Index.For(device.Id);

                static string StateName(HashState s) =>
                    s switch { HashState.BackedUp => "backed_up", HashState.Deleted => "deleted", _ => "new" };

                var results = new List<CheckItem>(hashes.Count + items.Count);
                var statuses = await index.CheckAsync(hashes, http.RequestAborted);
                results.AddRange(statuses.Select(st => new CheckItem(st.Sha256, StateName(st.State), st.Where, st.Reachable)));

                if (items.Count > 0)
                {
                    // 휴대폰이 해시를 계산해 보낸 키는 기억해 두고, 해시 없이 보낸 키는 기억해 둔 해시를 찾아 준다.
                    var given = items.Where(i => i.H is not null).Select(i => (i.K!, i.H!)).ToList();
                    if (given.Count > 0)
                        await index.RememberKeysAsync(given, http.RequestAborted);
                    var known = await index.LookupKeysAsync(items.Select(i => i.K!), http.RequestAborted);
                    var shas = items.Select((i, n) => i.H?.ToUpperInvariant() ?? known[n]).ToList();
                    var found = await index.CheckAsync(shas.Where(h => h is not null).Cast<string>(), http.RequestAborted);
                    var m = 0;
                    for (var n = 0; n < items.Count; n++)
                    {
                        if (shas[n] is null)
                        {
                            results.Add(new CheckItem(null, "unknown", null, true, items[n].K));
                            continue;
                        }
                        var st = found[m++];
                        results.Add(new CheckItem(st.Sha256, StateName(st.State), st.Where, st.Reachable, items[n].K));
                    }
                }
                return Results.Ok(new CheckResponse(results));
            }
            catch (StorageUnavailableException e)
            {
                storage.RememberError(device, e.Code, e.Message);
                return Error(StatusCodes.Status503ServiceUnavailable, e.Code, e.Message);
            }
            catch (Exception e) when (BackupStorage.IsDiskFull(e))
            {
                const string message = "PC 저장 공간이 부족해 백업 기록을 쓰지 못했습니다. PC에서 공간을 확보한 뒤 다시 시도해 주세요.";
                storage.RememberError(device, "disk_full", message);
                return Error(StatusCodes.Status507InsufficientStorage, "disk_full", message);
            }
            catch (OperationCanceledException)
            {
                return Results.StatusCode(499); // 휴대폰이 요청을 멈춤(응답은 전달되지 않는다).
            }
        });

        api.MapPost("/upload", async (HttpContext http) =>
        {
            var device = Authenticate(http, devices);
            if (device is null)
                return Unauthorized();

            // 사진·동영상은 크므로 이 요청만 크기 제한을 푼다.
            if (http.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit)
                limit.MaxRequestBodySize = null;

            var h = http.Request.Headers;
            var length = http.Request.ContentLength;
            var sha = h["X-Content-SHA256"].ToString();
            if (length is null or < 0
                || sha.Length != 64 || !sha.All(Uri.IsHexDigit)
                || !long.TryParse(h["X-Taken-At"].ToString(), out var takenMs)
                || !BackupStorage.IsValidTimestamp(takenMs)
                || h["X-File-Name"].ToString() is not { Length: > 0 } encodedName
                || h["X-Backup-Mode"].ToString() is not ("" or "full" or "selective"))
            {
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            }
            // 이어받기: X-Upload-Offset이 있으면 본문은 그 위치부터의 나머지다.
            long offset = 0;
            var offsetText = h["X-Upload-Offset"].ToString();
            if (offsetText.Length > 0 && (!long.TryParse(offsetText, out offset) || offset < 0))
            {
                return Error(StatusCodes.Status400BadRequest, "bad_request", "요청 형식이 올바르지 않습니다.");
            }

            DateTimeOffset? modified = long.TryParse(h["X-Modified-At"].ToString(), out var modifiedMs)
                && BackupStorage.IsValidTimestamp(modifiedMs)
                ? DateTimeOffset.FromUnixTimeMilliseconds(modifiedMs)
                : null;

            using var awake = sleepGuard.Hold();
            try
            {
                var result = await storage.StoreAsync(
                    device,
                    Uri.UnescapeDataString(encodedName),
                    DateTimeOffset.FromUnixTimeMilliseconds(takenMs),
                    modified,
                    sha,
                    length.Value,
                    http.Request.Body,
                    h["X-Backup-Mode"].ToString() == "full" ? BackupMode.Full : BackupMode.Selective,
                    http.RequestAborted,
                    offset);
                return Results.Ok(new UploadResponse(
                    result.Outcome switch { StoreOutcome.Saved => "saved", StoreOutcome.Deleted => "deleted", _ => "skipped" },
                    result.RelativePath));
            }
            catch (StorageUnavailableException e)
            {
                storage.RememberError(device, e.Code, e.Message);
                return Error(StatusCodes.Status503ServiceUnavailable, e.Code, e.Message);
            }
            catch (UploadRejectedException e)
            {
                return Error(e.Status, e.Code, e.Message);
            }
            catch (Exception e) when (BackupStorage.IsDiskFull(e))
            {
                const string message = "PC 저장 공간이 부족해 백업을 멈췄습니다. PC에서 공간을 확보한 뒤 다시 시도해 주세요.";
                storage.RememberError(device, "disk_full", message);
                return Error(StatusCodes.Status507InsufficientStorage, "disk_full", message);
            }
            catch (Exception e) when (e is OperationCanceledException or BadHttpRequestException or ConnectionResetException
                || (e is IOException && http.RequestAborted.IsCancellationRequested))
            {
                return Results.StatusCode(499); // 휴대폰이 전송을 멈춤(또는 연결 끊김). 받은 데까지는 임시 파일로 남겨 다음에 이어받는다.
            }
            catch (IOException e) when (!http.RequestAborted.IsCancellationRequested && e is not BadHttpRequestException)
            {
                // 쓰기 금지된 드라이브, 드라이브 오류 등. 파일마다 실패시키지 않고 백업을 멈추고 알린다.
                // 연결이 끊겨 난 오류와 구분할 수 없으므로 lastError로 기억하지는 않는다(엉뚱한 이유로 멈추지 않게).
                const string message = "PC의 저장 위치에 파일을 쓰지 못했습니다. 드라이브가 쓰기 금지 상태이거나 오류가 있는지 확인해 주세요.";
                return Error(StatusCodes.Status503ServiceUnavailable, "save_location_unavailable", message);
            }
            catch (UnauthorizedAccessException)
            {
                const string message = "PC의 저장 위치에 쓸 권한이 없습니다. PC 프로그램에서 다른 저장 위치를 지정해 주세요.";
                storage.RememberError(device, "save_location_denied", message);
                return Error(StatusCodes.Status503ServiceUnavailable, "save_location_denied", message);
            }
        });

        try
        {
            await app.StartAsync();
        }
        catch
        {
            await app.DisposeAsync();
            throw;
        }

        var actualPort = app.Services.GetRequiredService<IServer>()
            .Features.Get<IServerAddressesFeature>()!
            .Addresses.Select(a => new Uri(a).Port).First();

        return new BackupServer(app, actualPort);
    }

    /// <summary>Authorization: Bearer 토큰으로 등록 기기를 찾는다. 없으면 null.</summary>
    internal static RegisteredDevice? Authenticate(HttpContext http, DeviceRegistry devices)
    {
        var header = http.Request.Headers.Authorization.ToString();
        const string prefix = "Bearer ";
        if (!header.StartsWith(prefix, StringComparison.Ordinal))
            return null;
        return devices.FindByToken(header[prefix.Length..].Trim());
    }

    static IResult Unauthorized() =>
        Error(StatusCodes.Status401Unauthorized, "unauthorized", "등록되지 않았거나 등록이 해제된 기기입니다. 다시 등록해 주세요.");

    static IResult Error(int status, string code, string message, int? remainingAttempts = null) =>
        Results.Json(new ErrorResponse(code, message, remainingAttempts), statusCode: status);

    public async ValueTask DisposeAsync()
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            await _app.StopAsync(timeout.Token);
        }
        finally
        {
            await _app.DisposeAsync();
        }
    }
}
