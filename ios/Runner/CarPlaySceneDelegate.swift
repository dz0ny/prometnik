import CarPlay
import CoreLocation
import MapKit
import UIKit

/// CarPlay: a tab with the events, driver reports and cameras on the part
/// of the map the driver sees, and a tab of one-tap report buttons. Native
/// templates only; the Flutter UI stays on the phone (and need not be
/// running). The map itself is the system's: an app draws its own only with
/// the navigation entitlement.
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate,
  CPPointOfInterestTemplateDelegate, CLLocationManagerDelegate
{
  /// CarPlay shows at most this many points of interest.
  private static let maxPins = 12
  /// Cameras join the pins once the map shows less than this (degrees of
  /// latitude, about a city and its surroundings).
  private static let cameraSpan = 0.35

  private var interfaceController: CPInterfaceController?
  private var nearby: CPPointOfInterestTemplate?
  private let locationManager = CLLocationManager()
  private var location: CLLocation?
  private var items: [CarItem] = []
  private var cameras: [CarItem] = []
  private var loaded = false
  private var timer: Timer?
  private var sending = false
  /// The part of the map on screen; nil until the system reports it.
  private var region: MKCoordinateRegion?
  private var regionSettle: DispatchWorkItem?
  /// Ids of the pins on screen, in order, and the one the driver opened.
  private var shownIds: [String] = []
  private var shownTitle = ""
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
    regionSettle?.cancel()
    regionSettle = nil
    locationManager.stopUpdatingLocation()
    self.interfaceController = nil
    nearby = nil
  }

  // MARK: Nearby

  private func reload() {
    Task { @MainActor [weak self] in
      async let feed = CarFeed.load()
      // The cameras don't move: once is enough.
      async let found = (self?.cameras.isEmpty ?? false) ? CarFeed.cameras() : []
      let (loaded, newCameras) = await (feed, found)
      guard let self else { return }
      if !newCameras.isEmpty { self.cameras = newCameras }
      if let loaded {  // else keep the last list
        self.items = loaded
        self.loaded = true
      }
      self.showPins(force: true)
    }
  }

  /// The pins on the part of the map the driver sees, most important first,
  /// and a summary of all of them as the list's title. Until the system says
  /// which part that is: the ones nearest the car.
  ///
  /// Only redraws when the pins or the title changed: setting the pins
  /// closes an open pin's detail, and on a motorway a new position arrives
  /// every few seconds.
  private func showPins(force: Bool = false) {
    guard let nearby else { return }
    let here = location
    func meters(_ item: CarItem) -> CLLocationDistance {
      here?.distance(
        from: CLLocation(latitude: item.coordinate.latitude, longitude: item.coordinate.longitude))
        ?? 0
    }

    let shown: [CarItem]
    let title: String
    if let region {
      let inView = items.filter { region.contains($0.coordinate) }
      let camerasInView =
        region.span.latitudeDelta <= Self.cameraSpan
        ? cameras.filter { region.contains($0.coordinate) } : []
      let ranked = inView.sorted {
        ($0.kind, $0.priority, meters($0)) < ($1.kind, $1.priority, meters($1))
      }
      shown = Array((ranked + camerasInView.sorted { meters($0) < meters($1) }).prefix(Self.maxPins))
      title = summary(inView, cameras: camerasInView.count)
    } else {
      let sorted =
        here == nil
        ? items.sorted { $0.priority < $1.priority }
        : items.sorted { meters($0) < meters($1) }
      shown = Array(sorted.prefix(Self.maxPins))
      title = loaded ? "V bližini" : "Nalagam …"
    }

    let ids = shown.map(\.id)
    if !force && ids == shownIds && title == shownTitle { return }
    shownIds = ids
    shownTitle = title
    nearby.title = title

    let formatter = MKDistanceFormatter()
    formatter.unitStyle = .abbreviated
    formatter.locale = Locale(identifier: "sl_SI")

    let pins = shown.map { item -> CPPointOfInterest in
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
        pinImage: Self.pinImage(item.kind, selected: false))
      pin.selectedPinImage = Self.pinImage(item.kind, selected: true)
      pin.userInfo = item.id
      if let type = item.report {
        pin.primaryButton = CPTextButton(title: "Še vedno tam", textStyle: .confirm) {
          [weak self] _ in
          // Confirms the report where it is, not where the car is.
          self?.send(type, at: item.coordinate, thanks: "Potrjeno. Hvala!")
        }
      }
      if item.image != nil {
        pin.primaryButton = CPTextButton(title: "Slika", textStyle: .confirm) { [weak self] _ in
          self?.showPicture(item)
        }
      }
      return pin
    }
    let selected = selectedId.flatMap { ids.firstIndex(of: $0) }
    if selected == nil { selectedId = nil }
    nearby.setPointsOfInterest(pins, selectedIndex: selected ?? NSNotFound)
  }

  /// "Nesreče 1 · Zapore 4 · Prijave 1", accidents first.
  private func summary(_ inView: [CarItem], cameras: Int) -> String {
    if !loaded { return "Nalagam …" }
    var counts: [CarItemKind: Int] = [:]
    for item in inView { counts[item.kind, default: 0] += 1 }
    if cameras > 0 { counts[.camera] = cameras }
    let parts = counts.keys.sorted().map { "\($0.plural) \(counts[$0]!)" }
    return parts.isEmpty ? "Na karti ni dogodkov" : parts.joined(separator: " · ")
  }

  /// A coloured dot per kind; a camera has a lens.
  private static func pinImage(_ kind: CarItemKind, selected: Bool) -> UIImage {
    let size = selected ? CPPointOfInterest.selectedPinImageSize : CPPointOfInterest.pinImageSize
    let color: UIColor
    switch kind {
    case .accident: color = UIColor(red: 0.90, green: 0.32, blue: 0.0, alpha: 1)
    case .closed: color = UIColor(red: 0.83, green: 0.18, blue: 0.18, alpha: 1)
    case .jam, .roadworks: color = UIColor(red: 0.98, green: 0.75, blue: 0.18, alpha: 1)
    case .report: color = UIColor(red: 0.08, green: 0.40, blue: 0.75, alpha: 1)
    case .other: color = UIColor(red: 0.33, green: 0.43, blue: 0.48, alpha: 1)
    case .camera: color = UIColor(red: 0.15, green: 0.20, blue: 0.22, alpha: 1)
    }
    return UIGraphicsImageRenderer(size: size).image { _ in
      let side = min(size.width, size.height) * (kind == .camera ? 0.6 : 0.75)
      let rect = CGRect(
        x: (size.width - side) / 2, y: (size.height - side) / 2, width: side, height: side)
      color.setFill()
      UIBezierPath(ovalIn: rect).fill()
      UIColor.white.setStroke()
      let ring = UIBezierPath(ovalIn: rect.insetBy(dx: 1.5, dy: 1.5))
      ring.lineWidth = selected ? 4 : 2.5
      ring.stroke()
      if kind == .camera {
        UIColor.white.setFill()
        UIBezierPath(ovalIn: rect.insetBy(dx: side * 0.32, dy: side * 0.32)).fill()
      }
    }
  }

  /// The camera's current picture, as large as CarPlay draws a list image.
  private func showPicture(_ item: CarItem) {
    guard let interfaceController, let url = item.image else { return }
    let loading = CPListItem(text: "Nalagam sliko …", detailText: nil)
    let template = CPListTemplate(
      title: item.title, sections: [CPListSection(items: [loading])])
    interfaceController.pushTemplate(template, animated: true, completion: nil)
    Task { @MainActor [weak template] in
      let image = await CarFeed.picture(url)
      guard let template else { return }
      guard let image else {
        template.updateSections([
          CPListSection(items: [CPListItem(text: "Slike ni bilo mogoče naložiti.", detailText: nil)])
        ])
        return
      }
      let row: CPListTemplateItem
      if #available(iOS 26.0, *) {
        let card = CPListImageRowItemCardElement(
          image: image, showsImageFullHeight: true, title: item.title,
          subtitle: item.detail.isEmpty ? nil : item.detail, tintColor: nil)
        row = CPListImageRowItem(text: nil, cardElements: [card], allowsMultipleLines: false)
      } else {
        row = CPListImageRowItem(text: item.detail, images: [image])
      }
      template.updateSections([CPListSection(items: [row])])
    }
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
    // The pins follow the map once it has stopped moving. (A Timer made
    // here never fires: CarPlay calls in from outside the main run loop.)
    regionSettle?.cancel()
    let settle = DispatchWorkItem { [weak self] in
      self?.region = region
      self?.showPins()
    }
    regionSettle = settle
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.6, execute: settle)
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
    showPins()
  }

  func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {}

  func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
    manager.startUpdatingLocation()
  }
}
