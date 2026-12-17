# Philips TV Remote (Android)

A Wi-Fi remote app for Android phones, made for the Philips 55PUS8107/12 (Android TV) and working with other Philips Android TVs. The phone does **not** need an IR blaster.

**Download:** the latest APK is on the [Releases page](https://github.com/rhasan33/android-remote/releases).

## How it works

The app finds the TV on your Wi-Fi by itself and pairs with a code shown on the TV. It can talk to the TV in two ways and picks the one the TV offers:

1. **Android TV Remote protocol v2** (Google's, the one the Google TV app uses). Ports 6466/6467, TLS.
   - The app creates its own certificate the first time it runs and keeps it on the phone.
   - Pairing: the TV shows a **6-character code** (0-9, A-F). You type it in the app, and from then on the TV trusts this phone.
   - Buttons are sent as Android key codes (power, volume, D-pad, home, back, input, digits, colour keys and so on).
   - This is what the 55PUS8107/12 uses, since its Philips JointSpace API is switched off by default.
2. **Philips JointSpace API v6** (fallback, used when the TV has it on). HTTPS port 1926.
   - Pairing with a **4-digit PIN** shown on the TV.
   - Also controls **Ambilight** (on/off, follow video, follow audio, fixed colours). The Ambilight button only appears in this mode.

### Buttons

| Area | Buttons |
|---|---|
| Top | Power, Settings |
| Shortcuts | Input (Source), Home, Options/Menu, Ambilight (JointSpace mode only) |
| Navigation | D-pad with OK, Back, Mute, Play/Pause |
| Rockers | Volume +/-, Channel +/- |
| Number pad | 0-9, Info, TV |
| Colour keys | Red, Green, Yellow, Blue |
| Extra | The phone's volume buttons change the TV volume while the app is open |

## Install the APK

1. Download `philips-remote-*.apk` from [Releases](https://github.com/rhasan33/android-remote/releases) on your phone and open it.
2. Allow "Install unknown apps" for your browser or file manager when Android asks.
3. Samsung phones: if it says **"Blocked by Auto Blocker"**, turn it off for the install (Settings > Security and privacy > Auto Blocker), then turn it back on afterwards.

## First use

1. Phone on the **same Wi-Fi** as the TV, and the TV switched on.
2. Open the app. It searches by itself and lists the TV by name (for example "55PUS8107/12").
   - If it finds only one TV, it asks that TV for a code straight away.
3. Type the code shown on the TV. The remote opens.
4. The gear icon opens the connect screen again (to re-pair or pick another TV). If the TV isn't found, "Advanced" lets you type its IP address.

### Switching the TV on

Power **off** always works. Power **on** from standby needs the TV to keep Wi-Fi alive:

- On the TV: Settings > Wireless and networks > Wired or Wi-Fi > **Switch on with Wi-Fi (WoWLAN)** > On.
- The app sends a Wake-on-LAN packet to the TV's MAC address. It tries to learn the MAC during pairing; you can also type it under "Advanced" (TV: Settings > Wireless and networks > Wired or Wi-Fi > View network settings).

## Build from source

Requirements: JDK 17 and the Android SDK (platform 35, build-tools 35). Android Studio has both.

```bash
echo "sdk.dir=/path/to/android/sdk" > local.properties
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or open the folder in Android Studio and press Run. Every push to GitHub also builds the APK through `.github/workflows/build.yml` (download it from the run's artifacts).

## Troubleshooting

- **"No TV found"**: the TV must be fully on (not in standby), and phone and TV on the same Wi-Fi. Guest networks or "AP/client isolation" on the router block this.
- **Code not accepted**: tap "Show a new code" and type the new one; codes expire after a short time.
- **"The TV didn't accept this phone"**: pair again from the gear icon. A TV reset clears pairings. If it keeps failing, on the TV go to Settings > Apps > Show system apps > Android TV Remote Service > Clear data, then pair again.

## Code map

- `AndroidTvRemote.kt`: Android TV Remote protocol v2 (certificate, pairing on 6467, commands on 6466, protobuf framing, key map, TV name lookup).
- `PhilipsTvClient.kt`: Philips JointSpace API (pairing, Digest auth, keys, power, volume, Ambilight, Wake-on-LAN).
- `TvStore.kt`: saved TV, protocol and pairing; network scan that finds TVs and their names.
- `MainActivity.kt`: Jetpack Compose UI (remote screen and connect screen).

## Credits

Protocol details come from community work: [tronikos/androidtvremote2](https://github.com/tronikos/androidtvremote2) (Android TV Remote v2) and [eslavnov/pylips](https://github.com/eslavnov/pylips) / Home Assistant `philips_js` (JointSpace). Neither Google nor Philips publishes these protocols officially.
