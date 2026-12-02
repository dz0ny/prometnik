import 'package:flutter/material.dart';
import 'package:latlong2/latlong.dart';

/// What a driver can report. Keep in sync with worker/src/reports.js (and
/// the car screens: android/.../car/CarData.kt, ios/Runner/CarPlayData.swift).
enum ReportType {
  radar('radar', 'Radar', Icons.speed, Duration(minutes: 120)),
  police('policija', 'Policija', Icons.local_police, Duration(minutes: 60)),
  accident('nesreca', 'Nesreča', Icons.car_crash, Duration(minutes: 90)),
  obstacle(
    'ovira',
    'Ovira na cesti',
    Icons.report_problem,
    Duration(minutes: 90),
  ),
  jam('zastoj', 'Zastoj', Icons.traffic, Duration(minutes: 45));

  /// Identifier on the wire.
  final String id;
  final String label;
  final IconData icon;

  /// How long a report of this type stays on the map.
  final Duration ttl;

  const ReportType(this.id, this.label, this.icon, this.ttl);

  static ReportType? fromId(Object? id) {
    for (final t in values) {
      if (t.id == id) return t;
    }
    return null;
  }
}

/// A driver's report from the app, Android Auto or CarPlay.
@immutable
class UserReport {
  final String id;
  final ReportType type;
  final LatLng position;
  final DateTime at;

  /// How many drivers reported it (the first one included).
  final int count;

  const UserReport({
    required this.id,
    required this.type,
    required this.position,
    required this.at,
    required this.count,
  });

  bool isLive([DateTime? now]) =>
      (now ?? DateTime.now()).difference(at) < type.ttl;

  /// From one entry of `GET /reports`; null for a type this build doesn't
  /// know or a malformed entry.
  static UserReport? fromJson(Object? json) {
    if (json is! Map) return null;
    final type = ReportType.fromId(json['type']);
    final lat = json['lat'];
    final lon = json['lon'];
    final at = json['at'];
    if (type == null || lat is! num || lon is! num || at is! num) return null;
    final count = json['count'];
    return UserReport(
      id: '${json['id'] ?? ''}',
      type: type,
      position: LatLng(lat.toDouble(), lon.toDouble()),
      at: DateTime.fromMillisecondsSinceEpoch(at.toInt()),
      count: count is num ? count.toInt() : 1,
    );
  }
}
