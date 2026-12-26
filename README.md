# Meet in the Middle

A fair place to meet, for two to five people coming from different sides of a city — built on the
[Mappls World](https://developers.mappls.world) platform for **Mappls World Builder Night**.

No backend of our own: phones trade locations as a **Mappls Pin** (the platform's own
short location code) over a QR code or a typed code, each phone resolves its
own side of the problem, and the app ranks candidate places by *fairness* — the lowest worst-case
travel time, not just distance to the midpoint.

## Screenshots

| Who and when | Ranked by fairness | The place, in 3D | Travel together |
|---|---|---|---|
| ![Three people and a meeting time](screenshots/v1.1/setup.png) | ![Ranked places](screenshots/v1.1/ranked.png) | ![The place](screenshots/v1.1/place.png) | ![Everyone travelling](screenshots/v1.1/together.png) |

| Drive it | Arriving, at eye level | Any hour, any weather | Send it as a film |
|---|---|---|---|
| ![3D drive](screenshots/v1.1/drive.png) | ![Arriving](screenshots/v1.1/arrive.png) | ![At night](screenshots/v1.1/night.png) | ![The finished film](screenshots/v1.1/film.png) |

[Watch the app in use](showcase/Meet-in-the-Middle-Demo.mp4), or a
[film it made](showcase/invitation-film.mp4). The slide deck is in [`showcase/`](showcase/).

## What it does

**Plan**

1. **Your spot**: type-ahead search, or your live location.
2. **Your friends' spots**, up to four, each with a name if you like: scan their Mappls Pin as a QR
   code, type the pin, or just type a place. No account and no server of our own.
3. **When**: as soon as possible, or at a time you pick. For a time, the best places are routed again
   in the traffic expected at that hour, which can be much slower than now, and ranked by that.
4. **A fair place**: cafes, restaurants, parks, malls or cinemas around the middle, ranked by the
   *worst* of everyone's travel times. For two the middle is half way along the drive; for more it is
   the point whose farthest person is as near as can be. With it comes when each person has to leave.
5. Road reports, public transport, a drive on the flat map, and free-text questions about the area.

**See it in 3D**

| Scene | What it shows |
|---|---|
| Place | From space down to the block, waiting at each height until the city is drawn, then a slow orbit |
| Routes | Everyone's way to the place in one picture |
| Together | Everyone leaving in time to arrive together, on one clock, the camera closing in as you converge |
| Drive | Turn-by-turn guidance on the 3D road, as any of you, from behind, the driver's seat or above |
| Arrive | Eye level on the last stretch of your way in, turned to face the place |

Step through the other places without leaving 3D, tap a building for its name, slide the hour of
the day, use the live weather there or choose your own, and send the view as a picture with its
Mappls Pin.

**Send it as a film**

One tap makes a 15-second upright video of the meeting in the 3D city: the place, everyone
converging on it, and when each person has to leave. Every frame is drawn and waited for by itself,
so it is smooth on a slow phone too; it only takes longer (about a minute on an emulator).
Send it, or save it to Movies (Android 10 and later).

## When things go wrong

- **No connection**: every request answers with a sentence saying what to do. 3D says that it is
  offline and carries on by itself when the connection returns.
- **Low memory**: 3D uses smaller budgets on phones with little memory. If the engine runs out, it
  is started once more at low quality before the app gives up on it.
- **Slow frames**: the engine may lower its quality under load, but not to the level where the city turns
  into plain blocks. When it changes how many pixels it draws, the last good picture is held for a moment,
  because Android shows the first frames after that at the wrong size.
- **Rotation, or the system closing the app**: your spots, results and chosen place are kept through
  rotation, and everyone's spot and the meeting time survive the app being closed in the background.
- **Leaving while a film is made**: the film stops, says so, and the 3D city carries on.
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
| Traffic at the meeting time | `RouteRequest(arriveBy = …)` |
| Film | `ImmersiveView`: `setStepped`, `step`, `setCaptureSize`, `captureFrame`, `whyNotWhole` |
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
  Film.kt               the shots of the film and the words on them
  VideoWriter.kt        pictures in, MP4 out
app/src/test/           unit tests for Core.kt
gradle.properties.example   copy to gradle.properties, add your key
```

Run the unit tests with `./gradlew :app:testDebugUnitTest`.

## Known limits

- Drives are simulated, and travel times are estimates.
- How much detail 3D has depends on the place. Street-level photos have no data yet.
- 3D needs OpenGL ES 3 and a connection.
- Version 1.1 was tested on Android 17 and Android 11 emulators, not yet on a phone.
