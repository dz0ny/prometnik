package dev.dz0ny.promet.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import dev.dz0ny.promet.R
import java.util.concurrent.Executors

fun ReportType.iconRes(): Int = when (this) {
    ReportType.RADAR -> R.drawable.ic_car_radar
    ReportType.POLICE -> R.drawable.ic_car_police
    ReportType.ACCIDENT -> R.drawable.ic_car_accident
    ReportType.OBSTACLE -> R.drawable.ic_car_obstacle
    ReportType.JAM -> R.drawable.ic_car_jam
}

/** Sends [type] at the current position and says how it went. */
fun sendReport(
    carContext: CarContext,
    type: ReportType,
    location: CarLocationSource,
    onDone: (sent: Boolean) -> Unit,
) {
    val here = location.last
    if (here == null) {
        CarToast.makeText(carContext, "Lokacija še ni znana.", CarToast.LENGTH_LONG).show()
        onDone(false)
        return
    }
    val io = Executors.newSingleThreadExecutor()
    io.execute {
        val sent = CarFeed.send(type, here.latitude, here.longitude)
        carContext.mainExecutor.execute {
            CarToast.makeText(
                carContext,
                if (sent) "${type.label}: prijavljeno. Hvala!" else "Prijava ni uspela.",
                CarToast.LENGTH_LONG,
            ).show()
            onDone(sent)
        }
        io.shutdown()
    }
}

/** One tap per report type; the report goes to where the car is now. */
class ReportScreen(
    carContext: CarContext,
    private val location: CarLocationSource,
    private val onSent: () -> Unit,
) : Screen(carContext) {
    private var sending = false

    override fun onGetTemplate(): Template {
        val grid = ItemList.Builder()
        for (type in ReportType.entries) {
            grid.addItem(
                GridItem.Builder()
                    .setTitle(type.label)
                    .setImage(
                        CarIcon.Builder(IconCompat.createWithResource(carContext, type.iconRes())).build(),
                    )
                    .setOnClickListener { report(type) }
                    .build(),
            )
        }
        return GridTemplate.Builder()
            .setTitle("Kaj prijavljaš?")
            .setHeaderAction(Action.BACK)
            .setLoading(sending)
            .apply { if (!sending) setSingleList(grid.build()) }
            .build()
    }

    private fun report(type: ReportType) {
        if (sending) return
        sending = true
        invalidate()
        sendReport(carContext, type, location) { sent ->
            sending = false
            if (sent) {
                onSent()
                screenManager.pop()
            } else {
                invalidate()
            }
        }
    }
}

/** An event's text, or a driver report with "still there". */
class DetailScreen(
    carContext: CarContext,
    private val item: CarItem,
    private val onSent: () -> Unit,
) : Screen(carContext) {
    private val location = CarLocationSource(carContext) {}

    override fun onGetTemplate(): Template {
        val type = item.report
        val message = if (type != null) {
            val seen = if (item.reportCount > 1) "\nPotrdilo ${item.reportCount} voznikov." else ""
            "Prijavljeno ${agoText(item.reportedAt)}.$seen"
        } else {
            item.detail.ifEmpty { item.title }.take(400)
        }
        val builder = MessageTemplate.Builder(message)
            .setTitle(item.title)
            .setHeaderAction(Action.BACK)
        if (type != null) {
            builder.addAction(
                Action.Builder()
                    .setTitle("Še vedno tam")
                    .setOnClickListener {
                        // Confirms the report where it is, not where the car is.
                        val io = Executors.newSingleThreadExecutor()
                        io.execute {
                            val sent = CarFeed.send(type, item.lat, item.lon)
                            carContext.mainExecutor.execute {
                                CarToast.makeText(
                                    carContext,
                                    if (sent) "Potrjeno. Hvala!" else "Potrditev ni uspela.",
                                    CarToast.LENGTH_LONG,
                                ).show()
                                if (sent) onSent()
                                screenManager.pop()
                            }
                            io.shutdown()
                        }
                    }
                    .build(),
            )
        }
        return builder.build()
    }
}
