/// An error with a message meant for the person using the app.
class TvError implements Exception {
  final String message;
  TvError(this.message);
  @override
  String toString() => message;
}
