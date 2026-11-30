package com.rumor.mesh.simulator.engine

import com.rumor.mesh.core.crypto.CryptoManager
import com.rumor.mesh.core.crypto.CryptoManager.toBase64
import com.rumor.mesh.core.model.MessagePayload
import com.rumor.mesh.core.model.RoomAction
import com.rumor.mesh.core.model.RoomActionKind
import com.rumor.mesh.core.model.RoomInvite
import com.rumor.mesh.core.model.RoomMembershipPolicy
import com.rumor.mesh.core.model.RoomPostingPolicy
import com.rumor.mesh.core.model.RumorMessage
import com.rumor.mesh.core.model.roomActionSignableBytes
import com.rumor.mesh.core.model.roomInviteSignableBytes
import com.rumor.mesh.core.data.memory.InMemoryContactRepository
import com.rumor.mesh.core.data.memory.InMemoryMessageRepository
import com.rumor.mesh.core.protocol.DuplicateFilter
import com.rumor.mesh.core.protocol.MessageStore
import com.rumor.mesh.core.protocol.PeerExchangeResult
import com.rumor.mesh.core.protocol.RoomId
import com.rumor.mesh.core.wire.WireJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * O112: a room invite or ban names a userId a moderator typed or pasted. One that
 * is not a userId (wrong case or length, `|`, SQL, a null-like) must enter no
 * roster: refused when composed, and dropped by receivers even when a moderator
 * signs it, since a modified client skips the compose check.
 */
class RoomUserIdShapeTest {

    private val valid = "a".repeat(64)
    private val hostile = listOf(
        "A".repeat(64), "a".repeat(63), "a".repeat(65), "null", "",
        "'; DROP TABLE room_members;--", "a".repeat(32) + "|" + "a".repeat(31),
    )

    @Test
    fun composeRefusesAnInviteOrBanForANonUserId() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val mod = SimNode(0, scope)
            mod.gossipEngine.composeRoomCreate("shape", "lab", RoomMembershipPolicy.INVITE, RoomPostingPolicy.MEMBER_ONLY, false)!!
            val roomId = RoomId.derive(mod.userId, "shape")
            val far = System.currentTimeMillis() + 60_000
            for (bad in hostile) {
                assertNull("invite for <$bad> composed", mod.gossipEngine.composeRoomInvite(roomId, bad, "", far))
                assertNull("ban for <$bad> composed", mod.gossipEngine.composeRoomAction(roomId, RoomActionKind.BAN_USER, bad))
                assertFalse("<$bad> entered the moderator's roster", mod.roomRepo.isMember(roomId, bad))
            }
            // Control: the same calls with a real userId go through.
            assert(mod.gossipEngine.composeRoomInvite(roomId, valid, "", far) != null)
            assert(mod.gossipEngine.composeRoomAction(roomId, RoomActionKind.BAN_USER, valid) != null)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun receiversDropAModeratorSignedInviteOrBanForANonUserId() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val mod = SimNode(0, scope)
            val late = SimNode(1, scope)
            val e = mod.gossipEngine
            val create = e.composeRoomCreate("shape", "lab", RoomMembershipPolicy.INVITE, RoomPostingPolicy.MEMBER_ONLY, false)!!
            val roomId = RoomId.derive(mod.userId, "shape")
            val far = System.currentTimeMillis() + 60_000
            val inviteTemplate = e.composeRoomInvite(roomId, valid, "", far)!!
            val banTemplate = e.composeRoomAction(roomId, RoomActionKind.BAN_USER, valid)!!
            val key = mod.identityProvider.identity.value!!.privateKeyBytes
            val signer = MessageStore(InMemoryMessageRepository(), InMemoryContactRepository(), DuplicateFilter())

            // What a modified client would send: the moderator's own key signs both layers.
            fun resign(template: RumorMessage, id: String, payloadJson: String): RumorMessage {
                val unsigned = template.copy(id = id, payload = MessagePayload(template.payload!!.contentType, payloadJson), signature = "")
                return unsigned.copy(signature = CryptoManager.sign(signer.signableBytes(unsigned), key).toBase64())
            }
            fun invite(i: Int, target: String): RumorMessage {
                val inv = WireJson.decodeFromString<RoomInvite>(inviteTemplate.payload!!.content).copy(invitedUserId = target)
                val sig = CryptoManager.sign(roomInviteSignableBytes(inv.roomId, target, inv.encryptedRoomKey, inv.expiresAtMs, inv.moderatorId), key)
                return resign(inviteTemplate, "inv$i".padEnd(32, '0'), WireJson.encodeToString(inv.copy(moderatorSignature = sig.toBase64())))
            }
            fun ban(i: Int, target: String): RumorMessage {
                val a = WireJson.decodeFromString<RoomAction>(banTemplate.payload!!.content).copy(target = target)
                val sig = CryptoManager.sign(roomActionSignableBytes(a.roomId, a.kind, target, a.reason, a.moderatorId, a.takenAtMs), key)
                return resign(banTemplate, "ban$i".padEnd(32, '0'), WireJson.encodeToString(a.copy(moderatorSignature = sig.toBase64())))
            }

            // Two users: a ban also removes membership.
            val invited = "c".repeat(64)
            val banned = "d".repeat(64)
            val msgs = listOf(create, invite(99, invited), ban(99, banned)) +
                hostile.flatMapIndexed { i, bad -> listOf(invite(i, bad), ban(i, bad)) }
            late.deliverExchange(PeerExchangeResult(mod.userId, msgs, emptyList(), emptyMap(), 1L))

            // Control: the re-signing harness produces ops receivers accept.
            awaitUntil(what = "the re-signed control invite applies") { late.roomRepo.isMember(roomId, invited) }
            awaitUntil(what = "the re-signed control ban applies") { late.roomRepo.isBanned(roomId, banned) }
            delay(200)
            for (bad in hostile) {
                assertFalse("a signed invite put <$bad> in the roster", late.roomRepo.isMember(roomId, bad))
                assertFalse("a signed ban put <$bad> in the ban list", late.roomRepo.isBanned(roomId, bad))
            }
        } finally {
            scope.cancel()
        }
    }
}
