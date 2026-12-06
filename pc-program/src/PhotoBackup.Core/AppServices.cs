using System.Net.Sockets;
using System.Reflection;
using System.Security.Cryptography.X509Certificates;

namespace PhotoBackup.Core;

/// <summary>PC 프로그램의 기능을 한데 묶어 시작하고 정리한다. 화면과 시험 프로그램이 함께 쓴다.</summary>
public sealed class AppServices : IAsyncDisposable
{
    AppServices(
        DataPaths paths, TimeProvider time, SettingsStore settings, DeviceRegistry devices,
        PairingService pairing, BackupStorage storage, X509Certificate2 certificate, BackupServer server,
        DiscoveryResponder discovery, SleepGuard sleepGuard, DeviceManager manager, string version)
    {
        Manager = manager;
        SleepGuard = sleepGuard;
        Paths = paths;
        Time = time;
        Settings = settings;
        Devices = devices;
        Pairing = pairing;
        Storage = storage;
        Certificate = certificate;
        Server = server;
        Discovery = discovery;
        Version = version;
        CertificateFingerprint = ServerCertificate.Sha256Fingerprint(certificate);
    }

    public DataPaths Paths { get; }
    public TimeProvider Time { get; }
    public SettingsStore Settings { get; }
    public DeviceRegistry Devices { get; }
    public PairingService Pairing { get; }
    public BackupStorage Storage { get; }
    public X509Certificate2 Certificate { get; }
    public BackupServer Server { get; }
    public DiscoveryResponder Discovery { get; }
    /// <summary>기기 이름 변경·등록 해제·저장 위치 기록 지우기.</summary>
    public DeviceManager Manager { get; }
    /// <summary>휴대폰이 파일을 보내는 동안 PC 절전을 막는다.</summary>
    public SleepGuard SleepGuard { get; }
    public string Version { get; }
    public string CertificateFingerprint { get; }

    public static async Task<AppServices> StartAsync(
        DataPaths paths,
        TimeProvider? time = null,
        int httpsPort = BackupServer.DefaultPort,
        int discoveryPort = DiscoveryResponder.DefaultPort)
    {
        time ??= TimeProvider.System;
        var version = CurrentVersion();
        var settings = new SettingsStore(paths);
        var devices = new DeviceRegistry(paths, time);
        var pairing = new PairingService(devices, time);
        var index = new BackupIndex(paths);
        var storage = new BackupStorage(settings, index, time) { ResolveDevice = devices.Find };
        storage.CleanupTempFiles(); // 지난번에 전송 도중 꺼져 남은 임시 파일만 정리한다.

        // 지금 저장 위치를 모든 기기의 기록에 올리고, 저장 위치를 바꿀 때마다 새 위치도 올린다.
        // 그래야 백업한 적 없는 기기도 예전 위치에 있는 파일을 새 위치에 다시 저장하지 않는다.
        void RegisterCurrentLocation()
        {
            if (settings.SaveLocation is not { } root || !Directory.Exists(root))
                return;
            foreach (var d in devices.List())
            {
                try { index.For(d.Id).RegisterLocation(root, d.Name); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
        }
        RegisterCurrentLocation();
        // 기록 잠금을 기다릴 수 있으므로(다른 기기의 긴 검사 등) 화면·통신 스레드를 막지 않게 다른 스레드에서 한다.
        settings.Changed += (_, _) => _ = Task.Run(() =>
        {
            RegisterCurrentLocation();
            try { storage.CleanupTempFiles(); } // 새 저장 위치에 남아 있던 오래된 미완성 파일도 정리한다(7일 기준).
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        });
        pairing.DeviceRegistered += (_, _) => _ = Task.Run(RegisterCurrentLocation);
        var certificate = ServerCertificate.LoadOrCreate(paths, settings.ServerId);

        BackupServer? server = null;
        var sleepGuard = new SleepGuard(time);
        var manager = new DeviceManager(settings, devices, index, storage);
        try
        {
            server = await BackupServer.StartAsync(httpsPort, certificate, settings, devices, pairing, storage, sleepGuard, manager, version);
            var httpsActualPort = server.Port;
            var discovery = new DiscoveryResponder(discoveryPort, () => new DiscoveryAnnouncement(
                "announce", BackupServer.ProtocolVersion, settings.ServerId, settings.ServerName, httpsActualPort));

            return new AppServices(paths, time, settings, devices, pairing, storage, certificate, server, discovery, sleepGuard, manager, version);
        }
        catch
        {
            if (server is not null)
                await server.DisposeAsync();
            certificate.Dispose();
            sleepGuard.Dispose();
            throw;
        }
    }

    /// <summary>포트를 다른 프로그램이 쓰고 있어서 시작하지 못했는지.</summary>
    public static bool IsPortInUse(Exception ex)
    {
        for (var e = ex; e is not null; e = e.InnerException)
        {
            if (e is SocketException { SocketErrorCode: SocketError.AddressAlreadyInUse })
                return true;
            if (e.GetType().Name == "AddressInUseException")
                return true;
        }
        return false;
    }

    static string CurrentVersion()
    {
        var v = typeof(AppServices).Assembly
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "0.0.0";
        var plus = v.IndexOf('+');
        return plus >= 0 ? v[..plus] : v;
    }

    public async ValueTask DisposeAsync()
    {
        await Discovery.DisposeAsync();
        await Server.DisposeAsync();
        SleepGuard.Dispose();
        Certificate.Dispose();
    }
}
