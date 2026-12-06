using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace PhotoBackup.Core;

/// <summary>
/// HTTPS용 자체 인증서. 처음 실행할 때 만들어 계속 쓴다.
/// 앱은 등록할 때 본 인증서 지문만 신뢰하므로, 이 파일이 바뀌면 모든 기기를 다시 등록해야 한다.
/// </summary>
public static class ServerCertificate
{
    public static X509Certificate2 LoadOrCreate(DataPaths paths, string serverId)
    {
        var file = paths.CertificateFile;
        if (File.Exists(file))
        {
            try
            {
                var existing = X509CertificateLoader.LoadPkcs12(File.ReadAllBytes(file), null, X509KeyStorageFlags.UserKeySet);
                if (existing.HasPrivateKey && existing.NotAfter > DateTime.Now.AddDays(30))
                    return existing;
                existing.Dispose();
            }
            catch (CryptographicException)
            {
                // 깨진 파일은 옆에 보관하고 새로 만든다.
            }
            File.Move(file, $"{file}.old-{DateTime.Now:yyyyMMdd-HHmmss}", overwrite: true);
        }

        using var rsa = RSA.Create(2048);
        var request = new CertificateRequest($"CN=PhotoBackup {serverId}", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        request.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, false));
        request.CertificateExtensions.Add(new X509KeyUsageExtension(
            X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment, false));
        request.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(
            [new Oid("1.3.6.1.5.5.7.3.1")], false)); // 서버 인증

        using var created = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(20));
        var pfx = created.Export(X509ContentType.Pfx);

        var tmp = file + ".tmp";
        File.WriteAllBytes(tmp, pfx);
        File.Move(tmp, file, overwrite: true);

        // 윈도우 HTTPS(SChannel)는 메모리에서만 만든 키를 쓰지 못하므로 PFX로 다시 읽는다.
        return X509CertificateLoader.LoadPkcs12(pfx, null, X509KeyStorageFlags.UserKeySet);
    }

    public static string Sha256Fingerprint(X509Certificate cert) =>
        Convert.ToHexString(SHA256.HashData(cert.GetRawCertData()));
}
