import 'dart:typed_data';

/// Tiny protobuf writer/reader, enough for the few messages the TV protocols use.
class Pb {
  final BytesBuilder _out = BytesBuilder();

  Pb varint(int field, int v) {
    _raw((field << 3) | 0);
    _raw(v);
    return this;
  }

  Pb bytes(int field, List<int> b) {
    _raw((field << 3) | 2);
    _raw(b.length);
    _out.add(b);
    return this;
  }

  Pb str(int field, String s) => bytes(field, s.codeUnits);
  Pb msg(int field, Pb m) => bytes(field, m.toBytes());
  Uint8List toBytes() => _out.toBytes();

  void _raw(int v) {
    var x = v;
    while (x >= 0x80) {
      _out.addByte((x & 0x7f) | 0x80);
      x >>= 7;
    }
    _out.addByte(x);
  }

  /// Frames a message with its varint length, as both TV protocols expect.
  static Uint8List frame(Uint8List msg) {
    final b = BytesBuilder();
    var x = msg.length;
    while (x >= 0x80) {
      b.addByte((x & 0x7f) | 0x80);
      x >>= 7;
    }
    b.addByte(x);
    b.add(msg);
    return b.toBytes();
  }

  /// Parses one message: field number -> values (int for varints, Uint8List for bytes).
  static Map<int, List<Object>> parse(Uint8List b) {
    final res = <int, List<Object>>{};
    var i = 0;
    int vr() {
      var r = 0, s = 0;
      while (true) {
        final c = b[i++];
        r |= (c & 0x7f) << s;
        s += 7;
        if (c < 0x80) return r;
      }
    }

    while (i < b.length) {
      final k = vr();
      final f = k >> 3;
      Object v;
      switch (k & 7) {
        case 0:
          v = vr();
          break;
        case 2:
          final l = vr();
          v = Uint8List.sublistView(b, i, i + l);
          i += l;
          break;
        case 1:
          i += 8;
          v = 0;
          break;
        case 5:
          i += 4;
          v = 0;
          break;
        default:
          throw const FormatException('Bad message from TV');
      }
      res.putIfAbsent(f, () => []).add(v);
    }
    return res;
  }
}

extension PbMap on Map<int, List<Object>> {
  Map<int, List<Object>>? sub(int f) {
    final v = this[f]?.first;
    return v is Uint8List ? Pb.parse(v) : null;
  }

  int? num(int f) {
    final v = this[f]?.first;
    return v is int ? v : null;
  }
}

/// Collects framed messages from a byte stream.
class FrameReader {
  final List<int> _buf = [];

  /// Adds bytes, returns every complete message.
  List<Uint8List> add(List<int> data) {
    _buf.addAll(data);
    final out = <Uint8List>[];
    while (true) {
      var len = 0, s = 0, i = 0;
      var complete = false;
      while (i < _buf.length) {
        final c = _buf[i++];
        len |= (c & 0x7f) << s;
        s += 7;
        if (c < 0x80) {
          complete = true;
          break;
        }
      }
      if (!complete || _buf.length < i + len) return out;
      out.add(Uint8List.fromList(_buf.sublist(i, i + len)));
      _buf.removeRange(0, i + len);
    }
  }
}
