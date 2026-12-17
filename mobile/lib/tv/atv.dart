import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'dart:math';
import 'dart:typed_data';

import 'package:pointycastle/export.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'der.dart';
import 'pb.dart';
import 'tv_error.dart';

/// Google "Android TV Remote" protocol v2, the one the Google TV app uses.
///
/// - The phone has its own self-signed certificate, made once and kept in app storage.
/// - Pairing (port 6467): TLS with that certificate, a few protobuf messages, the TV shows a
///   6-character code, the app sends back SHA-256(client key, server key, code).
/// - Commands (port 6466): TLS with the same certificate, a configure handshake, ping/pong,
///   then one key message per button press (Android KEYCODE_* numbers).
///
/// Message layout follows the protocol descriptors in the open source androidtvremote2 package.
class AtvIdentity {
  final String certPem;
  final String keyPem;
  final BigInt modulus;
  final BigInt exponent;
  AtvIdentity(this.certPem, this.keyPem, this.modulus, this.exponent);

  static AtvIdentity? _cached;

  /// The phone's certificate and key, created on first use (takes a few seconds once).
  static Future<AtvIdentity> get() async {
    if (_cached != null) return _cached!;
    final prefs = await SharedPreferences.getInstance();
    var cert = prefs.getString('atv_cert');
    var key = prefs.getString('atv_key');
    if (cert == null || key == null) {
      final made = await Isolate.run(_generate);
      cert = made.$1;
      key = made.$2;
      await prefs.setString('atv_cert', cert);
      await prefs.setString('atv_key', key);
    }
    final (n, e) = Der.rsaKeyOfCertificate(_pemBody(cert));
    return _cached = AtvIdentity(cert, key, n, e);
  }

  SecurityContext context() => SecurityContext(withTrustedRoots: false)
    ..useCertificateChainBytes(utf8.encode(certPem))
    ..usePrivateKeyBytes(utf8.encode(keyPem));

  static Uint8List _pemBody(String pem) => base64.decode(
      pem.split('\n').where((l) => l.isNotEmpty && !l.startsWith('-----')).join());

  static String _pem(String label, List<int> der) {
    final b = base64.encode(der);
    final lines = [for (var i = 0; i < b.length; i += 64) b.substring(i, min(i + 64, b.length))];
    return '-----BEGIN $label-----\n${lines.join('\n')}\n-----END $label-----\n';
  }

  static (String, String) _generate() {
    final rnd = FortunaRandom();
    final seed = Random.secure();
    rnd.seed(KeyParameter(Uint8List.fromList(List.generate(32, (_) => seed.nextInt(256)))));
    final gen = RSAKeyGenerator()
      ..init(ParametersWithRandom(RSAKeyGeneratorParameters(BigInt.from(65537), 2048, 64), rnd));
    final pair = gen.generateKeyPair();
    final pub = pair.publicKey;
    final priv = pair.privateKey;

    final spki = Der.seq([
      Der.seq([Der.tlv(0x06, [0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01]), Der.nullValue]),
      Der.tlv(0x03, [0, ...Der.seq([Der.integer(pub.modulus!), Der.integer(pub.exponent!)])]),
    ]);
    final algId = Der.seq([Der.tlv(0x06, [0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x0b]), Der.nullValue]);
    final name = Der.seq([
      Der.set([
        Der.seq([Der.tlv(0x06, [0x55, 0x04, 0x03]), Der.tlv(0x0c, utf8.encode('TV Remote'))])
      ])
    ]);
    String t(DateTime d) {
      String two(int v) => v.toString().padLeft(2, '0');
      final u = d.toUtc();
      return '${two(u.year % 100)}${two(u.month)}${two(u.day)}${two(u.hour)}${two(u.minute)}${two(u.second)}Z';
    }

    final now = DateTime.now();
    final validity = Der.seq([
      Der.tlv(0x17, ascii.encode(t(now.subtract(const Duration(days: 1))))),
      Der.tlv(0x17, ascii.encode(t(now.add(const Duration(days: 365 * 20))))),
    ]);
    final serial = BigInt.from(seed.nextInt(1 << 31)) + BigInt.one;
    final tbs = Der.seq([
      Der.tlv(0xa0, Der.integer(BigInt.two)),
      Der.integer(serial),
      algId,
      name,
      validity,
      name,
      spki,
    ]);
    final signer = RSASigner(SHA256Digest(), '0609608648016503040201')
      ..init(true, PrivateKeyParameter<RSAPrivateKey>(priv));
    final sig = signer.generateSignature(tbs).bytes;
    final cert = Der.seq([tbs, algId, Der.tlv(0x03, [0, ...sig])]);

    final p = priv.p!, q = priv.q!, d = priv.privateExponent!;
    final pkcs1 = Der.seq([
      Der.integer(BigInt.zero),
      Der.integer(priv.modulus!),
      Der.integer(pub.exponent!),
      Der.integer(d),
      Der.integer(p),
      Der.integer(q),
      Der.integer(d % (p - BigInt.one)),
      Der.integer(d % (q - BigInt.one)),
      Der.integer(q.modInverse(p)),
    ]);
    return (_pem('CERTIFICATE', cert), _pem('RSA PRIVATE KEY', pkcs1));
  }
}

Future<SecureSocket> _openTls(String host, int port) async {
  final id = await AtvIdentity.get();
  try {
    return await SecureSocket.connect(host, port,
        context: id.context(), onBadCertificate: (_) => true, timeout: const Duration(seconds: 4));
  } on SocketException catch (e) {
    throw TvError("Can't reach the TV at $host. Is it on and on the same Wi-Fi? (${e.message})");
  } on HandshakeException catch (e) {
    throw TvError('Secure connection to the TV failed (${e.message}).');
  }
}

/// A socket that yields framed protobuf messages one by one.
class _MsgSocket {
  final SecureSocket socket;
  final _reader = FrameReader();
  final _queue = StreamController<Uint8List>();
  late final StreamIterator<Uint8List> _it = StreamIterator(_queue.stream);

  _MsgSocket(this.socket) {
    socket.listen((data) {
      for (final m in _reader.add(data)) {
        _queue.add(m);
      }
    }, onError: (_) => _queue.close(), onDone: () => _queue.close(), cancelOnError: true);
  }

  void send(Pb msg) => socket.add(Pb.frame(msg.toBytes()));

  Future<Map<int, List<Object>>> next({Duration timeout = const Duration(seconds: 10)}) async {
    final ok = await _it.moveNext().timeout(timeout, onTimeout: () => false);
    if (!ok) throw TvError('The TV stopped answering.');
    return Pb.parse(_it.current);
  }

  Stream<Uint8List> get messages => _queue.stream;

  void close() {
    socket.destroy();
  }
}

/// Pairing on port 6467. Keep the object between [start] and [finish].
class AtvPairing {
  final String host;
  _MsgSocket? _s;
  AtvPairing(this.host);

  /// The TV's MAC address, if it shows it in its certificate (Philips does).
  String? tvMac;

  Pb _outer() => Pb().varint(1, 2).varint(2, 200);

  Future<void> _exchange(Pb msg, int expectField) async {
    final s = _s ?? (throw TvError('Not connected'));
    s.send(msg);
    final r = await s.next();
    final status = r.num(2) ?? 200;
    if (status != 200) {
      throw TvError(status == 402 ? "That code didn't work." : 'TV refused pairing (status $status).');
    }
    if (r[expectField] == null) throw TvError('Unexpected answer from the TV during pairing.');
  }

  /// Asks the TV to show a 6-character code.
  Future<void> start() async {
    close();
    final sock = await _openTls(host, 6467);
    _s = _MsgSocket(sock);
    final subject = sock.peerCertificate?.subject ?? '';
    tvMac = RegExp(r'([0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5})').firstMatch(subject)?.group(1);
    final enc = Pb().varint(1, 3).varint(2, 6); // hexadecimal, 6 symbols
    await _exchange(_outer().msg(10, Pb().str(1, 'atvremote').str(2, 'TV Remote (${Platform.operatingSystem})')), 11);
    await _exchange(_outer().msg(20, Pb().msg(1, enc).varint(3, 1)), 20);
    await _exchange(_outer().msg(30, Pb().msg(1, enc).varint(2, 1)), 31);
  }

  /// Sends the code shown on the TV. Throws if it's wrong.
  Future<void> finish(String code) async {
    final c = code.trim().toUpperCase();
    if (!RegExp(r'^[0-9A-F]{6}$').hasMatch(c)) throw TvError('The code has 6 characters (0-9, A-F).');
    final s = _s ?? (throw TvError("Pairing timed out. Tap 'Show a new code'."));
    final id = await AtvIdentity.get();
    final serverDer = s.socket.peerCertificate?.der ?? (throw TvError('No certificate from the TV.'));
    final (sn, se) = Der.rsaKeyOfCertificate(serverDer);
    final d = SHA256Digest();
    for (final part in [
      Der.bigIntUnsigned(id.modulus),
      Der.bigIntUnsigned(id.exponent),
      Der.bigIntUnsigned(sn),
      Der.bigIntUnsigned(se),
      Uint8List.fromList([for (var i = 2; i < 6; i += 2) int.parse(c.substring(i, i + 2), radix: 16)]),
    ]) {
      d.update(part, 0, part.length);
    }
    final hash = Uint8List(32);
    d.doFinal(hash, 0);
    if (hash[0] != int.parse(c.substring(0, 2), radix: 16)) throw TvError("That code didn't work.");
    try {
      await _exchange(_outer().msg(40, Pb().bytes(1, hash)), 41);
    } finally {
      close();
    }
  }

  void close() {
    _s?.close();
    _s = null;
  }
}

/// Remote control connection on port 6466. Connects on demand and stays open.
class AtvRemote {
  final String host;
  AtvRemote(this.host);

  _MsgSocket? _s;
  Future<void>? _connecting;
  bool? isOn;

  static const _features = 1 | 2 | 32 | 64; // ping, key, power, volume

  Future<void> _connect() async {
    final sock = await _openTls(host, 6466);
    final s = _MsgSocket(sock);
    final ready = Completer<void>();
    s.messages.listen((raw) {
      final m = Pb.parse(raw);
      if (m[1] != null) {
        final supported = m.sub(1)?.num(1) ?? _features;
        s.send(Pb().msg(
            1,
            Pb().varint(1, _features & supported).msg(
                2, Pb().varint(3, 1).str(4, '1').str(5, 'atvremote').str(6, '1.0.0'))));
      } else if (m[2] != null) {
        s.send(Pb().msg(2, Pb().varint(1, _features)));
      } else if (m[8] != null) {
        s.send(Pb().msg(9, Pb().varint(1, m.sub(8)?.num(1) ?? 0)));
      } else if (m[40] != null) {
        isOn = (m.sub(40)?.num(1) ?? 0) != 0;
        if (!ready.isCompleted) ready.complete();
      }
    }, onDone: () {
      if (identical(_s, s)) _s = null;
      if (!ready.isCompleted) ready.completeError(TvError("The TV didn't accept this phone. Connect it again from Settings."));
    });
    _s = s;
    try {
      await ready.future.timeout(const Duration(seconds: 5));
    } on TimeoutException {
      close();
      throw TvError("The TV didn't accept this phone. Connect it again from Settings.");
    }
  }

  bool get isConnected => _s != null;

  /// Opens the connection if needed. Throws if the TV can't be reached or refuses this phone.
  Future<void> ensureConnected() async {
    if (_s != null) return;
    _connecting ??= _connect().whenComplete(() => _connecting = null);
    await _connecting;
  }

  static const keyPower = 26, keySleep = 223, keyWakeup = 224;

  /// Sends one key press. [keyCode] is an Android KEYCODE_* number.
  Future<void> sendKey(int keyCode) async {
    for (var attempt = 0; attempt < 2; attempt++) {
      if (_s == null) {
        _connecting ??= _connect().whenComplete(() => _connecting = null);
        await _connecting;
      }
      final s = _s;
      if (s == null) continue;
      try {
        s.send(Pb().msg(10, Pb().varint(1, keyCode).varint(2, 3)));
        await s.socket.flush();
        return;
      } catch (e) {
        close();
        if (attempt == 1) throw TvError('Lost the connection to the TV ($e)');
      }
    }
  }

  void close() {
    _s?.close();
    _s = null;
  }

  /// The TV's name from its Cast setup endpoint (HTTPS 8443), or null.
  static Future<String?> fetchName(String host) async {
    final c = HttpClient()
      ..connectionTimeout = const Duration(seconds: 2)
      ..badCertificateCallback = (_, _, _) => true;
    try {
      final req = await c.getUrl(Uri.parse('https://$host:8443/setup/eureka_info?params=name'));
      final res = await req.close().timeout(const Duration(seconds: 3));
      final j = jsonDecode(await res.transform(utf8.decoder).join()) as Map<String, dynamic>;
      final n = (j['name'] as String?)?.trim();
      return (n == null || n.isEmpty) ? null : n;
    } catch (_) {
      return null;
    } finally {
      c.close(force: true);
    }
  }
}
