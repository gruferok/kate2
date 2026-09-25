using System.Security.Cryptography;
using System.Text;
using Emo.Core.Vk;

namespace Emo.Desktop.Services;

/// <summary>
/// Windows DPAPI, CurrentUser scope: the session blob can only be decrypted by
/// this Windows account on this machine — a copied file or another local user
/// gets nothing. The entropy string just namespaces our blobs.
/// </summary>
public sealed class DpapiProtector : IDataProtector
{
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("EMO.Desktop.session.v1");

    public byte[] Protect(byte[] plain) => ProtectedData.Protect(plain, Entropy, DataProtectionScope.CurrentUser);

    public byte[] Unprotect(byte[] cipher) => ProtectedData.Unprotect(cipher, Entropy, DataProtectionScope.CurrentUser);
}
