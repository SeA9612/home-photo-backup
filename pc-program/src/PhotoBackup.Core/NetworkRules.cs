using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace PhotoBackup.Core;

/// <summary>같은 공유기 안(사설 네트워크)에서 온 요청만 받는다.</summary>
public static class NetworkRules
{
    public static bool IsAllowedClient(IPAddress address)
    {
        if (address.IsIPv4MappedToIPv6)
            address = address.MapToIPv4();

        if (IPAddress.IsLoopback(address))
            return true;

        var b = address.GetAddressBytes();
        if (address.AddressFamily == AddressFamily.InterNetwork)
        {
            return b[0] == 10
                || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
                || (b[0] == 192 && b[1] == 168)
                || (b[0] == 169 && b[1] == 254);
        }

        if (address.AddressFamily == AddressFamily.InterNetworkV6)
            return address.IsIPv6LinkLocal || (b[0] & 0xFE) == 0xFC; // 링크 로컬, 고유 로컬(fc00::/7)

        return false;
    }

    /// <summary>화면에 보여줄 이 PC의 공유기 내부 IPv4 주소들. IP 직접 입력에 쓴다.</summary>
    public static IReadOnlyList<string> GetLocalAddresses()
    {
        var result = new List<string>();
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up
                || nic.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                continue;

            foreach (var ua in nic.GetIPProperties().UnicastAddresses)
            {
                var ip = ua.Address;
                if (ip.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(ip))
                    continue;
                var b = ip.GetAddressBytes();
                if (b[0] == 169 && b[1] == 254)
                    continue; // 자동 할당 실패 주소는 안내하지 않는다.
                if (IsAllowedClient(ip))
                    result.Add(ip.ToString());
            }
        }
        return result.Distinct().ToList();
    }
}
