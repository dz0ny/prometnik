import 'package:flutter/material.dart';
import 'package:intl/intl.dart';

import '../models/user_report.dart';
import 'app_sheet.dart';

/// Colour of a report pin and its icon in the sheets.
const Color reportColor = Color(0xFF6D28D9);

/// Asks what the driver wants to report. Null when dismissed.
Future<ReportType?> showReportPicker(BuildContext context) {
  return showAppSheet<ReportType>(
    context,
    builder: (context) => AppSheet(
      title: 'Prijavi na cesti',
      subtitle: 'Prijava velja za mesto, kjer si zdaj.',
      initialSize: 0.62,
      children: [
        for (final type in ReportType.values)
          ListTile(
            contentPadding: EdgeInsets.zero,
            minVerticalPadding: 14,
            leading: _ReportIcon(type),
            title: Text(type.label),
            onTap: () => Navigator.of(context).pop(type),
          ),
      ],
    ),
  );
}

/// Details of a report; pops `true` when the driver confirms it is still
/// there.
Future<bool?> showReportSheet(BuildContext context, UserReport report) {
  final minutes = DateTime.now().difference(report.at).inMinutes;
  final ago = minutes < 1 ? 'pravkar' : 'pred $minutes min';
  final time = DateFormat.Hm().format(report.at);
  return showAppSheet<bool>(
    context,
    builder: (context) => AppSheet(
      title: report.type.label,
      subtitle: 'Prijava voznikov',
      leading: _ReportIcon(report.type),
      initialSize: 0.4,
      children: [
        Text('Prijavljeno $ago (ob $time).'),
        if (report.count > 1) ...[
          const SizedBox(height: 4),
          Text('Potrdilo ${report.count} voznikov.'),
        ],
        const SizedBox(height: 4),
        Text(
          'Prijave pošiljajo vozniki in niso preverjene. '
          'Same izginejo po ${report.type.ttl.inMinutes} minutah.',
          style: Theme.of(context).textTheme.bodySmall,
        ),
        const SizedBox(height: 16),
        FilledButton.icon(
          onPressed: () => Navigator.of(context).pop(true),
          icon: const Icon(Icons.check),
          label: const Text('Še vedno tam'),
        ),
      ],
    ),
  );
}

class _ReportIcon extends StatelessWidget {
  final ReportType type;
  const _ReportIcon(this.type);

  @override
  Widget build(BuildContext context) {
    return CircleAvatar(
      radius: 18,
      backgroundColor: reportColor,
      child: Icon(type.icon, size: 20, color: Colors.white),
    );
  }
}
