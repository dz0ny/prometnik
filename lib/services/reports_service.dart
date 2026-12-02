import 'dart:convert';

import 'package:http/http.dart' as http;
import 'package:latlong2/latlong.dart';

import '../models/user_report.dart';
import 'user_error.dart';
import 'webcam_proxy.dart';

/// Driver reports (radar, police, accident, obstacle, jam) on the Prometnik
/// worker: `GET /reports` and `POST /reports` (see worker/src/reports.js).
class ReportsService {
  final http.Client _client;
  ReportsService({http.Client? client}) : _client = client ?? http.Client();

  static final Uri endpoint = Uri.https(webcamProxyHost, '/reports');
  static const Duration _timeout = Duration(seconds: 15);

  /// Reports that are still live.
  Future<List<UserReport>> fetchReports() async {
    final response = await _client
        .get(endpoint, headers: const {'Accept': 'application/json'})
        .timeout(_timeout);
    if (response.statusCode != 200) {
      throw ReportsServiceException(
        'Strežnik je vrnil napako ${response.statusCode}.',
      );
    }
    return parseReports(utf8.decode(response.bodyBytes));
  }

  /// Reports [type] at [position]. Throws when the service didn't take it.
  Future<void> send(ReportType type, LatLng position) async {
    final response = await _client
        .post(
          endpoint,
          headers: const {'Content-Type': 'application/json'},
          body: json.encode({
            'type': type.id,
            'lat': position.latitude,
            'lon': position.longitude,
          }),
        )
        .timeout(_timeout);
    if (response.statusCode < 200 || response.statusCode >= 300) {
      throw ReportsServiceException(
        'Strežnik je vrnil napako ${response.statusCode}.',
      );
    }
  }

  /// The live reports in a `GET /reports` body.
  static List<UserReport> parseReports(String body, {DateTime? now}) {
    final Object? decoded;
    try {
      decoded = json.decode(body);
    } on FormatException {
      throw const ReportsServiceException('Nepričakovana oblika podatkov.');
    }
    if (decoded is! Map || decoded['reports'] is! List) {
      throw const ReportsServiceException('Nepričakovana oblika podatkov.');
    }
    return [
      for (final entry in decoded['reports'] as List)
        if (UserReport.fromJson(entry) case final report?)
          if (report.isLive(now)) report,
    ];
  }
}

class ReportsServiceException implements AppServiceException {
  @override
  final String message;
  const ReportsServiceException(this.message);
  @override
  String toString() => message;
}
