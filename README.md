# Meet in the Middle

A fair place to meet, for two friends coming from different sides of a city — built on the
[Mappls World](https://developers.mappls.world) platform for **Mappls World Builder Night**.

No backend of our own: the two phones trade locations as a **Mappls Pin** (the platform's own
short location code) over a QR code or a spoken/typed 6-character code, each phone resolves its
own side of the problem, and the app ranks candidate cafes by *fairness* — the lowest worst-case
travel time, not just distance to the midpoint.

## Screenshots

| Enter both spots | Fairest spot, ranked |
|---|---|
| ![Enter two places](screenshots/01-enter-two-places.png) | ![Ranked results](screenshots/02-fairest-spot-ranked.png) |

| Live Drive, turn by turn | 3D immersive flyover |
|---|---|
| ![Drive](screenshots/04-drive-route.png) | ![3D flyover](screenshots/03-3d-flyover.png) |

A full demo video and slide deck are in [`showcase/`](showcase/).

## What it does

1. **Each person resolves their own starting point** — type-ahead search, or tap the location
   icon to use the device's live GPS (falling back to a known venue spot if GPS can't get a fix
   indoors, rather than dead-ending the demo).
2. **Hand your spot to the other phone** — no account, no server: your location becomes a
   **Mappls Pin**, shown as a QR code and as a 6-character code you can read aloud. The other
   phone scans it or types it in.
3. **Find a fair place to meet** — candidate cafes near the midpoint are ranked by the *worse*
   of the two people's travel times, so "fair" means neither person gets the long end of the
   trip, not just "closest to the geometric middle."
4. **Pick a spot** and see both routes drawn on the map, plus a live **road-reports** card
   (traffic delay and any open incidents along the way).
5. **Drive** — a simulated turn-by-turn navigation session to the chosen cafe.
6. **Transit** — public-transit itinerary options for the same trip, if you'd rather not drive.
7. **3D flyover** — a cinematic, one-time camera sequence over the real 3D city: a wide
   establishing shot swoops in, circles the block once with labeled pins for **You**, **Friend**
   and the cafe plus your actual drive route drawn in, then settles on a close, low shot of the
   cafe itself — so you'll recognize it from the street, not just from above.
8. **Ask the map** — a free-text question about the area ("is there parking nearby?", "any
   hotels close by?"), answered live by the platform and sorted by actual distance from your spot.

## Real platform calls this app makes

Every call below is a real, documented or `javap`-verified method on the Kotlin SDK — nothing
here is a guess:

| Feature | Call |
|---|---|
| Type-ahead search | `client.search.autosuggest(query)` |
| Hand off a spot | `client.places.encodePin(location)` / `client.places.decodePin(code)` |
| Candidate cafes | `client.search.nearby(near, category, radiusM, limit)` |
| Fairness ranking | `client.routes.matrix(origins, destinations, profile)` |
| Route line(s) | `client.routes.directions(RouteRequest)` |
| Road reports | `client.live.trafficSummaryOrNull(bbox)`, `client.incidents.along(route.geometry)` |
| Simulated drive | `MapplsNavigation(context, route, options)` |
| Transit options | `client.transit.plan(TransitPlanRequest)` |
| Free-text Q&A | `client.ask(q, near)` |
| 3D flyover | `ImmersiveView` — `start`, `flyTo`, `orbit`, `addMarker`, `setRoute` (`mappls-immersive`) |

## Running it

1. **Get a free publishable key** (`mpk_...`) at the [developer console](https://developers.mappls.world/console).
2. Copy the key template and paste your key in:
   ```bash
   cp gradle.properties.example gradle.properties
   ```
   then edit `gradle.properties` and replace `mpk_your_key_here`. **`gradle.properties` is
   gitignored — a real key never gets committed.**
3. Open this folder in Android Studio (or build from the CLI below). It needs network access to
   `https://developers.mappls.world/maven/` to fetch the SDK (group `world.mappls`, BOM `0.9.0`).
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
app/src/main/java/world/mappls/sample/MainActivity.kt   — the whole app; one Activity, no backend
app/src/main/res/layout/                                 — the main sheet, 3D overlay, two dialogs
app/build.gradle.kts                                     — the four Mappls SDK deps (BOM 0.9.0)
gradle.properties.example                                — copy to gradle.properties, add your key
```

## What's deliberately out of scope

This was built end to end in one evening for a 2-minute demo slot. Known rough edges, left as-is
on purpose rather than polished at the expense of shipping more real platform features:
- The "Transit" button label wraps across two lines on some screen sizes — cosmetic only.
- No automated tests — every feature above was exercised by hand on a physical device and an
  emulator (two independent "friends," one ~95 km away) during development.
