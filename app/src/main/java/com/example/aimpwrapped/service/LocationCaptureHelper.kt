package com.example.aimpwrapped.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.aimpwrapped.AppLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.coroutines.resume

data class CapturedLocation(
    val latitude: Double,
    val longitude: Double,
    val placeName: String?
)

object LocationCaptureHelper {

    private const val PREFS_NAME = "aimp_wrapped_prefs"
    private const val KEY_LOCATION_ENABLED = "track_location_enabled"

    fun isLocationTrackingEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCATION_ENABLED, true)
    }

    fun setLocationTrackingEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LOCATION_ENABLED, enabled)
            .apply()
    }

    fun hasAnyLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun hasBackgroundLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    suspend fun captureCurrentLocation(context: Context): CapturedLocation? {
        val appCtx = context.applicationContext
        if (!isLocationTrackingEnabled(appCtx) || !hasAnyLocationPermission(appCtx)) {
            return null
        }

        val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null

        val recentCached = getBestLastKnownLocation(lm, maxAgeMs = 2L * 60L * 1000L)
        val location = recentCached
            ?: requestSingleLocationFix(lm)
            ?: getBestLastKnownLocation(lm, maxAgeMs = 30L * 60L * 1000L)
            ?: return null

        if (location.latitude == 0.0 && location.longitude == 0.0) return null

        val city = resolvePlaceName(appCtx, location.latitude, location.longitude)
        return CapturedLocation(
            latitude = location.latitude,
            longitude = location.longitude,
            placeName = city
        )
    }

    @SuppressLint("MissingPermission")
    fun getQuickLastKnownLocation(context: Context): Location? {
        val appCtx = context.applicationContext
        if (!hasAnyLocationPermission(appCtx)) return null
        val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return getBestLastKnownLocation(lm, maxAgeMs = 7L * 24L * 3600L * 1000L)
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(lm: LocationManager, maxAgeMs: Long): Location? {
        val now = System.currentTimeMillis()
        val providers = listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
            if (now - loc.time > maxAgeMs) continue
            if (best == null || loc.time > best.time) {
                best = loc
            }
        }
        return best
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestSingleLocationFix(lm: LocationManager): Location? {
        val candidates = ArrayList<String>(3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
        ) {
            candidates.add(LocationManager.FUSED_PROVIDER)
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            candidates.add(LocationManager.NETWORK_PROVIDER)
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            candidates.add(LocationManager.GPS_PROVIDER)
        }

        for (provider in candidates) {
            val timeoutMs = if (provider == LocationManager.GPS_PROVIDER) 7_000L else 4_500L
            val loc = queryProviderOnce(lm, provider, timeoutMs)
            if (loc != null && !(loc.latitude == 0.0 && loc.longitude == 0.0)) {
                return loc
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun queryProviderOnce(
        lm: LocationManager,
        provider: String,
        timeoutMs: Long
    ): Location? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val cancelSignal = CancellationSignal()
                val executor = Executors.newSingleThreadExecutor()
                cont.invokeOnCancellation {
                    cancelSignal.cancel()
                    executor.shutdown()
                }
                runCatching {
                    lm.getCurrentLocation(provider, cancelSignal, executor) { loc ->
                        executor.shutdown()
                        if (cont.isActive) cont.resume(loc)
                    }
                }.onFailure {
                    executor.shutdown()
                    if (cont.isActive) cont.resume(null)
                }
            } else {
                @Suppress("DEPRECATION")
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (cont.isActive) cont.resume(location)
                    }
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
                }
                cont.invokeOnCancellation {
                    runCatching { lm.removeUpdates(listener) }
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private suspend fun resolvePlaceName(context: Context, lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, AppLocale.locale())

        val address: Address? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        geocoder.getFromLocation(lat, lon, 1) { list ->
                            if (cont.isActive) cont.resume(list.firstOrNull())
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
                }.getOrNull()
            }
        }

        if (address == null) return null
        return address.locality
            ?: address.subAdminArea
            ?: address.adminArea
    }
}