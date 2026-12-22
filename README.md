# AirPods Cover

> **Status: experimental, and it doesn't work very well.** It was built for one phone
> (a Galaxy Z Flip 7 on One UI 9 / Android 17) and one pair of off-brand AirPods 2.
> While the lid is shut the case level is an **estimate**, not a reading. The charge
> model is guesswork on the slow side. Expect wrong numbers, and expect it to break on
> other phones, other One UI versions and other buds. Read
> [Known problems](#known-problems) before relying on it.

An Android AirPods companion, an Android port of
[AirPodsDecky](https://github.com/smackanoodle/AirPodsDecky). It shows a popup when the
case opens, with an animated case and quick pair, plus batteries, ear detection and the
buds' settings. It also shows **Samsung Wireless PowerShare** status and the charge of
a case sitting on the back of the phone, with an estimate of when the case will be
full, made to be seen on the **always-on display** of the closed phone.

All the logic is in Rust (`core/`, the `podcore` crate): Bluetooth broadcast and AAP
decoding, the buds' state, the case animation's pose graph, the charging session and
the charge model. The Kotlin layer (`app/`) only receives broadcasts, holds the
sockets, draws, and does what the core's events ask.

## AirPods features

- **Popup when the case opens.** A card slides up from the bottom of whichever screen is
  on (cover or main). The case animates open and follows each bud as you take it out
  or put it back; the three batteries show charging and in-ear state. It goes away by
  itself a few seconds after things settle, when the lid shuts, or when you swipe it
  down. It needs **Display over other apps**; without that, a notification is shown
  instead. Overlays never show over the lock screen.
- **Quick pair.** If a case opens near the phone and isn't paired, the popup (and the
  app) shows **Pair**. Pairing forces the classic transport, because an address seen
  only over BLE would otherwise bond over LE and get no audio. If it fails, hold the
  case button until the light flashes white and try again.
- **Exact batteries, ear detection, in-case per bud** over AAP while the buds are
  connected. Last real levels are remembered for when they aren't.
- **Low-battery notification** (threshold 5–50%).
- **Pause media when a bud leaves your ear** (off by default). It waits (0.1–10 s,
  default 2.5 s), then checks again, and putting the bud back in the case cancels it.
- **Noise control and the AirPods' own settings** (conversation awareness, with optional
  volume ducking, adaptive level, press-and-hold, the noise-control cycle, press speed,
  and so on), shown **only for what the buds report**. Off-brand buds usually report
  none of these; real AirPods should, but that is untested.
- **Connect / Disconnect.** Android only lets privileged apps do this. The app tries,
  and if Android refuses it opens Bluetooth settings. The buds reconnect by themselves
  when the lid opens anyway.

AAP allows **one app at a time**. Close or uninstall other AirPods battery or popup apps,
or AirPods Cover gets no exact levels, ear detection or settings (the home screen says
"no AAP" when that happens).

## What it shows, and where

- **Live Update (AOD and locked cover screen).** While charging, the app's notification
  is an Android 16 Live Update: "Case 93% · sharing power", "Full ≈ 12:04 PM", a
  progress bar, and a countdown to full that ticks without updates. One UI shows it in
  the Now Bar, including on the AOD of the closed phone.
- **FlexWindow widget (unlocked cover screen).** Settings → Cover screen → Widgets →
  **AirPods Cover**. It shows a clock, the PowerShare state, the case ring and
  **−5 / Start·Stop / +5** buttons. On One UI 9 the cover only shows widgets while the
  phone is unlocked.
- **Full-screen charging view**: **Open the charging screen** in the app.

## Where the numbers come from

1. **PowerShare state:** Samsung's sticky, unprotected broadcast
   `com.samsung.server.BatteryService.action.WIRELESS_POWER_SHARING_TX_EVENT`, int
   extra `tx_event`. Bit `0x1` means on and `0x2` means a device is drawing power. This
   starts and ends charging sessions.
2. **Exact level (AAP):** Apple's accessory protocol over classic L2CAP PSM `0x1001`,
   the same thing [AirPods Manager](https://github.com/smackanoodle/AirPodsManager) uses
   on Linux. The buds only answer while connected, which means while the lid is open.
   Android has no public API for this socket, so the app builds one with
   `BluetoothSocket`'s hidden constructor, using
   [HiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) limited to that
   constructor. This needs Google's Android 16 QPR3 / 17 Bluetooth fix; it works
   without root on the Flip 7 with One UI 9.
3. **Rough level (BLE broadcast):** the case's proximity-pairing advert gives 10 %
   steps. It's only used until the buds have answered over AAP once. Off-brand buds
   can broadcast stale bytes for hours.
4. **Between readings:** a conservative charge model (below) carries the last reading
   forward.

So: **open the lid once while the case sits on the phone.** AAP gives the exact level,
and the estimate runs from there.

## Charge model (conservative guesses)

| Quantity | Value | Why |
|---|---|---|
| Case battery | 1.52 Wh (398 mAh) | Apple's rating, AirPods 2 wireless case |
| Each bud | 0.093 Wh | Apple's rating |
| Into the case battery, 0–80 % | 0.6 W | PowerShare sends ≤ 4.5 W. Most of that is lost through a magnetic ring and case, and the case limits its own wireless intake |
| 80–100 % (taper) | 0.3 W | Lithium constant-voltage phase |

Empty to full is about 3 h. Buds in the case are topped up first, before the case
level rises. The values are in `ChargeModel::default()` in `core/src/estimate.rs`.
Off-brand cases may hold more or less than 1.52 Wh.

## Known problems

- **On the AOD the Live Update says "Gemini Intelligence" with Gemini's logo**, unless
  you turn on a Samsung test switch. One UI 9 only puts a third-party Live Update on the
  AOD and in the Now Bar if the app is on Samsung's allowlist or the notification is
  marked as an "automation", which One UI always credits to Gemini. With
  `adb shell settings put secure enable_notification_nowbar_test 1`, standard Live
  Updates are promoted too, and AirPods Cover then shows under its own name and icon.
  The switch affects every app that posts Live Updates; undo it with
  `adb shell settings delete secure enable_notification_nowbar_test`.
- **The level is an estimate while the lid is shut.** The case says nothing when it's
  closed; that's true of real AirPods too.
- **The buds accept one AAP connection at a time.** Another AirPods battery app on the
  phone, or a computer running AirPods Manager, can take the channel. The buds then
  refuse AirPods Cover (L2CAP "no resources", reason `0x4`), and it falls back to the
  rough broadcast.
- **Stuck broadcasts.** Before the first AAP reading, off-brand buds can report a frozen
  level. One test read case 30 % while the real level was 96 %.
- **No PowerShare on/off button.** The switch and Samsung's PowerShare screens need
  `signature|privileged` permissions. Use Samsung's quick settings tile.
- **No automatic AOD toggle.** One UI's `aod_mode` is a private `Settings.System` key
  that apps can't write, even with `WRITE_SECURE_SETTINGS`. A Samsung Modes &
  Routines routine works instead.
- **The Now Bar shows an AI/Gemini-style icon** on the item, probably because of the
  Samsung flag (`android.ongoingActivityNoti.automation`) that lets One UI show
  third-party Live Updates.
- **A foreground service runs all the time,** because Samsung only delivers the
  PowerShare broadcast to running receivers. It holds receivers and wakes nothing on
  its own, and it scans for the case only while PowerShare is sharing. Its
  notification is the Live Update.
- Only tested on one Flip 7 with one pair of off-brand AirPods 2, which identify
  themselves as model `0x0220`.

## Build

You need the Android SDK (platform 36 and 36.1) and the NDK, JDK 17 or 21, Rust with
`aarch64-linux-android`, and `cargo-ndk`:

```sh
rustup target add aarch64-linux-android
cargo install cargo-ndk
(cd core && cargo test)          # host tests for the Rust logic
./gradlew assembleRelease        # runs cargo ndk itself
adb install app/build/outputs/apk/release/app-release.apk
```

## Set up

Needs Android 14 or later; exact levels over AAP need Android 16 QPR3 / 17.

1. Open the app once on the main screen and allow **Nearby devices** and
   **Notifications**. This also starts the service; Android only allows that while
   the app is in the foreground. Open it again after updating the app.
2. For the case popup, tap **Allow popups** in the app (Display over other apps).
3. If the Live Update doesn't appear: Settings → Notifications → Advanced settings →
   **Live notifications** → allow AirPods Cover.
4. To see it on the closed phone: turn the AOD on with **Show always** (or use a
   routine), and turn power saving off; it hides the AOD.
5. Optional: add the cover widget (see above).

## License

BSD-3-Clause.

Case opening animation made by smackanoodle (shared with AirPodsDecky), using
["Airpods II gen."](https://sketchfab.com/3d-models/airpods-ii-gen-b50a4b00ce514ba9a18b943683a34a93)
by Satanmanjoke, licensed under
[Creative Commons Attribution 4.0](https://creativecommons.org/licenses/by/4.0/). The
model was animated and rendered in Blender. The frames in `app/src/main/assets/frames/`
are those renders, cropped and converted to WebP. The 3D model itself is not included.
Setting identifiers follow LibrePods' public protocol notes; no LibrePods code is used.
