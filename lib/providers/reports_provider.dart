import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:latlong2/latlong.dart';

import '../models/user_report.dart';
import '../services/reports_service.dart';
import 'feed.dart';

final reportsServiceProvider = Provider<ReportsService>(
  (ref) => ReportsService(),
);

/// Driver reports. The worker caches the list for 30 s.
class ReportsFeed extends FeedNotifier<UserReport> {
  @override
  Duration get refreshInterval => const Duration(minutes: 1);

  @override
  Duration get staleAfter => const Duration(seconds: 45);

  @override
  Future<List<UserReport>> fetchItems() =>
      ref.read(reportsServiceProvider).fetchReports();

  /// Sends a report and reloads the list. Throws when sending fails.
  Future<void> report(ReportType type, LatLng position) async {
    await ref.read(reportsServiceProvider).send(type, position);
    if (ref.mounted) await refresh();
  }
}

final reportsProvider = NotifierProvider<ReportsFeed, FeedState<UserReport>>(
  ReportsFeed.new,
);
