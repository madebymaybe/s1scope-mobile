package com.s1scope.mobile.ui

import android.content.Context
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.Locale
import org.osmdroid.config.Configuration
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon

/**
 * In-app OpenStreetMap view of the scooter's latest fix (osmdroid, no API
 * key). Pure marker/camera decisions live in `LiveLocationMapHelpers.kt`;
 * this file is only the AndroidView plumbing.
 *
 * Flicker discipline (the panel polls every ~2 s, relay-live faster):
 * [AndroidView]'s `update` runs on recompositions, but it is a no-op
 * unless the rounded fix key changed (marker/circle redraw) or
 * [shouldRecenterCamera] says the camera itself should move. The holder
 * below is deliberately a plain remembered object, not Compose state:
 * mutating it from `update` must not schedule further recompositions.
 *
 * Lifecycle: the lifecycle observer forwards ON_RESUME/ON_PAUSE to the
 * MapView; leaving the composition (item disposed by the LazyColumn,
 * navigating away) pauses and detaches it exactly once via the holder
 * guard, whether that arrives through `onRelease` or the dispose effect.
 *
 * Attribution: osmdroid 6.1.20 does not add its [CopyrightOverlay] by
 * default (verified against the AAR: MapView/DefaultOverlayManager never
 * reference it), so the factory adds it explicitly — the "© OpenStreetMap
 * contributors" notice drawn from the tile source, inside the map. The
 * Location card additionally shows the same attribution as a Compose
 * caption below the map, so it is visible even before tiles load. The
 * only overlay ever removed is our own accuracy circle, when a later fix
 * reports no usable accuracy radius.
 */

@Volatile
private var osmdroidConfigured: Boolean = false

private val osmdroidConfigLock = Any()

/**
 * One-time osmdroid configuration against the application context (the
 * Configuration singleton must not retain an Activity): the package name
 * as the tile-service user agent, and the base/tile caches under
 * `cacheDir/osmdroid`. Nothing is persisted via `save()`, so no `load()`
 * round-trip can override these values; every other setting keeps the
 * library default.
 */
private fun ensureOsmdroidConfigured(context: Context) {
    if (osmdroidConfigured) return
    synchronized(osmdroidConfigLock) {
        if (osmdroidConfigured) return
        val appContext = context.applicationContext
        val configuration = Configuration.getInstance()
        configuration.userAgentValue = appContext.packageName
        val basePath = File(appContext.cacheDir, "osmdroid")
        configuration.osmdroidBasePath = basePath
        configuration.osmdroidTileCache = File(basePath, "tiles")
        osmdroidConfigured = true
    }
}

/** Imperative per-map state; see the flicker note above. */
private class LiveLocationMapHolder {
    var mapView: MapView? = null
    var marker: Marker? = null
    var accuracyCircle: Polygon? = null

    /** Last fix actually drawn (marker + circle); see [roundedLiveLocationKey]. */
    var lastAppliedKey: RoundedLiveLocationFix? = null

    /** Last fix the camera was centred on; see [shouldRecenterCamera]. */
    var lastCenteredFix: LiveLocationFix? = null

    /** Recenter presses already honoured by the view's update block. */
    var lastHandledRecenterRequest: Int = NO_RECENTER_REQUEST_YET

    var hasSetInitialZoom: Boolean = false
    var detached: Boolean = false

    /** Pause + detach exactly once, however disposal reaches us. */
    fun detachMapView() {
        val view = mapView ?: return
        if (detached) return
        detached = true
        mapView = null
        marker = null
        accuracyCircle = null
        view.onPause()
        view.onDetach()
    }

    private companion object {
        const val NO_RECENTER_REQUEST_YET: Int = -1
    }
}

@Composable
fun LiveLocationMap(fix: LiveLocationFix, modifier: Modifier = Modifier) {
    val holder = remember { LiveLocationMapHolder() }
    // Recenter presses: a plain counter in Compose state. Incrementing it
    // recomposes this composable, which re-runs AndroidView's update with
    // the new count; the holder turns "count changed since last update"
    // into a forced centring for exactly that one update.
    var recenterRequest by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, holder) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME ->
                    if (!holder.detached) holder.mapView?.onResume()
                Lifecycle.Event.ON_PAUSE ->
                    if (!holder.detached) holder.mapView?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            holder.detachMapView()
        }
    }

    Box(
        modifier = modifier
            .height(LIVE_MAP_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(12.dp)),
    ) {
        AndroidView(
            factory = { context -> createLiveLocationMapView(context, holder) },
            update = { mapView ->
                val forceRecenter =
                    recenterRequest != holder.lastHandledRecenterRequest
                if (forceRecenter) holder.lastHandledRecenterRequest = recenterRequest
                applyLiveLocationFix(mapView, holder, fix, forceRecenter)
            },
            onRelease = { holder.detachMapView() },
            modifier = Modifier.fillMaxSize(),
        )
        Button(
            onClick = { recenterRequest++ },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .heightIn(min = 36.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text("Recenter")
        }
    }
}

private fun createLiveLocationMapView(context: Context, holder: LiveLocationMapHolder): MapView {
    ensureOsmdroidConfigured(context)
    return MapView(context).apply {
        holder.mapView = this
        holder.detached = false
        // Pinch/pan only; the built-in +/- controls would crowd a card map.
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        setMultiTouchControls(true)
        minZoomLevel = 3.0
        maxZoomLevel = 19.0
        // Attribution inside the map (not added by default in 6.1.20).
        overlays.add(CopyrightOverlay(context))
        // Marker now, positioned by the first update right after creation.
        val marker = Marker(this).apply {
            title = "Scooter"
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        }
        holder.marker = marker
        overlays.add(marker)
    }
}

private fun applyLiveLocationFix(
    mapView: MapView,
    holder: LiveLocationMapHolder,
    fix: LiveLocationFix,
    forceRecenter: Boolean,
) {
    val key = roundedLiveLocationKey(fix)
    val redrawMarker = holder.lastAppliedKey != key
    val centerCamera = shouldRecenterCamera(holder.lastCenteredFix, fix, forceRecenter)
    if (!redrawMarker && !centerCamera) return

    val point = GeoPoint(fix.latitude, fix.longitude)
    if (redrawMarker) {
        val marker = holder.marker ?: Marker(mapView).also { created ->
            created.title = "Scooter"
            created.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            mapView.overlays.add(created)
            holder.marker = created
        }
        marker.position = point
        marker.title = "Scooter"
        marker.snippet = formatLiveLocation(fix)
        updateAccuracyCircle(mapView, holder, point, fix)
        holder.lastAppliedKey = key
        mapView.invalidate()
    }
    if (centerCamera) {
        val controller = mapView.controller
        if (!holder.hasSetInitialZoom) {
            controller.setZoom(LIVE_MAP_DEFAULT_ZOOM)
            holder.hasSetInitialZoom = true
        }
        // First centring is instant (nothing to animate from); later
        // follows/recenters animate and preserve the user's zoom level —
        // setCenter/animateTo never change zoom, and the initial setZoom
        // above is the only one this view ever issues.
        if (holder.lastCenteredFix == null) {
            controller.setCenter(point)
        } else {
            controller.animateTo(point)
        }
        holder.lastCenteredFix = fix
    }
}

private fun updateAccuracyCircle(
    mapView: MapView,
    holder: LiveLocationMapHolder,
    point: GeoPoint,
    fix: LiveLocationFix,
) {
    val radiusM = accuracyCircleRadiusM(fix)
    if (radiusM == null) {
        holder.accuracyCircle?.let { existing ->
            mapView.overlays.remove(existing)
            holder.accuracyCircle = null
        }
        return
    }
    val circle = holder.accuracyCircle ?: Polygon(mapView).also { created ->
        // Paint-based setters: Polygon's colour/width setters are
        // deprecated in osmdroid 6.1.20 in favour of its Paints.
        created.fillPaint.color = Color.argb(45, 25, 118, 210)
        created.outlinePaint.color = Color.rgb(25, 118, 210)
        created.outlinePaint.strokeWidth = 2f
        // Index 0: under the marker (added after the circle) and under
        // any info window, above the tiles.
        mapView.overlays.add(0, created)
        holder.accuracyCircle = created
    }
    circle.points = Polygon.pointsAsCircle(point, radiusM)
    circle.title = "Scooter"
    circle.snippet = String.format(Locale.US, "Accuracy ±%.1f m", radiusM)
}
