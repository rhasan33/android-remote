import 'package:shared_preferences/shared_preferences.dart';

/// Saved TV: address, name, protocol and pairing.
class TvStore {
  final SharedPreferences _p;
  TvStore._(this._p);
  static Future<TvStore> open() async => TvStore._(await SharedPreferences.getInstance());

  String get host => _p.getString('host') ?? '';
  set host(String v) => _p.setString('host', v);
  String get name => _p.getString('name') ?? '';
  set name(String v) => _p.setString('name', v);

  /// "atv" (Google Android TV Remote) or "jointspace" (Philips API).
  String get protocol => _p.getString('protocol') ?? 'atv';
  set protocol(String v) => _p.setString('protocol', v);
  bool get isAtv => protocol == 'atv';

  String get user => _p.getString('user') ?? '';
  set user(String v) => _p.setString('user', v);
  String get password => _p.getString('password') ?? '';
  set password(String v) => _p.setString('password', v);
  String get mac => _p.getString('mac') ?? '';
  set mac(String v) => _p.setString('mac', v);
  /// MAC shown in the TV's certificate (usually its wired MAC), used to guess the Wi-Fi MAC.
  String get certMac => _p.getString('certMac') ?? '';
  set certMac(String v) => _p.setString('certMac', v);
  bool get paired => _p.getBool('paired') ?? false;
  set paired(bool v) => _p.setBool('paired', v);

  bool get isPaired => host.isNotEmpty && paired;
}
