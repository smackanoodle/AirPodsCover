# AirPods Cover

> **Status: experimental, and it doesn't work very well.** It was built for one phone
> (a Galaxy Z Flip 7 on One UI 9 / Android 17) and one pair of off-brand AirPods 2.
> While the lid is shut the case level is an **estimate**, not a reading. The charge
> model is guesswork on the slow side. Expect wrong numbers, and expect it to break on
> other phones, other One UI versions and other buds. Read
> [Known problems](#known-problems) before relying on it.

An Android app that shows **Samsung Wireless PowerShare** status and the charge of an
AirPods (2nd gen) case on the back of the phone, with an estimate of when the case will
be full. It's meant to be seen on the **always-on display** of the closed phone.

All the logic is in Rust (`core/`, the `podcore` crate): Bluetooth broadcast and AAP
decoding, the charging session and the charge model. The Kotlin layer (`app/`) only
receives broadcasts, holds the sockets, and draws.

## What it shows, and where

- **Live Update (AOD and locked cover screen).** While charging, the app's notification
  is an Android 16 Live Update: "Case 93% · sharing power", "Full ≈ 12:04 PM", a
  progress bar, and a countdown to full that ticks without updates. One UI shows it in
  the Now Bar, including on the AOD of the closed phone.
- **FlexWindow widget (unlocked cover screen).** Settings → Cover screen → Widgets →
  **AirPods Cover**. It shows a clock, the PowerShare state, the case ring and
  **−5 / Start·Stop / +5** buttons. On One UI 9 the cover only shows widgets while the
  phone is unlocked.
- **Full-screen view**, if you open the app.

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

1. Open the app once on the main screen and allow **Nearby devices** and
   **Notifications**. This also starts the service; Android only allows that while
   the app is in the foreground.
2. If the Live Update doesn't appear: Settings → Notifications → Advanced settings →
   **Live notifications** → allow AirPods Cover.
3. To see it on the closed phone: turn the AOD on with **Show always** (or use a
   routine), and turn power saving off; it hides the AOD.
4. Optional: add the cover widget (see above).

## License

BSD-3-Clause.
