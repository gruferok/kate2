using System.Net.Http;
using System.Windows.Input;
using System.Windows.Media.Imaging;
using Emo.Core.Vk;
using Emo.Desktop.Infrastructure;

namespace Emo.Desktop.ViewModels;

public enum LoginStep { Credentials, Code, Captcha }

/// <summary>
/// Login state machine UI (LoginScreen.kt): credentials → optional 2FA code →
/// optional captcha, plus fallback token paste (raw token or oauth.vk.com/blank.html#...).
/// </summary>
public sealed class LoginViewModel : ObservableObject
{
    private readonly MainViewModel _main;
    private LoginStep _step = LoginStep.Credentials;
    private string _login = "";
    private string _code = "";
    private string _captchaKey = "";
    private string _tokenInput = "";
    private bool _showTokenLogin;
    private string? _error;
    private string? _codeHint;
    private bool _isBusy;
    private BitmapSource? _captchaImage;
    private string? _captchaSid;

    public LoginViewModel(MainViewModel main)
    {
        _main = main;
        SubmitCommand = new AsyncCommand(SubmitAsync);
        VerifyTokenCommand = new AsyncCommand(VerifyTokenAsync);
        ToggleTokenLoginCommand = new RelayCommand(() =>
        {
            Error = null;
            ShowTokenLogin = !ShowTokenLogin;
        });
        CancelCommand = new RelayCommand(() => Reset(null));
    }

    public event Action? PasswordCleared;

    /// <summary>Set from the PasswordBox (it can't be bound, by design).</summary>
    public string Password { get; set; } = "";

    public ICommand SubmitCommand { get; }
    public ICommand VerifyTokenCommand { get; }
    public ICommand ToggleTokenLoginCommand { get; }
    public ICommand CancelCommand { get; }

    public LoginStep Step
    {
        get => _step;
        private set
        {
            if (!Set(ref _step, value)) return;
            NotifyStepProps();
        }
    }

    public bool ShowTokenLogin
    {
        get => _showTokenLogin;
        private set
        {
            if (!Set(ref _showTokenLogin, value)) return;
            NotifyStepProps();
        }
    }

    public bool IsCredentials => _step == LoginStep.Credentials && !_isBusy;
    public bool IsPasswordLogin => IsCredentials && !_showTokenLogin;
    public bool IsTokenLogin => IsCredentials && _showTokenLogin;
    public bool IsCode => _step == LoginStep.Code && !_isBusy;
    public bool IsCaptcha => _step == LoginStep.Captcha && !_isBusy;

    public string LoginText { get => _login; set => Set(ref _login, value); }
    public string Code { get => _code; set => Set(ref _code, value); }
    public string CaptchaKey { get => _captchaKey; set => Set(ref _captchaKey, value); }
    public string TokenInput { get => _tokenInput; set => Set(ref _tokenInput, value); }
    public string? Error { get => _error; private set => Set(ref _error, value); }
    public string? CodeHint { get => _codeHint; private set => Set(ref _codeHint, value); }
    public BitmapSource? CaptchaImage { get => _captchaImage; private set => Set(ref _captchaImage, value); }

    public bool IsBusy
    {
        get => _isBusy;
        private set
        {
            if (!Set(ref _isBusy, value)) return;
            NotifyStepProps();
        }
    }

    private void NotifyStepProps()
    {
        OnPropertyChanged(nameof(IsCredentials));
        OnPropertyChanged(nameof(IsPasswordLogin));
        OnPropertyChanged(nameof(IsTokenLogin));
        OnPropertyChanged(nameof(IsCode));
        OnPropertyChanged(nameof(IsCaptcha));
    }

    public void Reset(string? message)
    {
        Password = "";
        PasswordCleared?.Invoke();
        Code = "";
        CaptchaKey = "";
        TokenInput = "";
        _showTokenLogin = false;
        CaptchaImage = null;
        _captchaSid = null;
        IsBusy = false;
        Step = LoginStep.Credentials;
        Error = message;
        NotifyStepProps();
    }

    private async Task VerifyTokenAsync()
    {
        if (IsBusy) return;
        Error = null;
        IsBusy = true;
        LoginOutcome outcome;
        try
        {
            outcome = await _main.Services.Auth.VerifyTokenAsync(_tokenInput);
        }
        finally
        {
            IsBusy = false;
        }
        await HandleOutcomeAsync(outcome);
    }

    private async Task SubmitAsync()
    {
        if (IsBusy) return;
        var auth = _main.Services.Auth;
        if (string.IsNullOrWhiteSpace(_login) || string.IsNullOrEmpty(Password))
        {
            Error = "Введите телефон или email и пароль";
            return;
        }
        Error = null;
        IsBusy = true;
        LoginOutcome outcome;
        try
        {
            outcome = _step switch
            {
                LoginStep.Code => await auth.LoginWithCodeAsync(_login, Password, _code),
                LoginStep.Captcha => await auth.LoginWithCaptchaAsync(_login, Password, _captchaSid ?? "", _captchaKey,
                    string.IsNullOrWhiteSpace(_code) ? null : _code),
                _ => await auth.LoginAsync(_login, Password)
            };
        }
        finally
        {
            IsBusy = false;
        }
        await HandleOutcomeAsync(outcome);
    }

    private async Task HandleOutcomeAsync(LoginOutcome outcome)
    {
        switch (outcome)
        {
            case LoginOutcome.Success:
                Reset(null);
                _main.OnLoggedIn();
                break;
            case LoginOutcome.NeedCode c:
                _captchaSid = null;
                CaptchaKey = "";
                CaptchaImage = null;
                CodeHint = !string.IsNullOrWhiteSpace(c.PhoneMask)
                    ? $"Код отправлен на {c.PhoneMask}"
                    : c.ValidationType == "2fa_app"
                        ? "Введите код из приложения для подтверждения входа"
                        : "Введите код из SMS или приложения VK";
                Code = "";
                Step = LoginStep.Code;
                break;
            case LoginOutcome.NeedCaptcha cap:
                _captchaSid = cap.CaptchaSid;
                CaptchaKey = "";
                Step = LoginStep.Captcha;
                var img = await LoadCaptchaAsync(_main, cap.CaptchaImg);
                if (_step == LoginStep.Captcha && _captchaSid == cap.CaptchaSid)
                {
                    CaptchaImage = img;
                }
                break;
            case LoginOutcome.WrongCredentials w:
                Error = w.Message;
                break;
            case LoginOutcome.Blocked b:
                Error = b.Message;
                break;
            case LoginOutcome.IoFailure io:
                Error = "Нет связи с VK: " + io.Message;
                break;
        }
    }

    /// <summary>
    /// VK serves a "picture not supported" placeholder to unknown clients, so
    /// the captcha is fetched with the same UA as the rest of the session.
    /// </summary>
    public static async Task<BitmapSource?> LoadCaptchaAsync(MainViewModel main, string url)
    {
        if (string.IsNullOrEmpty(url)) return null;
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", main.Services.Device.UserAgent);
            using var resp = await main.Services.Http.SendAsync(req);
            var bytes = await resp.Content.ReadAsByteArrayAsync();
            var bi = new BitmapImage();
            bi.BeginInit();
            bi.CacheOption = BitmapCacheOption.OnLoad;
            bi.StreamSource = new System.IO.MemoryStream(bytes);
            bi.EndInit();
            bi.Freeze();
            return bi;
        }
        catch (Exception)
        {
            return null;
        }
    }
}
