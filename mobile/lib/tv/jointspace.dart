import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:pointycastle/export.dart';

import 'tv_error.dart';

/// Philips JointSpace API v6 (HTTPS port 1926, Digest auth). Used when the TV has it switched on;
/// it also controls Ambilight.
///
/// Pairing: POST /6/pair/request -> TV shows a 4-digit PIN -> POST /6/pair/grant with an HMAC
/// signature over (timestamp + PIN). Follows eslavnov/pylips and Home Assistant philips_js.
class JointSpace {
  final String host;
  String user;
  String password;
  JointSpace(this.host, {this.user = '', this.password = ''});

  static const _secretB64 =
      'JCqdN5AcnAHgJYseUn7ER5k3qgtemfUvMRghQpTfTZq7Cvv8EPQPqfz6dDxPQPSu4gKFPWkJGw32zyASgJkHwCjU';

  String get _base => 'https://$host:1926/6/';

  // ---------- Pairing ----------

  String? _deviceId;
  String? _authKey;
  int? _timestamp;

  Future<void> startPairing() async {
    _deviceId = _randomId(16);
    final body = {
      'scope': ['read', 'write', 'control'],
      'device': _device(_deviceId!),
    };
    final r = await _request('POST', 'pair/request', jsonEncode(body), auth: false);
    final j = jsonDecode(r.body) as Map<String, dynamic>;
    if (j['error_id'] != 'SUCCESS') throw TvError('TV refused pairing: ${r.body}');
    _authKey = j['auth_key'] as String;
    _timestamp = (j['timestamp'] as num).toInt();
  }

  Future<void> finishPairing(String pin) async {
    if (_deviceId == null) throw TvError('Start pairing first.');
    final body = {
      'auth': {
        'auth_AppId': '1',
        'pin': pin,
        'auth_timestamp': _timestamp,
        'auth_signature': signature(_timestamp!, pin),
      },
      'device': _device(_deviceId!),
    };
    user = _deviceId!;
    password = _authKey!;
    final r = await _request('POST', 'pair/grant', jsonEncode(body), auth: true);
    if (r.code < 200 || r.code > 299) {
      user = '';
      password = '';
      throw TvError("That code didn't work (HTTP ${r.code}).");
    }
  }

  Map<String, dynamic> _device(String id) => {
        'device_name': 'Phone',
        'device_os': Platform.operatingSystem,
        'app_name': 'TV Remote',
        'type': 'native',
        'app_id': 'com.rakib.tv_remote',
        'id': id,
      };

  static String signature(int timestamp, String pin) {
    final mac = HMac(SHA1Digest(), 64)..init(KeyParameter(base64.decode(_secretB64)));
    final hex = _hex(mac.process(Uint8List.fromList(utf8.encode('$timestamp$pin'))));
    return base64.encode(utf8.encode(hex));
  }

  // ---------- Commands ----------

  Future<void> sendKey(String key) => post('input/key', {'key': key});

  Future<String> getPowerState() async =>
      (jsonDecode(await get('powerstate')) as Map<String, dynamic>)['powerstate'] as String? ?? 'Unknown';

  Future<void> setPowerState(bool on) => post('powerstate', {'powerstate': on ? 'On' : 'Standby'});

  Future<void> setAmbilightPower(bool on) => post('ambilight/power', {'power': on ? 'On' : 'Off'});

  Future<void> setAmbilightStyle(String styleName, String menuSetting) => post('ambilight/currentconfiguration',
      {'styleName': styleName, 'isExpert': false, 'menuSetting': menuSetting});

  /// The TV's system info without auth (has "name"), or null if it wants auth. Throws if unreachable.
  Future<Map<String, dynamic>?> getSystem() async {
    final r = await _request('GET', 'system', null, auth: false);
    try {
      return jsonDecode(r.body) as Map<String, dynamic>;
    } catch (_) {
      return null;
    }
  }

  /// Best effort: the TV's MAC address (for Wake-on-LAN).
  Future<String?> getMac() async {
    try {
      final arr = jsonDecode(await get('network/devices')) as List<dynamic>;
      final devs = arr.cast<Map<String, dynamic>>()
        ..sort((a, b) => ((a['type'] as String?)?.toLowerCase() == 'wifi' ? 0 : 1)
            .compareTo((b['type'] as String?)?.toLowerCase() == 'wifi' ? 0 : 1));
      for (final d in devs) {
        final m = d['mac'] as String?;
        if (m != null && ':'.allMatches(m).length == 5) return m;
      }
    } catch (_) {}
    return null;
  }

  Future<String> get(String path) async => _checked(await _request('GET', path, null, auth: true));
  Future<String> post(String path, Map<String, dynamic> body) async =>
      _checked(await _request('POST', path, jsonEncode(body), auth: true));

  String _checked(_Resp r) {
    if (r.code == 401) throw TvError('Not paired (TV said 401). Connect again from Settings.');
    if (r.code < 200 || r.code > 299) throw TvError('TV answered HTTP ${r.code}.');
    return r.body;
  }

  // ---------- HTTP with Digest auth ----------

  Map<String, String>? _challenge;
  int _nc = 0;

  Future<_Resp> _request(String method, String path, String? body, {required bool auth}) async {
    final url = _base + path;
    var r = await _raw(method, url, body, auth && _challenge != null ? _authHeader(method, url) : null);
    if (auth && r.code == 401 && r.wwwAuth != null) {
      _challenge = _parseChallenge(r.wwwAuth!);
      _nc = 0;
      if (_challenge != null) r = await _raw(method, url, body, _authHeader(method, url));
    }
    return r;
  }

  String _authHeader(String method, String url) {
    final c = _challenge!;
    _nc++;
    final uri = Uri.parse(url).path;
    final cnonce = _randomId(16);
    final nc = _nc.toRadixString(16).padLeft(8, '0');
    final ha1 = _md5('$user:${c['realm']}:$password');
    final ha2 = _md5('$method:$uri');
    final qop = c['qop'];
    final resp = qop != null ? _md5('$ha1:${c['nonce']}:$nc:$cnonce:auth:$ha2') : _md5('$ha1:${c['nonce']}:$ha2');
    final sb = StringBuffer('Digest username="$user", realm="${c['realm']}", nonce="${c['nonce']}", uri="$uri", '
        'response="$resp", algorithm=MD5');
    if (qop != null) sb.write(', qop=auth, nc=$nc, cnonce="$cnonce"');
    if (c['opaque'] != null) sb.write(', opaque="${c['opaque']}"');
    return sb.toString();
  }

  static Map<String, String>? _parseChallenge(String h) {
    if (!h.trim().toLowerCase().startsWith('digest')) return null;
    final m = <String, String>{};
    for (final x in RegExp(r'(\w+)=(?:"([^"]*)"|([^,\s]+))').allMatches(h)) {
      m[x.group(1)!.toLowerCase()] = x.group(2) ?? x.group(3) ?? '';
    }
    return m.containsKey('nonce') ? m : null;
  }

  Future<_Resp> _raw(String method, String url, String? body, String? authHeader) async {
    final client = HttpClient()
      ..connectionTimeout = const Duration(seconds: 3)
      ..badCertificateCallback = (_, _, _) => true; // TV's self-signed cert, local network only
    try {
      final req = await client.openUrl(method, Uri.parse(url));
      req.headers.contentType = ContentType.json;
      if (authHeader != null) req.headers.set('Authorization', authHeader);
      if (body != null) req.write(body);
      final res = await req.close().timeout(const Duration(seconds: 5));
      final text = await res.transform(utf8.decoder).join();
      return _Resp(res.statusCode, text, res.headers.value('www-authenticate'));
    } on SocketException catch (e) {
      throw TvError("Can't reach the TV at $host (${e.message}). Is it on and on the same Wi-Fi?");
    } finally {
      client.close(force: true);
    }
  }

  static String _md5(String s) => _hex(MD5Digest().process(Uint8List.fromList(utf8.encode(s))));
  static String _hex(List<int> b) => b.map((x) => x.toRadixString(16).padLeft(2, '0')).join();
  static String _randomId(int len) {
    const chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';
    final r = Random.secure();
    return List.generate(len, (_) => chars[r.nextInt(chars.length)]).join();
  }
}

class _Resp {
  final int code;
  final String body;
  final String? wwwAuth;
  _Resp(this.code, this.body, this.wwwAuth);
}

/// Key names the UI uses (JointSpace names), with their Android TV key codes.
class Keys {
  static const standby = 'Standby', volumeUp = 'VolumeUp', volumeDown = 'VolumeDown', mute = 'Mute';
  static const channelUp = 'ChannelStepUp', channelDown = 'ChannelStepDown';
  static const up = 'CursorUp', down = 'CursorDown', left = 'CursorLeft', right = 'CursorRight', ok = 'Confirm';
  static const back = 'Back', home = 'Home', source = 'Source', options = 'Options', info = 'Info';
  static const playPause = 'PlayPause', watchTv = 'WatchTV';
  static const red = 'RedColour', green = 'GreenColour', yellow = 'YellowColour', blue = 'BlueColour';
  static String digit(int n) => 'Digit$n';

  static final Map<String, int> androidKeyCodes = {
    standby: 26, volumeUp: 24, volumeDown: 25, mute: 164, channelUp: 166, channelDown: 167,
    up: 19, down: 20, left: 21, right: 22, ok: 23, back: 4, home: 3, source: 178, options: 82,
    info: 165, playPause: 85, watchTv: 170, red: 183, green: 184, yellow: 185, blue: 186,
    for (var i = 0; i <= 9; i++) digit(i): 7 + i,
  };
}
