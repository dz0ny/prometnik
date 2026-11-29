Hello, and thank you for the review. Here is the requested information.

1. Screen recording
Attached: a recording made on a physical iPhone running the latest iOS. It starts with launching the app and shows the typical flow: map with traffic events, a weather station camera with its 24-hour history, travel times, the Nearby tab and saving a route (Moje poti), and the home screen widget. The app has no accounts, no login, no user-generated content and no paid content.

2. Purpose and audience
Prometnik shows the current state of Slovenian roads in one place for drivers in Slovenia: traffic events (closures, congestion, accidents, roadworks, bora wind warnings) drawn on a map, about 170 road cameras, roadside weather and road-surface conditions (road temperature, ice risk), motorway travel times and rest-area parking. Drivers can save a route they drive (for example to work) and get a local notification before departure if there is a closure, congestion, ice or wind on it. Today this information is spread over several official websites; the app collects it and makes it quick to check before a drive. It is free, has no accounts and no ads.

3. How to use the main features (no login needed)
- Karta (Map): pan and zoom Slovenia; tap any marker (event, camera, weather station, rest area) to open its details.
- Kamere: list of all cameras and weather stations with search; tap one to see the live image, the last 24 hours of hourly images and the weather from the same hour.
- Časi: motorway travel times with delays.
- Bližina: events near you (location is optional) and "Moje poti": tap "Nova pot", search a start and end (e.g. Ljubljana and Koper), pick one of the suggested routes and save it; the route then lists current warnings. Optionally choose days and a departure time for a notification before leaving.
- Widget: add the "Vremenska postaja" widget on the home screen and choose a station in its settings.

4. External services used
- DARS / promet.si open data (traffic events, cameras, travel times, rest areas, bora wind)
- ceste.si (DRSI) roadside weather stations and their cameras
- DRSI CVIS road-surface stations (road temperature, ice)
- ARSO cameras
- Map tiles: Esri World Imagery, OpenStreetMap, Mapy.cz; place search: Photon (komoot, OpenStreetMap data)
- Our own Cloudflare Worker (prometnik-cams.dz0ny.workers.dev) that caches camera images and keeps 24-hour history
No authentication, payment, analytics, advertising or AI services are used. Routes are calculated on the device from bundled OpenStreetMap road data.

5. Regional differences
The app works the same in all regions. Its content covers Slovenian roads only, which is the app's purpose; the user interface is in Slovenian.

6. Third-party material
All data and camera images come from public open-data services published by the Slovenian motorway company DARS (promet.si), the Slovenian Infrastructure Agency DRSI (ceste.si) and the Slovenian Environment Agency ARSO, which publish them for public use and re-use. The app credits each source in the app (About screen) and states that it is not an official DARS app. Map data is © OpenStreetMap contributors (ODbL), with Esri and Mapy.cz attribution shown on the map.
