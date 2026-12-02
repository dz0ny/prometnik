package dev.dz0ny.promet.car

import android.Manifest
import android.text.SpannableString
import android.text.Spanned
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
import androidx.car.app.model.ItemList
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Metadata
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Place
import androidx.car.app.model.PlaceListMapTemplate
import androidx.car.app.model.PlaceMarker
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.dz0ny.promet.R
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Root screen: the host's map with the nearest events and driver reports,
 * and a "Prijavi" button.
 */
class NearbyScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
    private val io = Executors.newSingleThreadScheduledExecutor()
    private var poll: ScheduledFuture<*>? = null
    private val location = CarLocationSource(carContext) { invalidate() }

    private var items: List<CarItem>? = null
    private var failed = false

    init {
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        location.start()
        poll = io.scheduleWithFixedDelay(::load, 0, 60, TimeUnit.SECONDS)
    }

    override fun onStop(owner: LifecycleOwner) {
        poll?.cancel(false)
        location.stop()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        io.shutdownNow()
    }

    /** Runs on [io]. */
    private fun load() {
        val loaded = runCatching { CarFeed.events() + CarFeed.reports() }.getOrNull()
        carContext.mainExecutor.execute {
            if (loaded != null) items = loaded
            failed = loaded == null
            invalidate()
        }
    }

    fun reload() {
        io.execute(::load)
    }

    override fun onGetTemplate(): Template {
        if (!location.granted) return permissionTemplate()

        val here = location.last
        val all = items
        val builder = PlaceListMapTemplate.Builder()
            .setTitle("Prometnik")
            .setHeaderAction(Action.APP_ICON)
            .setCurrentLocationEnabled(location.fineGranted)
            .setOnContentRefreshListener(::reload)
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setTitle("Prijavi")
                            .setIcon(icon(R.drawable.ic_car_report))
                            .setOnClickListener {
                                screenManager.push(ReportScreen(carContext, location, ::reload))
                            }
                            .build(),
                    )
                    .build(),
            )

        if (here == null || (all == null && !failed)) return builder.setLoading(true).build()

        val limit = if (carContext.carAppApiLevel >= 2) {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_PLACE_LIST)
        } else {
            6
        }
        val nearest = (all ?: emptyList())
            .map { it to it.distanceMeters(here.latitude, here.longitude) }
            .sortedBy { it.second }
            .take(limit)

        val list = ItemList.Builder()
        list.setNoItemsMessage(
            if (failed && all == null) "Podatkov ni bilo mogoče naložiti." else "V bližini ni dogodkov.",
        )
        for ((item, meters) in nearest) list.addItem(row(item, meters))
        return builder
            .setAnchor(Place.Builder(CarLocation.create(here.latitude, here.longitude)).build())
            .setItemList(list.build())
            .build()
    }

    private fun row(item: CarItem, meters: Double): Row {
        val km = meters / 1000
        val distance = if (km < 1) {
            Distance.create(meters.coerceAtLeast(1.0), Distance.UNIT_METERS)
        } else {
            Distance.create(km, if (km < 10) Distance.UNIT_KILOMETERS_P1 else Distance.UNIT_KILOMETERS)
        }
        val note = when (item.kind) {
            CarItemKind.REPORT -> "Prijava voznikov, ${agoText(item.reportedAt)}"
            CarItemKind.CLOSED -> "Zapora"
            CarItemKind.JAM -> "Zastoj"
            CarItemKind.ROADWORKS -> "Delo na cesti"
            CarItemKind.OTHER -> "Dogodek"
        }
        // A place list row must carry its distance.
        val text = SpannableString("  ·  $note")
        text.setSpan(DistanceSpan.create(distance), 0, 1, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val color = when (item.kind) {
            CarItemKind.CLOSED -> CarColor.RED
            CarItemKind.JAM, CarItemKind.ROADWORKS -> CarColor.YELLOW
            CarItemKind.REPORT -> CarColor.BLUE
            CarItemKind.OTHER -> CarColor.DEFAULT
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
