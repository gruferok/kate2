# EMO — UI Style Guide

The previous version of this file documented a "VG Store" leather-goods
site that has nothing to do with this music app. It is replaced here
with the actual EMO design tokens — taken from
`app/src/main/java/com/katplus/app/ui/theme/`.

## 1. Palette

Source of truth: `Color.kt` in the theme package. Names below match the
Compose `Color` constants used throughout `MusicComponents.kt`,
`LoginScreen.kt`, and the screen files.

| Token       | Hex        | Used for                                       |
|-------------|------------|------------------------------------------------|
| `Void`      | `#030304`  | Root background                                |
| `Surface`   | `#0F0F14`  | Cards, sheets, captcha frame                   |
| `Layer`     | `#16161C`  | Dialog containers, selection top bar           |
| `Pink`      | `#FF3D7F`  | Primary CTA, active state, brand               |
| `Blush`     | `#FF85A8`  | Secondary accent, switch-on, success ticks     |
| `White`     | `#F5F0F0`  | Primary text                                   |
| `Gray`      | `#7A7A8A`  | Secondary text, disabled icons                 |
| `RedAlert`  | `#FF6B6B`  | Inline error text                              |

Backgrounds are always one of `Void / Surface / Layer`. We never put
black-on-white surfaces anywhere.

## 2. Typography

Material 3 type scale, no custom font families. Reserve weight to mark
hierarchy:

- `titleLarge` + `FontWeight.Bold` → screen header
- `titleMedium` → dialog titles, prompt headers
- `titleSmall` + `SemiBold` → row primary line (track title, playlist name)
- `bodyMedium` → settings rows, button labels in secondary buttons
- `bodySmall` → row secondary line (artist, "X треков"), inline help
- `displayMedium` → only the "EMO" wordmark on login screen

Russian copy. Tone is brief and human, not corporate. Buttons are upper
case (`ВОЙТИ`, `ОТПРАВИТЬ`) — the rest of the UI is sentence case.

## 3. Spacing

- `12.dp` between row icon and row text content
- `16–20.dp` vertical between sections inside a screen
- `48.dp` square covers in lists, `144.dp` Coil decode size
- `54.dp` height for primary CTA buttons
- `RoundedCornerShape(6.dp)` for thumbnails, `8.dp` captcha image,
  `10–12.dp` for buttons, `16.dp` for player cover

## 4. Components

- **TrackCard** (`MusicComponents.kt`): `combinedClickable`; tap plays,
  long-press opens bottom sheet with "Добавить в очередь".
- **PlaylistRow** (`PlaylistScreen.kt`): tap opens, long-press toggles
  multi-select mode (which is derived from `selectedIds.isNotEmpty()`,
  never tracked separately).
- **ScreenHeader**: 32–36 dp top padding, title left, optional trailing
  slot for Settings / cache buttons.
- **Settings dialog**: `AlertDialog` with `containerColor = Layer`, body
  rows separated by `Spacer(8.dp)`.
- **Captcha image** (`LoginScreen.CaptchaForm`): always fetched with
  Kate Mobile UA — VK serves a "not supported" placeholder otherwise.

## 5. Loading and empty states

- Spinner: `CircularProgressIndicator(color = Pink)`.
- Empty: centered `Icons.AutoMirrored.Filled.QueueMusic` (or
  `Icons.Default.MusicNote`) at 64 dp, tinted `Gray`, plus single
  Russian sentence below.
- Error in dialogs: `Color(0xFFFF6B6B)` text, no icon.

## 6. Density

- LazyColumns end with `contentPadding = PaddingValues(bottom = 80.dp)`
  so the mini-player + bottom nav don't occlude the last row.
- Text in lists is `maxLines = 1` — no wrapping in track rows.

## 7. Motion

- Default: `crossfade(true)` on every Coil request that may swap (covers,
  captcha image).
- Sheets / drawers: stock Material 3 animation, no custom durations.
- The full player has a `combinedScale` shared-element-style zoom on
  cover — see `MusicPlayerScreen.kt`.

## 8. What we do NOT do

- No custom fonts beyond Material defaults.
- No glassmorphism / blur — the device-side blur cost was visible.
- No emoji in user-facing strings (Russian copy reads better without
  them).
- No light mode. The whole color system assumes dark.
