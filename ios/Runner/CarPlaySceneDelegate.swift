import CarPlay
import CoreLocation
import MapKit
import UIKit

/// CarPlay: a tab with the nearest events and driver reports on the map, and
/// a tab of one-tap report buttons. Native templates only; the Flutter UI
/// stays on the phone (and need not be running).
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate,
  CPPointOfInterestTemplateDelegate, CLLocationManagerDelegate
{
  /// CarPlay shows at most this many points of interest.
  private static let maxPins = 12

  private var interfaceController: CPInterfaceController?
  private var nearby: CPPointOfInterestTemplate?
  private let locationManager = CLLocationManager()
  private var location: CLLocation?
  private var items: [CarItem] = []
  private var timer: Timer?
  private var sending = false
  /// Ids of the pins on screen, in order, and the one the driver opened.
  private var shownIds: [String] = []
  private var selectedId: String?

  // MARK: Scene

  func templateApplicationScene(
    _ templateApplicationScene: CPTemplateApplicationScene,
    didConnect interfaceController: CPInterfaceController
  ) {
    self.interfaceController = interfaceController

    let nearby = CPPointOfInterestTemplate(
      title: "V bližini", pointsOfInterest: [], selectedIndex: NSNotFound)
    nearby.pointOfInterestDelegate = self
    nearby.tabTitle = "V bližini"
    nearby.tabImage = UIImage(systemName: "map.fill")
    self.nearby = nearby

    let buttons = CarReportType.allCases.map { type in
      CPGridButton(
        titleVariants: [type.label],
        image: UIImage(systemName: type.symbol) ?? UIImage()
      ) { [weak self] _ in self?.report(type) }
    }
    let report = CPGridTemplate(title: "Prijavi", gridButtons: buttons)
    report.tabTitle = "Prijavi"
    report.tabImage = UIImage(systemName: "plus.circle.fill")

    interfaceController.setRootTemplate(
      CPTabBarTemplate(templates: [nearby, report]), animated: false, completion: nil)

    locationManager.delegate = self
    locationManager.desiredAccuracy = kCLLocationAccuracyHundredMeters
    locationManager.distanceFilter = 200
    if locationManager.authorizationStatus == .notDetermined {
      // The prompt appears on the phone.
      locationManager.requestWhenInUseAuthorization()
    }
    locationManager.startUpdatingLocation()

    reload()
    timer = Timer.scheduledTimer(withTimeInterval: 60, repeats: true) { [weak self] _ in
      self?.reload()
    }
  }

  func templateApplicationScene(
    _ templateApplicationScene: CPTemplateApplicationScene,
    didDisconnectInterfaceController interfaceController: CPInterfaceController
  ) {
    timer?.invalidate()
    timer = nil
    locationManager.stopUpdatingLocation()
    self.interfaceController = nil
    nearby = nil
  }

  // MARK: Nearby

  private func reload() {
    Task { @MainActor [weak self] in
      guard let loaded = await CarFeed.load() else { return }  // keep the last list
      self?.items = loaded
      self?.showNearest(force: true)
    }
  }

  /// The nearest pins to the car; without a position, the most important.
  ///
  /// Position updates only redraw when the set of nearest pins changed:
  /// setting the pins closes an open pin's detail, and on a motorway a new
  /// position arrives every few seconds.
  private func showNearest(force: Bool = false) {
    guard let nearby else { return }
    let here = location
    func meters(_ item: CarItem) -> CLLocationDistance {
      here?.distance(
        from: CLLocation(latitude: item.coordinate.latitude, longitude: item.coordinate.longitude))
        ?? 0
    }
    let sorted =
      here == nil
      ? items.sorted { $0.priority < $1.priority }
      : items.sorted { meters($0) < meters($1) }
    let nearest = Array(sorted.prefix(Self.maxPins))
    let ids = nearest.map(\.id)
    if !force && ids == shownIds { return }
    shownIds = ids

    let formatter = MKDistanceFormatter()
    formatter.unitStyle = .abbreviated
    formatter.locale = Locale(identifier: "sl_SI")

    let pins = nearest.map { item -> CPPointOfInterest in
      let distance = here == nil ? nil : formatter.string(fromDistance: meters(item))
      let summary: String
      let detail: String
      if item.report != nil, let at = item.reportedAt {
        summary = "Prijava voznikov, \(carAgoText(at))"
        detail =
          item.reportCount > 1
          ? "Prijavljeno \(carAgoText(at)). Potrdilo \(item.reportCount) voznikov."
          : "Prijavljeno \(carAgoText(at))."
      } else {
        summary = item.detail
        detail = item.detail
      }
      let mapItem = MKMapItem(placemark: MKPlacemark(coordinate: item.coordinate))
      mapItem.name = item.title
      let pin = CPPointOfInterest(
        location: mapItem,
        title: item.title,
        subtitle: distance,
        summary: summary,
        detailTitle: item.title,
        detailSubtitle: distance,
        detailSummary: detail,
        pinImage: nil)
      pin.userInfo = item.id
      if let type = item.report {
        pin.primaryButton = CPTextButton(title: "Še vedno tam", textStyle: .confirm) {
          [weak self] _ in
          // Confirms the report where it is, not where the car is.
          self?.send(type, at: item.coordinate, thanks: "Potrjeno. Hvala!")
        }
      }
      return pin
    }
    let selected = selectedId.flatMap { ids.firstIndex(of: $0) }
    if selected == nil { selectedId = nil }
    nearby.setPointsOfInterest(pins, selectedIndex: selected ?? NSNotFound)
  }

  func pointOfInterestTemplate(
    _ pointOfInterestTemplate: CPPointOfInterestTemplate,
    didSelectPointOfInterest pointOfInterest: CPPointOfInterest
  ) {
    selectedId = pointOfInterest.userInfo as? String
  }

  func pointOfInterestTemplate(
    _ pointOfInterestTemplate: CPPointOfInterestTemplate,
    didChangeMapRegion region: MKCoordinateRegion
  ) {
    // The list follows the car, not the map.
  }

  // MARK: Reporting

  private func report(_ type: CarReportType) {
    guard let here = location else {
      let denied = [.denied, .restricted].contains(locationManager.authorizationStatus)
      alert(
        denied
          ? "Za prijavo dovoli Prometniku dostop do lokacije v nastavitvah telefona."
          : "Lokacija še ni znana. Poskusi znova čez trenutek.")
      return
    }
    send(type, at: here.coordinate, thanks: "\(type.label): prijavljeno. Hvala!")
  }

  private func send(_ type: CarReportType, at coordinate: CLLocationCoordinate2D, thanks: String) {
    guard !sending else { return }
    sending = true
    Task { @MainActor [weak self] in
      let sent = await CarFeed.send(type, at: coordinate)
      self?.sending = false
      self?.alert(sent ? thanks : "Prijava ni uspela. Poskusi znova.")
      if sent { self?.reload() }
    }
  }

  private func alert(_ message: String) {
    guard let interfaceController else { return }
    let ok = CPAlertAction(title: "V redu", style: .default) { [weak interfaceController] _ in
      interfaceController?.dismissTemplate(animated: true, completion: nil)
    }
    let template = CPAlertTemplate(titleVariants: [message], actions: [ok])
    if interfaceController.presentedTemplate != nil {
      interfaceController.dismissTemplate(animated: false) { _, _ in
        interfaceController.presentTemplate(template, animated: true, completion: nil)
      }
    } else {
      interfaceController.presentTemplate(template, animated: true, completion: nil)
    }
  }

  // MARK: Location

  func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
    guard let latest = locations.last else { return }
    location = latest
    showNearest()
  }

  func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {}

  func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
    manager.startUpdatingLocation()
  }
}
