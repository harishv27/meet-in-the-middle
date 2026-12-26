package world.mappls.sample

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import world.mappls.maps.MapplsMapController
import world.mappls.maps.MapplsMapOptions
import world.mappls.maps.MapplsMapView
import world.mappls.maps.MapplsMarker
import world.mappls.maps.MapplsMarkerKind
import world.mappls.maps.MapplsPadding
import world.mappls.navigation.MapplsNavigation
import world.mappls.navigation.MapplsNavigationCamera
import world.mappls.navigation.MapplsNavigationListener
import world.mappls.navigation.MapplsNavigationOptions
import world.mappls.navigation.RouteProgress
import world.mappls.sdk.BBox
import world.mappls.sdk.Itinerary
import world.mappls.sdk.LatLng
import world.mappls.sdk.PlaceSummary
import world.mappls.sdk.TransitPlanRequest
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.coroutines.resume

/**
 * The planner: your spot, your friend's spot, and the places between them ranked by how fair the
 * trip is. All state is in [PlannerViewModel]; this class only draws it. 3D is [WorldActivity].
 */
class MainActivity : AppCompatActivity() {
    private val model: PlannerViewModel by viewModels()
    private val client get() = (application as MeetApp).client
    private val bengaluru = LatLng(12.9716, 77.5946)

    private lateinit var mapView: MapplsMapView
    private lateinit var sheet: NestedScrollView
    private lateinit var sheetBehavior: BottomSheetBehavior<NestedScrollView>
    private lateinit var yourInputLayout: TextInputLayout
    private lateinit var yourInput: MaterialAutoCompleteTextView
    private lateinit var results: LinearLayout
    private lateinit var navHud: View
    private lateinit var navInstruction: TextView

    private var map: MapplsMapController? = null
    private var navigation: MapplsNavigation? = null
    private var dialog: AlertDialog? = null
    private var suggesting: Job? = null
    private var settingText = false
    private var topInset = 0
    private var bottomInset = 0

    // What is on screen already, so that a change of one thing does not redraw the rest.
    private var shownCandidates: List<Candidate> = emptyList()
    private var shownOnMap: Any? = null

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { addFriend(it, scannedFor) }
        scannedFor = ""
    }

    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted.values.any { it }) useLiveLocation() else toast("Allow location to use your current spot, or type a place.")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mapView = MapplsMapView(
            this, null,
            MapplsMapOptions(apiKey = BuildConfig.MAPPLS_KEY, center = bengaluru, zoom = 11.0, onMapCredit = CREDIT),
        )
        findViewById<FrameLayout>(R.id.mapContainer).addView(mapView)
        yourInputLayout = findViewById(R.id.inputALayout)
        yourInput = findViewById(R.id.inputA)
        results = findViewById(R.id.resultsContainer)
        navHud = findViewById(R.id.navHud)
        navInstruction = findViewById(R.id.navInstruction)

        setUpSheet()
        setUpYourInput()
        setUpKinds()

        findViewById<View>(R.id.findButton).setOnClickListener { find() }
        findViewById<View>(R.id.askButton).setOnClickListener { showAsk() }
        findViewById<View>(R.id.shareButton).setOnClickListener { shareMySpot() }
        findViewById<View>(R.id.scanButton).setOnClickListener { scan() }
        findViewById<View>(R.id.enterCodeLink).setOnClickListener { showEnterFriend() }
        findViewById<View>(R.id.addAnotherLink).setOnClickListener { showEnterFriend() }
        findViewById<View>(R.id.timeButton).setOnClickListener { pickTime() }
        findViewById<View>(R.id.clearTimeButton).setOnClickListener { model.setMeetAt(null) }
        (supportFragmentManager.findFragmentByTag(TIME) as? MaterialTimePicker)?.let(::listen)
        findViewById<View>(R.id.stopNavButton).setOnClickListener { stopDrive() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (navigation != null) {
                    stopDrive()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        mapView.getMapAsync { ready ->
            if (isDestroyed) return@getMapAsync
            map = ready
            drawMap(model.state.value)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { model.state.collect(::render) }
        }
    }

    // --- Layout ---

    private fun setUpSheet() {
        val root = findViewById<View>(R.id.rootContainer)
        sheet = findViewById(R.id.sheet)
        sheetBehavior = BottomSheetBehavior.from(sheet)
        sheetBehavior.isFitToContents = false
        sheetBehavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) = placeMapCredit()
            override fun onSlide(bottomSheet: View, slideOffset: Float) = placeMapCredit()
        })
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            topInset = bars.top
            bottomInset = maxOf(bars.bottom, ime.bottom)
            for (id in listOf(R.id.header, R.id.navHud)) {
                findViewById<View>(id).updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    topMargin = bars.top + 12.dp()
                    leftMargin = bars.left + 24.dp()
                    rightMargin = bars.right + 24.dp()
                }
            }
            sheet.updatePadding(bottom = bottomInset)
            sizeSheet()
            insets
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) root.post { sizeSheet() }
        }
    }

    /** The map always keeps a strip with the header and the Mappls mark, in every size and rotation. */
    private fun sizeSheet() {
        val height = findViewById<View>(R.id.rootContainer).height
        if (height == 0) return
        sheetBehavior.expandedOffset = (topInset + 108.dp()).coerceAtMost(height * 2 / 3)
        sheetBehavior.halfExpandedRatio = 0.55f
        sheetBehavior.peekHeight = (height * 0.3f).toInt().coerceAtLeast(96.dp() + bottomInset)
        if (sheetBehavior.state == BottomSheetBehavior.STATE_COLLAPSED && !sheetMoved) {
            sheetBehavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
        }
        sheetMoved = true
        sheet.post { placeMapCredit() }
    }

    private var sheetMoved = false

    private fun coveredBySheet(): Int = (findViewById<View>(R.id.rootContainer).height - sheet.top).coerceAtLeast(0)

    /** The mark has to stay in sight, so it rides on top of the sheet. */
    private fun placeMapCredit() {
        if (!isDestroyed) mapView.setCredit(CREDIT, bottomInsetPx = coveredBySheet(), dark = map?.isDark == true)
    }

    private fun setUpKinds() {
        val group = findViewById<ChipGroup>(R.id.kindChips)
        PlaceKind.entries.forEach { kind ->
            val chip = layoutInflater.inflate(R.layout.chip_choice, group, false) as Chip
            chip.id = View.generateViewId()
            chip.text = kind.label
            chip.isChecked = kind == model.state.value.kind
            chip.setOnClickListener { model.setKind(kind) }
            group.addView(chip)
        }
    }

    // --- Your spot ---

    private fun setUpYourInput() {
        val adapter = PlaceAdapter()
        yourInput.setAdapter(adapter)
        yourInput.setOnItemClickListener { _, _, position, _ ->
            suggesting?.cancel()
            model.setYou(adapter.places[position].toSpot())
            hideKeyboard()
        }
        yourInput.doAfterTextChanged { text ->
            val query = text?.toString()?.trim().orEmpty()
            // Android puts the text back after a rotation, which is not the person changing it.
            if (settingText || query == model.state.value.you?.name) return@doAfterTextChanged
            yourInputLayout.error = null
            model.setYou(null)
            suggesting?.cancel()
            if (query.length < 3) return@doAfterTextChanged
            suggesting = lifecycleScope.launch {
                delay(300)
                // Typing goes on without suggestions when there is no network; Find says what is wrong.
                attempt { model.suggest(query) }.onSuccess {
                    adapter.show(it)
                    if (it.isNotEmpty() && yourInput.hasFocus()) yourInput.showDropDown()
                }
            }
        }
        // The keyboard would cover the field in a half-open sheet.
        yourInput.setOnFocusChangeListener { _, focused ->
            if (focused) sheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        yourInput.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) hideKeyboard()
            false
        }
        yourInputLayout.errorIconDrawable = null // it would take the place of the location button
        yourInputLayout.setEndIconOnClickListener { requestLiveLocation() }
    }

    private inner class PlaceAdapter : ArrayAdapter<String>(this, R.layout.item_suggestion, R.id.suggestionName) {
        var places: List<PlaceSummary> = emptyList()
            private set

        fun show(found: List<PlaceSummary>) {
            places = found
            notifyDataSetChanged()
        }

        override fun getCount() = places.size
        override fun getItem(position: Int) = places.getOrNull(position)?.name
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getView(position, convertView, parent).apply {
                val where = places.getOrNull(position)?.whereabouts().orEmpty()
                findViewById<TextView>(R.id.suggestionWhere).apply { text = where; isVisible = where.isNotEmpty() }
            }

        // The platform has matched already; filtering again by prefix would drop good answers.
        override fun getFilter() = object : Filter() {
            override fun performFiltering(constraint: CharSequence?) = FilterResults()
            override fun publishResults(constraint: CharSequence?, results: FilterResults?) = Unit
        }
    }

    /** Your spot as picked, or else what the text resolves to. Null: the field says what is wrong. */
    private suspend fun yourSpot(): Spot? {
        model.state.value.you?.let { return it }
        val text = yourInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            yourInputLayout.error = "Add where you're starting from"
            return null
        }
        suggesting?.cancel()
        yourInput.dismissDropDown()
        val found = attempt { model.resolve(text) }.getOrElse {
            yourInputLayout.error = it.friendly()
            return null
        }
        if (found == null) yourInputLayout.error = "Couldn't find that place" else model.setYou(found)
        return found
    }

    private fun requestLiveLocation() {
        locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun useLiveLocation() {
        lifecycleScope.launch {
            yourInputLayout.helperText = "Finding you…"
            val here = attempt { currentLocation() }.getOrNull()
            yourInputLayout.helperText = null
            if (here == null) {
                yourInputLayout.error = "Couldn't get your location. Type a place instead."
            } else {
                yourInputLayout.error = null
                model.setYou(Spot("My location", LatLng(here.latitude, here.longitude)))
            }
        }
    }

    /** The first fix from any provider, or a known one that is under two minutes old. */
    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(): Location? {
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val providers = manager.getProviders(true).filter { it != LocationManager.PASSIVE_PROVIDER }
        fun ageMs(l: Location) = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
        providers.mapNotNull { p -> runCatching { manager.getLastKnownLocation(p) }.getOrNull() }
            .filter { ageMs(it) < 120_000 }.minByOrNull { it.accuracy }?.let { return it }
        return withTimeoutOrNull(12_000) {
            suspendCancellableCoroutine { waiting ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        manager.removeUpdates(this)
                        if (waiting.isActive) waiting.resume(location)
                    }

                    // Abstract before Android 11: leaving these out crashes there.
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit

                    @Deprecated("Called by Android 9 and older")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                }
                waiting.invokeOnCancellation { manager.removeUpdates(listener) }
                val asked = providers.count { p ->
                    runCatching { manager.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper()) }.isSuccess
                }
                if (asked == 0 && waiting.isActive) waiting.resume(null)
            }
        }
    }

    // --- Your friend's spot ---

    private fun shareMySpot() {
        lifecycleScope.launch {
            val mine = yourSpot() ?: return@launch
            attempt { model.pinFor(mine) }
                .onSuccess { pin -> if (pin == null) toast("This spot can't be turned into a Mappls Pin.") else showPin(mine.name, pin) }
                .onFailure { toast(it.friendly()) }
        }
    }

    private fun showPin(placeName: String, pin: String) {
        val view = layoutInflater.inflate(R.layout.dialog_share_pin, null)
        view.findViewById<TextView>(R.id.sharePlaceName).text = placeName
        view.findViewById<TextView>(R.id.pinText).text = pin
        view.findViewById<ImageView>(R.id.qrImage).setImageBitmap(qr(pin))
        show(
            MaterialAlertDialogBuilder(this).setView(view).setPositiveButton("Done", null)
                .setNeutralButton("Send") { _, _ ->
                    val message = "I'm starting from $placeName. My Mappls Pin is $pin. Enter it in Meet in the Middle."
                    startActivity(
                        Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message), "Send your spot"),
                    )
                },
        )
    }

    private fun qr(text: String): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
        val scale = (640 / matrix.width).coerceAtLeast(1)
        val size = matrix.width * scale
        val pixels = IntArray(size * size) { if (matrix[it % size / scale, it / size / scale]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
    }

    private fun scan() = scanner.launch(
        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Scan your friend's Mappls Pin")
            .setBeepEnabled(false).setOrientationLocked(false),
    )

    private fun showEnterFriend() {
        hideKeyboard() // or it comes back with the dialog gone, over the Find button
        val view = layoutInflater.inflate(R.layout.dialog_friend, null)
        val input = view.findViewById<TextInputEditText>(R.id.friendInput)
        val name = view.findViewById<TextInputEditText>(R.id.friendName)
        show(
            MaterialAlertDialogBuilder(this).setTitle("Where's your friend?").setView(view)
                .setPositiveButton("Use this spot") { _, _ -> addFriend(input.text?.toString().orEmpty(), name.text?.toString().orEmpty()) }
                .setNeutralButton("Scan") { _, _ -> scannedFor = name.text?.toString().orEmpty(); scan() }
                .setNegativeButton("Cancel", null),
        )
    }

    /** Whose code is being scanned, when a name was typed first. */
    private var scannedFor = ""

    private fun addFriend(codeOrName: String, name: String) {
        val text = codeOrName.trim()
        if (text.isEmpty()) return
        lifecycleScope.launch {
            attempt { model.resolve(text) }
                .onSuccess { if (it == null) toast("Couldn't find \"${text.take(40)}\".") else if (!model.addFriend(name, it)) toast("That's everyone: up to $MAX_FRIENDS friends fit.") }
                .onFailure { toast(it.friendly()) }
        }
    }

    private fun removeFriend(friend: Person) {
        val before = model.state.value.friends
        model.setFriends(before - friend)
        Snackbar.make(findViewById(R.id.rootContainer), "${friend.name} removed", Snackbar.LENGTH_LONG)
            .setAction("Undo") { model.setFriends(before) }
            .apply { view.elevation = findViewById<View>(R.id.sheet).elevation + 8 } // or the sheet covers it
            .show()
    }

    private fun renderFriends(friends: List<Person>) {
        if (friends == shownFriends) return
        shownFriends = friends
        val list = findViewById<LinearLayout>(R.id.friendsList)
        list.removeAllViews()
        friends.forEachIndexed { i, friend ->
            val row = layoutInflater.inflate(R.layout.item_friend, list, false)
            row.findViewById<ImageView>(R.id.friendIcon).imageTintList = ColorStateList.valueOf(colourOf(i + 1))
            row.findViewById<TextView>(R.id.friendStatusText).text = "${friend.name}: ${friend.spot.name}"
            row.findViewById<View>(R.id.removeFriendButton).apply {
                contentDescription = "Remove ${friend.name}"
                setOnClickListener { removeFriend(friend) }
            }
            list.addView(row)
        }
        val none = friends.isEmpty()
        findViewById<View>(R.id.addFriendRow).isVisible = none
        findViewById<View>(R.id.enterCodeLink).isVisible = none
        findViewById<View>(R.id.addAnotherLink).isVisible = !none && friends.size < MAX_FRIENDS
    }

    private var shownFriends: List<Person>? = null

    // --- When ---

    private fun pickTime() {
        val start = model.state.value.meetAt?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) } ?: ZonedDateTime.now().plusHours(2).withMinute(0)
        val picker = MaterialTimePicker.Builder().setTitleText("When do you want to meet?")
            .setTimeFormat(if (clock24) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H)
            .setHour(start.hour).setMinute(start.minute).build()
        listen(picker)
        picker.show(supportFragmentManager, TIME)
    }

    /** The next time the clock shows it: later today, or tomorrow. */
    private fun listen(picker: MaterialTimePicker) = picker.addOnPositiveButtonClickListener {
        val now = ZonedDateTime.now()
        val today = now.withHour(picker.hour).withMinute(picker.minute).withSecond(0).withNano(0)
        model.setMeetAt((if (today.isAfter(now)) today else today.plusDays(1)).toInstant().toEpochMilli())
    }

    // --- Results ---

    private fun find() {
        hideKeyboard()
        lifecycleScope.launch {
            yourSpot() ?: return@launch
            if (model.state.value.friends.isEmpty()) {
                showEnterFriend()
                return@launch
            }
            stopDrive()
            model.find()
        }
    }

    private fun render(state: PlannerState) {
        val name = state.you?.name
        if (name != null && yourInput.text?.toString() != name) {
            settingText = true
            yourInput.setText(name, false)
            yourInput.setSelection(yourInput.text.length)
            settingText = false
        }

        renderFriends(state.friends)
        findViewById<TextView>(R.id.timeButton).text = state.meetAt?.let { "Meet ${dayAndTime(it)}" } ?: "Meet as soon as possible"
        findViewById<View>(R.id.clearTimeButton).isVisible = state.meetAt != null

        val find = findViewById<MaterialButton>(R.id.findButton)
        find.isEnabled = state.busy == null
        find.isVisible = state.candidates.isEmpty()

        findViewById<View>(R.id.statusSpinner).isVisible = state.busy != null
        findViewById<TextView>(R.id.statusText).apply {
            text = state.busy ?: state.error ?: state.candidates.size.takeIf { it > 0 }?.let { "$it found, fairest first" }
            setTextColor(getColor(if (state.busy == null && state.error != null) R.color.error else R.color.ink_muted))
        }
        findViewById<View>(R.id.statusRow).isVisible = state.busy != null || state.error != null || state.candidates.isNotEmpty()

        renderCards(state)
        drawMap(state)
    }

    private fun renderCards(state: PlannerState) {
        if (state.candidates !== shownCandidates) {
            shownCandidates = state.candidates
            results.removeAllViews()
            state.candidates.forEachIndexed { index, candidate -> results.addView(card(index, candidate)) }
            if (state.candidates.isNotEmpty()) {
                sheetBehavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
                val status = findViewById<View>(R.id.statusRow)
                sheet.post { sheet.smoothScrollTo(0, status.top) }
            }
        }
        for (i in 0 until results.childCount) {
            val card = results.getChildAt(i) as MaterialCardView
            val chosen = i == state.selected
            card.strokeWidth = if (chosen) 2.dp() else 1.dp()
            card.setStrokeColor(ColorStateList.valueOf(getColor(if (chosen) R.color.brand else R.color.outline)))
            card.findViewById<View>(R.id.chosenDetails).isVisible = chosen
            card.findViewById<View>(R.id.startNavButton).isEnabled = state.legs.isNotEmpty()
            card.findViewById<TextView>(R.id.roadReportsText).apply {
                text = state.roads?.summary
                isVisible = chosen && state.roads != null
            }
        }
    }

    private fun card(index: Int, candidate: Candidate): View {
        val card = layoutInflater.inflate(R.layout.item_result, results, false)
        card.findViewById<TextView>(R.id.placeName).text = candidate.spot.name
        card.findViewById<TextView>(R.id.gap).text = gapLine(candidate)
        card.findViewById<TextView>(R.id.advice).text = advice(candidate, model.state.value.names, model.state.value.meetAt)
        card.findViewById<View>(R.id.fairestBadge).isVisible = index == 0
        // Each bar is that person's share of the longest trip in the list.
        val longest = shownCandidates.maxOf { it.worstS }.coerceAtLeast(1)
        val rows = card.findViewById<LinearLayout>(R.id.times)
        model.state.value.names.zip(candidate.times).forEachIndexed { i, (name, seconds) ->
            val row = layoutInflater.inflate(R.layout.item_time, rows, false)
            row.findViewById<TextView>(R.id.time).text = "$name ${duration(seconds)}"
            row.findViewById<LinearProgressIndicator>(R.id.bar).apply { setIndicatorColor(colourOf(i)); progress = seconds * 100 / longest }
            rows.addView(row)
        }
        card.setOnClickListener { stopDrive(); model.select(index) }
        card.findViewById<View>(R.id.preview3dButton).setOnClickListener { openWorld() }
        card.findViewById<View>(R.id.startNavButton).setOnClickListener { startDrive() }
        card.findViewById<View>(R.id.transitButton).setOnClickListener { showTransit() }
        card.findViewById<View>(R.id.roadReportsText).setOnClickListener { showRoadReports() }
        return card
    }

    private fun drawMap(state: PlannerState) {
        val map = map ?: return
        if (navigation != null) return
        val now = listOf(state.you, state.friends, state.chosen, state.legs)
        if (now == shownOnMap) return
        shownOnMap = now

        map.clearMarkers()
        state.you?.let { map.addMarker(MapplsMarker(id = "you", location = it.location, label = "Y", colour = "#4F7CFF")) }
        state.friends.forEachIndexed { i, friend ->
            map.addMarker(MapplsMarker(id = "friend:$i", location = friend.spot.location, label = friend.name.take(1).uppercase(), colour = "#%06X".format(PEOPLE[i + 1])))
        }
        state.chosen?.let {
            map.addMarker(MapplsMarker(id = "meet", location = it.spot.location, kind = MapplsMarkerKind.DESTINATION))
        }
        val legs = state.legs
        if (legs.isEmpty()) map.clearRoutes() else map.showRoutes(legs.map { it.route }, selected = legs.first().route.id)

        val seen = listOfNotNull(state.you?.location, state.chosen?.spot?.location) + state.friends.map { it.spot.location } + legs.flatMap { it.track.points }
        if (seen.isEmpty()) return
        sheet.post { if (!isDestroyed) show(map, seen) }
    }

    private fun show(map: MapplsMapController, points: List<LatLng>) {
        val pad = 0.004 // about 400 m, so that a single spot does not fill the screen with one roof
        val box = BBox(
            points.minOf { it.lng } - pad, points.minOf { it.lat } - pad,
            points.maxOf { it.lng } + pad, points.maxOf { it.lat } + pad,
        )
        val height = findViewById<View>(R.id.rootContainer).height
        val covered = minOf((height * 0.55f).toInt(), coveredBySheet())
        map.fitBounds(box, MapplsPadding(48.dp(), topInset + 84.dp(), 48.dp(), covered + 44.dp()))
    }

    private fun openWorld() {
        stopDrive()
        if (!WorldActivity.isSupported(this)) {
            toast("This phone's graphics can't show the 3D world.")
        } else if (model.openTrip()) {
            startActivity(Intent(this, WorldActivity::class.java))
        }
    }

    private fun showRoadReports() {
        val report = model.state.value.roads ?: return
        if (report.incidents.isEmpty()) return
        showList("Road reports", report.incidents.map { incident ->
            val ahead = incident.alongM?.let { "${distance(it)} into your drive" }
            Triple(incident.kind.replace('_', ' ').replaceFirstChar(Char::uppercase), listOfNotNull(incident.roadName, ahead).joinToString(" · "), emptyList())
        })
    }

    private fun showTransit() {
        val now = model.state.value
        val you = now.you ?: return
        val chosen = now.chosen ?: return
        lifecycleScope.launch {
            attempt { client.transit.plan(TransitPlanRequest(origin = you.location, destination = chosen.spot.location, departAt = now.meetAt?.let { isoTime(leaveAt(it, chosen.times.first())) })) }
                .onSuccess { plans ->
                    if (plans.isEmpty()) toast("No public transport found for this trip.") else showList("Public transport", plans.map(::describe))
                }
                .onFailure { toast(it.friendly()) }
        }
    }

    private fun describe(plan: Itinerary): Triple<String, String, List<String>> = Triple(
        duration(plan.durationS.toInt()),
        listOfNotNull(plan.label, if (plan.changes == 0) "no changes" else "${plan.changes} change${if (plan.changes == 1) "" else "s"}").joinToString(" · "),
        plan.legs.map { leg ->
            val mode = leg.mode.toString().lowercase().replaceFirstChar(Char::uppercase)
            leg.instruction ?: listOfNotNull(mode, leg.line?.name).joinToString(" · ")
        },
    )

    private fun showList(title: String, rows: List<Triple<String, String, List<String>>>) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp(), 8.dp(), 24.dp(), 8.dp())
        }
        fun line(text: String, colour: Int, size: Float, bold: Boolean = false, top: Int = 0) {
            if (text.isBlank()) return
            body.addView(TextView(this).apply {
                this.text = text
                setTextColor(getColor(colour))
                textSize = size
                if (bold) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, top.dp(), 0, 0)
            })
        }
        rows.forEach { (head, sub, details) ->
            line(head, R.color.ink, 15f, bold = true, top = 12)
            line(sub, R.color.ink_muted, 13f, top = 2)
            details.forEach { line(it, R.color.ink_muted, 13f, top = 4) }
        }
        show(MaterialAlertDialogBuilder(this).setTitle(title).setView(ScrollView(this).apply { addView(body) }).setPositiveButton("Close", null))
    }

    // --- Ask the map ---

    private fun showAsk() {
        val view = layoutInflater.inflate(R.layout.dialog_ask, null)
        var asking: Job? = null
        val submit = { asking?.cancel(); asking = lifecycleScope.launch { ask(view) } }
        view.findViewById<View>(R.id.askSubmitButton).setOnClickListener { submit() }
        view.findViewById<TextInputEditText>(R.id.askInput).setOnEditorActionListener { _, _, _ -> submit(); true }
        show(MaterialAlertDialogBuilder(this).setView(view).setNegativeButton("Close", null).setOnDismissListener { asking?.cancel() })
    }

    private suspend fun ask(view: View) {
        val question = view.findViewById<TextInputEditText>(R.id.askInput).text?.toString()?.trim().orEmpty()
        if (question.isEmpty()) return
        val progress = view.findViewById<View>(R.id.askProgress)
        val answer = view.findViewById<TextView>(R.id.askAnswer)
        val list = view.findViewById<LinearLayout>(R.id.askResultsList)
        progress.isVisible = true
        answer.text = null
        list.removeAllViews()
        val now = model.state.value
        val near = now.chosen?.spot?.location ?: now.you?.location ?: now.friends.firstOrNull()?.spot?.location ?: bengaluru
        attempt { client.ask(q = question, near = near) }
            .onSuccess { response ->
                answer.text = response.answer
                // Sorted here: the platform returns the best text match first, not the nearest.
                response.results.orEmpty().sortedBy { it.distanceM ?: Double.MAX_VALUE }.take(8).forEach { place ->
                    list.addView(TextView(this).apply {
                        text = listOfNotNull(place.name, place.distanceText ?: place.distanceM?.let(::distance)).joinToString(" · ")
                        setTextColor(getColor(R.color.ink_muted))
                        textSize = 13f
                        setPadding(0, 6.dp(), 0, 0)
                    })
                }
            }
            .onFailure { answer.text = it.friendly() }
        progress.isVisible = false
    }

    // --- A simulated drive on the flat map; the 3D one is in WorldActivity ---

    private fun startDrive() {
        val leg = model.state.value.legs.firstOrNull() ?: return
        val map = map ?: return
        stopDrive()
        val nav = MapplsNavigation(
            this, leg.route,
            MapplsNavigationOptions(simulate = true, simulationSpeed = 6.0, voice = false, foregroundService = false),
        )
        navigation = nav
        // The vehicle is drawn in the part of the map that the banner and the collapsed sheet leave free.
        val camera = MapplsNavigationCamera(map)
        val free = findViewById<View>(R.id.rootContainer).height - topInset - 96.dp() - sheetBehavior.peekHeight
        camera.followInsets = MapplsPadding(0, topInset + 96.dp(), 0, sheetBehavior.peekHeight)
        camera.followPadding = MapplsPadding(0, topInset + 96.dp() + (free / 3).coerceAtLeast(0), 0, sheetBehavior.peekHeight)
        nav.attachCamera(camera)
        nav.listener = object : MapplsNavigationListener {
            override fun onProgress(progress: RouteProgress) {
                if (navigation !== nav) return
                val next = (progress.upcomingStep ?: progress.currentStep).maneuver
                navInstruction.text = "${distance(progress.distanceToManeuverM)}: ${next.instruction}"
                map.setRouteCarpet(progress.fractionTraveled)
            }

            override fun onArrive() {
                if (navigation === nav) navInstruction.text = "You've arrived."
            }
        }
        navInstruction.text = "Starting your drive…"
        navHud.isVisible = true
        findViewById<View>(R.id.header).isVisible = false
        sheetBehavior.state = BottomSheetBehavior.STATE_COLLAPSED
        nav.start()
    }

    private fun stopDrive() {
        val nav = navigation ?: return
        navigation = null
        nav.listener = null
        nav.attachCamera(null)
        nav.stop()
        navHud.isVisible = false
        findViewById<View>(R.id.header).isVisible = true
        map?.setRouteCarpet(null)
        map?.setPadding(MapplsPadding())
        sheetBehavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
        shownOnMap = null
        drawMap(model.state.value)
    }

    // --- Small things ---

    private fun show(builder: MaterialAlertDialogBuilder) {
        if (isFinishing || isDestroyed) return
        dialog?.dismiss()
        dialog = builder.show()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(yourInput.windowToken, 0)
        yourInput.clearFocus()
        sheetBehavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    override fun onStart() {
        super.onStart()
        mapView.onStart()
        clock24 = android.text.format.DateFormat.is24HourFormat(this)
        model.syncFromTrip()
    }

    override fun onStop() {
        stopDrive()
        mapView.onStop()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        map = null
        mapView.onDestroy()
        super.onDestroy()
    }

    private companion object {
        const val CREDIT = "© MAPPLS"
        const val TIME = "time"
    }
}
