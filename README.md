# Meet in the Middle

A fair place to meet, for two friends coming from different sides of a city — built on the
[Mappls World](https://developers.mappls.world) platform for **Mappls World Builder Night**.

No backend of our own: the two phones trade locations as a **Mappls Pin** (the platform's own
short location code) over a QR code or a typed code, each phone resolves its
own side of the problem, and the app ranks candidate places by *fairness* — the lowest worst-case
travel time, not just distance to the midpoint.

## Screenshots

| Ranked by fairness | The place, in 3D | Travel together |
|---|---|---|
| ![Ranked places](screenshots/v1.0/ranked.png) | ![The place](screenshots/v1.0/place.png) | ![Both travelling](screenshots/v1.0/together.png) |

| Drive it | Arriving, at eye level | Any hour, any weather |
|---|---|---|
| ![3D drive](screenshots/v1.0/drive.png) | ![Arriving](screenshots/v1.0/arrive.png) | ![At night](screenshots/v1.0/night.png) |

A demo video and slide deck are in [`showcase/`](showcase/).

## What it does

**Plan**

1. **Your spot**: type-ahead search, or your live location.
2. **Your friend's spot**: scan their Mappls Pin as a QR code, type the pin, or just type a place.
   No account and no server of our own.
3. **A fair place**: cafes, restaurants, parks, malls or cinemas around the point half way along
   the drive between you, ranked by the *worse* of the two travel times. The search widens by
   itself where there is little to choose from.
4. **When to leave**: who should set off first, and by how much, so that you arrive together.
5. Road reports, public transport, a drive on the flat map, and free-text questions about the area.

**See it in 3D**

| Scene | What it shows |
|---|---|
| Place | From space down to the block, waiting at each height until the city is drawn, then a slow orbit |
| Routes | Both ways to the place in one picture |
| Together | Both of you travelling at once on one clock, the camera closing in as you converge |
| Drive | Turn-by-turn guidance on the 3D road, as you or your friend, from behind, the driver's seat or above |
| Arrive | Eye level on the last stretch of your way in, turned to face the place |

Step through the other places without leaving 3D, tap a building for its name, slide the hour of
the day, use the live weather there or choose your own, and send the view as a picture with its
Mappls Pin.

## When things go wrong

- **No connection**: every request answers with a sentence saying what to do. 3D says that it is
  offline and carries on by itself when the connection returns.
- **Low memory**: 3D uses smaller budgets on phones with little memory. If the engine runs out, it
  is started once more at low quality before the app gives up on it.
- **Slow frames**: the engine may lower its quality under load, but not to the level where the city turns
  into plain blocks.
- **Rotation, or the system closing the app**: your spots, results and chosen place are kept through
  rotation, and both spots survive the app being closed in the background.
- **Reduced motion**: with animations off in Android's settings, the camera cuts instead of flying.

## Real platform calls this app makes

Every call below is a real, documented or `javap`-verified method on the Kotlin SDK — nothing
here is a guess:

| Feature | Call |
|---|---|
| Type-ahead search | `client.search.autosuggest(query)` |
| Hand off a spot | `client.places.encodePin(location)` / `client.places.decodePin(code)` |
| Candidate places | `client.search.nearby(near, category, radiusM, limit)` |
| Fairness ranking | `client.routes.matrix(origins, destinations, profile)` |
| Route line(s) | `client.routes.directions(RouteRequest)` |
| Road reports | `client.incidents.along(route.geometry)` |
| Simulated drive | `MapplsNavigation(context, route, options)` |
| Transit options | `client.transit.plan(TransitPlanRequest)` |
| Free-text Q&A | `client.ask(q, near)` |
| 3D scenes | `ImmersiveView`: `flyTo`, `orbit`, `setCamera`, `addMarker`, `addLine`, `setNavigation`, `standOnRoad`, `capture` |
| Light and weather | `client.live.conditions(location)`, `ImmersiveView.setSolarHour`, `setWeather` |

## Running it

1. **Get a free publishable key** (`mpk_...`) at the [developer console](https://developers.mappls.world/console).
2. Copy the key template and paste your key in:
   ```bash
   cp gradle.properties.example gradle.properties
   ```
   then edit `gradle.properties` and replace `mpk_your_key_here`. **`gradle.properties` is
   gitignored — a real key never gets committed.**
3. Open this folder in Android Studio (or build from the CLI below). It needs network access to
   `https://developers.mappls.world/maven/` to fetch the SDK (group `world.mappls`, BOM `0.10.0`).
4. Build and run on a device or emulator with Google Play services — **minSdk 26**, compileSdk/
   targetSdk 36, JDK 17.

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

(No Gradle wrapper jar is committed here — if `./gradlew` is missing, run
`gradle wrapper --gradle-version 8.13` once with a local Gradle install, or open the folder in
Android Studio, which generates it automatically.)

### Permissions it asks for
- **Location** (fine + coarse) — only for "use my live location," never required.
- **Camera** — only for scanning a friend's QR code, never required (you can type their code
  instead).

## Project layout

```
app/src/main/java/world/mappls/sample/
  Core.kt               ranking, wording, geometry and camera framing; no Android in it
  MeetApp.kt            the API client, the route cache, and errors in plain words
  PlannerViewModel.kt   everything the first screen knows
  MainActivity.kt       the planner: map, sheet and dialogs
  WorldActivity.kt      the 3D scenes
app/src/test/           unit tests for Core.kt
gradle.properties.example   copy to gradle.properties, add your key
```

Run the unit tests with `./gradlew :app:testDebugUnitTest`.

## Known limits

- Drives are simulated, and travel times are typical for the hour rather than measured live.
- How much detail 3D has depends on the place. Street-level photos have no data yet.
- 3D needs OpenGL ES 3 and a connection.
