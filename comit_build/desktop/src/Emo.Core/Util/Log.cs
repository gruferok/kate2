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
    [GeneratedRegex(@"\b(access_token|exchange_tokens?|password|client_secret|receipt|code|captcha_key|token)=([^&\s""]+)", RegexOptions.IgnoreCase)]
    private static partial Regex ParamRegex();

    [GeneratedRegex(@"""(access_token|exchange_token|webview_refresh_token|token|password)""\s*:\s*""[^""]*""", RegexOptions.IgnoreCase)]
    private static partial Regex JsonRegex();

    public static string Scrub(string? text)
    {
        if (string.IsNullOrEmpty(text)) return text ?? "";
        var t = ParamRegex().Replace(text, m => $"{m.Groups[1].Value}=***");
        return JsonRegex().Replace(t, m => $"\"{m.Groups[1].Value}\":\"***\"");
    }
}
