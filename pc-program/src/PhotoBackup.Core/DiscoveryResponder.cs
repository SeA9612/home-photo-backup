using System.Net;
using System.Net.Sockets;
using System.Text.Json;

namespace PhotoBackup.Core;

public sealed record DiscoveryAnnouncement(string Type, int Protocol, string ServerId, string Name, int Port);

/// <summary>
/// 앱의 UDP 검색 요청에 답한다. 통신규약.md 2항.
/// </summary>
public sealed class DiscoveryResponder : IAsyncDisposable
{
    public const int DefaultPort = 47820;
    const int MaxPacketSize = 1024;

    static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    readonly UdpClient _udp;
    readonly Func<DiscoveryAnnouncement> _announcement;
    readonly CancellationTokenSource _cts = new();
    readonly Task _loop;

    public DiscoveryResponder(int port, Func<DiscoveryAnnouncement> announcement)
    {
        _announcement = announcement;
        _udp = new UdpClient(AddressFamily.InterNetwork);
        if (OperatingSystem.IsWindows())
        {
            // 답장을 받을 곳이 사라졌을 때 윈도우가 다음 수신을 오류로 끊는 동작(SIO_UDP_CONNRESET)을 끈다.
            _udp.Client.IOControl(unchecked((int)0x9800000C), [0, 0, 0, 0], null);
        }
        _udp.Client.Bind(new IPEndPoint(IPAddress.Any, port));
        Port = ((IPEndPoint)_udp.Client.LocalEndPoint!).Port;
        _loop = Task.Run(LoopAsync);
    }

    public int Port { get; }

    async Task LoopAsync()
    {
        while (!_cts.IsCancellationRequested)
        {
            UdpReceiveResult packet;
            try
            {
                packet = await _udp.ReceiveAsync(_cts.Token);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) { continue; }

            if (packet.Buffer.Length > MaxPacketSize
                || !NetworkRules.IsAllowedClient(packet.RemoteEndPoint.Address)
                || !IsDiscoverRequest(packet.Buffer))
                continue;

            try
            {
                var reply = JsonSerializer.SerializeToUtf8Bytes(_announcement(), Json);
                await _udp.SendAsync(reply, packet.RemoteEndPoint, _cts.Token);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) { }
        }
    }

    static bool IsDiscoverRequest(byte[] buffer)
    {
        try
        {
            using var doc = JsonDocument.Parse(buffer);
            var root = doc.RootElement;
            return root.ValueKind == JsonValueKind.Object
                && root.TryGetProperty("type", out var type)
                && type.ValueKind == JsonValueKind.String
                && type.GetString() == "discover";
        }
        catch (JsonException)
        {
            return false;
        }
    }

    public async ValueTask DisposeAsync()
    {
        _cts.Cancel();
        _udp.Dispose();
        try { await _loop; } catch { }
        _cts.Dispose();
    }
}
