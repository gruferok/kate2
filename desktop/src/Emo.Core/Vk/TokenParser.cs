using System.Globalization;

namespace Emo.Core.Vk;

public sealed record ParsedTokenInput(string AccessToken, string? UserId = null);

/// <summary>
/// Normalizes manual token pastes: raw tokens, quoted strings, `Bearer <token>`,
/// or VK OAuth redirect URLs (`https://oauth.vk.com/blank.html#access_token=...&user_id=...`).
/// </summary>
public static class TokenParser
{
    public static ParsedTokenInput Parse(string? rawInput)
    {
        var s = (rawInput ?? "").Trim();
        if (s.Length == 0) return new ParsedTokenInput("");

        if ((s.StartsWith('"') && s.EndsWith('"') && s.Length >= 2) ||
            (s.StartsWith('\'') && s.EndsWith('\'') && s.Length >= 2))
        {
            s = s[1..^1].Trim();
        }

        if (s.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
        {
            s = s[7..].Trim();
        }

        string? paramsSection = null;
        if (s.Contains("access_token=", StringComparison.OrdinalIgnoreCase))
        {
            var hashIdx = s.IndexOf('#');
            var queryIdx = s.IndexOf('?');
            if (hashIdx >= 0 && s.IndexOf("access_token=", hashIdx, StringComparison.OrdinalIgnoreCase) >= 0)
            {
                paramsSection = s[(hashIdx + 1)..];
            }
            else if (queryIdx >= 0 && s.IndexOf("access_token=", queryIdx, StringComparison.OrdinalIgnoreCase) >= 0)
            {
                var afterQuery = s[(queryIdx + 1)..];
                var frag = afterQuery.IndexOf('#');
                paramsSection = frag >= 0 ? afterQuery[..frag] : afterQuery;
            }
            else
            {
                paramsSection = s;
            }
        }

        if (paramsSection != null)
        {
            var token = "";
            string? userId = null;
            foreach (var pair in paramsSection.Split('&'))
            {
                var eq = pair.IndexOf('=');
                if (eq <= 0) continue;
                var key = Unescape(pair[..eq]).Trim();
                var value = Unescape(pair[(eq + 1)..]).Trim();
                if (string.Equals(key, "access_token", StringComparison.Ordinal))
                {
                    token = value;
                }
                else if (string.Equals(key, "user_id", StringComparison.Ordinal))
                {
                    if (long.TryParse(value, NumberStyles.Integer, CultureInfo.InvariantCulture, out var uid) && uid > 0)
                    {
                        userId = uid.ToString(CultureInfo.InvariantCulture);
                    }
                }
            }
            return new ParsedTokenInput(token, userId);
        }

        return new ParsedTokenInput(s, null);
    }

    private static string Unescape(string part)
    {
        try
        {
            return Uri.UnescapeDataString(part.Replace('+', ' '));
        }
        catch (Exception)
        {
            return part;
        }
    }
}
