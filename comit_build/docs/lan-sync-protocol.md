# EMO LAN Sync Protocol, version 1

Wire contract between the Android app (`com.katplus.app.sync`) and the Windows
desktop app. Both sides implement exactly this; there is no server. Everything
below is normative unless marked "recommended".

## 0. Summary

| Item | Value |
|---|---|
| Discovery | UDP broadcast, port **47801**, JSON beacon every **3 s** |
| Transport | TCP, port **47802** (fallback: any ephemeral port, announced in the beacon) |
| Framing | UTF-8 JSON, **one object per line**, terminated by `\n` (0x0A). Max line length **65536 bytes** excluding the `\n`. A trailing `\r` before `\n` must be tolerated and stripped. |
| Protocol version | `v = 1` (integer) in beacon and `hello` |
| App tag | `"app": "emo-sync"` in beacon |
| Pairing | 8-char code `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` (40 bits), PBKDF2-HMAC-SHA256, **200 000** iterations, 32-byte key; handshake version `pv = 2` in `pair_request`/`pair_challenge` |
| Message auth | HMAC-SHA256 over a canonical string, per-connection session id, strictly increasing `seq` |
| Times | integer milliseconds. Positions/durations in **ms**. Timestamps = ms since Unix epoch on the **sender's** clock (see 6.1) |
| JSON | Unknown fields MUST be ignored. Missing optional fields = default. Hex is **lowercase**. |

Never sent over the LAN: VK access tokens, stream URLs, any cookie/secret.
Tracks are identified by VK id `"<owner>_<audio>"` (owner may be negative, e.g.
`"-2001_456"`). Each device resolves the stream itself via its own VK session.
Tracks whose id starts with `local:` (files imported on one device) cannot be
played remotely: senders filter them out; receivers MUST also drop them.

## 1. Identity

- `deviceId`: stable per install, ASCII `[0-9a-f]{32}` (recommended: random
  UUID without dashes, `Guid.NewGuid().ToString("N")`). Generated once and persisted.
- `name`: human readable, e.g. `"Pixel 7"`, `"DESKTOP-ABC"`. Max 64 chars.
- `platform`: `"android"` or `"windows"`.
- All id comparisons are ordinal (byte-wise ASCII).

## 2. Discovery (UDP 47801)

Every 3 s, while the app is in the foreground (Android) / running (desktop),
each device sends a beacon to `255.255.255.255:47801` AND to every directed
subnet broadcast address of its active IPv4 interfaces (e.g. `192.168.1.255`).
The socket is bound to port 47801 with SO_REUSEADDR and SO_BROADCAST.

```json
{"t":"beacon","v":1,"app":"emo-sync","deviceId":"0123456789abcdef0123456789abcdef","name":"Pixel 7","platform":"android","tcpPort":47802,"probe":false}
```

| Field | Type | Notes |
|---|---|---|
| `t` | string | always `"beacon"` |
| `v` | int | protocol version, 1 |
| `app` | string | always `"emo-sync"`; ignore datagrams with any other value |
| `deviceId`,`name`,`platform` | string | see section 1 |
| `tcpPort` | int | port of this device's TCP listener |
| `probe` | bool, optional | `true` = "please answer now": receivers immediately send their own beacon (with `probe:false`) **unicast** to `sourceIp:47801` |

Rules:
- Ignore your own `deviceId`, datagrams > 2048 bytes, unparsable JSON, `v != 1`.
- The peer's address is the **UDP source address** of the datagram (the beacon carries no IP).
- A discovered device expires after **10 s** without a beacon.
- A device sends one `probe:true` beacon when discovery starts.
- Manual fallback: the user may enter `host[:port]` (default port 47802); the client then connects directly, no beacon needed.

## 3. TCP connection

Either device may connect to the other. The connecting side is the **client**,
the accepting side is the **server**; after the handshake the protocol is fully
symmetric.

### 3.1 Handshake

Both sides send `hello` as their first line (client immediately after connect;
server immediately after accept — do not wait for the other hello).

```json
{"t":"hello","v":1,"deviceId":"0123456789abcdef0123456789abcdef","name":"Pixel 7","platform":"android","appVersion":"1.0","nonce":"a0a1a2a3a4a5a6a7a8a9aaabacadaeaf","paired":true,"ts":1727270000000}
```

| Field | Type | Notes |
|---|---|---|
| `nonce` | hex string, 32 chars | 16 fresh random bytes (CSPRNG) per connection |
| `paired` | bool | "I hold a pairing key for **you**" — the sender can only know who "you" is when it is the client (from the beacon/manual target); the server sends `paired` based on the deviceId from the client's hello if it has already received it, otherwise `false`. Informational only; the real check is the `auth` frame. |
| `ts` | int64 ms | sender's clock at send time; used to seed the clock offset (6.1) |

Session id: `sid = clientNonce + serverNonce` (concatenation of the two hex
strings, 64 chars). The client is whoever opened the TCP connection.

If `v != 1`: send `{"t":"error","code":"unsupported_version"}` and close.
If `hello` does not arrive within 10 s: close.

After both hellos:
- If I hold a key for the peer's deviceId: send a signed `auth` frame (section 5) as `seq = 1`.
- Otherwise stay **unauthenticated**. In that state only these plain lines are allowed:
  `pair_request`, `pair_challenge`, `pair_confirm`, `pair_ok`, `error`, `bye`.
  Anything else → `{"t":"error","code":"not_paired"}` and close.
- A device that wants to (re-)pair on this connection does NOT send `auth` even if it holds an old key; it sends `pair_request` right after the hellos and silently ignores any signed frames it receives until pairing completes. A responder that receives `pair_request` before the connection is ready abandons its own auth attempt (drops the pending channel) and runs pairing.
- If I receive a signed frame but have no key for the peer (and I'm not pairing on this connection) → `{"t":"error","code":"not_paired"}` and close (the peer should tell its user "устройство забыло сопряжение, сопрягите заново"; it MUST NOT auto-delete its key because this error is unauthenticated).
- If the `auth` frame's MAC fails → `{"t":"error","code":"auth_failed"}` and close.

The connection is **ready** once I have (a) sent my `auth` and (b) received and
verified the peer's `auth`. After ready, send `subscribe` (if you want pushes) and a
burst of pings (section 6).

### 3.2 Duplicate connections

At most one ready connection per peer pair. If a device ends up with two ready
connections to the same peer, it keeps the one whose **client deviceId is
ordinally smaller** and closes the other (after sending
`{"t":"error","code":"duplicate_connection"}`). Both sides apply the same rule and
converge. To reduce collisions, auto-connect after a random 0–1500 ms delay.

### 3.3 Timeouts / keepalive

- Close a ready connection if nothing was received for **60 s** (pings keep it alive).
- Unauthenticated connections: close after **180 s** (enough to type a code).
- Max 8 simultaneous unauthenticated connections; reject more by closing.
- A line longer than 65536 bytes → `{"t":"error","code":"frame_too_large"}` and close.
- Graceful close: send signed `{"t":"bye"}` (or plain when unauthenticated), then close the socket.

## 4. Pairing

Requester = device where the user tapped "Pair" and **types** the code.
Responder = device that **shows** the code. Either platform may take either role.
Pairing runs on an unauthenticated connection after the hellos.

```
Requester                                   Responder
  hello  ------------------------------------>
  <------------------------------------  hello
  {"t":"pair_request","nonce":NR,"pv":2}  --->   generates code, shows it (with requester name)
  <---  {"t":"pair_challenge","nonce":NS,"pv":2}
  user types code; K = KDF(...)
  {"t":"pair_confirm","proof":P1} ----------->   K' = KDF(own code), check P1
  <----------------  {"t":"pair_ok","proof":P2}  stores (requesterId, name, K)
  checks P2, stores (responderId, name, K)
  signed auth (seq 1)  <---------------------->  signed auth (seq 1)
```

- `NR`, `NS`: 16 random bytes each, lowercase hex (32 chars).
- `pv`: pairing-handshake version, `2`. Both `pair_request` and `pair_challenge`
  carry it; a peer whose `pv` is absent (older build) or different gets
  `{"t":"error","code":"pair_incompatible"}` and close. Old builds ignore `pv`
  and fail at the code format instead — **mixed-version pairing is not
  supported, update both devices**. (Saved pairings are unaffected: the session
  frame format did not change, so previously stored 32-byte keys keep working.)
- Code: **8** characters of `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` (no `0`/`1`/`I`/`O`,
  32^8 = 2^40 equiprobable codes), uniform CSPRNG. The UI shows it as
  `XXXX-XXXX`; on input dashes/spaces are stripped and the rest uppercased
  before validation and before the KDF (the canonical form is 8 bare chars).
- Code validity: **300 s (5 min) from generation**. After that →
  `{"t":"error","code":"pair_expired"}` and close.
- Burn rules: the code is spent **immediately after one successful pairing**
  (or when it expires); on the **3rd** wrong proof the code *and* the waiting
  session are burned in memory — `{"t":"error","code":"pair_locked"}` and close.
  Either way the next attempt must use a **fresh code** (fresh `NR`/`NS`, so a
  fresh KDF salt). Wrong proofs before the 3rd → `{"t":"error","code":"pair_bad_pin"}`;
  the requester may send another `pair_confirm` (new code typed) on the same connection.
- Only one pairing at a time per responder: a second `pair_request` → `{"t":"error","code":"pair_busy"}`.
- A responder that does not accept pairing right now (e.g. app in background) → `{"t":"error","code":"pair_rejected"}`.
- User cancels on either side → `{"t":"bye"}` and close.
- Re-pairing an already paired device overwrites the stored key.

### 4.1 Key derivation (exact)

```
lo, hi   = the two deviceIds sorted ordinally (lo < hi)
salt     = UTF8("EMO-PAIR1|" + lo + "|" + hi + "|" + NR + "|" + NS)
K        = PBKDF2-HMAC-SHA256(password = UTF8(code), salt, iterations = 200000, dkLen = 32 bytes)
P1       = hex(HMAC-SHA256(K, UTF8("EMO-PAIR1|confirm|" + requesterDeviceId)))
P2       = hex(HMAC-SHA256(K, UTF8("EMO-PAIR1|ok|" + responderDeviceId)))
```

`NR` is always the requester's nonce and comes first, regardless of id order.
`code` is the canonical 8-char form (see above). The salt already carries 32
bytes of fresh per-session randomness in `NR`+`NS`, so every session derives
its own key from the same code. Proof comparison MUST be constant-time
(`MessageDigest.isEqual` / `CryptographicOperations.FixedTimeEquals`). Store
`K` (32 bytes) with the peer's deviceId and name. .NET:
`Rfc2898DeriveBytes.Pbkdf2(codeBytes, saltBytes, 200000, HashAlgorithmName.SHA256, 32)`.

Security note: recording the pairing exchange leaves an offline search over
2^40 codes × 200 000 PBKDF2 iterations — infeasible; the online rate is capped
at 3 proofs per code before the code burns. This is a home-LAN music remote;
the key never protects VK credentials.

## 5. Signed frames (after auth)

Every line after the hellos/pairing on a connection where a key exists is a
**signed frame**:

```json
{"seq":1,"ts":1727270000000,"p":"{\"t\":\"auth\"}","mac":"5ae836578a7a993a9d6bf41aa40ae27f3b2d47757c50dc382146a5b0522db246"}
```

| Field | Type | Notes |
|---|---|---|
| `seq` | int64 | per connection, per direction; starts at 1, +1 per frame |
| `ts` | int64 ms | sender clock at send time |
| `p` | string | the inner message, itself a JSON object **serialized to a string**. The MAC covers these exact characters, so no JSON canonicalization is needed: parse `p` only after the MAC verifies. |
| `mac` | hex string, 64 chars | see below |

Canonical MAC input (UTF-8, `|` separators, decimal integers without leading zeros or `+`):

```
"EMO1|" + sid + "|" + senderDeviceId + "|" + seq + "|" + ts + "|" + p
mac = hex(HMAC-SHA256(K, UTF8(canonical)))
```

Receiver rules, in order:
1. Frame is not an object with `seq`,`ts`,`p`,`mac` → `error bad_frame`, close.
2. MAC mismatch (constant-time compare; senderDeviceId = the peer's id from its hello) → `error bad_mac`, close.
3. `seq <= lastReceivedSeq` → `error replay`, close. (Frames from another connection cannot verify because `sid` differs.)
4. `|ts - (localNow + clockOffset)| > 120000` → drop the frame silently (log it), keep the connection. `clockOffset` = current estimate (6.1), seeded from `hello.ts`.
5. Parse `p`; unknown `t` → if it had an `id`, reply `result` with `code:"unknown_type"`, else ignore.

Errors after auth are sent as a signed `error` message when possible; plain
`{"t":"error",...}` lines are only for pre-auth / MAC failures.

## 6. Messages (inner `p` objects)

All carry `t`. Commands may carry `id` (string, unique per sender, e.g. counter or uuid); if present the receiver MUST answer with `result`.

### 6.1 Clock sync: `ping` / `pong`

```json
{"t":"ping","t0":1727270000000}
{"t":"pong","t0":1727270000000,"t1":1727270000350,"t2":1727270000351}
```

`t0` = requester send time (requester clock), `t1` = responder receive time, `t2` = responder send time (responder clock); `t3` = requester receive time (requester clock).

```
offset = ((t1 - t0) + (t2 - t3)) / 2      // peerClock - myClock
rtt    = (t3 - t0) - (t2 - t1)
```

Keep the last 8 samples; discard samples with `rtt < 0` or `rtt > 1000`; the
estimate is the `offset` of the sample with the **smallest rtt**.
Schedule: 4 pings 250 ms apart right after ready, then every 10 s while a
follow session involves this peer, otherwise every 20 s.
Before the first pong, seed `offset = hello.ts - localReceiveTime`.

Clocks: "ms since epoch" but it MUST NOT jump. Recommended: anchor wall clock
once at startup and advance with a monotonic timer (Android:
`anchor + SystemClock.elapsedRealtime()`, .NET: `startUtcMs + Stopwatch.ElapsedMilliseconds`).

### 6.2 `auth`, `bye`, `error`, `result`

```json
{"t":"auth"}
{"t":"bye"}
{"t":"error","code":"bad_mac","message":"optional human text"}
{"t":"result","ref":"c1","ok":true}
{"t":"result","ref":"c2","ok":false,"code":"local_track","message":"Локальный трек недоступен на другом устройстве"}
```

### 6.3 Track object (`TrackDto`)

```json
{"id":"-2001_456789","title":"Группа крови","artist":"Кино","durationMs":285000,"coverUrl":"https://sun9-1.userapi.com/....jpg"}
```

| Field | Type | Notes |
|---|---|---|
| `id` | string | required, `^-?\d+_\d+$`; `local:` ids never appear |
| `title`,`artist` | string, optional | display only |
| `durationMs` | int64, optional | ms, 0 if unknown |
| `coverUrl` | string, optional | plain https cover URL (VK signs it; may expire — display only) |

### 6.4 `subscribe`

```json
{"t":"subscribe","on":true}
```
`on:true` → the receiver immediately sends `state` (reason `"reply"`) and then
pushes `state` on every change + heartbeats. `on:false` stops pushes.

### 6.5 `state` (now playing)

```json
{"t":"state","reason":"change","track":{"id":"-2001_456789","title":"Группа крови","artist":"Кино","durationMs":285000,"coverUrl":"https://..."},"playing":true,"positionMs":61234,"atMs":1727270001000,"queueIndex":3,"queueLength":20,"repeat":0,"shuffle":false,"localTrack":false}
```

| Field | Type | Notes |
|---|---|---|
| `reason` | string | `"change"` (track / play-pause / queue changed), `"seek"`, `"heartbeat"`, `"reply"` |
| `track` | TrackDto or null | null = nothing loaded. If the current track is `local:`, send the dto with `id` = `""` and `localTrack:true` (display only, not playable remotely) |
| `playing` | bool | actually producing audio (not buffering-paused) |
| `positionMs` | int64 | position sampled at `atMs` |
| `atMs` | int64 | sender clock |
| `queueIndex`,`queueLength` | int | informational |
| `repeat` | int | 0 off, 1 all, 2 one |
| `shuffle` | bool | |
| `localTrack` | bool, optional | see `track` |

Push rules: immediately on change (track, playing, seek, queue) to all
subscribed peers; plus `"heartbeat"` every **2 s** only while `playing` and at
least one peer is subscribed. Nothing is sent while paused and unchanged.

Current position of a remote device at my local time `now`:
`pos = positionMs + (playing ? (now + offset - atMs) : 0)`, clamped to `[0, durationMs]`.

### 6.6 `cmd` (remote control)

```json
{"t":"cmd","id":"c1","action":"toggle"}
{"t":"cmd","id":"c2","action":"seek","positionMs":90000}
```
`action` ∈ `"play"`, `"pause"`, `"toggle"`, `"next"`, `"prev"`, `"seek"` (requires `positionMs`).
Receiver executes through its normal player logic (same as its own UI buttons)
and replies `result`. If the player isn't available (Android: UI process part
not running) → `result ok:false code:"not_ready"`.

### 6.7 `play_queue` (play a given track/queue; also used by handoff)

```json
{"t":"play_queue","id":"c3","reason":"remote","tracks":[{"id":"-2001_1","title":"A","artist":"X","durationMs":200000,"coverUrl":""},{"id":"-2001_2","title":"B","artist":"X","durationMs":180000,"coverUrl":""}],"index":1,"positionMs":61234,"atMs":1727270001000,"live":false}
```

| Field | Type | Notes |
|---|---|---|
| `reason` | string | `"remote"` or `"handoff"` |
| `tracks` | TrackDto[] | at most **150** items; sender takes a window around the current index (up to 50 before, rest after) and shrinks it until the line fits 64 KB |
| `index` | int | index into `tracks` to start with |
| `positionMs` | int64 | start position in that track |
| `atMs` | int64 | sender clock when `positionMs` was sampled |
| `live` | bool | `true` = sender kept playing, receiver adds `(now + offset - atMs)` to the position; `false` (handoff) = sender paused, use `positionMs` as is |

Receiver: drop `local:`/invalid ids (fix up `index`), if nothing remains →
`result ok:false code:"local_track"`. Otherwise replace its queue with
`tracks`, start `tracks[index]` at the position and play; `result ok:true`.

### 6.8 Handoff

- **Push** ("Отправить на ПК"): sender pauses its own playback, then sends
  `play_queue` with `reason:"handoff"`, `live:false`, its queue window and paused position.
- **Pull** ("Продолжить здесь"): requester sends
  `{"t":"handoff_pull","id":"c4"}`. The peer: if its current track is local or
  nothing is loaded → `result ok:false code:"local_track"`/`"nothing_playing"` and does nothing;
  otherwise pauses, sends `play_queue` (`reason:"handoff"`, `live:false`), then `result ok:true`.

### 6.9 Follow mode ("Слушать вместе")

```json
{"t":"follow","on":true}
```
Sent by the **follower** to the **leader**. Implies `subscribe on`. Leader shows
"<name> слушает вместе" and keeps pushing `state` (every 2 s while playing, immediately on change/seek).
Leader behaviour does not otherwise change. `on:false` ends it; closing the connection ends it.

Follower algorithm (runs on every leader `state` and whenever the follower's own
player changes state, e.g. finished loading):

```
leaderNow = localNow + offset
expected  = L.positionMs + (L.playing ? leaderNow - L.atMs : 0), clamp to [0, duration]

if L.track == null            -> pause, done
if L.localTrack               -> pause, show "Локальный трек недоступен на другом устройстве", done
if my track id != L.track.id  -> load L.track at (expected + seekLead) and play/pause as L.playing,
                                 remember switchAt = localNow, done
if my player is loading/buffering                   -> done (re-evaluated when it becomes ready)
if my.playing != L.playing    -> play / pause
if L.playing and localNow - lastSeekAt >= 1500 ms:
    drift = myPos - expected                         // myPos sampled "now"
    if |drift| > 250 ms -> seekTo(expected + seekLead), lastSeekAt = localNow
if !L.playing and |myPos - L.positionMs| > 250 ms -> seekTo(L.positionMs)
```

`seekLead` compensates the follower's seek/buffer latency. Start at 100 ms.
When a drift measurement happens within 5 s after our own seek, adapt:
`seekLead = clamp(seekLead - drift, 0, 1500)`. No playback-rate nudging.

Commands from the follower's own UI while following (play/pause/next/prev/seek)
are sent to the leader as `cmd` instead of being executed locally; the leader's
resulting `state` then drives the follower.

## 7. Error codes

| code | Meaning | Close? |
|---|---|---|
| `bad_json` | line is not valid JSON object | yes |
| `frame_too_large` | line > 65536 bytes | yes |
| `unsupported_version` | `v` != 1 | yes |
| `not_paired` | message requires auth but no key | yes |
| `auth_failed` | `auth` frame did not verify | yes |
| `bad_frame` | signed frame missing fields | yes |
| `bad_mac` | MAC mismatch | yes |
| `replay` | seq not increasing | yes |
| `duplicate_connection` | tie-break loser (3.2) | yes |
| `pair_bad_pin` | wrong code proof | no (until 3) |
| `pair_locked` | 3 wrong codes — code + session burned | yes |
| `pair_expired` | code older than 300 s | yes |
| `pair_busy` | another pairing in progress | yes |
| `pair_rejected` | pairing not accepted now | yes |
| `pair_incompatible` | pairing-handshake version mismatch (`pv`) | yes |
| `unknown_type` | `result` only | no |
| `bad_request` | missing/invalid fields | no |
| `not_ready` | player not available | no |
| `local_track` | track(s) are `local:` | no |
| `nothing_playing` | handoff with nothing loaded | no |

## 8. Test vectors (computed with Python `hashlib`/`hmac`)

Sanity: `PBKDF2-HMAC-SHA256("password","salt",1,32)` =
`120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b`.

Pairing:
```
code             = "ABCDEFGH"   (displayed as "ABCD-EFGH")
requesterId      = "0123456789abcdef0123456789abcdef"
responderId      = "fedcba9876543210fedcba9876543210"
NR               = "00112233445566778899aabbccddeeff"
NS               = "ffeeddccbbaa99887766554433221100"
salt (UTF-8)     = "EMO-PAIR1|0123456789abcdef0123456789abcdef|fedcba9876543210fedcba9876543210|00112233445566778899aabbccddeeff|ffeeddccbbaa99887766554433221100"
K                = 9e0ce6faaae70587a5bb4333dba4c4e54409bb5545e968eaa210118a5719750b
P1 (confirm)     = 7d56cb81f72785b5282f510940174561d2f8ff89f59e7826dc9e190385f2cd96
P2 (ok)          = 41f6a288247f558104f006f2dc3ab0ba856bab4dbfed523d61b53613e9324ab6
```

Primitive KDF vector (raw PBKDF2, for cross-platform checks):
```
code             = "ABCDEFGH"
saltHex          = "00112233445566778899aabbccddeeff"
iterations       = 200000
keyHex           = 207f0c90f1e9e49833a609ae93ba5d41c3d18ca6e625f4bbceb6d32e98fcca9e
```

Frames (key K above):
```
clientNonce = "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf"
serverNonce = "b0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
sid         = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"

1) sender = 0123456789abcdef0123456789abcdef, seq = 1, ts = 1727270000000, p = {"t":"auth"}
canonical = EMO1|a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf|0123456789abcdef0123456789abcdef|1|1727270000000|{"t":"auth"}
mac       = 92b8ada7958293dc562f9be13d3150cd9fa4915a98096524251fb4b8dcd5f56a

2) sender = fedcba9876543210fedcba9876543210, seq = 7, ts = 1727270001000, p = {"t":"cmd","id":"c1","action":"seek","positionMs":90000}
canonical = EMO1|a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf|fedcba9876543210fedcba9876543210|7|1727270001000|{"t":"cmd","id":"c1","action":"seek","positionMs":90000}
mac       = 0f190191be529f9664fe28127e9c044a76e0c243d08111d5e6799c078cbfa746
```
Wire line for 1): `{"seq":1,"ts":1727270000000,"p":"{\"t\":\"auth\"}","mac":"92b8ada7958293dc562f9be13d3150cd9fa4915a98096524251fb4b8dcd5f56a"}`

Clock offset example: `t0=1000, t1=5050, t2=5060, t3=1030` →
`offset = ((5050-1000) + (5060-1030)) / 2 = 4040`, `rtt = 30 - 10 = 20`.

## 9. Android specifics (informational)

- Discovery beacons + UDP listener run only while the app is in the foreground
  or a follow session is active; a `WifiManager.MulticastLock` is held while listening.
- The TCP listener and ready connections stay up in the background only while
  music is playing or a follow session is active; otherwise they close ~30 s after
  the app leaves the foreground. Desktop apps should simply reconnect when the phone
  reappears in discovery.
- When the Android UI part is gone (task swiped, playback continues in the
  service) incoming `cmd`/`play_queue`/`handoff_pull` get `result not_ready`.
