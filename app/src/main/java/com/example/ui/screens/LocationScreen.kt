package com.example.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.DeviceEntity
import com.example.ui.SentinelViewModel
import com.example.ui.theme.AlertOrange
import com.example.ui.theme.DangerRed
import com.example.ui.theme.EmeraldNeon
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.location.Geocoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.Circle as MapCircle
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapType
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocationScreen(
    viewModel: SentinelViewModel,
    devices: List<DeviceEntity>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var selectedDeviceId by remember { mutableStateOf(viewModel.localDeviceId) }
    var updateIntervalSec by remember { mutableStateOf(10) }
    var trackingModeHighPrecision by remember { mutableStateOf(true) }

    // Geocoder State
    var resolvedAddress by remember { mutableStateOf("Resolving address...") }

    // Interactive Map settings: default to Radar Telemetry (works offline with zero API key needed)
    val mapsKey = remember(context) { context.getString(com.example.R.string.google_maps_key) }
    val hasRealMapsKey = remember(mapsKey) {
        mapsKey.isNotBlank() && !mapsKey.contains("MockKey", ignoreCase = true)
    }
    var activeMapEngineGoogle by remember { mutableStateOf(hasRealMapsKey) }
    var googleMapType by remember { mutableStateOf("Satellite") } // Satellite, Default, Terrain
    var mapZoomLevel by remember { mutableStateOf(16) }
    val coroutineScope = rememberCoroutineScope()

    // Geofencing states from ViewModel
    val geofenceEnabled by viewModel.geofenceEnabled.collectAsStateWithLifecycle()
    val safeCenterLat by viewModel.safeZoneCenterLat.collectAsStateWithLifecycle()
    val safeCenterLng by viewModel.safeZoneCenterLng.collectAsStateWithLifecycle()
    val safeZoneRadiusMeters by viewModel.safeZoneRadiusMeters.collectAsStateWithLifecycle()
    val geofenceBreached by viewModel.geofenceBreached.collectAsStateWithLifecycle()
    val geofenceBreachDistance by viewModel.geofenceBreachDistance.collectAsStateWithLifecycle()
    val geofenceBreachDeviceName by viewModel.geofenceBreachDeviceName.collectAsStateWithLifecycle()

    val activeDevice = remember(devices, selectedDeviceId) {
        devices.find { it.id == selectedDeviceId } ?: devices.firstOrNull()
    }
    val breadcrumbTimeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    LaunchedEffect(activeDevice?.latitude, activeDevice?.longitude) {
        val lat = activeDevice?.latitude
        val lng = activeDevice?.longitude
        resolvedAddress = if (lat != null && lng != null) {
            withContext(Dispatchers.IO) {
                try {
                    val geocoder = Geocoder(context, Locale.getDefault())
                    @Suppress("DEPRECATION")
                    val addresses = geocoder.getFromLocation(lat, lng, 1)
                    if (!addresses.isNullOrEmpty()) {
                        val addr = addresses[0]
                        val fullAddress = listOfNotNull(addr.locality, addr.adminArea, addr.countryName).joinToString(", ")
                        if (fullAddress.isNotBlank()) fullAddress else "Location Unknown"
                    } else {
                        "Location Unknown"
                    }
                } catch (_: Exception) {
                    "Offline / GPS Only"
                }
            }
        } else {
            "Location unavailable"
        }
    }

    val activeDistanceToSafeCenter = remember(activeDevice?.latitude, activeDevice?.longitude, safeCenterLat, safeCenterLng) {
        val lat = activeDevice?.latitude
        val lng = activeDevice?.longitude
        val cLat = safeCenterLat
        val cLng = safeCenterLng
        if (lat != null && lng != null && cLat != null && cLng != null) {
            viewModel.calculateDistanceMeters(
                lat,
                lng,
                cLat,
                cLng
            )
        } else 0.0
    }

    val breadcrumbs = remember(activeDevice?.id) {
        // Real stored movement points only; empty when no historic telemetry stored
        emptyList<Pair<Long, Pair<Double, Double>>>()
    }

    // Animating Radar Grid Sweeper & Live pulsing
    val transition = rememberInfiniteTransition(label = "RadarSweep")
    val radarProgress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(3000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "RadarSweepFloat"
    )
    val mapMarkerPulse by transition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1500, easing = EaseInOutSine),
            repeatMode = RepeatMode.Reverse
        ),
        label = "MarkerPulse"
    )

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Engine Selector Switch & GPS Satellite Indicator Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ElevatedFilterChip(
                        selected = !activeMapEngineGoogle,
                        onClick = { activeMapEngineGoogle = false },
                        label = { Text("Radar Telemetry", fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                        leadingIcon = { Icon(Icons.Filled.Radar, contentDescription = null, modifier = Modifier.size(14.dp)) },
                        colors = FilterChipDefaults.elevatedFilterChipColors(
                            selectedContainerColor = EmeraldNeon.copy(alpha = 0.25f),
                            selectedLabelColor = EmeraldNeon
                        ),
                        modifier = Modifier.testTag("engine_radar_chip")
                    )
                    ElevatedFilterChip(
                        selected = activeMapEngineGoogle,
                        onClick = { activeMapEngineGoogle = true },
                        label = { Text("Google Maps (SDK View)", fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                        leadingIcon = { Icon(Icons.Filled.Map, contentDescription = null, modifier = Modifier.size(14.dp)) },
                        colors = FilterChipDefaults.elevatedFilterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier.testTag("engine_google_chip")
                    )
                }
            }
        }

        // High-fidelity Interactive Map Layout (Radar or Mock Google Maps)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(310.dp)
                    .border(
                        1.5.dp,
                        if (geofenceBreached && geofenceEnabled) DangerRed else MaterialTheme.colorScheme.primary.copy(alpha = 0.3f),
                        RoundedCornerShape(16.dp)
                    )
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (activeMapEngineGoogle) {
                        if (!hasRealMapsKey) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.KeyOff,
                                        contentDescription = "Google Maps API Key Required",
                                        tint = AlertOrange,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Text(
                                        text = "Google Maps API key not configured",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "Live street tiles need a real Maps SDK key in strings.xml. Radar Telemetry works offline with zero API key.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
                                    Button(
                                        onClick = { activeMapEngineGoogle = false },
                                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text("Switch to Offline Radar", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        } else {
                        // =========================================================================
                        // INTERACTIVE REAL GOOGLE MAPS SDK LAYOUT
                        // =========================================================================
                        val activeLat = activeDevice?.latitude
                        val activeLng = activeDevice?.longitude
                        if (activeLat == null || activeLng == null) {
                            Box(
                                modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        imageVector = Icons.Filled.LocationOff,
                                        contentDescription = "Location unavailable",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Location unavailable",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            val cameraPositionState = rememberCameraPositionState {
                                position = CameraPosition.fromLatLngZoom(
                                    LatLng(activeLat, activeLng),
                                    mapZoomLevel.toFloat()
                                )
                            }

                            LaunchedEffect(activeDevice.id, activeLat, activeLng) {
                                cameraPositionState.animate(
                                    CameraUpdateFactory.newLatLngZoom(
                                        LatLng(activeLat, activeLng),
                                        mapZoomLevel.toFloat()
                                    )
                                )
                            }

                            val mapProperties = remember(googleMapType) {
                                MapProperties(
                                    mapType = when (googleMapType) {
                                        "Satellite" -> MapType.SATELLITE
                                        "Terrain" -> MapType.TERRAIN
                                        else -> MapType.NORMAL
                                    }
                                )
                            }
                            val mapUiSettings = remember {
                                MapUiSettings(
                                    zoomControlsEnabled = false,
                                    compassEnabled = true,
                                    myLocationButtonEnabled = false,
                                    mapToolbarEnabled = false
                                )
                            }
                            GoogleMap(
                                modifier = Modifier.fillMaxSize(),
                                cameraPositionState = cameraPositionState,
                                properties = mapProperties,
                                uiSettings = mapUiSettings
                            ) {
                                // Safe Zone Geofencing Circle on Google Map
                                val cLat = safeCenterLat
                                val cLng = safeCenterLng
                                if (geofenceEnabled && cLat != null && cLng != null) {
                                    MapCircle(
                                        center = LatLng(cLat, cLng),
                                        radius = safeZoneRadiusMeters,
                                        fillColor = (if (geofenceBreached) DangerRed else EmeraldNeon).copy(alpha = 0.22f),
                                        strokeColor = if (geofenceBreached) DangerRed else EmeraldNeon,
                                        strokeWidth = 3f
                                    )
                                }

                                // Markers for all Managed Android Devices
                                devices.forEach { dev ->
                                    val devLat = dev.latitude
                                    val devLng = dev.longitude
                                    if (devLat != null && devLng != null) {
                                        key(dev.id) {
                                            Marker(
                                                state = rememberUpdatedMarkerState(position = LatLng(devLat, devLng)),
                                                title = "${dev.name} [${if (dev.isOnline) "ONLINE" else "OFFLINE"}]",
                                                snippet = "Lat: ${"%.5f".format(Locale.US, devLat)}, Lng: ${"%.5f".format(Locale.US, devLng)} • Batt: ${if (dev.batteryPercentage >= 0) "${dev.batteryPercentage}%" else "N/A"}",
                                                onClick = {
                                                    selectedDeviceId = dev.id
                                                    false
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            // Google Maps HUD Layer Elements
                            // Top Google Maps Search Bar
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                                shape = RoundedCornerShape(24.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp)
                                    .align(Alignment.TopCenter)
                                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(24.dp))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Filled.Search, contentDescription = null, tint = Color.Gray, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = activeDevice?.let { "Tracking: ${it.name} [Google Maps SDK]" } ?: "Search Google Maps...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(Icons.Filled.Mic, contentDescription = null, tint = Color.Gray, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .background(
                                                if (activeDevice?.isOnline == true) EmeraldNeon else Color.Gray,
                                                CircleShape
                                            )
                                    ) {
                                        Icon(
                                            imageVector = if (activeDevice?.isOnline == true) Icons.Filled.Wifi else Icons.Filled.WifiOff,
                                            contentDescription = null,
                                            tint = Color.Black,
                                            modifier = Modifier.size(12.dp).align(Alignment.Center)
                                        )
                                    }
                                }
                            }

                            // Bottom-Left Map Type Selector FAB Grid
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    listOf("Satellite", "Default", "Terrain").forEach { type ->
                                        val isSel = googleMapType == type
                                        Surface(
                                            color = if (isSel) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.75f),
                                            shape = RoundedCornerShape(6.dp),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable { googleMapType = type }
                                        ) {
                                            Text(
                                                text = type.uppercase(),
                                                color = if (isSel) Color.White else Color.LightGray,
                                                fontSize = 8.sp,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            // Bottom-Right Control Cluster (Zoom in, Zoom out, Compass)
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                // Compass / Center on Active Device
                                FloatingActionButton(
                                    onClick = {
                                        activeDevice?.let { dev ->
                                            val lat = dev.latitude
                                            val lng = dev.longitude
                                            if (lat != null && lng != null) {
                                                coroutineScope.launch {
                                                    cameraPositionState.animate(
                                                        CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 16f)
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    containerColor = Color.Black.copy(alpha = 0.82f),
                                    contentColor = Color.White,
                                    modifier = Modifier.size(48.dp),
                                    shape = CircleShape
                                ) {
                                    Icon(Icons.Filled.Explore, contentDescription = "Compass Center", modifier = Modifier.size(20.dp))
                                }

                                // Zoom In
                                FloatingActionButton(
                                    onClick = {
                                        coroutineScope.launch {
                                            cameraPositionState.animate(CameraUpdateFactory.zoomIn())
                                        }
                                    },
                                    containerColor = Color.Black.copy(alpha = 0.82f),
                                    contentColor = Color.White,
                                    modifier = Modifier.size(48.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = "Zoom In", modifier = Modifier.size(20.dp))
                                }

                                // Zoom Out
                                FloatingActionButton(
                                    onClick = {
                                        coroutineScope.launch {
                                            cameraPositionState.animate(CameraUpdateFactory.zoomOut())
                                        }
                                    },
                                    containerColor = Color.Black.copy(alpha = 0.82f),
                                    contentColor = Color.White,
                                    modifier = Modifier.size(48.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Filled.Remove, contentDescription = "Zoom Out", modifier = Modifier.size(20.dp))
                                }
                            }

                            // Small Google Logo in Bottom Left Corner
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(horizontal = 10.dp, vertical = 35.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "Google",
                                        fontWeight = FontWeight.Black,
                                        fontSize = 11.sp,
                                        color = Color.White.copy(alpha = 0.7f)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Maps SDK",
                                        fontSize = 8.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White.copy(alpha = 0.5f)
                                    )
                                }
                            }
                        }
                        }

                    } else {
                        // =========================================================================
                        // TACTICAL TELEMETRY VECTOR RADAR MAP
                        // =========================================================================
                        val originLat = safeCenterLat ?: devices.firstOrNull { it.latitude != null }?.latitude
                        val originLng = safeCenterLng ?: devices.firstOrNull { it.longitude != null }?.longitude
                        if (originLat == null || originLng == null) {
                            Box(
                                modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        imageVector = Icons.Filled.Radar,
                                        contentDescription = "Radar unavailable",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Radar telemetry unavailable — no GPS fix",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            Canvas(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0xFF030814))
                            ) {
                                val canvasWidth = size.width
                                val canvasHeight = size.height
                                val centerX = canvasWidth / 2f
                                val centerY = canvasHeight / 2f
                                val coordOffsetMultiplier = 8000f

                                // Draw Grid Coordinates
                                val gridSpacing = 60f
                                var x = 0f
                                while (x < canvasWidth) {
                                    drawLine(
                                        color = Color(0xFF00E676).copy(alpha = 0.05f),
                                        start = Offset(x, 0f),
                                        end = Offset(x, canvasHeight),
                                        strokeWidth = 1f
                                    )
                                    x += gridSpacing
                                }
                                var y = 0f
                                while (y < canvasHeight) {
                                    drawLine(
                                        color = Color(0xFF00E676).copy(alpha = 0.05f),
                                        start = Offset(0f, y),
                                        end = Offset(canvasWidth, y),
                                        strokeWidth = 1f
                                    )
                                    y += gridSpacing
                                }

                                // Draw  Streets/Roads
                                drawLine(Color(0xFF2979FF).copy(alpha = 0.12f), Offset(0f, centerY - 80), Offset(canvasWidth, centerY + 120), strokeWidth = 6f)
                                drawLine(Color(0xFF2979FF).copy(alpha = 0.12f), Offset(centerX - 150, 0f), Offset(centerX + 80, canvasHeight), strokeWidth = 6f)
                                drawLine(Color(0xFF2979FF).copy(alpha = 0.12f), Offset(centerX + 200, 0f), Offset(centerX - 240, canvasHeight), strokeWidth = 4f)

                                // Draw Radar sweeping circle waves
                                val maxRadarRadius = Math.max(canvasWidth, canvasHeight) / 2.5f
                                drawCircle(
                                    color = Color(0xFF00E676).copy(alpha = 0.2f * (1f - radarProgress)),
                                    radius = maxRadarRadius * radarProgress,
                                    center = Offset(centerX, centerY),
                                    style = Stroke(width = 2f)
                                )

                                // Draw Safe Zone Geofence Circle on Map
                                val cLat = safeCenterLat
                                val cLng = safeCenterLng
                                if (geofenceEnabled && cLat != null && cLng != null) {
                                    val safeX = centerX + ((cLng - originLng) * coordOffsetMultiplier).toFloat()
                                    val safeY = centerY - ((cLat - originLat) * coordOffsetMultiplier).toFloat()
                                    val safeRadiusPx = (safeZoneRadiusMeters / 8.0).toFloat().coerceIn(35f, 220f)
                                    val zoneColor = if (geofenceBreached) DangerRed else EmeraldNeon

                                    // Filled Safe Zone
                                    drawCircle(
                                        color = zoneColor.copy(alpha = 0.12f),
                                        radius = safeRadiusPx,
                                        center = Offset(safeX, safeY)
                                    )
                                    // Perimeter Ring
                                    drawCircle(
                                        color = zoneColor.copy(alpha = 0.7f),
                                        radius = safeRadiusPx,
                                        center = Offset(safeX, safeY),
                                        style = Stroke(width = 2f)
                                    )
                                    // Center Anchor Dot
                                    drawCircle(
                                        color = zoneColor,
                                        radius = 5f,
                                        center = Offset(safeX, safeY)
                                    )

                                    // Threat vector line if breached
                                    activeDevice?.let { dev ->
                                        val devLat = dev.latitude
                                        val devLng = dev.longitude
                                        if (devLat != null && devLng != null) {
                                            val devX = centerX + ((devLng - originLng) * coordOffsetMultiplier).toFloat()
                                            val devY = centerY - ((devLat - originLat) * coordOffsetMultiplier).toFloat()
                                            if (geofenceBreached) {
                                                drawLine(
                                                    color = DangerRed,
                                                    start = Offset(safeX, safeY),
                                                    end = Offset(devX, devY),
                                                    strokeWidth = 3f
                                                )
                                            }
                                        }
                                    }
                                }

                                // Draw Enrolled Devices Ping Circles
                                devices.forEach { dev ->
                                    val devLat = dev.latitude
                                    val devLng = dev.longitude
                                    if (devLat != null && devLng != null) {
                                        val isCurrentSelected = dev.id == selectedDeviceId
                                        val mapX = centerX + ((devLng - originLng) * coordOffsetMultiplier).toFloat()
                                        val mapY = centerY - ((devLat - originLat) * coordOffsetMultiplier).toFloat()

                                        val accuracyRadius = if (isCurrentSelected) 50f else 35f
                                        drawCircle(
                                            color = if (dev.isOnline) Color(0xFF00E676).copy(alpha = 0.12f) else Color.Gray.copy(alpha = 0.1f),
                                            radius = accuracyRadius,
                                            center = Offset(mapX, mapY)
                                        )

                                        // Inner Glowing Center Dot
                                        drawCircle(
                                            color = if (geofenceBreached && dev.name == geofenceBreachDeviceName) DangerRed else if (isCurrentSelected) Color(0xFF2979FF) else if (dev.isOnline) Color(0xFF00E676) else Color.Gray,
                                            radius = if (isCurrentSelected) 8f else 5f,
                                            center = Offset(mapX, mapY)
                                        )
                                    }
                                }
                            }
                        }

                        // Tactical HUD Layer Overlay
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.75f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .background(if (geofenceBreached && geofenceEnabled) DangerRed else EmeraldNeon, CircleShape)
                                        )
                                        Text(
                                            text = if (!geofenceEnabled) "GEOFENCE DISABLED" else if (geofenceBreached) "GEOFENCE BREACH ALERT" else "SAFE ZONE ACTIVE",
                                            color = if (!geofenceEnabled) Color.LightGray else if (geofenceBreached) DangerRed else EmeraldNeon,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }

                                Surface(
                                    color = Color.Black.copy(alpha = 0.75f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    val acc = activeDevice?.locationAccuracyMeters ?: -1f
                                    Text(
                                        text = if (acc > 0f) "GPS ACCURACY: ±${acc.toInt()}m" else "GPS FIX: UNAVAILABLE",
                                        color = if (acc > 0f) MaterialTheme.colorScheme.primary else Color.LightGray,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Bottom Coordinates overlay HUD inside the Box (shared across both view engines)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .padding(10.dp)
                    ) {
                        activeDevice?.let { dev ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.85f)),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(
                                            text = "${dev.name} ${if (geofenceBreached && dev.name == geofenceBreachDeviceName) "(OUTSIDE)" else ""}",
                                            color = if (geofenceBreached && dev.name == geofenceBreachDeviceName) DangerRed else Color.White,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "LAT: ${dev.latitude?.let { "%.6f".format(Locale.US, it) } ?: "N/A"} | LNG: ${dev.longitude?.let { "%.6f".format(Locale.US, it) } ?: "N/A"}",
                                            color = Color.LightGray,
                                            fontSize = 9.5.sp,
                                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                        )
                                        Text(
                                            text = "ADDR: $resolvedAddress",
                                            color = EmeraldNeon,
                                            fontSize = 9.5.sp,
                                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                        )
                                        val isInside = !geofenceBreached
                                        Text(
                                            text = "PERIMETER: ${if (isInside) "WITHIN SAFE ZONE" else "OUTSIDE SAFE ZONE"}",
                                            color = if (isInside) EmeraldNeon else AlertOrange,
                                            fontSize = 9.5.sp,
                                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            text = "ZONE: ${safeZoneRadiusMeters.toInt()}m",
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 9.5.sp
                                        )
                                        Text(
                                            text = "DIST: ${activeDistanceToSafeCenter.toInt()}m",
                                            color = if (activeDistanceToSafeCenter > safeZoneRadiusMeters && geofenceEnabled) DangerRed else EmeraldNeon,
                                            fontWeight = FontWeight.ExtraBold,
                                            fontSize = 9.5.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // =========================================================================
        // GEOFENCING & SAFE ZONE PERIMETER CONTROL HUB
        // =========================================================================
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.5.dp,
                        if (geofenceBreached && geofenceEnabled) DangerRed else EmeraldNeon.copy(alpha = 0.4f),
                        RoundedCornerShape(16.dp)
                    )
                    .testTag("geofence_control_card")
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    // Header Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .background(
                                        if (geofenceBreached && geofenceEnabled) DangerRed.copy(alpha = 0.2f) else EmeraldNeon.copy(alpha = 0.2f),
                                        CircleShape
                                    )
                                    .padding(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Fence,
                                    contentDescription = "Geofence Icon",
                                    tint = if (geofenceBreached && geofenceEnabled) DangerRed else EmeraldNeon,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "Safe Zone Geo-Fencing",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = if (!geofenceEnabled) "Perimeter Guard Inactive" else if (geofenceBreached) "🚨 BREACH DETECTED (${geofenceBreachDistance.toInt()}m)" else "Perimeter Protected (${safeZoneRadiusMeters.toInt()}m limit)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (!geofenceEnabled) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f) else if (geofenceBreached) DangerRed else EmeraldNeon
                                )
                            }
                        }

                        Switch(
                            checked = geofenceEnabled,
                            onCheckedChange = {
                                viewModel.setGeofenceEnabled(it)
                                Toast.makeText(context, if (it) "Safe Zone Geofencing Activated" else "Geofencing Paused", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.testTag("geofence_toggle_switch")
                        )
                    }

                    // Critical Alert Banner if Breached
                    AnimatedVisibility(visible = geofenceBreached && geofenceEnabled) {
                        Surface(
                            color = DangerRed.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 14.dp)
                                .border(1.dp, DangerRed, RoundedCornerShape(12.dp))
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Warning,
                                        contentDescription = "Alert",
                                        tint = DangerRed,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Column {
                                        Text(
                                            text = "GEOFENCE BREACH ALERT",
                                            fontWeight = FontWeight.ExtraBold,
                                            fontSize = 13.sp,
                                            color = DangerRed
                                        )
                                        Text(
                                            text = "Device '$geofenceBreachDeviceName' is ${geofenceBreachDistance.toInt()} meters away from the Safe Zone center (Radius Limit: ${safeZoneRadiusMeters.toInt()}m).",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                                            lineHeight = 16.sp
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(10.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            activeDevice?.let { dev ->
                                                viewModel.triggerRemoteCommand(dev.id, "LOCK_DEVICE")
                                                Toast.makeText(context, "Lock command sent to ${dev.name}", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = DangerRed, contentColor = Color.White),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.weight(1f).testTag("breach_lock_device_btn")
                                    ) {
                                        Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("LOCK DEVICE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            activeDevice?.let {
                                                viewModel.resetGeofenceLocation(it.id)
                                                Toast.makeText(context, "Device location reset inside safe zone", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.weight(1f).testTag("reset_device_location_btn")
                                    ) {
                                        Text("RETURN INSIDE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // Safe Zone Radius Config Slider
                    Text(
                        text = "Safe Zone Radius Limit: ${safeZoneRadiusMeters.toInt()} meters",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Triggers immediate audit log & system notification if device leaves this radius.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )

                    Slider(
                        value = safeZoneRadiusMeters.toFloat(),
                        onValueChange = { viewModel.setSafeZoneRadius(it.toDouble()) },
                        valueRange = 100f..3000f,
                        steps = 28,
                        colors = SliderDefaults.colors(
                            thumbColor = if (geofenceBreached && geofenceEnabled) DangerRed else EmeraldNeon,
                            activeTrackColor = if (geofenceBreached && geofenceEnabled) DangerRed else EmeraldNeon
                        ),
                        modifier = Modifier.testTag("geofence_radius_slider")
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // Location details & Recalibrate Button
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "Current Safe Zone Center:",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "LAT: ${safeCenterLat?.let { "%.6f".format(it) } ?: "N/A"} | LNG: ${safeCenterLng?.let { "%.6f".format(it) } ?: "N/A"}",
                                fontSize = 11.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Active Device Distance: ${activeDistanceToSafeCenter.toInt()} meters",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (activeDistanceToSafeCenter > safeZoneRadiusMeters && geofenceEnabled) DangerRed else EmeraldNeon
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Button Row: Recalibrate & Test Simulation
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                activeDevice?.let { dev ->
                                    viewModel.setSafeZoneToCurrentDeviceLocation(dev.id)
                                    Toast.makeText(context, "Safe Zone center updated to ${dev.name}'s coordinates", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f).testTag("recalibrate_geofence_btn")
                        ) {
                            Icon(Icons.Filled.MyLocation, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Set Current as Center", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
        // Selected Device Selector Toggles
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                devices.forEach { dev ->
                    val isSelected = dev.id == selectedDeviceId
                    FilterChip(
                        selected = isSelected,
                        onClick = { selectedDeviceId = dev.id },
                        label = { Text(if (dev.id == viewModel.localDeviceId) "This Device" else dev.name, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier.testTag("location_chip_${dev.id}")
                    )
                }
            }
        }

        // Interval & Power Savings Panel
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Battery-Aware Tracking Configuration",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Optimize update frequency to conserve hardware battery cells remotely.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    // Update Interval Slider
                    Text(
                        text = "Location Sync Interval: $updateIntervalSec seconds",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = updateIntervalSec.toFloat(),
                        onValueChange = { updateIntervalSec = it.toInt() },
                        valueRange = 5f..120f,
                        steps = 23,
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier.testTag("interval_slider")
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Tracking mode switch
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "High-Precision GPS Mode",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Uses GNSS triangulation. Higher battery discharge.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                            )
                        }
                        Switch(
                            checked = trackingModeHighPrecision,
                            onCheckedChange = { trackingModeHighPrecision = it },
                            modifier = Modifier.testTag("gps_precision_switch")
                        )
                    }
                }
            }
        }

        // Location Breadcrumbs Title
        item {
            Text(
                text = "Breadcrumbs History Tracking (Last 12 hours)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        // Mock Breadcrumbs Timeline
        items(breadcrumbs) { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.width(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.MyLocation,
                        contentDescription = "Breadcrumb",
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                        modifier = Modifier.size(16.dp)
                    )
                    Box(
                        modifier = Modifier
                            .width(2.dp)
                            .height(32.dp)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column {
                    Text(
                        text = "Geofence Ping Reported: Verified",
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Coords: (${"%.6f".format(item.second.first)}, ${"%.6f".format(item.second.second)}) — Last updated ${breadcrumbTimeFormat.format(Date(item.first))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

