package world.mappls.sample

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import world.mappls.sdk.LatLng
import world.mappls.sdk.MapplsPin
import world.mappls.sdk.PlaceSummary
import world.mappls.sdk.RoadIncident
import world.mappls.sdk.Suggestion

data class RoadReport(val summary: String, val incidents: List<RoadIncident>)

data class PlannerState(
    val you: Spot? = null,
    val friend: Spot? = null,
    val kind: PlaceKind = PlaceKind.CAFE,
    val busy: String? = null,
    val error: String? = null,
    val candidates: List<Candidate> = emptyList(),
    val selected: Int = -1,
    val yourLeg: Leg? = null,
    val friendLeg: Leg? = null,
    val roads: RoadReport? = null,
) {
    val chosen: Candidate? get() = candidates.getOrNull(selected)
}

/** Everything the first screen knows. Lives through rotation; both spots live through process death too. */
class PlannerViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val meet = app as MeetApp
    private val client get() = meet.client

    private val _state = MutableStateFlow(
        PlannerState(
            you = restore("you"),
            friend = restore("friend"),
            kind = PlaceKind.entries.getOrElse(saved.get<Int>("kind") ?: 0) { PlaceKind.CAFE },
        ),
    )
    val state: StateFlow<PlannerState> = _state.asStateFlow()

    private var search: Job? = null
    private var selection: Job? = null

    init {
        // 3D needs a lot of memory, and the system may drop this screen meanwhile. The trip it was
        // opened with is still in the app, so the person comes back to their list all the same.
        val now = _state.value
        meet.trip?.takeIf { it.you.location == now.you?.location && it.friend.location == now.friend?.location }?.let { trip ->
            _state.update { it.copy(candidates = trip.candidates) }
            select(trip.selected)
        }
    }

    fun setYou(spot: Spot?) {
        if (spot == _state.value.you) return
        store("you", spot)
        clearResults { it.copy(you = spot) }
    }

    fun setFriend(spot: Spot?) {
        store("friend", spot)
        clearResults { it.copy(friend = spot) }
    }

    fun setKind(kind: PlaceKind) {
        if (kind == _state.value.kind) return
        val searchAgain = _state.value.candidates.isNotEmpty()
        saved["kind"] = kind.ordinal
        clearResults { it.copy(kind = kind) }
        if (searchAgain) find()
    }

    private fun clearResults(change: (PlannerState) -> PlannerState) {
        search?.cancel()
        selection?.cancel()
        _state.update {
            change(it).copy(
                busy = null, error = null, candidates = emptyList(), selected = -1,
                yourLeg = null, friendLeg = null, roads = null,
            )
        }
    }

    suspend fun suggest(text: String): List<PlaceSummary> =
        client.search.autosuggest(text, limit = 6).filterIsInstance<Suggestion.PlaceHit>().map { it.place }

    /** A Mappls Pin, a DIGIPIN, a `lat,lng` pair or simply the name of a place. */
    suspend fun resolve(text: String): Spot? {
        if (MapplsPin.looksLikeCode(text)) {
            attempt { client.places.decodePin(text) }
                .onSuccess { return Spot(it.place?.name?.ifBlank { null } ?: "Pinned spot", it.location) }
                .onFailure { if ((it as? world.mappls.sdk.MapplsException)?.isNetwork == true) throw it }
        }
        return suggest(text).firstOrNull()?.toSpot()
    }

    suspend fun pinFor(spot: Spot): String? {
        val pin = client.places.encodePin(spot.location)
        return pin.pin?.ifBlank { null } ?: pin.digipin.ifBlank { null }
    }

    fun find() {
        val you = _state.value.you ?: return
        val friend = _state.value.friend ?: return
        val kind = _state.value.kind
        clearResults { it.copy(busy = "Finding the middle of your two trips…") }
        search = viewModelScope.launch {
            val outcome = attempt {
                val middle = middleOf(you.location, friend.location)
                _state.update { it.copy(busy = "Looking for ${kind.plural} there…") }
                val places = placesAround(middle, kind)
                if (places.isEmpty()) return@attempt emptyList()
                _state.update { it.copy(busy = "Comparing both travel times…") }
                val times = client.routes.matrix(
                    origins = listOf(you.location, friend.location),
                    destinations = places.map { it.location },
                ).durationsS
                rankByFairness(
                    places.mapIndexedNotNull { i, spot ->
                        val yours = times.getOrNull(0)?.getOrNull(i) ?: return@mapIndexedNotNull null
                        val theirs = times.getOrNull(1)?.getOrNull(i) ?: return@mapIndexedNotNull null
                        Candidate(spot, yours.toInt(), theirs.toInt())
                    },
                )
            }
            outcome.onSuccess { found ->
                if (found.isEmpty()) {
                    _state.update { it.copy(busy = null, error = "No ${kind.plural} near the middle. Try another kind of place.") }
                } else {
                    _state.update { it.copy(busy = null, candidates = found) }
                    select(0)
                }
            }.onFailure { e -> _state.update { it.copy(busy = null, error = e.friendly()) } }
        }
    }

    /** Half way along the drive between the two, which can be far from the straight-line middle. */
    private suspend fun middleOf(a: LatLng, b: LatLng): LatLng =
        attempt { meet.leg(a, b).track.at(0.5) }.getOrElse { e ->
            if ((e as? world.mappls.sdk.MapplsException)?.isNetwork == true) throw e
            midpoint(a, b)
        }

    /** Widens the circle until there is something to choose from. */
    private suspend fun placesAround(middle: LatLng, kind: PlaceKind): List<Spot> {
        var best = emptyList<Spot>()
        for (radiusM in listOf(3_000, 8_000, 20_000)) {
            val found = client.search.nearby(near = middle, category = kind.category, radiusM = radiusM, limit = 8)
                .filter { it.name.isNotBlank() }
                .map { it.toSpot() }
            if (found.size > best.size) best = found
            if (best.size >= 3) break
        }
        return best
    }

    fun select(index: Int) {
        val now = _state.value
        val you = now.you ?: return
        val friend = now.friend ?: return
        val chosen = now.candidates.getOrNull(index) ?: return
        if (index == now.selected && now.yourLeg != null) return
        selection?.cancel()
        _state.update { it.copy(selected = index, yourLeg = null, friendLeg = null, roads = null, error = null) }
        selection = viewModelScope.launch {
            attempt {
                coroutineScope {
                    val yours = async { meet.leg(you.location, chosen.spot.location) }
                    val theirs = async { meet.leg(friend.location, chosen.spot.location) }
                    yours.await() to theirs.await()
                }
            }.onSuccess { (yours, theirs) ->
                _state.update { it.copy(yourLeg = yours, friendLeg = theirs) }
                // A bonus: without it the rest of the screen stands.
                attempt { roadReport(yours) }.onSuccess { report -> _state.update { it.copy(roads = report) } }
            }.onFailure { e -> _state.update { it.copy(error = e.friendly()) } }
        }
    }

    /** Says only what is known: no answer about incidents is not the same as a clear road. */
    private suspend fun roadReport(leg: Leg): RoadReport? {
        val along = client.incidents.along(leg.route.geometry, null, null)
        val slowerMin = ((leg.route.durationS - leg.route.durationTypicalS) / 60).toInt()
            .takeIf { leg.route.durationTypicalS > 0 && !leg.route.trafficEstimated && it > 0 }
        val count = along.items.size
        val parts = listOfNotNull(
            when {
                count > 0 -> "$count road report${if (count == 1) "" else "s"} on your way"
                along.status == "live" -> "No road reports on your way"
                else -> null
            },
            slowerMin?.let { "$it min slower than usual" },
        )
        return if (parts.isEmpty()) null else RoadReport(parts.joinToString(" · "), along.items)
    }

    fun openTrip(): Boolean {
        val now = _state.value
        if (now.chosen == null) return false
        meet.trip = Trip(now.you ?: return false, now.friend ?: return false, now.candidates, now.selected)
        return true
    }

    /** The person may have moved on to another place while in 3D. */
    fun syncFromTrip() {
        val trip = meet.trip ?: return
        if (trip.candidates === _state.value.candidates && trip.selected != _state.value.selected) select(trip.selected)
    }

    private fun store(key: String, spot: Spot?) {
        saved[key] = spot?.let { arrayListOf(it.name, it.location.lat.toString(), it.location.lng.toString()) }
    }

    private fun restore(key: String): Spot? {
        val parts = saved.get<ArrayList<String>>(key) ?: return null
        return Spot(parts[0], LatLng(parts[1].toDouble(), parts[2].toDouble()))
    }
}

fun PlaceSummary.toSpot() = Spot(name, location, pin.ifBlank { null })

/** Tells two places of one name apart in a list. */
fun PlaceSummary.whereabouts(): String =
    listOfNotNull(address.locality, address.city, address.state).filter { it.isNotBlank() }.distinct().take(2).joinToString(", ")
