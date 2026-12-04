namespace Emo.Core.Vk;

public static class VkConstants
{
    // Reverse-engineered from the official com.vkontakte.android manifest
    // (api_id / api_secret). VK locks audio.* to a small allowlist of client
    // ids; this pair is what the mobile client uses for login, refresh and
    // every API call — all three must agree or VK's anti-bot drops the token.
    public const string ClientId = "2274003";
    public const string ClientSecret = "hHbZxrka2uZ6jB1inYsH";

    public const string ApiBase = "https://api.vk.com/method/";
    public const string OAuthTokenUrl = "https://oauth.vk.com/token";
    public const string OAuthAnonymTokenUrl = "https://api.vk.com/oauth/get_anonym_token";

    /// <summary>Pinned for all audio.* calls so response shapes never drift under us.</summary>
    public const string ApiVersion = "5.131";

    /// <summary>Official VK Android auth flow (validateAccount, ecosystem.*, without_password / tg_flow).</summary>
    public const string AuthApiVersion = "5.199";

    /// <summary>
    /// catalog.* is the official client's section/block protocol and only answers
    /// on newer versions; scoped to those calls so audio.* parsing never sees a
    /// new response shape.
    /// </summary>
    public const string CatalogApiVersion = "5.199";

    /// <summary>VK's search pages stop yielding past ~1000 results; don't page into the void.</summary>
    public const int SearchOffsetCap = 1000;
}
