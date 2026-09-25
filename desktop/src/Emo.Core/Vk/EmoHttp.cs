using System.Net;

namespace Emo.Core.Vk;

/// <summary>
/// The one HttpClient for the whole process. A single pooled handler keeps
/// TLS sessions to api.vk.com / the CDN warm (cheaper than a handshake per
/// request) and avoids socket exhaustion from per-call clients.
/// </summary>
public static class EmoHttp
{
    public static HttpClient Create()
    {
        var handler = new SocketsHttpHandler
        {
            // Recycle pooled connections so DNS changes (VK rotates CDN shards)
            // are picked up without restarting the app.
            PooledConnectionLifetime = TimeSpan.FromMinutes(10),
            PooledConnectionIdleTimeout = TimeSpan.FromMinutes(2),
            MaxConnectionsPerServer = 8,
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate | DecompressionMethods.Brotli,
            ConnectTimeout = TimeSpan.FromSeconds(15),
            AllowAutoRedirect = true,
            UseCookies = false
        };
        return new HttpClient(handler)
        {
            // Per-request timeouts are enforced with CancellationTokens where it
            // matters (segment downloads); this is only the runaway guard.
            Timeout = TimeSpan.FromSeconds(60)
        };
    }
}
