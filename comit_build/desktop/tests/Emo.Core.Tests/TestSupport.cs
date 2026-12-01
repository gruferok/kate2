using System.Net;
using System.Text;
using System.Text.Json;

namespace Emo.Core.Tests;

/// <summary>Scripted HttpMessageHandler: each request is answered by the callback.</summary>
internal sealed class FakeHandler : HttpMessageHandler
{
    private readonly Func<HttpRequestMessage, string?, HttpResponseMessage> _respond;
    public List<(HttpRequestMessage Request, string? Body)> Requests { get; } = new();

    public FakeHandler(Func<HttpRequestMessage, string?, HttpResponseMessage> respond) => _respond = respond;

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var body = request.Content == null ? null : await request.Content.ReadAsStringAsync(cancellationToken);
        lock (Requests) Requests.Add((request, body));
        return _respond(request, body);
    }

    public static HttpResponseMessage Json(string json, HttpStatusCode code = HttpStatusCode.OK) =>
        new(code) { Content = new StringContent(json, Encoding.UTF8, "application/json") };

    public static HttpResponseMessage Bytes(byte[] bytes, HttpStatusCode code = HttpStatusCode.OK) =>
        new(code) { Content = new ByteArrayContent(bytes) };

    public static Dictionary<string, string> ParseForm(string? body)
    {
        var d = new Dictionary<string, string>();
        if (string.IsNullOrEmpty(body)) return d;
        foreach (var pair in body.Split('&'))
        {
            var idx = pair.IndexOf('=');
            var k = Uri.UnescapeDataString(pair[..idx].Replace('+', ' '));
            var v = Uri.UnescapeDataString(pair[(idx + 1)..].Replace('+', ' '));
            d[k] = v;
        }
        return d;
    }
}

internal static class J
{
    /// <summary>Parses a `{"response": ...}` body into the detached response element.</summary>
    public static JsonElement Response(string json)
    {
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.GetProperty("response").Clone();
    }

    public static JsonElement Parse(string json)
    {
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.Clone();
    }

    /// <summary>Lets tests write JSON with single quotes.</summary>
    public static string Q(string s) => s.Replace('\'', '"');
}

internal static class NoDelay
{
    public static Task Instance(TimeSpan _, CancellationToken __) => Task.CompletedTask;
}
