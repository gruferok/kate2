using System.Text;
using System.Text.Json;
using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

public sealed class LegacySessionMigratorTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "emo-mig-test-" + Guid.NewGuid().ToString("N"));

    public void Dispose()
    {
        try { if (Directory.Exists(_root)) Directory.Delete(_root, recursive: true); } catch { }
    }

    private string Dir(string name)
    {
        var path = Path.Combine(_root, name);
        Directory.CreateDirectory(path);
        return path;
    }

    private static byte[] XorProtect(byte[] plain) => plain.Select(b => (byte)(b ^ 0x5A)).ToArray();
    private static byte[] XorUnprotect(byte[] blob) => blob.Select(b => (byte)(b ^ 0x5A)).ToArray();

    [Fact]
    public void Migrates_legacy_session_and_adopts_device_identity_and_data_files()
    {
        var sourceDir = Dir("comit");
        var targetDir = Dir("target");

        var session = new SessionData
        {
            AccessToken = "vk1.a.legacy_tok",
            UserId = "42",
            ExchangeToken = "ex_legacy",
            TokenCreatedAtMs = 1731234567000
        };
        File.WriteAllBytes(
            Path.Combine(sourceDir, "session.bin"),
            XorProtect(JsonSerializer.SerializeToUtf8Bytes(session, EmoJsonContext.Default.SessionData)));

        var sourceSettings = new AppSettings
        {
            DeviceId = "old-dev|abcd",
            UserAgent = "VKAndroidApp/8.174.1-51488 (old)",
            DownloadFolder = @"D:\Music\VK"
        };
        JsonFile.Save(Path.Combine(sourceDir, "settings.json"), sourceSettings, EmoJsonContext.Default.AppSettings);
        File.WriteAllText(Path.Combine(sourceDir, "library.json"), "[]");
        File.WriteAllText(Path.Combine(sourceDir, "liked.json"), "[]");

        var targetSettings = new AppSettings
        {
            DeviceId = "newly-generated-wrong-dev|9999",
            UserAgent = "VKAndroidApp/8.174.1-51488 (new)"
        };

        var result = LegacySessionMigrator.TryMigrate(
            targetDir, targetSettings, XorUnprotect, NullLog.Instance, new[] { sourceDir });

        Assert.Equal(MigrationStatus.Migrated, result.Status);
        Assert.True(result.SettingsUpdated);
        Assert.Equal("old-dev|abcd", targetSettings.DeviceId);
        Assert.Equal("VKAndroidApp/8.174.1-51488 (old)", targetSettings.UserAgent);
        Assert.Equal(@"D:\Music\VK", targetSettings.DownloadFolder);
        Assert.True(File.Exists(Path.Combine(targetDir, "session.bin")));
        Assert.True(File.Exists(Path.Combine(targetDir, "library.json")));
        Assert.True(File.Exists(Path.Combine(targetDir, "liked.json")));

        var read = SessionCompat.Read(XorUnprotect(File.ReadAllBytes(Path.Combine(targetDir, "session.bin"))));
        Assert.NotNull(read);
        Assert.Equal("vk1.a.legacy_tok", read!.Data.AccessToken);
        Assert.Equal("ex_legacy", read.Data.ExchangeToken);
    }

    [Fact]
    public void Skips_migration_when_explicit_logout_is_set()
    {
        var sourceDir = Dir("comit");
        var targetDir = Dir("target");

        File.WriteAllBytes(
            Path.Combine(sourceDir, "session.bin"),
            Encoding.UTF8.GetBytes(@"{""AccessToken"":""vk1.a.legacy"",""UserId"":""1""}"));

        var settings = new AppSettings { ExplicitLogout = true };
        var result = LegacySessionMigrator.TryMigrate(
            targetDir, settings, b => b, NullLog.Instance, new[] { sourceDir });

        Assert.Equal(MigrationStatus.SkippedExplicitLogout, result.Status);
        Assert.False(File.Exists(Path.Combine(targetDir, "session.bin")));
    }

    [Fact]
    public void Does_not_overwrite_existing_valid_target_session()
    {
        var sourceDir = Dir("comit");
        var targetDir = Dir("target");

        File.WriteAllBytes(
            Path.Combine(sourceDir, "session.bin"),
            Encoding.UTF8.GetBytes(@"{""AccessToken"":""old"",""UserId"":""1""}"));
        File.WriteAllBytes(
            Path.Combine(targetDir, "session.bin"),
            Encoding.UTF8.GetBytes(@"{""AccessToken"":""current_valid"",""UserId"":""2""}"));

        var settings = new AppSettings();
        var result = LegacySessionMigrator.TryMigrate(
            targetDir, settings, b => b, NullLog.Instance, new[] { sourceDir });

        Assert.Equal(MigrationStatus.AlreadyPresent, result.Status);
        var current = SessionCompat.Read(File.ReadAllBytes(Path.Combine(targetDir, "session.bin")));
        Assert.Equal("current_valid", current!.Data.AccessToken);
    }

    [Fact]
    public void Skips_corrupt_candidate_and_falls_back_to_next_valid_dir()
    {
        var corruptDir = Dir("delivery");
        var validDir = Dir("comit");
        var targetDir = Dir("target");

        File.WriteAllBytes(Path.Combine(corruptDir, "session.bin"), new byte[] { 1, 2, 3, 4 });
        File.WriteAllBytes(
            Path.Combine(validDir, "session.bin"),
            Encoding.UTF8.GetBytes(@"{""access_token"":""good_tok"",""user_id"":""77""}"));

        var settings = new AppSettings();
        var result = LegacySessionMigrator.TryMigrate(
            targetDir, settings, _ => throw new InvalidOperationException("bad dpapi"), NullLog.Instance,
            new[] { corruptDir, validDir });

        Assert.Equal(MigrationStatus.Migrated, result.Status);
        Assert.Equal(Path.GetFullPath(validDir), result.SourceDir);
    }
}
