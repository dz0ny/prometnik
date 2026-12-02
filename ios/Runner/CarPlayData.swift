import CoreLocation
import MapKit
import Foundation
import UIKit

/// What a driver can report. Keep in sync with worker/src/reports.js.
enum CarReportType: String, CaseIterable {
  case radar, policija, nesreca, ovira, zastoj

  var label: String {
    switch self {
    case .radar: return "Radar"
    case .policija: return "Policija"
    case .nesreca: return "Nesreča"
    case .ovira: return "Ovira na cesti"
    case .zastoj: return "Zastoj"
    }
  }

  var symbol: String {
    switch self {
    case .radar: return "camera.fill"
    case .policija: return "shield.fill"
    case .nesreca: return "car.fill"
    case .ovira: return "exclamationmark.triangle.fill"
    case .zastoj: return "car.2.fill"
    }
  }

  var ttlMinutes: Double {
    switch self {
    case .radar: return 120
    case .policija: return 60
    case .nesreca, .ovira: return 90
    case .zastoj: return 45
    }
  }
}

/// What a pin is, most important first (the order the map fills its pins).
enum CarItemKind: Int, Comparable {
  case accident, closed, jam, report, roadworks, other, camera

  static func < (a: Self, b: Self) -> Bool { a.rawValue < b.rawValue }

  /// The summary's word for several of these.
  var plural: String {
    switch self {
    case .accident: return "Nesreče"
    case .closed: return "Zapore"
    case .jam: return "Zastoji"
    case .report: return "Prijave"
    case .roadworks: return "Dela"
    case .other: return "Drugo"
    case .camera: return "Kamere"
    }
  }
}

/// One pin on the car screen: a promet.si event or camera, or a driver report.
struct CarItem {
  let id: String
  let title: String
  let detail: String
  let coordinate: CLLocationCoordinate2D
  /// Lower is more important (events: the feed's priority; reports: 0).
  let priority: Int
  var kind: CarItemKind = .other
  var report: CarReportType? = nil
  var reportedAt: Date? = nil
  var reportCount = 0
  /// A camera's live picture.
  var image: URL? = nil
}

/// The data behind the CarPlay screens, fetched natively (like the home
/// screen widget): Flutter does not run on the car display.
enum CarFeed {
  private static let eventsURL = URL(string: "https://www.promet.si/dc/agg.dogodki.v2")!
  private static let reportsURL = URL(string: "https://prometnik-cams.dz0ny.workers.dev/reports")!
  private static let camerasURL = URL(string: "https://www.promet.si/dc/agg.kamere.v2")!

  private static let session: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.timeoutIntervalForRequest = 15
    config.httpAdditionalHeaders = [
      "Accept": "application/json",
      "User-Agent": "promet-ios-carplay/1.0 (+https://www.promet.si/)",
    ]
    return URLSession(configuration: config)
  }()

  /// Events and live reports. Nil when the events feed can't be read; reports
  /// that can't be read are left out.
  static func load() async -> [CarItem]? {
    async let events = fetch(eventsURL)
    async let reports = fetch(reportsURL)
    guard let eventsBody = await events else { return nil }
    let reportItems = await reports.map { parseReports($0, now: Date()) } ?? []
    return parseEvents(eventsBody) + reportItems
  }

  /// Traffic cameras; empty when the feed can't be read.
  static func cameras() async -> [CarItem] {
    guard let body = await fetch(camerasURL) else { return [] }
    return parseCameras(body)
  }

  /// A camera's current picture.
  static func picture(_ url: URL) async -> UIImage? {
    var request = URLRequest(url: url)
    request.cachePolicy = .reloadIgnoringLocalCacheData
    guard let (data, response) = try? await session.data(for: request),
      (response as? HTTPURLResponse)?.statusCode == 200
    else { return nil }
    return UIImage(data: data)
  }

  static func parseCameras(_ data: Data) -> [CarItem] {
    guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let features = root["features"] as? [[String: Any]]
    else { return [] }
    return features.compactMap { feature in
      guard let props = feature["properties"] as? [String: Any],
        let geometry = feature["geometry"] as? [String: Any],
        let coords = geometry["coordinates"] as? [NSNumber], coords.count >= 2,
        let image = (props["Image"] as? String)
          .map({ $0.trimmingCharacters(in: .whitespaces) })
          .flatMap(URL.init(string:)),
        image.scheme == "https"
      else { return nil }
      let title = (props["Title"] as? String)?.trimmingCharacters(in: .whitespaces) ?? ""
      let description =
        (props["Description"] as? String)?.trimmingCharacters(in: .whitespaces) ?? ""
      return CarItem(
        id: "camera:\(props["Id"] as? String ?? "")",
        title: title.isEmpty ? "Kamera" : title,
        detail: description,
        coordinate: CLLocationCoordinate2D(
          latitude: coords[1].doubleValue, longitude: coords[0].doubleValue),
        priority: 9,
        kind: .camera,
        image: image
      )
    }
  }

  /// Sends a report; true when the service took it.
  static func send(_ type: CarReportType, at c: CLLocationCoordinate2D) async -> Bool {
    var request = URLRequest(url: reportsURL)
    request.httpMethod = "POST"
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    request.httpBody = try? JSONSerialization.data(withJSONObject: [
      "type": type.rawValue, "lat": c.latitude, "lon": c.longitude,
    ])
    guard let (_, response) = try? await session.data(for: request),
      let http = response as? HTTPURLResponse
    else { return false }
    return (200..<300).contains(http.statusCode)
  }

  private static func fetch(_ url: URL) async -> Data? {
    guard let (data, response) = try? await session.data(from: url),
      (response as? HTTPURLResponse)?.statusCode == 200
    else { return nil }
    return data
  }

  /// Events in force at [now].
  static func parseEvents(_ data: Data, now: Date = Date()) -> [CarItem] {
    let plain = ISO8601DateFormatter()
    let fractional = ISO8601DateFormatter()
    fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    // An unreadable date does not hide an event.
    func date(_ value: String) -> Date? {
      value.isEmpty ? nil : (plain.date(from: value) ?? fractional.date(from: value))
    }
    guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let features = root["features"] as? [[String: Any]]
    else { return [] }
    return features.compactMap { feature in
      guard let props = feature["properties"] as? [String: Any],
        let geometry = feature["geometry"] as? [String: Any],
        let coords = geometry["coordinates"] as? [NSNumber], coords.count >= 2
      else { return nil }
      func text(_ key: String) -> String {
        guard let value = props[key], !(value is NSNull) else { return "" }
        return "\(value)".trimmingCharacters(in: .whitespacesAndNewlines)
      }
      if let from = date(text("VeljavnostOd")), now < from { return nil }
      if let to = date(text("VeljavnostDo")), now > to { return nil }
      let road = text("Cesta")
      let cause = text("VzrokShortName")
      let title = text("Title")
      let heading = [road, cause.prefix(1).uppercased() + cause.dropFirst()]
        .filter { !$0.isEmpty }.joined(separator: " · ")
      let description = text("Description")
      func flag(_ key: String) -> Bool {
        let v = props[key]
        return (v as? Bool) == true || (v as? String) == "true" || (v as? NSNumber)?.intValue == 1
      }
      let kind: CarItemKind
      // The feed has no flag for accidents, only the cause's name.
      if cause.localizedCaseInsensitiveContains("nesreč") {
        kind = .accident
      } else if flag("IsRoadClosed") {
        kind = .closed
      } else if flag("IsZastoj") {
        kind = .jam
      } else if flag("IsDelo") {
        kind = .roadworks
      } else {
        kind = .other
      }
      return CarItem(
        id: text("Id"),
        title: heading.isEmpty ? (title.isEmpty ? "Dogodek" : title) : heading,
        detail: description.isEmpty ? title : description,
        coordinate: CLLocationCoordinate2D(
          latitude: coords[1].doubleValue, longitude: coords[0].doubleValue),
        priority: (props["PrioritetaVal"] as? NSNumber)?.intValue ?? 9,
        kind: kind
      )
    }
  }

  static func parseReports(_ data: Data, now: Date) -> [CarItem] {
    // Until the service is deployed this path answers with a web page.
    guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let reports = root["reports"] as? [[String: Any]]
    else { return [] }
    return reports.compactMap { r in
      guard let type = (r["type"] as? String).flatMap(CarReportType.init(rawValue:)),
        let lat = (r["lat"] as? NSNumber)?.doubleValue,
        let lon = (r["lon"] as? NSNumber)?.doubleValue,
        let at = (r["at"] as? NSNumber)?.doubleValue
      else { return nil }
      let reportedAt = Date(timeIntervalSince1970: at / 1000)
      guard now.timeIntervalSince(reportedAt) < type.ttlMinutes * 60 else { return nil }
      return CarItem(
        id: "report:\(r["id"] as? String ?? "")",
        title: type.label,
        detail: "",
        coordinate: CLLocationCoordinate2D(latitude: lat, longitude: lon),
        priority: 0,
        kind: .report,
        report: type,
        reportedAt: reportedAt,
        reportCount: (r["count"] as? NSNumber)?.intValue ?? 1
      )
    }
  }
}

/// "pred 5 min", "pravkar".
func carAgoText(_ date: Date, now: Date = Date()) -> String {
  let minutes = Int(now.timeIntervalSince(date) / 60)
  if minutes < 1 { return "pravkar" }
  if minutes < 60 { return "pred \(minutes) min" }
  return "pred \(minutes / 60) h"
}

extension MKCoordinateRegion {
  func contains(_ c: CLLocationCoordinate2D) -> Bool {
    abs(c.latitude - center.latitude) <= span.latitudeDelta / 2
      && abs(c.longitude - center.longitude) <= span.longitudeDelta / 2
  }
}
