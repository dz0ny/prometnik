package dev.dz0ny.promet.car

import android.Manifest
import android.text.SpannableString
import android.text.Spanned
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarLocation
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Metadata
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Place
import androidx.car.app.model.PlaceListMapTemplate
import androidx.car.app.model.PlaceMarker
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.dz0ny.promet.R
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Root screen: a map with events, driver reports and cameras, and a "Prijavi"
 * button. Where the host allows it (Car API 7) the app draws the map itself
 * ([CarMap]) and a tap on a pin opens it; older hosts show their own map,
 * which can't be moved, next to a list of the nearest events.
 */
class NearbyScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
    private val io = Executors.newSingleThreadScheduledExecutor()
    private var poll: ScheduledFuture<*>? = null
    private val location = CarLocationSource(carContext) { fix ->
        map?.setLocation(fix.latitude, fix.longitude)
        invalidate()
    }
    private var map: CarMap? = null

    private var items: List<CarItem>? = null
    private var failed = false

    // Own map only.
    private var cameras: List<CarItem> = emptyList()
    private var selected: CarItem? = null

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) {
        if (carContext.carAppApiLevel < 7) return
        val own = CarMap(carContext, ::select) { if (selected == null) invalidate() }
        // A host that refuses the surface keeps its own map.
        runCatching {
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(own)
        }.onSuccess { map = own }.onFailure { own.destroy() }
    }

    override fun onStart(owner: LifecycleOwner) {
        location.start()
        location.last?.let { map?.setLocation(it.latitude, it.longitude) }
        poll = io.scheduleWithFixedDelay(::load, 0, 60, TimeUnit.SECONDS)
    }

    override fun onStop(owner: LifecycleOwner) {
        poll?.cancel(false)
        location.stop()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        io.shutdownNow()
        map?.let {
            runCatching { carContext.getCarService(AppManager::class.java).setSurfaceCallback(null) }
            it.destroy()
        }
    }

    /** Runs on [io]. */
    private fun load() {
        val loaded = runCatching { CarFeed.events() + CarFeed.reports() }.getOrNull()
        // The cameras don't move: once is enough.
        val found = if (map != null && cameras.isEmpty()) CarFeed.cameras() else emptyList()
        carContext.mainExecutor.execute {
            if (loaded != null) items = loaded
            if (found.isNotEmpty()) cameras = found
            failed = loaded == null
            invalidate()
        }
    }

    fun reload() {
        io.execute(::load)
    }

    override fun onGetTemplate(): Template {
        if (!location.granted) return permissionTemplate()
        map?.let { return ownMapTemplate(it) }

        val here = location.last
        val all = items
        val builder = PlaceListMapTemplate.Builder()
            .setTitle("Prometnik")
            .setHeaderAction(Action.APP_ICON)
            .setCurrentLocationEnabled(location.fineGranted)
            .setOnContentRefreshListener(::reload)
            .setActionStrip(reportStrip())

        if (here == null || (all == null && !failed)) return builder.setLoading(true).build()

        val limit = if (carContext.carAppApiLevel >= 2) {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_PLACE_LIST)
        } else {
            6
        }
        val list = ItemList.Builder()
        list.setNoItemsMessage(noItemsMessage())
        for ((item, meters) in nearest(here, limit)) list.addItem(row(item, meters))
        return builder
            .setAnchor(Place.Builder(CarLocation.create(here.latitude, here.longitude)).build())
            .setItemList(list.build())
            .build()
    }

    /** Opens [item] in the panel beside the map (null closes it). */
    private fun select(item: CarItem?) {
        selected = item
        map?.select(item?.id)
        invalidate()
        if (item == null || item.image.isEmpty()) {
            map?.showPicture(null)
            return
        }
        // The picture goes on the map: the panel has no room for it.
        map?.showPicture(null, "Nalagam sliko …")
        io.execute {
            val loaded = CarFeed.picture(item.image)
            carContext.mainExecutor.execute {
                if (selected?.id == item.id) {
                    map?.showPicture(loaded, if (loaded == null) "Slike ni bilo mogoče naložiti." else null)
                }
            }
        }
    }

    /**
     * The app's own map. The template has to carry a panel: one line until
     * the driver taps a pin, then that pin's details.
     */
    private fun ownMapTemplate(map: CarMap): Template {
        val here = location.last
        val all = items ?: emptyList()
        val near = if (here == null) emptyList() else nearest(here, 3).map { it.first.id }
        map.setPins(all.map { CarPin(it, it.id in near) } + cameras.map { CarPin(it) })
        return MapWithContentTemplate.Builder()
            .setContentTemplate(selected?.let(::detailPanel) ?: inViewPanel(map))
            .setActionStrip(reportStrip())
            .setMapController(
                MapController.Builder()
                    .setMapActionStrip(
                        ActionStrip.Builder()
                            .addAction(Action.PAN)
                            .addAction(mapAction(R.drawable.ic_car_zoom_in) { map.zoomBy(1.0) })
                            .addAction(mapAction(R.drawable.ic_car_zoom_out) { map.zoomBy(-1.0) })
                            .addAction(mapAction(R.drawable.ic_car_my_location) { map.recenter() })
                            .build(),
                    )
                    .build(),
            )
            .build()
    }

    /**
     * One line on what the map shows right now, accidents first; it follows
     * the map as the car or the driver moves it. Details open from the pins.
     */
    private fun inViewPanel(map: CarMap): Template {
        val all = items
        val seen = (all ?: emptyList()).filter { map.inView(it.lat, it.lon) }
        fun count(label: String, vararg kinds: CarItemKind) =
            seen.count { it.kind in kinds }.takeIf { it > 0 }?.let { "$label $it" }
        val counts = listOfNotNull(
            count("Nesreče", CarItemKind.ACCIDENT),
            count("Zastoji", CarItemKind.JAM),
            count("Zapore", CarItemKind.CLOSED),
            count("Prijave", CarItemKind.REPORT),
            count("Dela", CarItemKind.ROADWORKS),
            count("Drugo", CarItemKind.OTHER),
        )
        val row = Row.Builder().setTitle(
            when {
                all == null && failed -> "Podatkov ni bilo mogoče naložiti."
                all == null -> "Nalagam …"
                counts.isEmpty() -> "Na karti ni dogodkov."
                else -> counts.take(2).joinToString(" · ")
            },
        )
        if (counts.size > 2) row.addText(counts.drop(2).joinToString(" · "))
        return ListTemplate.Builder()
            .setSingleList(ItemList.Builder().addItem(row.build()).build())
            .build()
    }

    private fun kindNote(item: CarItem) = when (item.kind) {
        CarItemKind.REPORT -> "Prijava voznikov, ${agoText(item.reportedAt)}"
        CarItemKind.ACCIDENT -> "Nesreča"
        CarItemKind.CLOSED -> "Zapora"
        CarItemKind.JAM -> "Zastoj"
        CarItemKind.ROADWORKS -> "Delo na cesti"
        CarItemKind.OTHER -> "Dogodek"
        CarItemKind.CAMERA -> "Kamera"
    }

    private fun detailPanel(item: CarItem): Template {
        val header = Header.Builder().setTitle(item.title).build()
        val close = Action.Builder().setTitle("Zapri").setOnClickListener { select(null) }.build()
        if (item.kind == CarItemKind.CAMERA) {
            val pane = Pane.Builder()
                .addRow(Row.Builder().setTitle(item.detail.ifEmpty { item.title }).build())
                .addAction(close)
            return PaneTemplate.Builder(pane.build()).setHeader(header).build()
        }
        val builder = MessageTemplate.Builder(item.message()).setHeader(header)
        if (item.report != null) {
            builder.addAction(
                Action.Builder()
                    .setTitle("Še vedno tam")
                    .setOnClickListener {
                        confirmReport(carContext, item) { sent ->
                            if (sent) reload()
                            select(null)
                        }
                    }
                    .build(),
            )
        }
        return builder.addAction(close).build()
    }

    private fun mapAction(res: Int, onClick: () -> Unit) =
        Action.Builder().setIcon(icon(res)).setOnClickListener(onClick).build()

    private fun reportStrip() = ActionStrip.Builder()
        .addAction(
            Action.Builder()
                .setTitle("Prijavi")
                .setIcon(icon(R.drawable.ic_car_report))
                .setOnClickListener {
                    screenManager.push(ReportScreen(carContext, location, ::reload))
                }
                .build(),
        )
        .build()

    private fun noItemsMessage() =
        if (failed && items == null) "Podatkov ni bilo mogoče naložiti." else "V bližini ni dogodkov."

    /** The [limit] items closest to [here], each with its distance in metres. */
    private fun nearest(here: android.location.Location, limit: Int): List<Pair<CarItem, Double>> =
        (items ?: emptyList())
            .map { it to it.distanceMeters(here.latitude, here.longitude) }
            .sortedBy { it.second }
            .take(limit)

    private fun row(item: CarItem, meters: Double): Row {
        val km = meters / 1000
        val distance = if (km < 1) {
            Distance.create(meters.coerceAtLeast(1.0), Distance.UNIT_METERS)
        } else {
            Distance.create(km, if (km < 10) Distance.UNIT_KILOMETERS_P1 else Distance.UNIT_KILOMETERS)
        }
        val note = kindNote(item)
        // A place list row must carry its distance.
        val text = SpannableString("  ·  $note")
        text.setSpan(DistanceSpan.create(distance), 0, 1, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val color = when (item.kind) {
            CarItemKind.ACCIDENT, CarItemKind.CLOSED -> CarColor.RED
            CarItemKind.JAM, CarItemKind.ROADWORKS -> CarColor.YELLOW
            CarItemKind.REPORT -> CarColor.BLUE
            CarItemKind.OTHER, CarItemKind.CAMERA -> CarColor.DEFAULT
        }
        return Row.Builder()
            .setTitle(item.title)
            .addText(text)
            .setMetadata(
                Metadata.Builder()
                    .setPlace(
                        Place.Builder(CarLocation.create(item.lat, item.lon))
                            .setMarker(PlaceMarker.Builder().setColor(color).build())
                            .build(),
                    )
                    .build(),
            )
            .setOnClickListener {
                screenManager.push(DetailScreen(carContext, item, ::reload))
            }
            .build()
    }

    /** Without the phone's location there is nothing "nearby" to show. */
    private fun permissionTemplate(): Template =
        MessageTemplate.Builder("Za dogodke v bližini in prijave dovoli Prometniku dostop do lokacije.")
            .setTitle("Prometnik")
            .setHeaderAction(Action.APP_ICON)
            .addAction(
                Action.Builder()
                    .setTitle("Dovoli")
                    // The system prompt opens on the phone: only when parked.
                    .setOnClickListener(
                        ParkedOnlyOnClickListener.create {
                            carContext.requestPermissions(
                                listOf(Manifest.permission.ACCESS_FINE_LOCATION),
                            ) { granted, _ ->
                                if (granted.isNotEmpty()) {
                                    location.start()
                                    invalidate()
                                } else {
                                    CarToast.makeText(
                                        carContext,
                                        "Lokacijo dovoli v aplikaciji na telefonu.",
                                        CarToast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        },
                    )
                    .build(),
            )
            .build()

    private fun icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, res)).build()
}
