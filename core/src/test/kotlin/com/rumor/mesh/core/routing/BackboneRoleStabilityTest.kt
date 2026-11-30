package com.rumor.mesh.core.routing

import com.rumor.mesh.core.Clock
import com.rumor.mesh.core.model.UserMode
import com.rumor.mesh.core.routing.BackboneRealizer.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O238: two nodes hold the same link but compute roles from views that
 * disagree for a round or two. The radio acts on every role change (a flip
 * tears a group down, ~60 s to rebuild), and two Hosts on one link means
 * nobody joins.
 *
 * Ids are chosen so the userId tie-break favours B: B only ranks below A
 * because A is FREE, which is exactly the information a stale beacon loses.
 */
class BackboneRoleStabilityTest {

    private class FakeClock(var now: Long = 1_000_000L) : Clock {
        override fun now(): Long = now
    }

    private val a = "zz"   // FREE: should host
    private val b = "aa"   // MOBILE: should join a

    private val window = 10_000L

    private class Node(val tracker: MeshViewTracker, val coord: PersistenceCoordinator)

    private fun node(self: String, mode: () -> UserMode, other: String, clock: Clock) =
        MeshViewTracker(freshWindowMs = window, clock = clock).let { t ->
            Node(t, PersistenceCoordinator(self, t, selfMode = mode, clock = clock).also { it.onExchanged(other) })
        }

    /** A newer beacon; the tracker ignores one that is not newer, which made a blip invisible. */
    private fun beacon(n: Node, clock: FakeClock, id: String, mode: UserMode, neighbors: List<String>) {
        clock.now += 1
        assertTrue(n.tracker.record(id, mode, neighbors, clock.now), "control: beacon from $id was accepted")
    }

    @Test
    fun `a beacon stale on one side only does not make both ends Host`() {
        val clock = FakeClock()
        val na = node(a, { UserMode.FREE }, b, clock)
        val nb = node(b, { UserMode.MOBILE }, a, clock)
        na.tracker.record(b, UserMode.MOBILE, listOf(a), clock.now)
        nb.tracker.record(a, UserMode.FREE, listOf(b), clock.now)
        na.coord.recompute(); nb.coord.recompute()
        assertEquals(Role.Host(setOf(b)), na.coord.selfRole(), "control: A hosts while both views are fresh")
        assertEquals(Role.Client(a), nb.coord.selfRole(), "control: B joins A while both views are fresh")

        // A keeps hearing B; B misses A's beacons for as long as the link is held
        // (longer than the role hold, so the hold alone cannot paper over it).
        clock.now += window + 1
        repeat(PersistenceCoordinator.ROLE_HOLD_ROUNDS) { round ->
            beacon(na, clock, b, UserMode.MOBILE, listOf(a))
            na.coord.recompute(); nb.coord.recompute()
            assertEquals(setOf(a), nb.coord.backbonePeers, "control: B still holds the link (round $round)")
            assertEquals(Role.Host(setOf(b)), na.coord.selfRole())
            assertEquals(Role.Client(a), nb.coord.selfRole(), "B forgot A was FREE and hosted too (round $round)")
        }
    }

    @Test
    fun `a one-round mode blip does not flip the role`() {
        val clock = FakeClock()
        val nb = node(b, { UserMode.MOBILE }, a, clock)
        nb.tracker.record(a, UserMode.FREE, listOf(b), clock.now)
        nb.coord.recompute()
        assertEquals(Role.Client(a), nb.coord.selfRole())

        beacon(nb, clock, a, UserMode.MOBILE, listOf(b))   // one late/odd beacon
        nb.coord.recompute()
        assertEquals(Role.Client(a), nb.coord.selfRole(), "one round of a changed view flipped the role")

        beacon(nb, clock, a, UserMode.FREE, listOf(b))
        nb.coord.recompute()
        assertEquals(Role.Client(a), nb.coord.selfRole())
    }

    @Test
    fun `a lasting change does switch the role once the hold has passed`() {
        val clock = FakeClock()
        val nb = node(b, { UserMode.MOBILE }, a, clock)
        nb.tracker.record(a, UserMode.FREE, listOf(b), clock.now)
        nb.coord.recompute()
        assertEquals(Role.Client(a), nb.coord.selfRole())

        beacon(nb, clock, a, UserMode.MOBILE, listOf(b))
        val seen = (1..PersistenceCoordinator.ROLE_HOLD_ROUNDS).map { nb.coord.recompute(); nb.coord.selfRole() }
        assertEquals(Role.Host(setOf(a)), seen.last(), "a lasting change never took effect: $seen")
    }

    @Test
    fun `a first role is taken at once`() {
        val clock = FakeClock()
        val nb = node(b, { UserMode.MOBILE }, a, clock)
        nb.tracker.record(a, UserMode.FREE, listOf(b), clock.now)
        nb.coord.recompute()
        assertEquals(Role.Client(a), nb.coord.selfRole(), "joining the backbone waited out a hold")
    }
}
