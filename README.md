# Prometnik

Prometnik prikazuje prometne dogodke, kamere, vreme, potovalne čase in opozorila na slovenskih cestah.

Podatki prihajajo iz DARS / promet.si, zemljevidi in cestna geometrija pa iz OpenStreetMap.

## CarPlay in Android Auto

Na zaslonu avtomobila aplikacija pokaže najbližje dogodke in prijave voznikov na zemljevidu ter gumbe za prijavo (radar, policija, nesreča, ovira, zastoj). Zaslona sta napisana izvorno, Flutter na avtomobilskem zaslonu ne teče:

- Android Auto: `android/app/src/main/kotlin/dev/dz0ny/promet/car/` (Car App Library, kategorija POI, zemljevid riše Android Auto).
- CarPlay: `ios/Runner/CarPlaySceneDelegate.swift` in `CarPlayData.swift` (predlogi Point of Interest in Grid).
- Prijave: `worker/src/reports.js` (`GET`/`POST /reports`), v aplikaciji `lib/providers/reports_provider.dart`.

Pred objavo:

- Worker je treba objaviti (`cd worker && bun run deploy`), sicer `/reports` ne obstaja in prijave ne delujejo.
- CarPlay potrebuje Applovo dovoljenje `com.apple.developer.carplay-driving-task` (zahtevek na developer.apple.com/contact/carplay). Dokler ga ni, je `ios/Runner/CarPlay.entitlements` vključen samo za simulator (Debug). Ko ga Apple odobri, nastavi `CODE_SIGN_ENTITLEMENTS` za vse konfiguracije tarče Runner.
- Android Auto: zunaj Play Store deluje le z vklopljenimi "Neznanimi viri" v razvijalskih nastavitvah Android Auto; za Play je potreben pregled za avtomobilske aplikacije.
