using System.Security.Cryptography;
using Emo.Core.Util;

namespace Emo.Core.Vk;

/// <summary>
/// The (device_id, User-Agent) pair every VK request carries.
///
/// VK's OAuth backend cross-checks device_id between oauth.vk.com/token and
/// later api.vk.com calls, and fingerprints the UA; a constant fake id got the
/// mobile client's tokens invalidated right after login. A PC has no
/// ANDROID_ID, so we synthesise one per install with the same shape the
/// official Android app produces ("&lt;android_id&gt;|md5(Build.*)") and persist it,
/// so login, refresh and API calls always present one consistent device.
/// </summary>
public sealed record DeviceProfile(string DeviceId, string UserAgent)
{
    // Frozen snapshot of the official app version the mobile client falls back
    // to when VK isn't installed (VkUserAgentProvider.FALLBACK_*).
    private const string VkVersionName = "8.174.1";
    private const long VkVersionCode = 51488;

    public static DeviceProfile CreateNew()
    {
        Span<byte> idBytes = stackalloc byte[8];
        RandomNumberGenerator.Fill(idBytes);
        var androidId = Convert.ToHexString(idBytes).ToLowerInvariant();

        // Build.PRODUCT|BOARD|BRAND|DEVICE|MANUFACTURER|MODEL|HARDWARE|TAGS of a
        // common retail phone, joined exactly like VkDeviceIdProvider does.
        const string fingerprint = "panther|panther|google|panther|Google|Pixel 7|panther|release-keys";
        var deviceId = $"{androidId}|{Hashing.Md5Hex(fingerprint)}";

        // Same template as VkUserAgentProvider (xsna/iub.java case 2), display
        // emitted tall x short like the official app on portrait devices.
        var ua = $"VKAndroidApp/{VkVersionName}-{VkVersionCode} " +
                 "(Android 14; SDK 34; arm64-v8a; Google Pixel 7; ru; 2400x1080)";
        return new DeviceProfile(deviceId, ua);
    }
}
