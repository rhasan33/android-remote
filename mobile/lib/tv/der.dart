import 'dart:typed_data';

/// Minimal DER (ASN.1) writer and reader for the certificate work.
class Der {
  static Uint8List _len(int n) {
    if (n < 0x80) return Uint8List.fromList([n]);
    final bytes = <int>[];
    var x = n;
    while (x > 0) {
      bytes.insert(0, x & 0xff);
      x >>= 8;
    }
    return Uint8List.fromList([0x80 | bytes.length, ...bytes]);
  }

  static Uint8List tlv(int tag, List<int> body) =>
      Uint8List.fromList([tag, ..._len(body.length), ...body]);
  static Uint8List seq(List<List<int>> parts) => tlv(0x30, parts.expand((e) => e).toList());
  static Uint8List set(List<List<int>> parts) => tlv(0x31, parts.expand((e) => e).toList());
  static Uint8List integer(BigInt v) => tlv(0x02, bigIntSigned(v));
  static final nullValue = Uint8List.fromList([0x05, 0x00]);

  /// Two's complement big-endian bytes of a non-negative BigInt (with a leading 0 if needed).
  static Uint8List bigIntSigned(BigInt v) {
    final u = bigIntUnsigned(v);
    if (u.isNotEmpty && u[0] >= 0x80) return Uint8List.fromList([0, ...u]);
    return u.isEmpty ? Uint8List.fromList([0]) : u;
  }

  /// Minimal unsigned big-endian bytes (no sign byte).
  static Uint8List bigIntUnsigned(BigInt v) {
    if (v == BigInt.zero) return Uint8List(0);
    final hex = v.toRadixString(16);
    final h = hex.length.isOdd ? '0$hex' : hex;
    return Uint8List.fromList([for (var i = 0; i < h.length; i += 2) int.parse(h.substring(i, i + 2), radix: 16)]);
  }

  static BigInt toBigInt(List<int> bytes) {
    var r = BigInt.zero;
    for (final b in bytes) {
      r = (r << 8) | BigInt.from(b);
    }
    return r;
  }

  /// Reads the children of a constructed element: list of (tag, content).
  static List<(int, Uint8List)> children(Uint8List b) {
    final out = <(int, Uint8List)>[];
    var i = 0;
    while (i < b.length) {
      final tag = b[i++];
      var len = b[i++];
      if (len & 0x80 != 0) {
        final n = len & 0x7f;
        len = 0;
        for (var k = 0; k < n; k++) {
          len = (len << 8) | b[i++];
        }
      }
      out.add((tag, Uint8List.sublistView(b, i, i + len)));
      i += len;
    }
    return out;
  }

  /// Modulus and exponent of the RSA key in an X.509 certificate.
  static (BigInt, BigInt) rsaKeyOfCertificate(Uint8List certDer) {
    final cert = children(children(certDer).first.$2);
    final tbs = children(cert.first.$2);
    // tbs: [0]version?, serial, sigAlg, issuer, validity, subject, spki, ...
    final offset = tbs.first.$1 == 0xa0 ? 1 : 0;
    final spki = children(tbs[offset + 5].$2);
    final bitString = spki[1].$2;
    final rsa = children(children(Uint8List.sublistView(bitString, 1)).first.$2);
    return (toBigInt(rsa[0].$2), toBigInt(rsa[1].$2));
  }
}
