using System.Text.RegularExpressions;

namespace Emo.Core.Util;

public enum LogLevel { Debug, Info, Warn, Error }

public interface ILog
{
    void Write(LogLevel level, string tag, string message, Exception? error = null);
}

public static class LogExtensions
{
    public static void D(this ILog log, string tag, string msg) => log.Write(LogLevel.Debug, tag, msg);
    public static void I(this ILog log, string tag, string msg) => log.Write(LogLevel.Info, tag, msg);
    public static void W(this ILog log, string tag, string msg, Exception? e = null) => log.Write(LogLevel.Warn, tag, msg, e);
    public static void E(this ILog log, string tag, string msg, Exception? e = null) => log.Write(LogLevel.Error, tag, msg, e);
}

public sealed class NullLog : ILog
{
    public static readonly NullLog Instance = new();
    public void Write(LogLevel level, string tag, string message, Exception? error = null) { }
}

/// <summary>
/// Last line of defence for the "tokens never land in logs" rule. Callers are
/// expected not to log secrets at all; this scrubs anything that slips through
/// (exception messages from HttpClient can echo URLs, VK error bodies can echo
/// request params).
/// </summary>
public static partial class Redactor
{
    // K-13b: the checklist is access_token, exchange_token, refresh_token,
    // client_secret, sig, vk1.a.*, Bearer — key=value form.
    [GeneratedRegex(@"\b(access_token|exchange_tokens?|refresh_tokens?|password|client_secret|receipt|code|captcha_key|sig|token)=([^&\s""]+)", RegexOptions.IgnoreCase)]
    private static partial Regex ParamRegex();

    [GeneratedRegex(@"""(access_token|exchange_token|webview_refresh_token|refresh_token|client_secret|token|password|receipt|sig)""\s*:\s*""[^""]*""", RegexOptions.IgnoreCase)]
    private static partial Regex JsonRegex();

    // Standalone VK token values (vk1.a.<payload>) leak even without their key
    // name — stack traces, copied URLs, referrer lines.
    [GeneratedRegex(@"vk1\.a\.[A-Za-z0-9_\-\.\+]{4,}")]
    private static partial Regex VkTokenRegex();

    // Authorization headers echoed by HttpClient/OkHttp exception messages.
    [GeneratedRegex(@"\bBearer\s+[A-Za-z0-9_\-\.\+]+", RegexOptions.IgnoreCase)]
    private static partial Regex BearerRegex();

    public static string Scrub(string? text)
    {
        if (string.IsNullOrEmpty(text)) return text ?? "";
        var t = ParamRegex().Replace(text, m => $"{m.Groups[1].Value}=***");
        t = JsonRegex().Replace(t, m => $"\"{m.Groups[1].Value}\":\"***\"");
        t = VkTokenRegex().Replace(t, "vk1.a.***");
        return BearerRegex().Replace(t, "Bearer ***");
    }
}
