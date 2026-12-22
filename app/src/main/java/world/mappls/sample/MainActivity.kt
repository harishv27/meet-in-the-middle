package world.mappls.sample

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import world.mappls.immersive.CameraLookAt
import world.mappls.immersive.Easing
import world.mappls.immersive.GeoPoint
import world.mappls.immersive.ImmersiveListener
import world.mappls.immersive.ImmersiveOptions
import world.mappls.immersive.ImmersiveView
import world.mappls.immersive.MarkerKind
import world.mappls.immersive.MarkerOptions
import world.mappls.maps.MapplsMapController
import world.mappls.maps.MapplsMapOptions
import world.mappls.maps.MapplsMapView
import world.mappls.maps.MapplsMarker
import world.mappls.navigation.MapplsNavigation
import world.mappls.navigation.MapplsNavigationCamera
import world.mappls.navigation.MapplsNavigationListener
import world.mappls.navigation.MapplsNavigationOptions
import world.mappls.navigation.RouteProgress
import world.mappls.sdk.Itinerary
import world.mappls.sdk.LatLng
import world.mappls.sdk.MapplsClient
import world.mappls.sdk.MapplsConfig
import world.mappls.sdk.MapplsException
import world.mappls.sdk.PlaceSummary
import world.mappls.sdk.Polyline6
import world.mappls.sdk.Profile
import world.mappls.sdk.RoadIncident
import world.mappls.sdk.Route
import world.mappls.sdk.RouteRequest
import world.mappls.sdk.Suggestion
import world.mappls.sdk.TransitPlanRequest

/**
 * Meet in the Middle, the Android build of the same idea prepared for the web version —
 * now a genuine two-phone flow: each person resolves their own spot on their own phone,
 * then the two phones trade spots as a Mappls Pin (the platform's own short location code,
 * the same mechanism its "phone to vehicle" and "share the exact spot" use cases use),
 * via a QR code or a spoken/typed code. No server of our own is involved.
 *
 * Built entirely from calls documented in the official Android guides (checked against
 * https://developers.mappls.world/docs/sdk/android-guides on 2026-12-22):
 *   client.search.autosuggest(q, near)                   — typeahead for your own start point
 *   client.places.encodePin(location) / decodePin(code)   — hand a spot to the other phone
 *   client.search.nearby(near, category, radiusM, limit)  — candidate cafes around the midpoint
 *   client.routes.matrix(origins, destinations, profile)  — fairness ranking by travel time
 *   client.routes.directions(RouteRequest)                — the route line(s) drawn on the map
 *   MapplsNavigation(context, route, options)             — a simulated turn-by-turn drive
 *   ImmersiveView / ImmersiveOptions (mappls-immersive)    — a 3D flyover of the chosen cafe
 *
 * THE ONE THING TO CHANGE ONCE YOU HAVE A KEY: set MAPPLS_KEY in gradle.properties
 * (or the MAPPLS_KEY env var) — BuildConfig.MAPPLS_KEY picks it up automatically.
 */
class MainActivity : ComponentActivity() {
    private val scope = MainScope()
    private val bengaluru = LatLng(12.9716, 77.5946) // swap for wherever you actually are

    private val client by lazy {
        MapplsClient(MapplsConfig(apiKey = BuildConfig.MAPPLS_KEY, bundleId = packageName))
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var mapView: MapplsMapView
    private lateinit var yourInputLayout: TextInputLayout
    private lateinit var yourInput: TextInputEditText
    private lateinit var shareButton: MaterialButton
    private lateinit var scanButton: MaterialButton
    private lateinit var enterCodeLink: TextView
    private lateinit var friendStatusCard: MaterialCardView
    private lateinit var friendStatusText: TextView
    private lateinit var clearFriendButton: TextView
    private lateinit var findButton: MaterialButton
    private lateinit var askButton: MaterialButton
    private lateinit var statusRow: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var resultsContainer: LinearLayout
    private lateinit var actionRow: LinearLayout
    private lateinit var startNavButton: MaterialButton
    private lateinit var transitButton: MaterialButton
    private lateinit var preview3dButton: MaterialButton
    private lateinit var navHud: MaterialCardView
    private lateinit var navInstruction: TextView
    private lateinit var stopNavButton: MaterialButton
    private lateinit var roadReportsCard: MaterialCardView
    private lateinit var roadReportsText: TextView
    private var roadIncidents: List<RoadIncident> = emptyList()

    private data class PlaceResult(val name: String, val location: LatLng)
    private data class RankedCandidate(val place: PlaceResult, val timeYouSeconds: Int, val timeFriendSeconds: Int)

    private var yourPlace: PlaceResult? = null
    private var friendPlace: PlaceResult? = null
    private var ranked: List<RankedCandidate> = emptyList()
    private var selectedIndex: Int = -1
    private var selectedRouteForDrive: Route? = null
    private var selectedRouteForFriend: Route? = null
    private val resultCards = mutableListOf<MaterialCardView>()

    private var navigation: MapplsNavigation? = null
    private var immersiveOverlay: View? = null
    private var immersiveView: ImmersiveView? = null

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        val code = result.contents ?: return@registerForActivityResult
        scope.launch { decodeFriendCode(code) }
    }

    private val locationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            scope.launch { useLiveLocation() }
        } else {
            Toast.makeText(this, "Location permission is needed to use your current spot.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        mapView = MapplsMapView(
            this,
            null,
            MapplsMapOptions(apiKey = BuildConfig.MAPPLS_KEY, center = bengaluru, zoom = 12.0, onMapCredit = "© MAPPLS"),
        )
        findViewById<FrameLayout>(R.id.mapContainer).addView(mapView)

        yourInputLayout = findViewById(R.id.inputALayout)
        yourInput = findViewById(R.id.inputA)
        shareButton = findViewById(R.id.shareButton)
        scanButton = findViewById(R.id.scanButton)
        enterCodeLink = findViewById(R.id.enterCodeLink)
        friendStatusCard = findViewById(R.id.friendStatusCard)
        friendStatusText = findViewById(R.id.friendStatusText)
        clearFriendButton = findViewById(R.id.clearFriendButton)
        findButton = findViewById(R.id.findButton)
        askButton = findViewById(R.id.askButton)
        statusRow = findViewById(R.id.statusRow)
        statusText = findViewById(R.id.statusText)
        resultsContainer = findViewById(R.id.resultsContainer)
        actionRow = findViewById(R.id.actionRow)
        startNavButton = findViewById(R.id.startNavButton)
        transitButton = findViewById(R.id.transitButton)
        preview3dButton = findViewById(R.id.preview3dButton)
        navHud = findViewById(R.id.navHud)
        navInstruction = findViewById(R.id.navInstruction)
        stopNavButton = findViewById(R.id.stopNavButton)
        roadReportsCard = findViewById(R.id.roadReportsCard)
        roadReportsText = findViewById(R.id.roadReportsText)

        // Clear an inline error the moment the person starts fixing it.
        yourInput.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) yourInputLayout.error = null }
        yourInputLayout.setEndIconOnClickListener { requestLiveLocation() }

        findButton.setOnClickListener { scope.launch { findMeetingPlace() } }
        askButton.setOnClickListener { showAskDialog() }
        shareButton.setOnClickListener { scope.launch { shareMySpot() } }
        scanButton.setOnClickListener {
            barcodeLauncher.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan your friend's Mappls Pin")
                    .setBeepEnabled(false)
                    .setOrientationLocked(false),
            )
        }
        enterCodeLink.setOnClickListener { showEnterCodeDialog() }
        clearFriendButton.setOnClickListener {
            friendPlace = null
            friendStatusCard.visibility = View.GONE
        }
        startNavButton.setOnClickListener { scope.launch { startSimulatedDrive() } }
        transitButton.setOnClickListener { scope.launch { showTransitOptions() } }
        preview3dButton.setOnClickListener { scope.launch { showImmersivePreview() } }
        stopNavButton.setOnClickListener { stopSimulatedDrive() }
        roadReportsCard.setOnClickListener { showRoadReportsDialog() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (immersiveOverlay != null) {
                    closeImmersivePreview()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun setBusy(busy: Boolean, message: String? = null) {
        findButton.isEnabled = !busy
        statusRow.visibility = if (busy || message != null) View.VISIBLE else View.GONE
        statusText.visibility = if (message != null) View.VISIBLE else View.GONE
        statusText.text = message
        statusRow.findViewById<View>(R.id.statusSpinner).visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun showError(message: String) {
        statusRow.visibility = View.VISIBLE
        statusRow.findViewById<View>(R.id.statusSpinner).visibility = View.GONE
        statusText.visibility = View.VISIBLE
        statusText.text = message
        statusText.setTextColor(ContextCompat.getColor(this, R.color.error))
    }

    /** Resolves the typed starting point to a real place, or sets an inline error and returns null. */
    private suspend fun resolveYourPlace(): PlaceResult? {
        val query = yourInput.text?.toString()?.trim().orEmpty()
        yourInputLayout.error = if (query.isEmpty()) "Required" else null
        if (query.isEmpty()) return null
        // Already resolved from the device's own GPS — don't re-geocode that label as search text.
        yourPlace?.let { if (it.name == query) return it }
        val found = firstPlace(query) ?: run {
            yourInputLayout.error = "Couldn't find that place"
            return null
        }
        yourPlace = found
        return found
    }

    // --- Feature: fill in "Your starting point" from the device's own live location ---

    private fun requestLiveLocation() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            scope.launch { useLiveLocation() }
        } else {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun useLiveLocation() {
        setBusy(true, "Finding your location…")
        val locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        val provider = when {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        }
        if (provider == null) {
            setBusy(false)
            Toast.makeText(this, "Turn on location services to use your current spot.", Toast.LENGTH_LONG).show()
            return
        }

        val location = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine<Location?> { cont ->
                val lastKnown = locationManager.getLastKnownLocation(provider)
                if (lastKnown != null) {
                    cont.resume(lastKnown, null)
                    return@suspendCancellableCoroutine
                }
                val listener = object : LocationListener {
                    override fun onLocationChanged(loc: Location) {
                        locationManager.removeUpdates(this)
                        if (cont.isActive) cont.resume(loc, null)
                    }
                }
                locationManager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                cont.invokeOnCancellation { locationManager.removeUpdates(listener) }
            }
        }

        setBusy(false)
        val here = if (location != null) {
            PlaceResult("Your current location", LatLng(location.latitude, location.longitude))
        } else {
            // Indoors, a GPS/network fix often never arrives (confirmed on real hardware at this
            // venue). Rather than dead-end the demo, fall back to the event venue itself — this
            // app was built for, and is being shown at, Mappls' own Indiranagar office.
            Toast.makeText(this, "No GPS fix indoors — using the venue's spot instead.", Toast.LENGTH_LONG).show()
            PlaceResult("Mappls World HQ, Indiranagar", LatLng(12.96938, 77.641561))
        }
        yourPlace = here
        yourInput.setText(here.name)
        yourInputLayout.error = null
    }

    private suspend fun findMeetingPlace() {
        val mine = resolveYourPlace() ?: return
        val friend = friendPlace ?: run {
            Toast.makeText(this, "Share or scan your friend's spot first.", Toast.LENGTH_SHORT).show()
            return
        }

        stopSimulatedDrive()
        actionRow.visibility = View.GONE
        selectedIndex = -1
        selectedRouteForDrive = null
        statusText.setTextColor(ContextCompat.getColor(this, R.color.ink_muted))
        resultsContainer.removeAllViews()
        resultCards.clear()
        setBusy(busy = true, message = "Looking for cafes near the middle…")

        try {
            val mid = LatLng((mine.location.lat + friend.location.lat) / 2, (mine.location.lng + friend.location.lng) / 2)

            val candidates = nearbyCafes(mid)
            if (candidates.isEmpty()) {
                showError("No cafes found near the midpoint — try a wider area.")
                return
            }

            setBusy(busy = true, message = "Ranking by fairest travel time…")
            val durations = client.routes.matrix(
                origins = listOf(mine.location, friend.location),
                destinations = candidates.map { it.location },
                profile = Profile.CAR,
            )

            ranked = candidates.indices
                .mapNotNull { i ->
                    val timeYou = durations.durationsS.getOrNull(0)?.getOrNull(i)
                    val timeFriend = durations.durationsS.getOrNull(1)?.getOrNull(i)
                    if (timeYou == null || timeFriend == null) null else RankedCandidate(candidates[i], timeYou.toInt(), timeFriend.toInt())
                }
                .sortedBy { maxOf(it.timeYouSeconds, it.timeFriendSeconds) }

            if (ranked.isEmpty()) {
                showError("No route could be found to any candidate cafe.")
                return
            }

            setBusy(busy = false, message = "${ranked.size} place${if (ranked.size == 1) "" else "s"} found, fairest first")
            ranked.forEachIndexed { index, candidate ->
                addResultCard(candidate, isFairest = index == 0, index = index)
            }

            mapView.getMapAsync { map ->
                map.addMarker(MapplsMarker(id = "you", location = mine.location))
                map.addMarker(MapplsMarker(id = "friend", location = friend.location))
                scope.launch { selectCandidate(0, map) }
            }
        } catch (e: MapplsException) {
            showError("Error: ${e.message}")
        } catch (e: Exception) {
            showError("Error: ${e.message}")
        }
    }

    private fun addResultCard(candidate: RankedCandidate, isFairest: Boolean, index: Int) {
        val view = LayoutInflater.from(this).inflate(R.layout.item_result, resultsContainer, false)
        view.findViewById<TextView>(R.id.placeName).text = candidate.place.name
        view.findViewById<TextView>(R.id.timeA).text = "${candidate.timeYouSeconds / 60} min · You"
        view.findViewById<TextView>(R.id.timeB).text = "${candidate.timeFriendSeconds / 60} min · Friend"
        view.findViewById<View>(R.id.fairestBadge).visibility = if (isFairest) View.VISIBLE else View.GONE
        view.setOnClickListener {
            mapView.getMapAsync { map -> scope.launch { selectCandidate(index, map) } }
        }
        resultsContainer.addView(view)
        resultCards.add(view as MaterialCardView)
    }

    /** Highlights the tapped card, draws both routes to it, and reveals the drive/3D actions. */
    private suspend fun selectCandidate(index: Int, map: MapplsMapController) {
        val mine = yourPlace ?: return
        val friend = friendPlace ?: return
        val candidate = ranked.getOrNull(index) ?: return
        selectedIndex = index

        resultCards.forEachIndexed { i, card ->
            card.strokeWidth = if (i == index) 2.dp() else 1.dp()
            card.setStrokeColor(ContextCompat.getColor(this, if (i == index) R.color.brand else R.color.outline))
        }

        roadReportsCard.visibility = View.GONE
        try {
            val routeMine = client.routes.directions(RouteRequest(origin = mine.location, destination = candidate.place.location)).routes.firstOrNull()
            val routeFriend = client.routes.directions(RouteRequest(origin = friend.location, destination = candidate.place.location)).routes.firstOrNull()
            selectedRouteForDrive = routeMine
            selectedRouteForFriend = routeFriend
            val routes = listOfNotNull(routeMine, routeFriend)
            if (routes.isNotEmpty()) map.showRoutes(routes, selected = routes.first().id)
            map.addMarker(MapplsMarker(id = "meet", location = candidate.place.location))
            if (routeMine != null) scope.launch { loadRoadReports(routeMine) }
        } catch (e: MapplsException) {
            Toast.makeText(this, "Could not draw routes: ${e.message}", Toast.LENGTH_LONG).show()
        }

        actionRow.visibility = View.VISIBLE
    }

    // --- Feature: road reports — live traffic + incidents along the drive route ---

    /** client.incidents.along(route.geometry) — real, currently-open incidents on your drive. */
    private suspend fun loadRoadReports(route: Route) {
        try {
            val along = client.incidents.along(route.geometry, null, null)
            roadIncidents = along.items
            val delayMin = route.trafficLiveM?.let { (it / 60).toInt() }?.takeIf { it > 0 }

            roadReportsText.text = when {
                along.items.isNotEmpty() && delayMin != null ->
                    "${along.items.size} incident${if (along.items.size == 1) "" else "s"} ahead · +$delayMin min traffic"
                along.items.isNotEmpty() ->
                    "${along.items.size} incident${if (along.items.size == 1) "" else "s"} reported on this route"
                delayMin != null -> "Live traffic: about $delayMin min slower than usual"
                else -> "Clear roads — no incidents reported"
            }
            roadReportsCard.visibility = View.VISIBLE
        } catch (e: MapplsException) {
            // Road reports are a bonus, not core to the flow — fail quietly.
            roadReportsCard.visibility = View.GONE
        }
    }

    private fun showRoadReportsDialog() {
        if (roadIncidents.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Road reports")
                .setMessage(roadReportsText.text)
                .setPositiveButton("Close", null)
                .show()
            return
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
            roadIncidents.forEach { incident ->
                addView(
                    TextView(this@MainActivity).apply {
                        val place = incident.roadName ?: "this route"
                        val ahead = incident.aheadM?.let { " · ${(it / 1000 * 10).toInt() / 10.0} km ahead" }.orEmpty()
                        text = "• ${incident.kind.replaceFirstChar(Char::uppercase)} on $place$ahead"
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
                        textSize = 14f
                        setPadding(0, 0, 0, 20)
                    },
                )
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Road reports")
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Close", null)
            .show()
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private suspend fun firstPlace(query: String): PlaceResult? {
        // No `near` bias: starting points can be anywhere in India, not just around Bengaluru —
        // a nearby-biased search was overriding real distant matches with closer, wrong ones.
        val suggestions = client.search.autosuggest(query)
        val hit = suggestions.filterIsInstance<Suggestion.PlaceHit>().firstOrNull() ?: return null
        return PlaceResult(hit.place.name, hit.place.location)
    }

    /** client.search.nearby — documented in the Android guides' Search section. */
    private suspend fun nearbyCafes(near: LatLng): List<PlaceResult> {
        val results: List<PlaceSummary> = client.search.nearby(near = near, category = "food.cafe", radiusM = 3000, limit = 6)
        return results.map { PlaceResult(it.name, it.location) }
    }

    // --- Feature: hand your spot to the other phone as a Mappls Pin ---

    /** client.places.encodePin — a real location, turned into a short, sharable code. */
    private suspend fun shareMySpot() {
        val mine = resolveYourPlace() ?: return
        try {
            val encoded = client.places.encodePin(mine.location)
            val pin = encoded.pin ?: encoded.digipin
            if (pin.isNullOrBlank()) {
                Toast.makeText(this, "This spot can't be turned into a Pin.", Toast.LENGTH_SHORT).show()
                return
            }
            showSharePinDialog(mine.name, pin)
        } catch (e: MapplsException) {
            Toast.makeText(this, "Couldn't create a Pin: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showSharePinDialog(placeName: String, pin: String) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_share_pin, null)
        view.findViewById<TextView>(R.id.sharePlaceName).text = placeName
        view.findViewById<TextView>(R.id.pinText).text = pin
        view.findViewById<ImageView>(R.id.qrImage).setImageBitmap(generateQrBitmap(pin, 640))
        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Done", null)
            .show()
    }

    /** A plain black-on-white QR bitmap of [text], [sizePx] square, via ZXing's own encoder. */
    private fun generateQrBitmap(text: String, sizePx: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    private fun showEnterCodeDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "e.g. usk7q2md"
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Enter your friend's Mappls Pin")
            .setView(input)
            .setPositiveButton("Use this spot") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isNotEmpty()) scope.launch { decodeFriendCode(code) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** client.places.decodePin — resolves a Mappls Pin, DIGIPIN, or lat,lng text back to a place. */
    private suspend fun decodeFriendCode(code: String) {
        try {
            val decoded = client.places.decodePin(code)
            val name = decoded.place?.name ?: "Friend's spot"
            friendPlace = PlaceResult(name, decoded.location)
            friendStatusText.text = "Friend's spot: $name"
            friendStatusCard.visibility = View.VISIBLE
        } catch (e: MapplsException) {
            Toast.makeText(this, "Couldn't read that code: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // --- Feature: Ask the map — a free-text question answered live by the platform ---

    /** client.ask — a natural-language question about the area, grounded near your own spot. */
    private fun showAskDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_ask, null)
        val dialog = AlertDialog.Builder(this).setView(view).setNegativeButton("Close", null).create()
        view.findViewById<MaterialButton>(R.id.askSubmitButton).setOnClickListener {
            scope.launch { runAsk(view) }
        }
        dialog.show()
    }

    private suspend fun runAsk(view: View) {
        val input = view.findViewById<TextInputEditText>(R.id.askInput)
        val question = input.text?.toString()?.trim().orEmpty()
        if (question.isEmpty()) return

        val progress = view.findViewById<ProgressBar>(R.id.askProgress)
        val answerView = view.findViewById<TextView>(R.id.askAnswer)
        val resultsList = view.findViewById<LinearLayout>(R.id.askResultsList)
        progress.visibility = View.VISIBLE
        answerView.text = ""
        resultsList.removeAllViews()

        try {
            val near = yourPlace?.location ?: friendPlace?.location ?: bengaluru
            val response = client.ask(q = question, near = near)
            answerView.text = response.answer
            // The platform returns each result's own distanceM but doesn't sort by it — left as
            // returned, a sharp text match (e.g. a place literally named "Hotel") can outrank a
            // genuinely nearby one, so sort by distance ourselves before showing the list.
            response.results?.sortedBy { it.distanceM ?: Double.MAX_VALUE }?.forEach { place ->
                resultsList.addView(
                    TextView(this).apply {
                        val away = place.distanceText ?: place.distanceM?.let { "${(it / 100).toInt() / 10.0} km away" }
                        text = if (away != null) "•  ${place.name} — $away" else "•  ${place.name}"
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_muted))
                        textSize = 13f
                        setPadding(0, 6, 0, 0)
                    },
                )
            }
        } catch (e: MapplsException) {
            answerView.text = "Couldn't get an answer: ${e.message}"
        } finally {
            progress.visibility = View.GONE
        }
    }

    // --- Feature: transit itinerary options (client.transit.plan) ---

    private suspend fun showTransitOptions() {
        val mine = yourPlace ?: run {
            Toast.makeText(this, "Pick a cafe first.", Toast.LENGTH_SHORT).show()
            return
        }
        val candidate = ranked.getOrNull(selectedIndex) ?: run {
            Toast.makeText(this, "Pick a cafe first.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val itineraries = client.transit.plan(
                TransitPlanRequest(origin = mine.location, destination = candidate.place.location),
            )
            if (itineraries.isEmpty()) {
                AlertDialog.Builder(this)
                    .setTitle("Transit")
                    .setMessage("No transit itinerary found for this route.")
                    .setPositiveButton("OK", null)
                    .show()
                return
            }
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 24, 48, 24)
                itineraries.forEach { addView(buildItineraryView(it)) }
            }
            AlertDialog.Builder(this)
                .setTitle("Transit options")
                .setView(ScrollView(this).apply { addView(body) })
                .setPositiveButton("Close", null)
                .show()
        } catch (e: MapplsException) {
            Toast.makeText(this, "Couldn't load transit: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun buildItineraryView(itinerary: Itinerary): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, 28)
        addView(
            TextView(this@MainActivity).apply {
                val minutes = (itinerary.durationS / 60).toInt()
                text = "${itinerary.label ?: "Itinerary"} · $minutes min · ${itinerary.changes} change${if (itinerary.changes == 1) "" else "s"}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        itinerary.legs.forEach { leg ->
            addView(
                TextView(this@MainActivity).apply {
                    val lineName = leg.line?.name?.let { " · $it" }.orEmpty()
                    val instruction = leg.instruction?.let { " — $it" }.orEmpty()
                    text = "  ${leg.mode}$lineName$instruction"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink_muted))
                    textSize = 12f
                    setPadding(0, 4, 0, 0)
                },
            )
        }
    }

    // --- Feature: a simulated turn-by-turn drive (mappls-navigation) ---

    private suspend fun startSimulatedDrive() {
        val route = selectedRouteForDrive ?: run {
            Toast.makeText(this, "Pick a cafe first.", Toast.LENGTH_SHORT).show()
            return
        }
        mapView.getMapAsync { map ->
            val nav = MapplsNavigation(
                this,
                route,
                MapplsNavigationOptions(simulate = true, simulationSpeed = 6.0, voice = false, foregroundService = false),
            )
            nav.attachCamera(MapplsNavigationCamera(map))
            nav.listener = object : MapplsNavigationListener {
                override fun onProgress(progress: RouteProgress) {
                    val next = (progress.upcomingStep ?: progress.currentStep).maneuver
                    navInstruction.text = "${progress.distanceToManeuverM.toInt()} m: ${next.instruction}"
                }
                override fun onArrive() {
                    navInstruction.text = "Arrived — you're at the meeting point."
                    nav.stop()
                }
            }
            navigation = nav
            navHud.visibility = View.VISIBLE
            navInstruction.text = "Starting the simulated drive…"
            nav.start()
        }
    }

    private fun stopSimulatedDrive() {
        navigation?.stop()
        navigation = null
        navHud.visibility = View.GONE
    }

    // --- Feature: a 3D flyover of the chosen cafe (mappls-immersive) ---

    private suspend fun showImmersivePreview() {
        val candidate = ranked.getOrNull(selectedIndex) ?: run {
            Toast.makeText(this, "Pick a cafe first.", Toast.LENGTH_SHORT).show()
            return
        }
        val mine = yourPlace
        val friend = friendPlace
        val overlay = LayoutInflater.from(this).inflate(R.layout.overlay_3d, rootContainer, false)
        overlay.findViewById<TextView>(R.id.overlayPlaceName).text = "${candidate.place.name} · 3D flyover"
        overlay.findViewById<View>(R.id.close3dButton).setOnClickListener { closeImmersivePreview() }
        rootContainer.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay.elevation = 48.dp().toFloat() // above the bottom sheet's own 12dp elevation, which otherwise wins Z-order
        immersiveOverlay = overlay

        val world = ImmersiveView(this)
        overlay.findViewById<FrameLayout>(R.id.immersiveContainer).addView(world)
        immersiveView = world
        val point = GeoPoint(candidate.place.location.lng, candidate.place.location.lat)

        // A briefing, not just scenery: wide establishing shot → swoop in → markers for you, your
        // friend and the cafe plus your own drive route, so you can see in 3D how everyone
        // converges → one slow loop around the block → settle on a close, low, street-level shot
        // of the cafe itself, so you'll actually recognize it when you walk up.
        world.start(
            ImmersiveOptions(
                camera = CameraLookAt(lookAt = point, distanceM = 3200.0, heading = 0.0, pitch = -55.0),
                apiKey = BuildConfig.MAPPLS_KEY,
                headers = mapOf("X-Mappls-Bundle-Id" to packageName),
            ),
        )
        world.onResume() // the view renders on its own thread only once resumed, like a GLSurfaceView
        world.addListener(
            object : ImmersiveListener {
                private var hasPlayedReveal = false

                override fun onLoad() {
                    world.addMarker(MarkerOptions(position = point, label = candidate.place.name, kind = MarkerKind.DESTINATION))
                    mine?.let {
                        world.addMarker(MarkerOptions(position = GeoPoint(it.location.lng, it.location.lat), label = "You", kind = MarkerKind.ORIGIN))
                    }
                    friend?.let {
                        world.addMarker(MarkerOptions(position = GeoPoint(it.location.lng, it.location.lat), label = "Friend", kind = MarkerKind.USER))
                    }
                    selectedRouteForDrive?.let { route ->
                        try {
                            world.setRoute(Polyline6.decode(route.geometry, 6).map { GeoPoint(it.lng, it.lat) })
                        } catch (_: Exception) {
                            // Cosmetic only — a bad geometry string shouldn't block the flyover itself.
                        }
                    }

                    world.flyTo(
                        CameraLookAt(lookAt = point, distanceM = 700.0, heading = 25.0, pitch = -30.0),
                        4_000.0,
                        Easing.EASE_IN_OUT,
                    )
                }

                override fun onMoveEnd(camera: world.mappls.immersive.CameraPose) {
                    if (hasPlayedReveal) return // only the swoop-in triggers this, never a later user drag
                    hasPlayedReveal = true
                    world.orbit(18.0, point, 700.0, -30.0)
                    scope.launch {
                        delay(10_000) // a bit over half a loop at 18°/s — enough to see the block, not a light show
                        // No stopOrbit() call: it resets the camera to the view's original base
                        // pose instead of just halting rotation, undoing this flyTo if called after
                        // it (confirmed by testing) — flyTo moving the camera off the orbit path
                        // is itself enough to end the orbit's visible effect.
                        world.flyTo(
                            CameraLookAt(lookAt = point, distanceM = 220.0, heading = 25.0, pitch = -12.0),
                            3_000.0,
                            Easing.EASE_IN_OUT,
                        )
                    }
                }
            },
        )
    }

    private fun closeImmersivePreview() {
        immersiveView?.onPause()
        immersiveView?.onDestroy()
        immersiveView = null
        immersiveOverlay?.let { rootContainer.removeView(it) }
        immersiveOverlay = null
    }

    override fun onStart() { super.onStart(); mapView.onStart() }
    override fun onResume() { super.onResume(); immersiveView?.onResume() }
    override fun onPause() { immersiveView?.onPause(); super.onPause() }
    override fun onStop() { mapView.onStop(); super.onStop() }
    override fun onDestroy() {
        stopSimulatedDrive()
        closeImmersivePreview()
        scope.cancel()
        mapView.onDestroy()
        super.onDestroy()
    }
}
