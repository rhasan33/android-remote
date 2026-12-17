import 'dart:async';
import 'dart:io';

import 'atv.dart';
import 'jointspace.dart';

/// A TV found on the network. [atv] is true for the Google Android TV Remote protocol.
class FoundTv {
  final String host;
  final String name;
  final bool atv;
  const FoundTv(this.host, this.name, this.atv);
}

class TvFinder {
  /// The phone's private IPv4 address on Wi-Fi, e.g. 192.168.1.23.
  static Future<String?> phoneIp() async {
    final ifs = await NetworkInterface.list(type: InternetAddressType.IPv4, includeLoopback: false);
    String? fallback;
    for (final i in ifs) {
      for (final a in i.addresses) {
        final ip = a.address;
        final private = ip.startsWith('192.168.') ||
            ip.startsWith('10.') ||
            RegExp(r'^172\.(1[6-9]|2\d|3[01])\.').hasMatch(ip);
        if (!private) continue;
        final n = i.name.toLowerCase();
        if (n.startsWith('wlan') || n == 'en0' || n.startsWith('wifi')) return ip;
        fallback ??= ip;
      }
    }
    return fallback;
  }

  static Future<bool> isPortOpen(String ip, int port, {Duration timeout = const Duration(milliseconds: 500)}) async {
    try {
      final s = await Socket.connect(ip, port, timeout: timeout);
      s.destroy();
      return true;
    } catch (_) {
      return false;
    }
  }

  /// Checks every address of the phone's /24 subnet for the Philips JointSpace port (1926) or the
  /// Android TV Remote port (6466), then asks each TV for its name. Null if the phone isn't on Wi-Fi.
  /// JointSpace is preferred when both answer, because it also does Ambilight.
  static Future<List<FoundTv>?> scan() async {
    final ip = await phoneIp();
    if (ip == null) return null;
    final prefix = ip.substring(0, ip.lastIndexOf('.'));
    final hits = <(String, bool)>[];
    final candidates = [for (var n = 1; n <= 254; n++) '$prefix.$n']..remove(ip);
    // Probe in batches so the phone doesn't open hundreds of sockets at once.
    const batch = 48;
    for (var i = 0; i < candidates.length; i += batch) {
      final part = candidates.sublist(i, i + batch > candidates.length ? candidates.length : i + batch);
      final res = await Future.wait(part.map((h) async {
        if (await isPortOpen(h, 1926)) return (h, false);
        if (await isPortOpen(h, 6466)) return (h, true);
        return null;
      }));
      hits.addAll(res.whereType<(String, bool)>());
    }
    return Future.wait(hits.map((hit) async {
      final (h, atv) = hit;
      String? name;
      if (!atv) {
        try {
          name = (await JointSpace(h).getSystem())?['name'] as String?;
        } catch (_) {}
      }
      if (name == null || name.isEmpty) name = await AtvRemote.fetchName(h);
      return FoundTv(h, name ?? 'Philips TV', atv);
    }));
  }

  /// MAC addresses worth waking: the saved one, plus the one from the TV's certificate and the
  /// next one up. Philips TVs put the wired MAC in the certificate, and their Wi-Fi MAC is usually
  /// that number + 1 (on the 55PUS8107: ...:7F wired, ...:80 Wi-Fi).
  static List<String> wakeMacs(String saved, String? certMac) {
    final out = <String>[];
    void add(String? m) {
      if (m == null) return;
      final norm = m.toUpperCase().replaceAll('-', ':');
      if (RegExp(r'^([0-9A-F]{2}:){5}[0-9A-F]{2}$').hasMatch(norm) && !out.contains(norm)) out.add(norm);
    }

    String? next(String? m) {
      if (m == null) return null;
      final hex12 = m.toUpperCase().replaceAll(RegExp('[:-]'), '');
      if (!RegExp(r'^[0-9A-F]{12}$').hasMatch(hex12)) return null;
      final hex = (BigInt.parse(hex12, radix: 16) + BigInt.one).toRadixString(16).padLeft(12, '0').toUpperCase();
      return [for (var i = 0; i < 12; i += 2) hex.substring(i, i + 2)].join(':');
    }

    // Older builds saved the certificate (wired) MAC as "the MAC", so try the next one up for both.
    add(saved);
    add(certMac);
    add(next(certMac));
    add(next(saved));
    return out;
  }

  /// Wake-on-LAN: sends magic packets for each MAC to the broadcast address, the subnet broadcast
  /// and the TV's own IP, on ports 9 and 7, three times over about 2 seconds. The TV needs
  /// "Switch on with Wi-Fi (WoWLAN)" turned on. On iPhone, broadcasts need an Apple entitlement,
  /// so there only the TV's own IP may get through.
  static Future<void> wakeOnLan(List<String> macs, {String? tvIp}) async {
    if (macs.isEmpty) return;
    final packets = <List<int>>[];
    for (final mac in macs) {
      final parts = mac.split(RegExp('[:-]'));
      if (parts.length != 6) continue;
      final m = parts.map((p) => int.parse(p, radix: 16)).toList();
      packets.add([...List.filled(6, 0xff), for (var i = 0; i < 16; i++) ...m]);
    }
    final targets = <InternetAddress>[InternetAddress('255.255.255.255')];
    if (tvIp != null && tvIp.contains('.')) {
      targets.add(InternetAddress('${tvIp.substring(0, tvIp.lastIndexOf('.'))}.255'));
      targets.add(InternetAddress(tvIp));
    }
    final s = await RawDatagramSocket.bind(InternetAddress.anyIPv4, 0);
    try {
      try {
        s.broadcastEnabled = true;
      } catch (_) {}
      for (var round = 0; round < 3; round++) {
        for (final pkt in packets) {
          for (final t in targets) {
            for (final port in [9, 7]) {
              try {
                s.send(pkt, t, port);
              } catch (_) {}
            }
          }
        }
        if (round < 2) await Future<void>.delayed(const Duration(milliseconds: 900));
      }
    } finally {
      s.close();
    }
  }
}
