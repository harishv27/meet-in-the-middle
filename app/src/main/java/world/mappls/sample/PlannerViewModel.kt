package world.mappls.sample

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import world.mappls.sdk.LatLng
import world.mappls.sdk.MapplsPin
import world.mappls.sdk.PlaceSummary
import world.mappls.sdk.RoadIncident
import world.mappls.sdk.Suggestion

data class RoadReport(val summary: String, val incidents: List<RoadIncident>)

data class PlannerState(
    val you: Spot? = null,
    val friends: List<Person> = emptyList(),
    val meetAt: Long? = null,
    val kind: PlaceKind = PlaceKind.CAFE,
    val busy: String? = null,
    val error: String? = null,
    val candidates: List<Candidate> = emptyList(),
    val selected: Int = -1,
    val legs: List<Leg> = emptyList(),
    val roads: RoadReport? = null,
) {
    val names: List<String> get() = listOf(YOU) + friends.map { it.name }
    val chosen: Candidate? get() = candidates.getOrNull(selected)
}

/** Everything the first screen knows. Lives through rotation; everyone's spot lives through process death too. */
class PlannerViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val meet = app as MeetApp
    private val client get() = meet.client

    private val _state = MutableStateFlow(
        PlannerState(
            you = restore("you").firstOrNull()?.spot,
            friends = restore("friends"),
            meetAt = saved.get<Long>("meetAt")?.takeIf { it > System.currentTimeMillis() },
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
        meet.trip?.takeIf { it.people == now.people() && it.meetAt == now.meetAt }?.let { trip ->
            _state.update { it.copy(candidates = trip.candidates) }
            select(trip.selected)
        }
    }

    fun setYou(spot: Spot?) {
        if (spot == _state.value.you) return
        store("you", listOfNotNull(spot?.let { Person(YOU, it) }))
        clearResults { it.copy(you = spot) }
    }

    /** False when the group is full. */
    fun addFriend(name: String, spot: Spot): Boolean {
        val friends = _state.value.friends
        if (friends.size >= MAX_FRIENDS) return false
        val taken = friends.map { it.name } + YOU
        setFriends(friends + Person(nameFor(taken, name), spot))
        return true
    }

    fun setFriends(friends: List<Person>) {
        store("friends", friends)
        clearResults { it.copy(friends = friends) }
    }

    /** Null: as soon as everyone can be there. */
    fun setMeetAt(at: Long?) {
        if (at == _state.value.meetAt) return
        val searchAgain = _state.value.candidates.isNotEmpty()
        saved["meetAt"] = at
        clearResults { it.copy(meetAt = at) }
        if (searchAgain) find()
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
                legs = emptyList(), roads = null,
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
        if (_state.value.meetAt?.let { it <= System.currentTimeMillis() } == true) setMeetAt(null)
        val people = _state.value.people() ?: return
        val kind = _state.value.kind
        val meetAt = _state.value.meetAt
        clearResults { it.copy(busy = "Finding the middle of your trips…") }
        search = viewModelScope.launch {
            val outcome = attempt {
                val middle = middleOf(people.map { it.spot.location })
                _state.update { it.copy(busy = "Looking for ${kind.plural} there…") }
                val places = placesAround(middle, kind)
                if (places.isEmpty()) return@attempt emptyList()
                _state.update { it.copy(busy = "Comparing everyone's travel times…") }
                val times = client.routes.matrix(
                    origins = people.map { it.spot.location },
                    destinations = places.map { it.location },
                ).durationsS
                val ranked = rankByFairness(
                    places.mapIndexedNotNull { i, spot ->
                        val each = people.indices.map { p -> times.getOrNull(p)?.getOrNull(i)?.toInt() ?: return@mapIndexedNotNull null }
                        Candidate(spot, each)
                    },
                )
                if (meetAt == null) return@attempt ranked
                _state.update { it.copy(busy = "Checking the traffic for ${clockTime(meetAt)}…") }
                inTrafficOf(meetAt, people, ranked.take(TIMED))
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

    /**
     * The table of times only knows the traffic of this minute, and an evening trip can take twice
     * as long. So the best few are routed again for the hour of the meeting, and ranked by that.
     */
    private suspend fun inTrafficOf(meetAt: Long, people: List<Person>, best: List<Candidate>): List<Candidate> = coroutineScope {
        val few = Semaphore(5)
        rankByFairness(
            best.map { c ->
                async {
                    val legs = people.map { p -> async { few.withPermit { meet.leg(p.spot.location, c.spot.location, meetAt) } } }.awaitAll()
                    c.copy(times = legs.map { it.route.durationS.toInt() })
                }
            }.awaitAll(),
        )
    }

    /** For two: half way along the drive, which can be far from the straight-line middle. */
    private suspend fun middleOf(starts: List<LatLng>): LatLng {
        if (starts.size != 2) return centreOf(starts)
        return attempt { meet.leg(starts[0], starts[1]).track.at(0.5) }.getOrElse { e ->
            if ((e as? world.mappls.sdk.MapplsException)?.isNetwork == true) throw e
            midpoint(starts[0], starts[1])
        }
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
        val people = now.people() ?: return
        val chosen = now.candidates.getOrNull(index) ?: return
        if (index == now.selected && now.legs.isNotEmpty()) return
        selection?.cancel()
        _state.update { it.copy(selected = index, legs = emptyList(), roads = null, error = null) }
        selection = viewModelScope.launch {
            attempt { meet.legs(people, chosen.spot.location, now.meetAt) }.onSuccess { legs ->
                _state.update { it.copy(legs = legs) }
                // A bonus: without it the rest of the screen stands.
                attempt { roadReport(legs.first()) }.onSuccess { report -> _state.update { it.copy(roads = report) } }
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
        meet.trip = Trip(now.people() ?: return false, now.candidates, now.selected, now.meetAt)
        return true
    }

    /** The person may have moved on to another place while in 3D. */
    fun syncFromTrip() {
        val trip = meet.trip ?: return
        if (trip.candidates === _state.value.candidates && trip.selected != _state.value.selected) select(trip.selected)
    }

    private fun store(key: String, people: List<Person>) {
        saved[key] = ArrayList(people.flatMap { listOf(it.name, it.spot.name, it.spot.location.lat.toString(), it.spot.location.lng.toString()) })
    }

    private fun restore(key: String): List<Person> = saved.get<ArrayList<String>>(key).orEmpty().chunked(4).map { (name, place, lat, lng) ->
        Person(name, Spot(place, LatLng(lat.toDouble(), lng.toDouble())))
    }

    private companion object {
        /** How many of the best places are routed again for the hour of the meeting. */
        const val TIMED = 5
    }
}

/** Everyone, you first; null until there are two. */
private fun PlannerState.people(): List<Person>? =
    you?.takeIf { friends.isNotEmpty() }?.let { listOf(Person(YOU, it)) + friends }

fun PlaceSummary.toSpot() = Spot(name, location, pin.ifBlank { null })

/** Tells two places of one name apart in a list. */
fun PlaceSummary.whereabouts(): String =
    listOfNotNull(address.locality, address.city, address.state).filter { it.isNotBlank() }.distinct().take(2).joinToString(", ")
