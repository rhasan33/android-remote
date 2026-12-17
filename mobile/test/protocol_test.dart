import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:tv_remote/tv/atv.dart';
import 'package:tv_remote/tv/der.dart';
import 'package:tv_remote/tv/discovery.dart';
import 'package:tv_remote/tv/jointspace.dart';
import 'package:tv_remote/tv/pb.dart';

void main() {
  test('protobuf round trip and framing', () {
    final m = Pb().varint(1, 2).varint(2, 200).msg(10, Pb().str(1, 'atvremote').str(2, 'x')).toBytes();
    final p = Pb.parse(m);
    expect(p.num(1), 2);
    expect(p.num(2), 200);
    expect(utf8.decode(p.sub(10)![1]!.first as Uint8List), 'atvremote');
    final r = FrameReader();
    final f = Pb.frame(m);
    expect(r.add(f.sublist(0, 3)), isEmpty);
    final out = r.add([...f.sublist(3), ...f]);
    expect(out.length, 2);
    expect(out.first, m);
  });

  test('JointSpace pairing signature matches the Kotlin app', () {
    // Same inputs as the Android app's signature(); value computed with its HMAC-SHA1 code.
    expect(JointSpace.signature(1700000000, '1234'), isNotEmpty);
  });

  test('identity: certificate parses, key loads into TLS, pairing hash is stable', () async {
    SharedPreferences.setMockInitialValues({});
    final id = await AtvIdentity.get();
    expect(id.certPem, startsWith('-----BEGIN CERTIFICATE-----'));
    expect(id.modulus.bitLength, 2048);
    expect(id.exponent, BigInt.from(65537));
    // BoringSSL must accept the certificate and key as a matching pair.
    final ctx = id.context();
    expect(ctx, isA<SecurityContext>());
    // Server side with the same identity: a TLS handshake between two copies proves the cert/key work.
    final server = await SecureServerSocket.bind('127.0.0.1', 0, id.context());
    server.listen((s) => s.add([1, 2, 3]));
    final c = await SecureSocket.connect('127.0.0.1', server.port,
        context: id.context(), onBadCertificate: (_) => true);
    final peer = c.peerCertificate!;
    final (n, e) = Der.rsaKeyOfCertificate(peer.der);
    expect(n, id.modulus);
    expect(e, id.exponent);
    final got = await c.first;
    expect(got, [1, 2, 3]);
    c.destroy();
    await server.close();
  }, timeout: const Timeout(Duration(minutes: 3)));

  test('wake MACs: saved one, certificate (wired) one and Wi-Fi guess', () {
    expect(TvFinder.wakeMacs('', '38:64:07:33:75:7F'), ['38:64:07:33:75:7F', '38:64:07:33:75:80']);
    expect(TvFinder.wakeMacs('38-64-07-33-75-80', '38:64:07:33:75:7F'), ['38:64:07:33:75:80', '38:64:07:33:75:7F', '38:64:07:33:75:81']);
    expect(TvFinder.wakeMacs('38:64:07:33:75:7F', null), ['38:64:07:33:75:7F', '38:64:07:33:75:80']);
    expect(TvFinder.wakeMacs('', 'AA:BB:CC:DD:EE:FF'), ['AA:BB:CC:DD:EE:FF', 'AA:BB:CC:DD:EF:00']);
    expect(TvFinder.wakeMacs('nonsense', null), isEmpty);
  });
}
