using System.IO;
using System.Text.Json;
using Emo.Core.Sync;
using Emo.Core.Util;

namespace Emo.Desktop.Services;

/// <summary>
/// %LOCALAPPDATA%\EMO\sync.json: this install's sync identity plus the paired
/// devices. Pairing keys are DPAPI-protected (CurrentUser) so a copied file is
/// useless on another account or machine; they are only decrypted in memory.
/// </summary>
public sealed class SyncDeviceStore
{
    private const string Tag = "SyncStore";

    public sealed class PairedDevice
    {
        public string DeviceId { get; set; } = "";
        public string Name { get; set; } = "";
        public string Platform { get; set; } = "";
        /// <summary>Base64 of the DPAPI blob of the 32-byte key.</summary>
        public string Key { get; set; } = "";
        public long PairedAt { get; set; }
        public string? LastHost { get; set; }
        public int LastPort { get; set; }
    }

    private sealed class FileModel
    {
        public string? DeviceId { get; set; }
        public List<PairedDevice> Devices { get; set; } = new();
    }

    private static readonly JsonSerializerOptions Json = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase, WriteIndented = true };

    private readonly string _path;
    private readonly DpapiProtector _protector = new();
    private readonly ILog _log;
    private readonly object _gate = new();
    private readonly Dictionary<string, (PairedDevice Info, byte[] Key)> _devices = new(StringComparer.Ordinal);

    public SyncDeviceStore(string dataDir, ILog log)
    {
        _path = Path.Combine(dataDir, "sync.json");
        _log = log;
        FileModel? model = null;
        try
        {
            if (File.Exists(_path)) model = JsonSerializer.Deserialize<FileModel>(File.ReadAllText(_path), Json);
        }
        catch (Exception e)
        {
            _log.W(Tag, $"sync.json unreadable: {e.GetType().Name}");
        }
        model ??= new FileModel();
        foreach (var d in model.Devices)
        {
            try
            {
                if (!SyncCrypto.IsDeviceId(d.DeviceId)) continue;
                var key = _protector.Unprotect(Convert.FromBase64String(d.Key));
                if (key.Length == SyncCrypto.KeyBytes) _devices[d.DeviceId] = (d, key);
            }
            catch (Exception e)
            {
                // Another Windows account / machine: the pairing simply has to be redone.
                _log.W(Tag, $"paired key for {d.DeviceId[..Math.Min(8, d.DeviceId.Length)]} unreadable: {e.GetType().Name}");
            }
        }
        if (SyncCrypto.IsDeviceId(model.DeviceId))
        {
            DeviceId = model.DeviceId!;
        }
        else
        {
            DeviceId = Guid.NewGuid().ToString("N");
            Save();
        }
    }

    /// <summary>Stable per install, 32 lowercase hex chars.</summary>
    public string DeviceId { get; }

    public byte[]? GetKey(string deviceId)
    {
        lock (_gate) return _devices.TryGetValue(deviceId, out var d) ? d.Key : null;
    }

    public bool IsPaired(string deviceId)
    {
        lock (_gate) return _devices.ContainsKey(deviceId);
    }

    public IReadOnlyList<PairedDevice> All()
    {
        lock (_gate) return _devices.Values.Select(v => v.Info).OrderBy(v => v.Name, StringComparer.CurrentCultureIgnoreCase).ToList();
    }

    public PairedDevice? Get(string deviceId)
    {
        lock (_gate) return _devices.TryGetValue(deviceId, out var d) ? d.Info : null;
    }

    /// <summary>Re-pairing overwrites the stored key.</summary>
    public void Put(string deviceId, string name, string platform, byte[] key, string? host, int port)
    {
        lock (_gate)
        {
            var info = new PairedDevice
            {
                DeviceId = deviceId,
                Name = SyncLogic.TrimName(name),
                Platform = platform,
                Key = Convert.ToBase64String(_protector.Protect(key)),
                PairedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                LastHost = host,
                LastPort = port
            };
            _devices[deviceId] = (info, (byte[])key.Clone());
        }
        Save();
    }

    /// <summary>Keeps the last known address/name fresh for reconnects without discovery.</summary>
    public void Touch(string deviceId, string? name, string? host, int port)
    {
        var changed = false;
        lock (_gate)
        {
            if (!_devices.TryGetValue(deviceId, out var d)) return;
            if (!string.IsNullOrEmpty(name) && d.Info.Name != name) { d.Info.Name = SyncLogic.TrimName(name); changed = true; }
            if (!string.IsNullOrEmpty(host) && (d.Info.LastHost != host || d.Info.LastPort != port))
            {
                d.Info.LastHost = host;
                d.Info.LastPort = port;
                changed = true;
            }
        }
        if (changed) Save();
    }

    public void Remove(string deviceId)
    {
        lock (_gate)
        {
            if (!_devices.Remove(deviceId)) return;
        }
        Save();
    }

    private void Save()
    {
        try
        {
            FileModel model;
            lock (_gate) model = new FileModel { DeviceId = DeviceId, Devices = _devices.Values.Select(v => v.Info).ToList() };
            var tmp = _path + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(model, Json));
            File.Move(tmp, _path, overwrite: true);
        }
        catch (Exception e)
        {
            _log.W(Tag, $"sync.json save failed: {e.GetType().Name}");
        }
    }
}
