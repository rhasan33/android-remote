import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'tv/atv.dart';
import 'tv/discovery.dart';
import 'tv/jointspace.dart';
import 'tv/store.dart';

const bg = Color(0xFF121417);
const keyColor = Color(0xFF23272E);
const accent = Color(0xFF1F6FEB);
const powerRed = Color(0xFFD9363E);

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  final store = await TvStore.open();
  runApp(TvRemoteApp(store: store));
}

class TvRemoteApp extends StatelessWidget {
  final TvStore store;
  const TvRemoteApp({super.key, required this.store});

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'TV Remote',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
          brightness: Brightness.dark,
          scaffoldBackgroundColor: bg,
          colorScheme: const ColorScheme.dark(primary: accent, surface: bg),
          useMaterial3: true,
        ),
        home: Home(store: store),
      );
}

/// Talks to the saved TV with whichever protocol it was paired with.
class TvController {
  final TvStore store;
  TvController(this.store);

  AtvRemote? _atv;
  JointSpace? _js;

  AtvRemote get atv {
    if (_atv == null || _atv!.host != store.host) {
      _atv?.close();
      _atv = AtvRemote(store.host);
    }
    return _atv!;
  }

  JointSpace get js {
    final j = _js;
    if (j == null || j.host != store.host || j.user != store.user || j.password != store.password) {
      _js = JointSpace(store.host, user: store.user, password: store.password);
    }
    return _js!;
  }

  Future<void> send(String key) async {
    if (store.isAtv) {
      final code = Keys.androidKeyCodes[key];
      if (code != null) await atv.sendKey(code);
    } else {
      await js.sendKey(key);
    }
  }

  List<String> get _macs => TvFinder.wakeMacs(store.mac, store.certMac.isEmpty ? null : store.certMac);

  /// Power button. Turns the TV off if it's on, and on if it's off or in standby.
  /// [onStatus] gets progress messages while it works.
  Future<String> togglePower(void Function(String) onStatus) async {
    if (!store.isAtv) return _togglePowerJointSpace();
    final a = atv;
    // 1. TV reachable (on, or in standby with the network still awake)?
    try {
      await a.ensureConnected();
      if (a.isOn == false) {
        await a.sendKey(AtvRemote.keyWakeup);
        return 'Turning the TV on';
      }
      await a.sendKey(AtvRemote.keyPower);
      return 'Turning the TV off';
    } catch (_) {
      a.close();
    }
    // 2. Deep standby: wake it over Wi-Fi, then wait for it to come up.
    final macs = _macs;
    if (macs.isEmpty) {
      return "The TV is off and the app doesn't know its MAC address. Add it under Settings > Advanced.";
    }
    onStatus('Waking the TV…');
    final start = DateTime.now();
    var lastWol = DateTime.fromMillisecondsSinceEpoch(0);
    while (DateTime.now().difference(start) < const Duration(seconds: 30)) {
      if (DateTime.now().difference(lastWol) > const Duration(seconds: 6)) {
        lastWol = DateTime.now();
        await TvFinder.wakeOnLan(macs, tvIp: store.host);
      }
      if (await TvFinder.isPortOpen(store.host, 6466, timeout: const Duration(milliseconds: 800))) {
        onStatus('TV is waking up…');
        try {
          await a.ensureConnected();
          if (a.isOn != true) await a.sendKey(AtvRemote.keyWakeup);
          return 'TV is on';
        } catch (_) {
          a.close();
        }
      }
      await Future<void>.delayed(const Duration(seconds: 2));
    }
    return "The TV didn't wake up. On the TV, turn on Settings > Wireless and networks > "
        "Wired or Wi-Fi > Switch on with Wi-Fi (WoWLAN).";
  }

  Future<String> _togglePowerJointSpace() async {
    String? state;
    try {
      state = await js.getPowerState();
    } catch (_) {}
    if (state == 'On') {
      await js.sendKey(Keys.standby);
      return 'Turning the TV off';
    }
    await TvFinder.wakeOnLan(_macs, tvIp: store.host);
    for (var i = 0; i < 10; i++) {
      try {
        await js.setPowerState(true);
        return 'Turning the TV on';
      } catch (_) {
        await Future<void>.delayed(const Duration(seconds: 2));
      }
    }
    return "TV not reachable. Turn on 'Switch on with Wi-Fi (WoWLAN)' on the TV.";
  }

  void close() {
    _atv?.close();
  }
}

class Home extends StatefulWidget {
  final TvStore store;
  const Home({super.key, required this.store});
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> with WidgetsBindingObserver {
  late final TvController tv = TvController(widget.store);
  late bool showSetup = !widget.store.isPaired;
  static const _volumeChannel = MethodChannel('tv_remote/volume_keys');

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _volumeChannel.setMethodCallHandler((call) async {
      if (showSetup) return;
      if (call.method == 'up') _send(Keys.volumeUp);
      if (call.method == 'down') _send(Keys.volumeDown);
    });
    _syncVolumeKeys();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    tv.close();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused) tv.close();
  }

  void _syncVolumeKeys() {
    if (Platform.isAndroid) _volumeChannel.invokeMethod('enable', !showSetup).catchError((_) => null);
  }

  String status = '';

  Future<void> _send(String key) async {
    try {
      await tv.send(key);
    } catch (e) {
      if (mounted) setState(() => status = '$e');
    }
  }

  @override
  Widget build(BuildContext context) {
    final child = showSetup
        ? SetupScreen(
            store: widget.store,
            onDone: (msg) {
              tv.close();
              setState(() {
                showSetup = false;
                status = msg;
              });
              _syncVolumeKeys();
            },
          )
        : RemoteScreen(
            store: widget.store,
            tv: tv,
            status: status,
            onStatus: (s) => setState(() => status = s),
            onSettings: () {
              setState(() => showSetup = true);
              _syncVolumeKeys();
            },
          );
    return Scaffold(body: SafeArea(child: child));
  }
}

// ---------------------------------------------------------------- Remote screen

class RemoteScreen extends StatelessWidget {
  final TvStore store;
  final TvController tv;
  final String status;
  final ValueChanged<String> onStatus;
  final VoidCallback onSettings;
  const RemoteScreen(
      {super.key,
      required this.store,
      required this.tv,
      required this.status,
      required this.onStatus,
      required this.onSettings});

  void _send(String key) async {
    HapticFeedback.lightImpact();
    try {
      await tv.send(key);
    } catch (e) {
      onStatus('$e');
    }
  }

  void _do(String label, Future<void> Function(JointSpace) f) async {
    try {
      await f(tv.js);
      onStatus(label);
    } catch (e) {
      onStatus('$e');
    }
  }

  @override
  Widget build(BuildContext context) {
    return SingleChildScrollView(
      padding: const EdgeInsets.all(20),
      child: Column(children: [
        Row(children: [
          RoundKey(Icons.power_settings_new, 'Power', color: powerRed, onTap: () async {
            HapticFeedback.mediumImpact();
            try {
              onStatus(await tv.togglePower(onStatus));
            } catch (e) {
              onStatus('$e');
            }
          }),
          Expanded(
            child: Text(store.name.isEmpty ? 'Philips TV' : store.name,
                textAlign: TextAlign.center,
                style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w600)),
          ),
          IconButton(onPressed: onSettings, icon: const Icon(Icons.settings, color: Colors.white70)),
        ]),
        const SizedBox(height: 20),
        Row(mainAxisAlignment: MainAxisAlignment.spaceEvenly, children: [
          RoundKey(Icons.input, 'Input', onTap: () => _send(Keys.source)),
          RoundKey(Icons.home, 'Home', onTap: () => _send(Keys.home)),
          RoundKey(Icons.menu, 'Options', onTap: () => _send(Keys.options)),
          if (!store.isAtv) _ambilight(context),
        ]),
        const SizedBox(height: 24),
        _dpad(),
        const SizedBox(height: 16),
        Row(mainAxisAlignment: MainAxisAlignment.spaceEvenly, children: [
          RoundKey(Icons.arrow_back, 'Back', onTap: () => _send(Keys.back)),
          RoundKey(Icons.volume_off, 'Mute', onTap: () => _send(Keys.mute)),
          RoundKey(Icons.play_arrow, 'Play/Pause', onTap: () => _send(Keys.playPause)),
        ]),
        const SizedBox(height: 24),
        Row(mainAxisAlignment: MainAxisAlignment.spaceEvenly, children: [
          Rocker('VOL', () => _send(Keys.volumeUp), () => _send(Keys.volumeDown)),
          Rocker('CH', () => _send(Keys.channelUp), () => _send(Keys.channelDown)),
        ]),
        const SizedBox(height: 24),
        _numberPad(),
        const SizedBox(height: 16),
        Row(mainAxisAlignment: MainAxisAlignment.center, children: [
          for (final (c, k) in [
            (const Color(0xFFE53935), Keys.red),
            (const Color(0xFF43A047), Keys.green),
            (const Color(0xFFFDD835), Keys.yellow),
            (const Color(0xFF1E88E5), Keys.blue),
          ])
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 5),
              child: Material(
                color: c,
                borderRadius: BorderRadius.circular(10),
                child: InkWell(
                    borderRadius: BorderRadius.circular(10),
                    onTap: () => _send(k),
                    child: const SizedBox(width: 56, height: 22)),
              ),
            ),
        ]),
        const SizedBox(height: 16),
        Text(status, style: const TextStyle(color: Colors.grey, fontSize: 13), textAlign: TextAlign.center),
      ]),
    );
  }

  Widget _ambilight(BuildContext context) => PopupMenuButton<VoidCallback>(
        tooltip: 'Ambilight',
        onSelected: (f) => f(),
        itemBuilder: (_) => [
          PopupMenuItem(value: () => _do('Ambilight on', (j) => j.setAmbilightPower(true)), child: const Text('Ambilight on')),
          PopupMenuItem(value: () => _do('Ambilight off', (j) => j.setAmbilightPower(false)), child: const Text('Ambilight off')),
          PopupMenuItem(
              value: () => _do('Ambilight: video', (j) => j.setAmbilightStyle('FOLLOW_VIDEO', 'STANDARD')),
              child: const Text('Follow video: Standard')),
          PopupMenuItem(
              value: () => _do('Ambilight: vivid', (j) => j.setAmbilightStyle('FOLLOW_VIDEO', 'VIVID')),
              child: const Text('Follow video: Vivid')),
          PopupMenuItem(
              value: () => _do('Ambilight: party', (j) => j.setAmbilightStyle('FOLLOW_AUDIO', 'PARTY')),
              child: const Text('Follow audio: Party')),
          PopupMenuItem(
              value: () => _do('Ambilight: warm white', (j) => j.setAmbilightStyle('FOLLOW_COLOR', 'ISF')),
              child: const Text('Colour: Warm white')),
          PopupMenuItem(
              value: () => _do('Ambilight: hot lava', (j) => j.setAmbilightStyle('FOLLOW_COLOR', 'HOT_LAVA')),
              child: const Text('Colour: Hot lava')),
          PopupMenuItem(
              value: () => _do('Ambilight: deep water', (j) => j.setAmbilightStyle('FOLLOW_COLOR', 'DEEP_WATER')),
              child: const Text('Colour: Deep water')),
        ],
        child: const RoundKey(Icons.light_mode, 'Ambilight', color: Color(0xFF6A4BC4)),
      );

  Widget _dpad() {
    Widget arrow(IconData i, String k) => IconButton(
          iconSize: 40,
          padding: const EdgeInsets.all(12),
          onPressed: () => _send(k),
          icon: Icon(i, color: Colors.white),
        );
    return Container(
      width: 230,
      height: 230,
      decoration: const BoxDecoration(color: keyColor, shape: BoxShape.circle),
      child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
        arrow(Icons.keyboard_arrow_up, Keys.up),
        Row(mainAxisAlignment: MainAxisAlignment.center, children: [
          arrow(Icons.keyboard_arrow_left, Keys.left),
          SizedBox(
            width: 84,
            height: 84,
            child: FilledButton(
              style: FilledButton.styleFrom(shape: const CircleBorder(), padding: EdgeInsets.zero),
              onPressed: () => _send(Keys.ok),
              child: const Text('OK', style: TextStyle(fontSize: 18)),
            ),
          ),
          arrow(Icons.keyboard_arrow_right, Keys.right),
        ]),
        arrow(Icons.keyboard_arrow_down, Keys.down),
      ]),
    );
  }

  Widget _numberPad() {
    Widget key(String label, String k) => Padding(
          padding: const EdgeInsets.all(4),
          child: Material(
            color: keyColor,
            borderRadius: BorderRadius.circular(12),
            child: InkWell(
              borderRadius: BorderRadius.circular(12),
              onTap: () => _send(k),
              child: SizedBox(
                  width: 80,
                  height: 48,
                  child: Center(child: Text(label, style: const TextStyle(fontSize: 16)))),
            ),
          ),
        );
    return Column(children: [
      for (final row in [
        [1, 2, 3],
        [4, 5, 6],
        [7, 8, 9]
      ])
        Row(mainAxisAlignment: MainAxisAlignment.center, children: [for (final n in row) key('$n', Keys.digit(n))]),
      Row(mainAxisAlignment: MainAxisAlignment.center, children: [
        key('INFO', Keys.info),
        key('0', Keys.digit(0)),
        key('TV', Keys.watchTv),
      ]),
    ]);
  }
}

class RoundKey extends StatelessWidget {
  final IconData icon;
  final String label;
  final Color color;
  final VoidCallback? onTap;
  const RoundKey(this.icon, this.label, {super.key, this.color = keyColor, this.onTap});

  @override
  Widget build(BuildContext context) => Column(mainAxisSize: MainAxisSize.min, children: [
        Material(
          color: color,
          shape: const CircleBorder(),
          child: InkWell(
            customBorder: const CircleBorder(),
            onTap: onTap == null
                ? null
                : () {
                    HapticFeedback.lightImpact();
                    onTap!();
                  },
            child: SizedBox(width: 56, height: 56, child: Icon(icon, color: Colors.white)),
          ),
        ),
        const SizedBox(height: 2),
        Text(label, style: const TextStyle(color: Colors.grey, fontSize: 11)),
      ]);
}

class Rocker extends StatelessWidget {
  final String label;
  final VoidCallback up, down;
  const Rocker(this.label, this.up, this.down, {super.key});

  @override
  Widget build(BuildContext context) => Container(
        width: 80,
        padding: const EdgeInsets.symmetric(vertical: 6),
        decoration: BoxDecoration(color: keyColor, borderRadius: BorderRadius.circular(40)),
        child: Column(children: [
          IconButton(iconSize: 28, onPressed: up, icon: const Icon(Icons.add)),
          Text(label, style: const TextStyle(color: Colors.white70, fontWeight: FontWeight.w600)),
          IconButton(iconSize: 28, onPressed: down, icon: const Icon(Icons.remove)),
        ]),
      );
}

// ---------------------------------------------------------------- Setup screen

sealed class Step {}

class Searching extends Step {}

class Found extends Step {
  final List<FoundTv> tvs;
  final String? note;
  Found(this.tvs, [this.note]);
}

class Busy extends Step {
  final String text;
  Busy(this.text);
}

class EnterCode extends Step {
  final FoundTv tv;
  final int length; // 4 digits (JointSpace) or 6 hex characters (Android TV)
  final Future<void> Function(String code) finish;
  final String? error;
  EnterCode(this.tv, this.length, this.finish, [this.error]);
  EnterCode withError(String e) => EnterCode(tv, length, finish, e);
}

class SetupScreen extends StatefulWidget {
  final TvStore store;
  final ValueChanged<String> onDone;
  const SetupScreen({super.key, required this.store, required this.onDone});
  @override
  State<SetupScreen> createState() => _SetupScreenState();
}

class _SetupScreenState extends State<SetupScreen> {
  Step step = Searching();
  bool advanced = false;
  late final hostCtl = TextEditingController(text: widget.store.host);
  late final macCtl = TextEditingController(text: widget.store.mac);
  AtvPairing? _pairing;
  int _search = 0;

  TvStore get store => widget.store;

  @override
  void initState() {
    super.initState();
    _scan();
  }

  @override
  void dispose() {
    _pairing?.close();
    super.dispose();
  }

  Future<void> _scan() async {
    final run = ++_search;
    setState(() => step = Searching());
    final tvs = await TvFinder.scan();
    if (!mounted || run != _search) return;
    if (tvs == null) {
      setState(() => step = Found([], "Your phone isn't on Wi-Fi. Connect to the same Wi-Fi as the TV."));
    } else if (tvs.length == 1 && !store.isPaired) {
      _requestCode(tvs.first);
    } else {
      setState(() => step = Found(tvs));
    }
  }

  Future<void> _requestCode(FoundTv tv) async {
    setState(() => step = Busy('Connecting to ${tv.name}…'));
    try {
      if (tv.atv) {
        _pairing?.close();
        final p = _pairing = AtvPairing(tv.host);
        await p.start();
        _show(EnterCode(tv, 6, (code) async {
          await p.finish(code);
          store
            ..protocol = 'atv'
            ..user = ''
            ..password = '';
          if (p.tvMac != null) store.certMac = p.tvMac!;
        }));
      } else {
        final j = JointSpace(tv.host);
        await j.startPairing();
        _show(EnterCode(tv, 4, (code) async {
          await j.finishPairing(code);
          store
            ..protocol = 'jointspace'
            ..user = j.user
            ..password = j.password;
          final mac = await j.getMac();
          if (mac != null) store.mac = mac;
        }));
      }
    } catch (e) {
      _show(Found([tv], "Couldn't ask ${tv.name} for a code: $e"));
    }
  }

  void _show(Step s) {
    if (mounted) setState(() => step = s);
  }

  Future<void> _submit(EnterCode st, String code) async {
    setState(() => step = Busy('Checking the code…'));
    try {
      if (macCtl.text.trim().isNotEmpty) store.mac = macCtl.text.trim();
      await st.finish(code);
      store
        ..host = st.tv.host
        ..name = st.tv.name
        ..paired = true;
      widget.onDone('Connected to ${st.tv.name}');
    } catch (e) {
      _show(st.withError("$e Check the code on the TV, or tap 'Show a new code'."));
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = step;
    return ListView(padding: const EdgeInsets.all(24), children: [
      Row(children: [
        const Expanded(child: Text('Connect your TV', style: TextStyle(fontSize: 24, fontWeight: FontWeight.w600))),
        if (store.isPaired) TextButton(onPressed: () => widget.onDone(''), child: const Text('Done')),
      ]),
      if (store.isPaired)
        Padding(
          padding: const EdgeInsets.only(top: 6),
          child: Text('Connected to ${store.name.isEmpty ? store.host : store.name}',
              style: const TextStyle(color: Color(0xFF7EE787))),
        ),
      const SizedBox(height: 16),
      ...switch (s) {
        Searching() => [
            _spinner('Looking for your TV…'),
            const SizedBox(height: 12),
            const Text('Make sure the TV is switched on and your phone is on the same Wi-Fi.',
                style: TextStyle(color: Colors.grey)),
          ],
        Busy(:final text) => [_spinner(text)],
        Found(:final tvs, :final note) => [
            if (note != null) Text(note, style: const TextStyle(color: Color(0xFFFFA657))),
            const SizedBox(height: 8),
            if (tvs.isEmpty) ...[
              const Text('No TV found', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w600)),
              const SizedBox(height: 6),
              const Text(
                  'Check that the TV is on (not in standby) and on the same Wi-Fi as your phone. '
                  'Guest networks often block this.',
                  style: TextStyle(color: Colors.grey)),
            ] else ...[
              Text(tvs.length == 1 ? 'Found your TV. Tap it to connect.' : 'Tap your TV to connect.',
                  style: const TextStyle(color: Colors.grey)),
              const SizedBox(height: 10),
              for (final tv in tvs) _tvCard(tv),
            ],
            const SizedBox(height: 12),
            Align(
                alignment: Alignment.centerLeft,
                child: OutlinedButton(onPressed: _scan, child: const Text('Search again'))),
          ],
        EnterCode() => [
            CodeEntry(
              key: ValueKey(s),
              tv: s.tv,
              length: s.length,
              error: s.error,
              onSubmit: (c) => _submit(s, c),
              onResend: () => _requestCode(s.tv),
              onCancel: () => _show(Found([s.tv])),
            )
          ],
      },
      const SizedBox(height: 24),
      Align(
        alignment: Alignment.centerLeft,
        child: TextButton(
            onPressed: () => setState(() => advanced = !advanced),
            child: Text(advanced ? 'Hide advanced' : 'Advanced', style: const TextStyle(color: Colors.grey))),
      ),
      if (advanced) ...[
        const Text("Only needed if the TV isn't found automatically.", style: TextStyle(color: Colors.grey)),
        const SizedBox(height: 8),
        TextField(
            controller: hostCtl,
            keyboardType: TextInputType.url,
            decoration: const InputDecoration(labelText: 'TV IP address', border: OutlineInputBorder())),
        const SizedBox(height: 8),
        Align(
          alignment: Alignment.centerLeft,
          child: OutlinedButton(
            onPressed: () async {
              final h = hostCtl.text.trim();
              if (h.isEmpty) return;
              setState(() => step = Busy('Looking at $h…'));
              final js = await TvFinder.isPortOpen(h, 1926, timeout: const Duration(milliseconds: 1500));
              final name = await AtvRemote.fetchName(h) ?? 'TV at $h';
              _requestCode(FoundTv(h, name, !js));
            },
            child: const Text('Connect to this address'),
          ),
        ),
        const SizedBox(height: 12),
        TextField(
          controller: macCtl,
          onChanged: (v) => store.mac = v.trim(),
          decoration: const InputDecoration(
              labelText: 'TV MAC address (optional, for power on)', border: OutlineInputBorder()),
        ),
      ],
    ]);
  }

  Widget _spinner(String text) => Padding(
        padding: const EdgeInsets.only(top: 16),
        child: Row(children: [
          const SizedBox(width: 28, height: 28, child: CircularProgressIndicator(strokeWidth: 3)),
          const SizedBox(width: 14),
          Expanded(child: Text(text, style: const TextStyle(fontSize: 18))),
        ]),
      );

  Widget _tvCard(FoundTv tv) => Padding(
        padding: const EdgeInsets.only(bottom: 10),
        child: Material(
          color: keyColor,
          borderRadius: BorderRadius.circular(16),
          child: InkWell(
            borderRadius: BorderRadius.circular(16),
            onTap: () => _requestCode(tv),
            child: Padding(
              padding: const EdgeInsets.all(18),
              child: Row(children: [
                const Icon(Icons.tv, size: 32, color: accent),
                const SizedBox(width: 16),
                Expanded(
                  child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    Text(tv.name, style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w600)),
                    Text(
                        store.isPaired && store.host == tv.host ? 'Connected' : tv.host,
                        style: const TextStyle(color: Colors.grey, fontSize: 12)),
                  ]),
                ),
                const Icon(Icons.chevron_right, color: Colors.grey),
              ]),
            ),
          ),
        ),
      );
}

/// Boxes for the code shown on the TV; submits when all are filled.
class CodeEntry extends StatefulWidget {
  final FoundTv tv;
  final int length;
  final String? error;
  final ValueChanged<String> onSubmit;
  final VoidCallback onResend, onCancel;
  const CodeEntry(
      {super.key,
      required this.tv,
      required this.length,
      this.error,
      required this.onSubmit,
      required this.onResend,
      required this.onCancel});
  @override
  State<CodeEntry> createState() => _CodeEntryState();
}

class _CodeEntryState extends State<CodeEntry> {
  final ctl = TextEditingController();
  final focus = FocusNode();

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) => focus.requestFocus());
  }

  @override
  void dispose() {
    ctl.dispose();
    focus.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final hex = widget.length == 6;
    final code = ctl.text;
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      const Text('Enter the code on your TV', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
      const SizedBox(height: 6),
      Text(
        hex
            ? '${widget.tv.name} is now showing a 6-character code (numbers and letters A-F). Type it here.'
            : '${widget.tv.name} is now showing a 4-digit code. Type it here.',
        style: const TextStyle(color: Colors.grey),
      ),
      const SizedBox(height: 18),
      GestureDetector(
        onTap: () => focus.requestFocus(),
        child: Stack(alignment: Alignment.center, children: [
          // Invisible field that receives the typing; the boxes show it.
          Opacity(
            opacity: 0,
            child: SizedBox(
              width: 1,
              child: TextField(
                controller: ctl,
                focusNode: focus,
                autocorrect: false,
                enableSuggestions: false,
                keyboardType: hex ? TextInputType.visiblePassword : TextInputType.number,
                textCapitalization: TextCapitalization.characters,
                inputFormatters: [
                  FilteringTextInputFormatter.allow(RegExp(hex ? '[0-9a-fA-F]' : '[0-9]')),
                  LengthLimitingTextInputFormatter(widget.length),
                  TextInputFormatter.withFunction(
                      (o, n) => n.copyWith(text: n.text.toUpperCase(), selection: n.selection)),
                ],
                onChanged: (v) {
                  setState(() {});
                  if (v.length == widget.length) widget.onSubmit(v);
                },
              ),
            ),
          ),
          Row(mainAxisAlignment: MainAxisAlignment.center, children: [
            for (var i = 0; i < widget.length; i++)
              Container(
                width: hex ? 46 : 58,
                height: 70,
                margin: const EdgeInsets.symmetric(horizontal: 5),
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: i == code.length ? const Color(0xFF2D333B) : keyColor,
                  borderRadius: BorderRadius.circular(14),
                  border: i == code.length ? Border.all(color: accent, width: 1.5) : null,
                ),
                child: Text(i < code.length ? code[i] : '',
                    style: const TextStyle(fontSize: 32, fontWeight: FontWeight.w600)),
              ),
          ]),
        ]),
      ),
      if (widget.error != null) ...[
        const SizedBox(height: 12),
        Text(widget.error!, style: const TextStyle(color: Color(0xFFFF7B72))),
      ],
      const SizedBox(height: 8),
      Row(children: [
        TextButton(onPressed: widget.onResend, child: const Text('Show a new code')),
        TextButton(onPressed: widget.onCancel, child: const Text('Cancel')),
      ]),
    ]);
  }
}
