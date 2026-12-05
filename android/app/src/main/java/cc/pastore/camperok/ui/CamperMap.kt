package cc.pastore.camperok.ui

import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.content.ContextCompat
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import cc.pastore.camperok.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.savedstate.compose.LocalSavedStateRegistryOwner
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.data.Position
import cc.pastore.camperok.core.MapZoom
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

/** Ospita la mappa Google, aggiorna il punto del camper e collega i callback al ciclo di vita della vista. */
@Composable
fun CamperMap(position: Position?, initialZoom: Double, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val playServicesAvailable = remember(context) {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }
    if (!BuildConfig.MAPS_CONFIGURED || !playServicesAvailable) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(if (!BuildConfig.MAPS_CONFIGURED) "Mappa non configurata" else "Mappa non disponibile: verifica Google Play Services",
                modifier = Modifier.padding(20.dp))
        }
        return
    }

    val owner = LocalLifecycleOwner.current
    val savedStateOwner = LocalSavedStateRegistryOwner.current
    val savedStateKey = "camperok.google_map"
    // No map ID: use the standard native map. Location is supplied by our own GPS service.
    val view = remember(context, savedStateOwner) {
        MapView(context, GoogleMapOptions()
            .mapType(GoogleMap.MAP_TYPE_NORMAL)
            .camera(CameraPosition.fromLatLngZoom(LatLng(42.5, 12.5), initialZoom.toFloat()))
            .zoomControlsEnabled(false).mapToolbarEnabled(false)).apply {
                onCreate(savedStateOwner.savedStateRegistry.consumeRestoredStateForKey(savedStateKey))
            }
    }
    var map by remember { mutableStateOf<GoogleMap?>(null) }
    var marker by remember { mutableStateOf<Marker?>(null) }
    val cameraScope = rememberCoroutineScope()
    var recenterJob by remember { mutableStateOf<Job?>(null) }
    var visibleZoom by remember { mutableDoubleStateOf(initialZoom) }
    var loaded by remember { mutableStateOf(false) }
    var loadingTimedOut by remember { mutableStateOf(false) }
    DisposableEffect(view, owner, savedStateOwner) {
        var disposed = false
        view.getMapAsync { readyMap ->
            if (!disposed) {
                readyMap.setMinZoomPreference(MapZoom.MIN.toFloat())
                readyMap.setMaxZoomPreference(MapZoom.MAX.toFloat())
                readyMap.uiSettings.isZoomGesturesEnabled = true
                readyMap.setOnCameraMoveStartedListener { reason ->
                    if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) {
                        recenterJob?.cancel()
                        recenterJob = cameraScope.launch {
                            // Independent of GPS cadence: even an old fix remains the anchor.
                            delay(14_000)
                            marker?.position?.let { point ->
                                readyMap.moveCamera(CameraUpdateFactory.newCameraPosition(
                                    CameraPosition.builder(readyMap.cameraPosition).target(point).build()))
                            }
                        }
                    }
                }
                readyMap.setOnCameraIdleListener { visibleZoom = readyMap.cameraPosition.zoom.toDouble() }
                readyMap.setOnMapLoadedCallback { loaded = true }
                map = readyMap
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        val memoryCallbacks = object : ComponentCallbacks {
            /** Passa la nuova configurazione Android alla vista associata. */
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            /** Propaga alla mappa il segnale di memoria limitata di Android. */
            @Suppress("OVERRIDE_DEPRECATION") // Still required by MapView on supported Android versions.
            override fun onLowMemory() { view.onLowMemory() }
        }
        savedStateOwner.savedStateRegistry.registerSavedStateProvider(savedStateKey) {
            Bundle().also(view::onSaveInstanceState)
        }
        context.registerComponentCallbacks(memoryCallbacks)
        owner.lifecycle.addObserver(observer)
        onDispose {
            disposed = true
            recenterJob?.cancel()
            map?.setOnCameraMoveStartedListener(null)
            map?.setOnCameraIdleListener(null)
            map?.setOnMapLoadedCallback(null)
            owner.lifecycle.removeObserver(observer)
            context.unregisterComponentCallbacks(memoryCallbacks)
            savedStateOwner.savedStateRegistry.unregisterSavedStateProvider(savedStateKey)
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }
    LaunchedEffect(view) { delay(20_000); loadingTimedOut = true }
    LaunchedEffect(map, initialZoom) {
        val targetMap = map ?: return@LaunchedEffect
        targetMap.moveCamera(CameraUpdateFactory.zoomTo(initialZoom.toFloat()))
        visibleZoom = targetMap.cameraPosition.zoom.toDouble()
    }
    val camperBitmap = remember(context) {
        val drawable = requireNotNull(ContextCompat.getDrawable(context, R.drawable.ic_camper_marker))
        Bitmap.createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight, Bitmap.Config.ARGB_8888).also { bitmap ->
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap))
        }
    }
    val fixTimeFormat = remember { DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss", Locale.ITALY).withZone(ZoneId.systemDefault()) }
    LaunchedEffect(map, position?.eventId) {
        val targetMap = map ?: return@LaunchedEffect
        position?.let {
            val point = LatLng(it.latitude, it.longitude)
            if (marker == null) marker = targetMap.addMarker(MarkerOptions().position(point).title("Camper · ultima rilevazione GPS")
                .icon(BitmapDescriptorFactory.fromBitmap(camperBitmap)).anchor(.5f, 62f / 64f))
            else marker?.position = point
            val wasOpen = marker?.isInfoWindowShown == true
            marker?.snippet = fixTimeFormat.format(Instant.ofEpochMilli(it.observedAtMs))
            if (wasOpen) marker?.showInfoWindow()
            // New fixes change only the center, preserving the user's zoom, bearing and tilt.
            targetMap.moveCamera(CameraUpdateFactory.newCameraPosition(
                CameraPosition.builder(targetMap.cameraPosition).target(point).build()))
        }
    }
    Box(modifier) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        if (!loaded) {
            Surface(Modifier.align(Alignment.Center).padding(12.dp), shape = MaterialTheme.shapes.medium) {
                Text(if (loadingTimedOut) "Mappa non caricata. Verifica connessione e configurazione."
                    else "Caricamento mappa…", modifier = Modifier.padding(12.dp), fontSize = 12.sp)
            }
        }
        // Keep the map's Google logo and attribution unobstructed along the lower edge.
        Surface(Modifier.align(Alignment.TopEnd).padding(8.dp), shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface.copy(alpha = .94f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = audibleClick({
                    map?.let { it.moveCamera(CameraUpdateFactory.zoomTo(
                        (it.cameraPosition.zoom - MapZoom.STEP.toFloat()).coerceAtLeast(MapZoom.MIN.toFloat()))) }
                }), enabled = map != null && visibleZoom > MapZoom.MIN,
                    modifier = Modifier.semantics { contentDescription = "Riduci zoom" }) { Text("−", fontSize = 22.sp) }
                Text(String.format(Locale.ITALY, "Zoom %.1f", visibleZoom), fontSize = 12.sp)
                TextButton(onClick = audibleClick({
                    map?.let { it.moveCamera(CameraUpdateFactory.zoomTo(
                        (it.cameraPosition.zoom + MapZoom.STEP.toFloat()).coerceAtMost(MapZoom.MAX.toFloat()))) }
                }), enabled = map != null && visibleZoom < MapZoom.MAX,
                    modifier = Modifier.semantics { contentDescription = "Aumenta zoom" }) { Text("+", fontSize = 22.sp) }
            }
        }
    }
}
