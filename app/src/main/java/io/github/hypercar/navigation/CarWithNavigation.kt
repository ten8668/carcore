package io.github.hypercar.navigation

import android.os.SystemClock
import io.github.hypercar.core.CarWithInstrumentMap
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.CarCoreRepo
import org.json.JSONObject

/** Each nativeStart gets a fresh token, including retries within one Android connection attempt. */
internal object CarWithNavigation {
    private val state = CarWithNavigationState()
    private var nextLogAt = 0L

    fun prepareConfig(json: String): String {
        val token = HudSourceWrites.publish {
            CarWithInstrumentMap.invalidate()
            state.begin()
        }
        return JSONObject(json).put("carwith_navigation_token", token)
            .put("carwith_navigation_enabled", CarCoreRepo.carWithHudNavigationAllowed).toString()
    }

    fun clear() = HudSourceWrites.publish {
        CarWithInstrumentMap.invalidate()
        state.clear()
    }

    fun receive(sourceToken: Long, json: String) {
        if (!state.accepts(sourceToken)) return
        if (json == "{\"reset\":true}") {
            if (HudSourceWrites.publish { state.reset(sourceToken, CarWithInstrumentMap::invalidate) }) CarCoreRepo.log("HUD: CarWith route=source_reset")
            return
        }
        val update = if (CarCoreRepo.carWithHudNavigationAllowed && json != "null") runCatching {
            require(json.length <= 2048)
            val n = JSONObject(json)
            val action = n.getInt("action")
            val cue = CarWithCueMapper.map(action,
                if (n.isNull("turn")) null else n.getInt("turn"),
                if (n.isNull("distance")) null else n.getLong("distance"), n.getString("road"))
            Triple(action, cue, n.optLong("replaySampledAt").takeIf { n.has("replaySampledAt") })
        }.getOrNull() else null
        var transition: CarWithNavigationState.Transition? = null
        val loggedCue = HudSourceWrites.publish {
            if (!CarCoreRepo.carWithHudNavigationAllowed) {
                state.reset(sourceToken)
                return@publish null
            }
            val cue = update?.second
            val now = SystemClock.elapsedRealtime()
            if (!state.update(sourceToken, cue, now, startsRoute = update?.first == 1,
                    replaySampledAt = update?.third) { transition = it } ||
                cue == null) return@publish null
            // A transport reset retires discovery. Only a current, live navigation event
            // may re-arm it. The observer keeps its own cadence and verifies access off-thread.
            if (cue.state == 1 && update.third == null && CarCoreRepo.xiaomiInstrumentMapSelected)
                CarWithInstrumentMap.refresh()
            if (now < nextLogAt) return@publish null
            nextLogAt = now + 10_000
            cue
        }
        transition?.let { CarCoreRepo.log("HUD: CarWith route=${it.name.lowercase()}") }
        loggedCue?.let { cue ->
            CarCoreRepo.log("HUD: CarWith结构化导航 state=${cue.state} maneuver=${cue.maneuver} distance=${cue.distanceMeters}m（不记录道路文本）")
        }
    }

    fun snapshot(forHud: Boolean = false): NavigationCue? = if (CarCoreRepo.carWithHudNavigationAllowed) {
        val now = SystemClock.elapsedRealtime()
        val useLinkTrip = CarCoreRepo.carLifeLinkTripAllowed
        val continuity = CarCoreRepo.carWithBmwHudTripContinuityAllowed
        val linkCluster = if (useLinkTrip) AmapLinkNavigation.clusterRoute(now, forHud) else null
        val cue = if (forHud && CarCoreRepo.systemCarLifeBmwHudTripAllowed) {
            state.systemHudSnapshot(now, AmapLinkNavigation.systemHudTrip(now)) { CarCoreRepo.log(it) }
        } else if (CarCoreRepo.carPlusLinkTripAllowed) {
            state.carPlusSnapshot(now, AmapLinkNavigation.carPlusTrip(now, forHud), continuity)
        } else {
            state.snapshot(now, linkCluster, continuity)
        }
        val linkFallback = if (forHud && useLinkTrip && (cue == null || cue.remainingDistanceMeters == null)) {
            val freshLink = linkCluster?.takeIf { it.guidanceAt != null && now - it.guidanceAt in 0..10_000L }
            freshLink?.cue?.takeIf { link ->
                link.state == 1 && link.maneuver != null && link.remainingDistanceMeters != null &&
                    (link.estimatedArrivalEpochSeconds ?: 0L) > 0L &&
                    (cue == null || cue.maneuver == link.maneuver ||
                        cue.nextRoad.isNotBlank() && cue.nextRoad == link.nextRoad)
            }?.copy(routeGeneration = freshLink.routeGeneration, usesMatchedTrip = false)
        } else null
        linkFallback ?: cue?.copy(usesMatchedTrip = useLinkTrip)
    } else null

    fun ownedRouteGeneration(): Long? = state.ownedRouteGeneration(SystemClock.elapsedRealtime())
}

internal object CarWithCueMapper {
    // CarLife TurnKind and CP maneuver types are DIFFERENT enums. Unknowns have no arrow.
    private val turns = mapOf(
        1 to NavigationTurn.STRAIGHT, 2 to NavigationTurn.SLIGHT_RIGHT, 3 to NavigationTurn.RIGHT,
        4 to NavigationTurn.SHARP_RIGHT, 5 to NavigationTurn.UTURN, 6 to NavigationTurn.SHARP_LEFT,
        7 to NavigationTurn.LEFT, 8 to NavigationTurn.SLIGHT_LEFT,
        9 to NavigationTurn.ROUNDABOUT_ENTER, 10 to NavigationTurn.ROUNDABOUT_EXIT,
        11 to NavigationTurn.KEEP_LEFT, 12 to NavigationTurn.KEEP_RIGHT,
        23 to NavigationTurn.START, 24 to NavigationTurn.DESTINATION,
    )

    fun map(action: Int, turn: Int?, distance: Long?, road: String): NavigationCue? {
        if (action !in 1..3 || turn != null && turn !in 0..255 ||
            distance != null && distance !in 0..Int.MAX_VALUE.toLong() || road.encodeToByteArray().size > 512) return null
        // Action 3 means stop/hide, which may be cancellation rather than arrival.
        if (action == 3) return NavigationCue("", null, null, state = 0, sourceName = "CarWith")
        if (turn == null) return null
        val mapped = turns[turn]
        val nextRoad = road.replace('\u0000', ' ').trim().take(100)
        val instruction = listOfNotNull(mapped?.canonical, nextRoad.takeIf(String::isNotEmpty)).joinToString(" ")
        return NavigationCue(instruction, mapped?.wireType, distance,
            nextRoad = nextRoad, sourceName = "CarWith", generatedTurnLabel = mapped?.label)
    }
}

internal object NavigationSources {
    // A debug test drive never owns the projected map or a live route.
    internal val preview = java.util.concurrent.atomic.AtomicReference<((Long) -> NavigationCue?)?>()

    fun snapshot(): NavigationCue? {
        // Local map guidance must survive when a receiver has no HUD subscription/support.
        if (!CarCoreRepo.hudNavigationAllowed) return null
        val simulation = if (io.github.hypercar.BuildConfig.DEBUG) preview.get() else null
        val live = when {
            CarCoreRepo.carWithHudNavigationAllowed -> CarWithNavigation.snapshot(forHud = true)
            CarCoreRepo.googleHudNavigationAllowed -> GoogleNavigation.snapshot()
            CarCoreRepo.autoMapNavigationAllowed -> AmapAutoNavigation.snapshot(forHud = true)
            else -> {
                val now = SystemClock.elapsedRealtime()
                AmapLinkNavigation.hudSnapshot(now, AmapNavigation.clusterRoute(now))
            }
        }
        val cue = if (simulation == null) live else {
            val simulated = if (live == null && ownedRouteGeneration() == null)
                simulation(SystemClock.elapsedRealtime()) else null
            if (simulated == null) preview.compareAndSet(simulation, null)
            live ?: simulated
        } ?: return null
        val resources = CarCoreRepo.applicationResources ?: return cue
        return cue.withDisplayInstruction(StatusStrings(resources::getString))
    }

    fun ownedRouteGeneration(): Long? {
        if (!CarCoreRepo.hudNavigationAllowed) return null
        if (CarCoreRepo.googleHudNavigationAllowed) return null
        val now = SystemClock.elapsedRealtime()
        if (CarCoreRepo.carWithHudNavigationAllowed) return CarWithNavigation.ownedRouteGeneration()
        if (CarCoreRepo.autoMapNavigationAllowed) return AmapAutoNavigation.snapshot(now)?.routeGeneration
        return AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
    }

    fun clear() {
        if (io.github.hypercar.BuildConfig.DEBUG) HudSourceWrites.publish { preview.set(null) }
        AmapAutoNavigation.stop()
        AmapUcarAppearance.stop()
        AmapNavigation.clear()
        GoogleNavigation.clear()
        AmapLinkNavigation.clear()
        CarWithNavigation.clear()
        AmapLinkProbe.stop()
    }
}
