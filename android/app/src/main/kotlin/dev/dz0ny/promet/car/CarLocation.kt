package dev.dz0ny.promet.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper

/** The phone's position for the car screens (the app's own permission). */
class CarLocationSource(private val context: Context, private val onFix: (Location) -> Unit) {
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val listener = LocationListener { fix ->
        last = fix
        onFix(fix)
    }

    var last: Location? = null
        private set

    /** Precise location: what the host needs to draw the car on its map. */
    val fineGranted: Boolean
        get() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    val granted: Boolean
        get() = fineGranted ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (!granted) return
        val providers = manager.getProviders(true)
        last = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time } ?: last
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (p !in providers) continue
            runCatching {
                manager.requestLocationUpdates(p, 10_000L, 50f, listener, Looper.getMainLooper())
            }
        }
    }

    fun stop() {
        runCatching { manager.removeUpdates(listener) }
    }
}
