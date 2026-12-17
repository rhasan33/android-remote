# TV Remote (Flutter: Android + iPhone)

The same remote as the Android app in `../app`, written once in Flutter so it runs on both Android and iOS.

- Finds the TV on the Wi-Fi by itself, lists it by name, pairs with the code shown on the TV.
- Google Android TV Remote protocol v2 (6-character code), Philips JointSpace v6 fallback (4-digit PIN, Ambilight).
- All protocol code is plain Dart (`lib/tv/`): the same code runs on both platforms.

| File | What it does |
|---|---|
| `lib/tv/atv.dart` | Android TV Remote v2: phone certificate, pairing (6467), commands (6466) |
| `lib/tv/jointspace.dart` | Philips JointSpace API, Digest auth, Ambilight, key names and Android key codes |
| `lib/tv/discovery.dart` | Finds TVs on the /24 subnet, gets their names, Wake-on-LAN |
| `lib/tv/pb.dart`, `der.dart` | Minimal protobuf and DER helpers |
| `lib/main.dart` | Screens: connect (search, code entry) and remote |

## Build

```bash
flutter pub get
flutter test
flutter build apk --release --split-per-abi --target-platform android-arm64   # Android
flutter build ios --release            # iPhone, needs Xcode and signing with your Apple ID
```

GitHub Actions (`.github/workflows/flutter.yml`) builds both on every push: an Android APK and an
unsigned iOS `.ipa` (download from the run's artifacts).

## Putting it on an iPhone

iPhones only run signed apps. Either:

1. **Xcode** (Mac): open `ios/Runner.xcworkspace`, Signing & Capabilities > Team = your Apple ID, change the
   bundle id if Xcode asks, plug in the iPhone, press Run. On the iPhone: Settings > Privacy & Security >
   Developer Mode on.
2. **Sideloadly / AltStore** (Mac or Windows): load the unsigned `.ipa` from GitHub Actions and sign it with
   your Apple ID.

With a free Apple ID the app stops opening after 7 days and must be installed again. A paid Apple Developer
account ($99/year) gives 1-year signing and TestFlight.

On first launch iOS asks to allow "local network" access: allow it, or the app can't see the TV.

## Power on and off

- **Off:** the power button sends POWER when the TV says it's on.
- **On, light standby** (TV still on the network): the app connects and sends WAKEUP.
- **On, deep standby** (TV off the network): the app sends Wake-on-LAN packets, waits up to 30 s for the TV to
  come back, then sends WAKEUP. The TV needs **Settings > Wireless and networks > Wired or Wi-Fi > Switch on with
  Wi-Fi (WoWLAN) = On**. The app wakes the saved MAC, the MAC in the TV's certificate (wired) and that MAC + 1
  (Philips' Wi-Fi MAC), so it usually needs no manual MAC.
- **iPhone:** iOS only lets apps send broadcast packets with Apple's multicast entitlement
  (`com.apple.developer.networking.multicast`, requested from Apple). Without it the app still sends the packet
  straight to the TV's IP, which works on many routers but not all.
