using System.Security.Cryptography;
using System.Text;
using Emo.Core.Models;
using Emo.Core.Sync;

namespace Emo.Core.Tests;

/// <summary>Vectors from docs/lan-sync-protocol.md section 8 (computed with Python hashlib/hmac).</summary>
public class SyncCryptoTests
{
    private const string Requester = "0123456789abcdef0123456789abcdef";
    private const string Responder = "fedcba9876543210fedcba9876543210";
    private const string Nr = "00112233445566778899aabbccddeeff";
    private const string Ns = "ffeeddccbbaa99887766554433221100";
    private const string Code = "ABCDEFGH";
    private const string KHex = "9e0ce6faaae70587a5bb4333dba4c4e54409bb5545e968eaa210118a5719750b";
    private const string Sid = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf";

    [Fact]
    public void Pbkdf2_sanity_vector()
    {
        var k = Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes("password"), Encoding.UTF8.GetBytes("salt"), 1, HashAlgorithmName.SHA256, 32);
        Assert.Equal("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b", SyncCrypto.ToHex(k));
    }

    [Fact]
    public void Pairing_salt_is_ordered_ids_then_requester_nonce_first()
    {
        const string expected = "EMO-PAIR1|0123456789abcdef0123456789abcdef|fedcba9876543210fedcba9876543210|00112233445566778899aabbccddeeff|ffeeddccbbaa99887766554433221100";
        Assert.Equal(expected, SyncCrypto.PairingSalt(Requester, Responder, Nr, Ns));
        // Swapping the id arguments must not change the order in the salt.
        Assert.Equal(expected, SyncCrypto.PairingSalt(Responder, Requester, Nr, Ns));
    }

    [Fact]
    public void Pairing_key_and_proofs_match_vectors()
    {
        var k = SyncCrypto.DeriveKey(Code, Requester, Responder, Nr, Ns);
        Assert.Equal(KHex, SyncCrypto.ToHex(k));
        Assert.Equal("7d56cb81f72785b5282f510940174561d2f8ff89f59e7826dc9e190385f2cd96", SyncCrypto.ConfirmProof(k, Requester));
        Assert.Equal("41f6a288247f558104f006f2dc3ab0ba856bab4dbfed523d61b53613e9324ab6", SyncCrypto.OkProof(k, Responder));
    }

    [Fact]
    public void Pairing_fingerprint_matches_vector_and_is_order_independent()
    {
        // K-27: the short-auth-string both devices show after pairing.
        var k = SyncCrypto.DeriveKey(Code, Requester, Responder, Nr, Ns);
        Assert.Equal("716679", SyncCrypto.PairFingerprint(k, Requester, Responder));
        Assert.Equal("716679", SyncCrypto.PairFingerprint(k, Responder, Requester));
    }

    [Fact]
    public void Pair_code_kdf_vector_code_saltHex_iterations()
    {
        // The TZ vector: (code, saltHex, iterations=200_000) -> keyHex, raw PBKDF2.
        var k = Rfc2898DeriveBytes.Pbkdf2(
            Encoding.UTF8.GetBytes(Code), SyncCrypto.FromHex("00112233445566778899aabbccddeeff"),
            200_000, HashAlgorithmName.SHA256, 32);
        Assert.Equal("207f0c90f1e9e49833a609ae93ba5d41c3d18ca6e625f4bbceb6d32e98fcca9e", SyncCrypto.ToHex(k));
    }

    [Fact]
    public void Pair_code_normalization_and_format()
    {
        // Accepts any case, dashes and spaces; canonical form feeds the KDF.
        Assert.Equal(Code, SyncCrypto.NormalizePairCode("abcd-efgh"));
        Assert.Equal(Code, SyncCrypto.NormalizePairCode("  abcd efgh "));
        Assert.Equal(Code, SyncCrypto.NormalizePairCode("ABCDEFGH"));
        // Rejects 0/1/I/O and wrong lengths — before any KDF work.
        Assert.Null(SyncCrypto.NormalizePairCode("ABCD1FGH"));
        Assert.Null(SyncCrypto.NormalizePairCode("ABCDIFGH"));
        Assert.Null(SyncCrypto.NormalizePairCode("ABCDEFG"));
        Assert.Null(SyncCrypto.NormalizePairCode("ABCDEFGHI"));
        Assert.Null(SyncCrypto.NormalizePairCode("123456"));
        Assert.Equal("ABCD-EFGH", SyncCrypto.FormatPairCode(Code));
        Assert.Equal("ABCD-EFGH", SyncCrypto.FormatPairCode(SyncCrypto.NormalizePairCode("abcd efgh")!));
    }

    [Fact]
    public void Frame_mac_vector_1_auth()
    {
        var k = SyncCrypto.FromHex(KHex);
        const string p = "{\"t\":\"auth\"}";
        Assert.Equal("EMO1|" + Sid + "|" + Requester + "|1|1727270000000|{\"t\":\"auth\"}", SyncCrypto.Canonical(Sid, Requester, 1, 1727270000000, p));
        Assert.Equal("92b8ada7958293dc562f9be13d3150cd9fa4915a98096524251fb4b8dcd5f56a", SyncCrypto.FrameMac(k, Sid, Requester, 1, 1727270000000, p));
    }

    [Fact]
    public void Frame_mac_vector_2_cmd()
    {
        var k = SyncCrypto.FromHex(KHex);
        const string p = "{\"t\":\"cmd\",\"id\":\"c1\",\"action\":\"seek\",\"positionMs\":90000}";
        Assert.Equal("0f190191be529f9664fe28127e9c044a76e0c243d08111d5e6799c078cbfa746", SyncCrypto.FrameMac(k, Sid, Responder, 7, 1727270001000, p));
    }

    [Fact]
    public void Codec_serializes_the_inner_cmd_exactly_like_the_vector()
    {
        var p = SyncCodec.Serialize(new CmdMsg { Id = "c1", Action = "seek", PositionMs = 90000 });
        Assert.Equal("{\"t\":\"cmd\",\"id\":\"c1\",\"action\":\"seek\",\"positionMs\":90000}", p);
        Assert.Equal("{\"t\":\"auth\"}", SyncCodec.Serialize(new AuthMsg()));
    }

    [Fact]
    public void Signed_wire_line_matches_vector_byte_for_byte()
    {
        var ch = new SecureChannel(SyncCrypto.FromHex(KHex), Sid, Requester, Responder);
        var frame = ch.Sign(SyncCodec.Serialize(new AuthMsg()), 1727270000000);
        Assert.Equal("{\"seq\":1,\"ts\":1727270000000,\"p\":\"{\\\"t\\\":\\\"auth\\\"}\",\"mac\":\"92b8ada7958293dc562f9be13d3150cd9fa4915a98096524251fb4b8dcd5f56a\"}",
            SyncCodec.Serialize(frame));
    }

    [Fact]
    public void Channel_verifies_peer_frames_and_rejects_replay_and_tamper()
    {
        var key = SyncCrypto.FromHex(KHex);
        var a = new SecureChannel(key, Sid, Requester, Responder);
        var b = new SecureChannel(key, Sid, Responder, Requester);
        const long now = 1727270000000;

        var f1 = a.Sign("{\"t\":\"auth\"}", now);
        var f2 = a.Sign("{\"t\":\"ping\",\"t0\":1}", now);
        Assert.Equal(1, f1.Seq);
        Assert.Equal(2, f2.Seq);
        Assert.Equal(FrameVerdict.Ok, b.Verify(f1, now));
        Assert.Equal(FrameVerdict.Ok, b.Verify(f2, now));
        Assert.Equal(FrameVerdict.Replay, b.Verify(f1, now));

        var tampered = a.Sign("{\"t\":\"bye\"}", now);
        tampered.P = "{\"t\":\"cmd\",\"action\":\"next\"}";
        Assert.Equal(FrameVerdict.BadMac, b.Verify(tampered, now));

        // A frame signed for another session (different sid) never verifies.
        var other = new SecureChannel(key, new string('0', 64), Requester, Responder);
        Assert.Equal(FrameVerdict.BadMac, b.Verify(other.Sign("{\"t\":\"auth\"}", now), now));

        // My own frame reflected back doesn't verify (sender id is part of the MAC).
        Assert.Equal(FrameVerdict.BadMac, b.Verify(b.Sign("{\"t\":\"auth\"}", now), now));
    }

    [Fact]
    public void Channel_drops_frames_outside_ts_window_but_advances_seq()
    {
        var key = SyncCrypto.FromHex(KHex);
        var a = new SecureChannel(key, Sid, Requester, Responder);
        var b = new SecureChannel(key, Sid, Responder, Requester);
        var stale = a.Sign("{\"t\":\"auth\"}", 1_000_000);
        Assert.Equal(FrameVerdict.Stale, b.Verify(stale, 1_000_000 + 120_001));
        Assert.Equal(1, b.LastReceivedSeq);
        var fresh = a.Sign("{\"t\":\"auth\"}", 1_000_000 + 120_000);
        Assert.Equal(FrameVerdict.Ok, b.Verify(fresh, 1_000_000 + 120_001 + 119_999));
    }

    [Fact]
    public void Pairing_responder_accepts_right_code_and_locks_after_three_wrong()
    {
        var r = new PairingResponder(Responder, Requester, Nr, nowMs: 0, code: Code, responderNonce: Ns);
        var goodKey = SyncCrypto.DeriveKey(Code, Requester, Responder, Nr, Ns);
        var badKey = SyncCrypto.DeriveKey("ZZZZZZZZ", Requester, Responder, Nr, Ns);
        var bad = SyncCrypto.ConfirmProof(badKey, Requester);

        Assert.Equal(PinCheck.BadCode, r.Check(bad, 1000));
        Assert.Equal(PinCheck.BadCode, r.Check(bad, 2000));
        Assert.Equal(PinCheck.Ok, r.Check(SyncCrypto.ConfirmProof(goodKey, Requester), 3000));
        Assert.Equal("41f6a288247f558104f006f2dc3ab0ba856bab4dbfed523d61b53613e9324ab6", r.OkProof());
        // K-26: one success burns the code in memory; the key survives.
        Assert.Equal("", r.Code);
        Assert.NotNull(r.Key);

        // K-26: the 3rd wrong proof burns code AND key — the next attempt needs
        // a fresh code with fresh nonces.
        var locked = new PairingResponder(Responder, Requester, Nr, 0, Code, Ns);
        Assert.Equal(PinCheck.BadCode, locked.Check(bad, 1));
        Assert.Equal(PinCheck.BadCode, locked.Check(bad, 2));
        Assert.Equal(PinCheck.Locked, locked.Check(bad, 3));
        Assert.Equal("", locked.Code);
        Assert.Null(locked.Key);
    }

    [Fact]
    public void Pairing_code_expires_after_5_minutes()
    {
        var r = new PairingResponder(Responder, Requester, Nr, nowMs: 10_000, code: Code, responderNonce: Ns);
        // TTL = 300_000 ms from generation; a check exactly at the edge is
        // still inside the window (wrong proof just counts as an attempt)...
        Assert.Equal(PinCheck.BadCode, r.Check("deadbeef", 10_000 + 300_000));
        // ...one millisecond past it is expired — and burned.
        var r2 = new PairingResponder(Responder, Requester, Nr, nowMs: 10_000, code: Code, responderNonce: Ns);
        Assert.Equal(PinCheck.Expired, r2.Check("deadbeef", 10_000 + 300_001));
        Assert.Equal("", r2.Code);
        Assert.Null(r2.Key);
    }

    [Fact]
    public void Random_code_is_eight_alphabet_chars_and_nonce_is_32_lowercase_hex()
    {
        for (var i = 0; i < 50; i++)
        {
            var code = SyncCrypto.RandomPairCode();
            Assert.Equal(8, code.Length);
            Assert.True(code.All(SyncCrypto.PairCodeAlphabet.Contains));
            Assert.DoesNotContain('0', code);
            Assert.DoesNotContain('1', code);
            Assert.DoesNotContain('I', code);
            Assert.DoesNotContain('O', code);
            Assert.True(SyncCrypto.IsHex(SyncCrypto.RandomHex(), 32));
        }
    }
}

public class SyncClockTests
{
    [Fact]
    public void Offset_example_from_spec()
    {
        var s = ClockSync.Compute(1000, 5050, 5060, 1030);
        Assert.Equal(4040, s.OffsetMs);
        Assert.Equal(20, s.RttMs);
    }

    [Fact]
    public void Estimate_uses_smallest_rtt_and_rejects_bad_samples()
    {
        var c = new ClockSync();
        c.Seed(-500);
        Assert.Equal(-500, c.OffsetMs);
        Assert.False(c.AddSample(0, 0, 0, 1500)); // rtt 1500 > 1000
        Assert.False(c.AddSample(100, 0, 50, 90)); // rtt < 0
        Assert.Equal(-500, c.OffsetMs);
        Assert.True(c.AddSample(1000, 5100, 5110, 1100)); // rtt 90, offset 4055
        Assert.True(c.AddSample(1000, 5050, 5060, 1030)); // rtt 20, offset 4040
        Assert.True(c.AddSample(1000, 5200, 5210, 1300)); // rtt 290
        Assert.Equal(4040, c.OffsetMs);
        Assert.Equal(20, c.RttMs);
    }

    [Fact]
    public void Keeps_only_last_eight_samples()
    {
        var c = new ClockSync();
        c.AddSample(0, 100, 100, 0); // rtt 0, offset 100 — will be evicted
        for (var i = 0; i < 8; i++) c.AddSample(0, 200, 200, 10); // rtt 10, offset 195
        Assert.Equal(195, c.OffsetMs);
    }

    [Fact]
    public void Odd_sum_floors_like_android()
    {
        Assert.Equal(-2, ClockSync.Compute(0, -3, 0, 0).OffsetMs);
        Assert.Equal(1, ClockSync.Compute(0, 3, 0, 0).OffsetMs);
    }

    [Fact]
    public void Sync_clock_is_monotonic()
    {
        var a = SyncClock.NowMs;
        var b = SyncClock.NowMs;
        Assert.True(b >= a);
    }
}

public class SyncCodecTests
{
    [Fact]
    public void Beacon_round_trip_and_field_names()
    {
        var b = new BeaconMsg { DeviceId = "0123456789abcdef0123456789abcdef", Name = "DESKTOP-ABC", TcpPort = 47802, Probe = true };
        var json = SyncCodec.Serialize(b);
        Assert.Equal("{\"t\":\"beacon\",\"v\":1,\"app\":\"emo-sync\",\"deviceId\":\"0123456789abcdef0123456789abcdef\",\"name\":\"DESKTOP-ABC\",\"platform\":\"windows\",\"tcpPort\":47802,\"probe\":true}", json);
        var back = SyncCodec.Parse<BeaconMsg>("{\"t\":\"beacon\",\"v\":1,\"app\":\"emo-sync\",\"deviceId\":\"0123456789abcdef0123456789abcdef\",\"name\":\"Pixel 7\",\"platform\":\"android\",\"tcpPort\":47802,\"extra\":{\"x\":1}}")!;
        Assert.Equal("Pixel 7", back.Name);
        Assert.Equal("android", back.Platform);
        Assert.False(back.Probe); // missing optional = default
    }

    [Fact]
    public void Hello_round_trip()
    {
        var h = new HelloMsg { DeviceId = "0123456789abcdef0123456789abcdef", Name = "Pixel 7", Platform = "android", AppVersion = "1.0", Nonce = "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf", Paired = true, Ts = 1727270000000 };
        var json = SyncCodec.Serialize(h);
        Assert.Equal("{\"t\":\"hello\",\"v\":1,\"deviceId\":\"0123456789abcdef0123456789abcdef\",\"name\":\"Pixel 7\",\"platform\":\"android\",\"appVersion\":\"1.0\",\"nonce\":\"a0a1a2a3a4a5a6a7a8a9aaabacadaeaf\",\"paired\":true,\"ts\":1727270000000}", json);
        Assert.True(SyncCodec.TryParseObject(json, out var root));
        Assert.Equal("hello", SyncCodec.TypeOf(root));
        var back = SyncCodec.To<HelloMsg>(root)!;
        Assert.Equal(1727270000000, back.Ts);
        Assert.True(back.Paired);
    }

    [Fact]
    public void State_round_trip_keeps_cyrillic_and_explicit_null_track()
    {
        var s = new StateMsg
        {
            Reason = "change",
            Track = new TrackDto { Id = "-2001_456789", Title = "Группа крови", Artist = "Кино", DurationMs = 285000, CoverUrl = "https://sun9-1.userapi.com/x.jpg" },
            Playing = true, PositionMs = 61234, AtMs = 1727270001000, QueueIndex = 3, QueueLength = 20, Repeat = 0
        };
        var json = SyncCodec.Serialize(s);
        Assert.Contains("\"title\":\"Группа крови\"", json);
        var back = SyncCodec.Parse<StateMsg>(json)!;
        Assert.Equal("-2001_456789", back.Track!.Id);
        Assert.Equal("Кино", back.Track.Artist);
        Assert.Equal(61234, back.PositionMs);
        Assert.True(back.Playing);

        var empty = SyncCodec.Serialize(new StateMsg { Reason = "reply" });
        Assert.Contains("\"track\":null", empty);
        Assert.Null(SyncCodec.Parse<StateMsg>(empty)!.Track);
    }

    [Fact]
    public void Android_state_example_parses()
    {
        const string line = "{\"t\":\"state\",\"reason\":\"change\",\"track\":{\"id\":\"-2001_456789\",\"title\":\"Группа крови\",\"artist\":\"Кино\",\"durationMs\":285000,\"coverUrl\":\"https://...\"},\"playing\":true,\"positionMs\":61234,\"atMs\":1727270001000,\"queueIndex\":3,\"queueLength\":20,\"repeat\":0,\"shuffle\":false,\"localTrack\":false}";
        var s = SyncCodec.Parse<StateMsg>(line)!;
        Assert.Equal(20, s.QueueLength);
        Assert.Equal(285000, s.Track!.DurationMs);
    }

    [Fact]
    public void Play_queue_and_result_round_trip()
    {
        const string line = "{\"t\":\"play_queue\",\"id\":\"c3\",\"reason\":\"remote\",\"tracks\":[{\"id\":\"-2001_1\",\"title\":\"A\",\"artist\":\"X\",\"durationMs\":200000,\"coverUrl\":\"\"},{\"id\":\"-2001_2\",\"title\":\"B\",\"artist\":\"X\",\"durationMs\":180000,\"coverUrl\":\"\"}],\"index\":1,\"positionMs\":61234,\"atMs\":1727270001000,\"live\":false}";
        var q = SyncCodec.Parse<PlayQueueMsg>(line)!;
        Assert.Equal(2, q.Tracks.Count);
        Assert.Equal(1, q.Index);
        Assert.Equal("c3", q.Id);
        var again = SyncCodec.Parse<PlayQueueMsg>(SyncCodec.Serialize(q))!;
        Assert.Equal("-2001_2", again.Tracks[1].Id);

        var r = SyncCodec.Serialize(new ResultMsg { Ref = "c2", Ok = false, Code = "local_track", Message = "Локальный трек недоступен на другом устройстве" });
        Assert.Equal("{\"t\":\"result\",\"ref\":\"c2\",\"ok\":false,\"code\":\"local_track\",\"message\":\"Локальный трек недоступен на другом устройстве\"}", r);
        Assert.Equal("{\"t\":\"result\",\"ref\":\"c1\",\"ok\":true}", SyncCodec.Serialize(new ResultMsg { Ref = "c1", Ok = true }));
    }

    [Fact]
    public void Ping_pong_and_small_messages()
    {
        Assert.Equal("{\"t\":\"ping\",\"t0\":1727270000000}", SyncCodec.Serialize(new PingMsg { T0 = 1727270000000 }));
        Assert.Equal("{\"t\":\"pong\",\"t0\":1,\"t1\":2,\"t2\":3}", SyncCodec.Serialize(new PongMsg { T0 = 1, T1 = 2, T2 = 3 }));
        Assert.Equal("{\"t\":\"subscribe\",\"on\":true}", SyncCodec.Serialize(new SubscribeMsg { On = true }));
        Assert.Equal("{\"t\":\"follow\",\"on\":false}", SyncCodec.Serialize(new FollowMsg { On = false }));
        Assert.Equal("{\"t\":\"handoff_pull\",\"id\":\"c4\"}", SyncCodec.Serialize(new HandoffPullMsg { Id = "c4" }));
        Assert.Equal("{\"t\":\"cmd\",\"id\":\"c1\",\"action\":\"toggle\"}", SyncCodec.Serialize(new CmdMsg { Id = "c1", Action = "toggle" }));
        Assert.Equal("{\"t\":\"pair_request\",\"nonce\":\"00\"}", SyncCodec.Serialize(new PairRequestMsg { Nonce = "00" }));
        Assert.Equal("{\"t\":\"error\",\"code\":\"not_paired\"}", SyncCodec.Serialize(new ErrorMsg { Code = "not_paired" }));
        Assert.Equal("{\"t\":\"bye\"}", SyncCodec.Serialize(new ByeMsg()));
    }

    [Fact]
    public void Frame_parsing_requires_all_fields()
    {
        Assert.True(SyncCodec.TryParseObject("{\"seq\":1,\"ts\":2,\"p\":\"{}\",\"mac\":\"ab\"}", out var ok));
        Assert.True(SyncCodec.LooksSigned(ok));
        Assert.NotNull(SyncCodec.TryFrame(ok));
        Assert.True(SyncCodec.TryParseObject("{\"seq\":1,\"p\":\"{}\",\"mac\":\"ab\"}", out var missing));
        Assert.True(SyncCodec.LooksSigned(missing));
        Assert.Null(SyncCodec.TryFrame(missing));
        Assert.True(SyncCodec.TryParseObject("{\"seq\":\"1\",\"ts\":2,\"p\":\"{}\",\"mac\":\"ab\"}", out var str));
        Assert.Null(SyncCodec.TryFrame(str));
        Assert.False(SyncCodec.TryParseObject("[1,2]", out _));
        Assert.False(SyncCodec.TryParseObject("{nope", out _));
    }

    [Fact]
    public async Task Line_reader_splits_strips_cr_and_enforces_cap()
    {
        var data = Encoding.UTF8.GetBytes("{\"a\":1}\r\n{\"b\":\"ж\"}\n\npartial");
        var r = new SyncLineReader(new MemoryStream(data));
        Assert.Equal("{\"a\":1}", await r.ReadLineAsync());
        Assert.Equal("{\"b\":\"ж\"}", await r.ReadLineAsync());
        Assert.Equal("", await r.ReadLineAsync());
        Assert.Null(await r.ReadLineAsync());

        var exact = new string('x', SyncProtocol.MaxLineBytes);
        var r2 = new SyncLineReader(new MemoryStream(Encoding.ASCII.GetBytes(exact + "\r\nok\n")));
        Assert.Equal(exact, await r2.ReadLineAsync());
        Assert.Equal("ok", await r2.ReadLineAsync());

        var r3 = new SyncLineReader(new MemoryStream(Encoding.ASCII.GetBytes(exact + "x\n")));
        await Assert.ThrowsAsync<SyncFrameTooLargeException>(() => r3.ReadLineAsync());

        var r4 = new SyncLineReader(new MemoryStream(Encoding.ASCII.GetBytes(new string('y', 200_000))));
        await Assert.ThrowsAsync<SyncFrameTooLargeException>(() => r4.ReadLineAsync());
    }
}

public class SyncLogicTests
{
    private static TrackDto T(string id, long dur = 200_000) => new() { Id = id, Title = id, Artist = "X", DurationMs = dur };

    [Fact]
    public void Repeat_mapping_differs_from_enum_numbering()
    {
        Assert.Equal(0, SyncLogic.RepeatToWire(RepeatMode.Off));
        Assert.Equal(1, SyncLogic.RepeatToWire(RepeatMode.All));
        Assert.Equal(2, SyncLogic.RepeatToWire(RepeatMode.One));
        Assert.Equal(RepeatMode.All, SyncLogic.RepeatFromWire(1));
        Assert.Equal(RepeatMode.One, SyncLogic.RepeatFromWire(2));
    }

    [Fact]
    public void Remote_position_extrapolates_only_while_playing_and_clamps()
    {
        var s = new StateMsg { Track = T("1_1", 100_000), Playing = true, PositionMs = 10_000, AtMs = 50_000 };
        // local 1000 + offset 50_000 = leader 51_000 → +1000
        Assert.Equal(11_000, SyncLogic.RemotePosition(s, 1_000, 50_000));
        s.Playing = false;
        Assert.Equal(10_000, SyncLogic.RemotePosition(s, 1_000, 50_000));
        s.Playing = true;
        Assert.Equal(100_000, SyncLogic.RemotePosition(s, 1_000_000, 50_000));
    }

    [Fact]
    public void Sanitize_drops_local_and_invalid_ids_and_fixes_index()
    {
        var q = new List<TrackDto> { T("local:abc"), T("-1_2"), T("garbage"), T("3_4"), T("") };
        var r = SyncLogic.SanitizeQueue(q, 3)!.Value;
        Assert.Equal(new[] { "-1_2", "3_4" }, r.Tracks.Select(t => t.Id));
        Assert.Equal(1, r.Index);

        // Index pointed at a dropped track → the next surviving one.
        var r2 = SyncLogic.SanitizeQueue(q, 2)!.Value;
        Assert.Equal(1, r2.Index);
        // Nothing after it → the last surviving one.
        var r3 = SyncLogic.SanitizeQueue(q, 4)!.Value;
        Assert.Equal(1, r3.Index);

        Assert.Null(SyncLogic.SanitizeQueue(new List<TrackDto> { T("local:x") }, 0));
        Assert.Null(SyncLogic.SanitizeQueue(new List<TrackDto>(), 0));
    }

    [Fact]
    public void Queue_window_takes_up_to_50_before_and_rest_after()
    {
        Assert.Equal((0, 10), SyncLogic.QueueWindow(10, 5));
        Assert.Equal((50, 150), SyncLogic.QueueWindow(500, 100));
        Assert.Equal((0, 150), SyncLogic.QueueWindow(500, 20));
        var (start, count) = SyncLogic.QueueWindow(500, 499);
        Assert.Equal(449, start);
        Assert.Equal(51, count);
    }

    [Fact]
    public void Build_play_queue_filters_local_and_shrinks_to_fit()
    {
        var queue = new List<Track>();
        for (var i = 0; i < 400; i++)
            queue.Add(new Track(i % 7 == 3 ? "local:" + i : $"-2001_{i}", new string('т', 40), "Исполнитель", 200, null, null));
        var current = 200;
        var msg = SyncLogic.BuildPlayQueue(queue, current, 5_000, 123, live: false, "handoff", "c1",
            m => SyncCodec.Utf8Length(SyncCodec.Serialize(m)), limit: 8_000)!;
        Assert.NotNull(msg);
        Assert.True(SyncCodec.Utf8Length(SyncCodec.Serialize(msg)) <= 8_000);
        Assert.All(msg.Tracks, t => Assert.True(t.IsPlayable));
        Assert.Equal("-2001_200", msg.Tracks[msg.Index].Id);
        Assert.False(msg.Live);

        var full = SyncLogic.BuildPlayQueue(queue, current, 0, 0, true, "remote", null, m => SyncCodec.Utf8Length(SyncCodec.Serialize(m)))!;
        Assert.True(full.Tracks.Count <= SyncProtocol.MaxQueueTracks);
        Assert.Equal("-2001_200", full.Tracks[full.Index].Id);

        // Current track is local → nothing to hand off.
        Assert.Null(SyncLogic.BuildPlayQueue(queue, 3, 0, 0, false, "handoff", null, _ => 0));
    }

    [Fact]
    public void Track_dto_never_carries_stream_url_or_local_ids()
    {
        var t = new Track("local:C:/x.mp3", "A", "B", 10, "file:///C:/cover.jpg", "https://cs1.vkuseraudio.net/x.m3u8");
        var dto = TrackDto.From(t);
        Assert.Equal("", dto.Id);
        Assert.Equal("", dto.CoverUrl);
        Assert.DoesNotContain("m3u8", SyncCodec.Serialize(new StateMsg { Track = dto }));
        var back = new TrackDto { Id = "1_2", Title = "T", DurationMs = 61_500 }.ToTrack();
        Assert.Null(back.StreamUrl);
        Assert.Equal(61, back.DurationSec);
    }

    [Theory]
    [InlineData("192.168.1.5", "192.168.1.5", 47802)]
    [InlineData("192.168.1.5:5000", "192.168.1.5", 5000)]
    [InlineData(" pc.local ", "pc.local", 47802)]
    [InlineData("[fe80::1]:47802", "fe80::1", 47802)]
    public void Host_port_parsing(string input, string host, int port)
    {
        Assert.True(SyncLogic.TryParseHostPort(input, out var h, out var p));
        Assert.Equal(host, h);
        Assert.Equal(port, p);
    }

    [Theory]
    [InlineData("")]
    [InlineData("host:0")]
    [InlineData("host:99999")]
    [InlineData("host:abc")]
    public void Host_port_rejects_garbage(string input) => Assert.False(SyncLogic.TryParseHostPort(input, out _, out _));

    [Fact]
    public void Duplicate_tie_break_keeps_smaller_client_id()
    {
        Assert.True(SyncLogic.KeepFirst("0123", "fedc"));
        Assert.False(SyncLogic.KeepFirst("fedc", "0123"));
    }
}

public class FollowSyncTests
{
    private static readonly TrackDto A = new() { Id = "1_1", DurationMs = 300_000 };
    private static readonly TrackDto B = new() { Id = "1_2", DurationMs = 300_000 };

    [Fact]
    public void Switches_track_with_seek_lead_when_leader_plays_something_else()
    {
        var f = new FollowSync();
        var d = f.Decide(new FollowSync.Leader(B, false, true, 10_000, 1_000), new FollowSync.Local("1_1", true, false, 5_000), localNowMs: 1_000, offsetMs: 500);
        Assert.Same(B, d.SwitchTrack);
        Assert.True(d.SetPlaying);
        // expected = 10_000 + (1_000 + 500 - 1_000) = 10_500; + lead 100
        Assert.Equal(10_600, d.SeekTo);

        // While our load is still resolving, don't re-issue the switch.
        Assert.True(f.Decide(new FollowSync.Leader(B, false, true, 10_000, 1_000), new FollowSync.Local("1_1", false, true, 0), 1_200, 500).IsNoop);
    }

    [Fact]
    public void Pauses_on_null_or_local_leader_track()
    {
        var f = new FollowSync();
        Assert.False(f.Decide(new FollowSync.Leader(null, false, false, 0, 0), new FollowSync.Local("1_1", true, false, 0), 0, 0).SetPlaying);
        var d = f.Decide(new FollowSync.Leader(new TrackDto { Id = "" }, true, true, 0, 0), new FollowSync.Local("1_1", true, false, 0), 0, 0);
        Assert.True(d.LocalTrackBlocked);
        Assert.False(d.SetPlaying);
    }

    [Fact]
    public void Waits_while_loading_and_matches_play_state()
    {
        var f = new FollowSync();
        Assert.True(f.Decide(new FollowSync.Leader(A, false, true, 0, 0), new FollowSync.Local("1_1", false, true, 0), 10_000, 0).IsNoop);
        var d = f.Decide(new FollowSync.Leader(A, false, false, 5_000, 0), new FollowSync.Local("1_1", true, false, 5_100), 10_000, 0);
        Assert.False(d.SetPlaying);
        Assert.Null(d.SeekTo); // within 250 ms
        var d2 = f.Decide(new FollowSync.Leader(A, false, false, 5_000, 0), new FollowSync.Local("1_1", false, false, 9_000), 10_000, 0);
        Assert.Equal(5_000, d2.SeekTo);
    }

    [Fact]
    public void Corrects_drift_over_threshold_with_cooldown()
    {
        var f = new FollowSync();
        var leader = new FollowSync.Leader(A, false, true, 0, 0);
        // leaderNow = 10_000 → expected 10_000; my pos 10_200: within threshold.
        Assert.Null(f.Decide(leader, new FollowSync.Local("1_1", true, false, 10_200), 10_000, 0).SeekTo);
        // 400 ms behind → seek to expected + lead.
        var d = f.Decide(leader, new FollowSync.Local("1_1", true, false, 19_600), 20_000, 0);
        Assert.Equal(20_100, d.SeekTo);
        // Inside the 1.5 s cooldown nothing happens even with a big drift.
        Assert.Null(f.Decide(leader, new FollowSync.Local("1_1", true, false, 0), 21_000, 0).SeekTo);
    }

    [Fact]
    public void Seek_lead_adapts_from_drift_after_own_seek()
    {
        var f = new FollowSync();
        var leader = new FollowSync.Leader(A, false, true, 0, 0);
        f.Decide(leader, new FollowSync.Local("1_1", true, false, 19_000), 20_000, 0); // seek, lead pending
        // 2 s later we're 150 ms behind: lead grows by 150.
        var d = f.Decide(leader, new FollowSync.Local("1_1", true, false, 21_850), 22_000, 0);
        Assert.Null(d.SeekTo);
        Assert.Equal(250, f.SeekLeadMs);
        // A later measurement without a fresh seek must not adapt again.
        f.Decide(leader, new FollowSync.Local("1_1", true, false, 23_850), 24_000, 0);
        Assert.Equal(250, f.SeekLeadMs);
    }

    [Fact]
    public void Expected_position_clamps_to_duration()
    {
        var leader = new FollowSync.Leader(A, false, true, 299_000, 0);
        Assert.Equal(300_000, FollowSync.ExpectedPosition(leader, 10_000, 0));
    }
}
