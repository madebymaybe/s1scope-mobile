package com.s1scope.mobile.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.s1scope.mobile.data.RideTrail
import com.s1scope.mobile.data.TrailPoint
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline

/**
 * In-app OpenStreetMap view of one ride's travelled path (osmdroid), shown
 * in the local ride detail and in each synced ride group. Trail extraction
 * and validation are pure (`RideTrail`); this file is only the AndroidView
 * plumbing, mirroring `LiveLocationMapView.kt`'s discipline:
 *
 * - the [MapView] sits inside the shared [TwoFingerMapContainer] gate, so
 *   one finger scrolls the (LazyColumn) detail page and only a two-finger
 *   gesture pans/pinches the map;
 * - updates are a no-op unless the point list actually changed (the holder
 *   is a plain remembered object, never Compose state);
 * - the lifecycle observer forwards ON_RESUME/ON_PAUSE, and disposal pauses
 *   and detaches the MapView exactly once.
 *
 * A single point draws its marker only (no polyline). With two or more
 * points the polyline joins every point in recorded order — no smoothing or
 * jump filtering (see `RideTrail`) — with a Start marker on the first point
 * and an End marker on the last, and the camera fits the whole trail's
 * bounds (expanded, plus pixel padding) instead of centring on the last
 * point. Attribution is the in-map [CopyrightOverlay] plus the Compose
 * caption in [RideTrailSection], exactly as on the live map.
 */

/** Padding left around a fitted trail, in dp. */
const val TRAIL_MAP_PADDING_DP: Int = 32

/** Imperative per-map state; see the flicker note in the file header. */
private class RideTrailMapHolder {
    var mapView: MapView? = null
    var startMarker: Marker? = null
    var endMarker: Marker? = null
    var polyline: Polyline? = null

    /** Last point list actually drawn; equal lists are a no-op redraw. */
    var lastAppliedPoints: List<TrailPoint>? = null

    var detached: Boolean = false

    /** Pause + detach exactly once, however disposal reaches us. */
    fun detachMapView() {
        val view = mapView ?: return
        if (detached) return
        detached = true
        mapView = null
        startMarker = null
        endMarker = null
        polyline = null
        view.onPause()
        view.onDetach()
    }
}

/**
 * Heading + map + attribution caption for one ride's trail. Callers only
 * compose this when the trail is non-empty; with no valid points there is
 * no map at all (and no empty map placeholder).
 */
@Composable
fun RideTrailSection(points: List<TrailPoint>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Ride trail",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
        )
        RideTrailMap(points = points, modifier = Modifier.fillMaxWidth())
        Text(
            "Map data © OpenStreetMap contributors",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun RideTrailMap(points: List<TrailPoint>, modifier: Modifier = Modifier) {
    // Snapshot the list so a caller mutating/replacing its sample list can
    // never change the points under a drawn map mid-composition.
    val appliedPoints = remember(points) { points.toList() }
    val holder = remember { RideTrailMapHolder() }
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
            factory = { context ->
                TwoFingerMapContainer(context, createRideTrailMapView(context, holder))
            },
            update = {
                holder.mapView?.let { applyRideTrail(it, holder, appliedPoints) }
            },
            onRelease = { holder.detachMapView() },
            modifier = Modifier.fillMaxSize(),
        )
        // Same hint treatment as the live map: pointer-transparent, it only
        // explains the two-finger rule (attribution is bottom-start inside
        // osmdroid, and the section caption repeats it in Compose).
        Text(
            LIVE_MAP_TWO_FINGER_HINT,
            style = MaterialTheme.typography.labelSmall,
            color = ComposeColor.White,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(50))
                .background(ComposeColor.Black.copy(alpha = 0.55f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private fun createRideTrailMapView(context: Context, holder: RideTrailMapHolder): MapView {
    ensureOsmdroidConfigured(context)
    return MapView(context).apply {
        holder.mapView = this
        holder.detached = false
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        setMultiTouchControls(true)
        minZoomLevel = 3.0
        maxZoomLevel = 19.0
        overlays.add(CopyrightOverlay(context))

        // Polyline first (under the markers), then Start/End. Both markers
        // start hidden; the first update positions/shows what the trail has.
        val polyline = Polyline(this).apply {
            // Paint-based setters: Polyline's colour/width setters are
            // deprecated in osmdroid 6.1.20 in favour of its Paints (the
            // same reason the live map styles its accuracy Polygon so).
            outlinePaint.color = Color.rgb(25, 118, 210)
            outlinePaint.strokeWidth = 6f
            outlinePaint.style = Paint.Style.STROKE
            setVisible(false)
        }
        holder.polyline = polyline
        overlays.add(polyline)

        holder.startMarker = Marker(this).apply {
            title = "Start"
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            setVisible(false)
        }
        overlays.add(holder.startMarker)
        holder.endMarker = Marker(this).apply {
            title = "End"
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            setVisible(false)
        }
        overlays.add(holder.endMarker)
    }
}

private fun applyRideTrail(mapView: MapView, holder: RideTrailMapHolder, points: List<TrailPoint>) {
    if (holder.lastAppliedPoints == points) return
    holder.lastAppliedPoints = points

    val geoPoints = points.map { GeoPoint(it.latitude, it.longitude) }
    val startMarker = holder.startMarker ?: return
    val endMarker = holder.endMarker ?: return
    val polyline = holder.polyline ?: return

    if (geoPoints.size == 1) {
        // Single fix: marker only, no line and no End marker on top of it.
        polyline.setPoints(emptyList())
        polyline.setVisible(false)
        startMarker.position = geoPoints[0]
        startMarker.title = "Start"
        startMarker.setVisible(true)
        endMarker.setVisible(false)
    } else if (geoPoints.isNotEmpty()) {
        polyline.setPoints(geoPoints)
        polyline.setVisible(true)
        startMarker.position = geoPoints.first()
        startMarker.title = "Start"
        startMarker.setVisible(true)
        endMarker.position = geoPoints.last()
        endMarker.title = "End"
        endMarker.setVisible(true)
    } else {
        polyline.setPoints(emptyList())
        polyline.setVisible(false)
        startMarker.setVisible(false)
        endMarker.setVisible(false)
    }
    mapView.invalidate()
    fitTrailCamera(mapView, holder, points)
}

/**
 * Centres the camera on the whole trail: street zoom on a single point,
 * otherwise the expanded bounds at 32 dp padding. Zooming to a bounding
 * box needs a laid-out view, so while the MapView has no size yet (the
 * first update can run before layout) the fit is posted to the next frame
 * instead of zooming against a 0x0 viewport.
 */
private fun fitTrailCamera(mapView: MapView, holder: RideTrailMapHolder, points: List<TrailPoint>) {
    if (points.isEmpty()) return
    if (mapView.width == 0 || mapView.height == 0) {
        mapView.post {
            if (!holder.detached && holder.mapView === mapView && holder.lastAppliedPoints == points) {
                fitTrailCamera(mapView, holder, points)
            }
        }
        return
    }
    val controller = mapView.controller
    if (points.size == 1) {
        controller.setZoom(LIVE_MAP_DEFAULT_ZOOM)
        controller.setCenter(GeoPoint(points[0].latitude, points[0].longitude))
        return
    }
    val bounds = RideTrail.bounds(points)?.expanded() ?: return
    val box = BoundingBox(
        bounds.maxLatitude,
        bounds.maxLongitude,
        bounds.minLatitude,
        bounds.minLongitude,
    )
    val paddingPx = (TRAIL_MAP_PADDING_DP * mapView.resources.displayMetrics.density).toInt()
    mapView.zoomToBoundingBox(box, false, paddingPx)
}
