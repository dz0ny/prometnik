import 'package:flutter_test/flutter_test.dart';
import 'package:promet/models/user_report.dart';
import 'package:promet/services/reports_service.dart';

void main() {
  final now = DateTime.fromMillisecondsSinceEpoch(1800000000000);
  int minutesAgo(int m) => now.millisecondsSinceEpoch - m * 60000;

  test('parses live reports and drops expired or unknown ones', () {
    final body =
        '{"reports":['
        '{"id":"radar_46.050_14.500","type":"radar","lat":46.05,"lon":14.5,'
        '"at":${minutesAgo(10)},"count":3},'
        '{"id":"b","type":"zastoj","lat":46.1,"lon":14.6,"at":${minutesAgo(50)}},'
        '{"id":"c","type":"nlp","lat":46.1,"lon":14.6,"at":${minutesAgo(1)}},'
        '{"id":"d","type":"radar","lat":"x","lon":14.6,"at":${minutesAgo(1)}}'
        ']}';
    final reports = ReportsService.parseReports(body, now: now);
    expect(reports, hasLength(1));
    expect(reports.single.type, ReportType.radar);
    expect(reports.single.count, 3);
    expect(reports.single.position.latitude, 46.05);
  });

  test('a web page instead of JSON is an error, not a crash', () {
    // What the worker answers until /reports is deployed.
    expect(
      () => ReportsService.parseReports('<!doctype html><html></html>'),
      throwsA(isA<ReportsServiceException>()),
    );
    expect(
      () => ReportsService.parseReports('{"error":"x"}'),
      throwsA(isA<ReportsServiceException>()),
    );
  });

  test('wire ids match the worker', () {
    expect(ReportType.values.map((t) => t.id), [
      'radar',
      'policija',
      'nesreca',
      'ovira',
      'zastoj',
    ]);
  });
}
