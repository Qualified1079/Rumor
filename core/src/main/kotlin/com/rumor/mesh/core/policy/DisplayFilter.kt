package com.rumor.mesh.core.policy

import com.rumor.mesh.core.block.BlockManager
import com.rumor.mesh.core.data.ContactRepository
import com.rumor.mesh.core.model.RumorMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * O259 — what the user sees of the stored messages. Every message screen reads
 * the store through this. The inbox check in GossipEngine covers live events
 * only; by then the message is stored, so a screen reading the store directly
 * shows blocked senders.
 *
 * Display only: nothing is dropped from storage, offers or relay, so unblocking
 * brings the messages back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DisplayFilter(
    private val blockManager: BlockManager,
    private val inboxFilter: InboxFilter,
    contactRepo: ContactRepository,
) {
    // The policy verdict depends on who is a contact or friend. Reduced to that,
    // so last-seen updates don't re-filter every screen.
    private val trust = contactRepo.observeAll()
        .map { contacts -> contacts.associate { it.userId to it.friended } }
        .distinctUntilChanged()

    /**
     * Up to [target] visible messages from [query], in its order. The query is
     * limited before hidden messages are removed, so when they crowd out the rest
     * it is re-run with a larger limit; otherwise blocking a flooder would leave
     * an empty screen instead of the posts behind the flood.
     */
    fun visible(target: Int, query: (limit: Int) -> Flow<List<RumorMessage>>): Flow<List<RumorMessage>> {
        val window = MutableStateFlow(target)
        return combine(
            window.flatMapLatest { limit -> query(limit).map { limit to it } },
            blockManager.blocked,
            inboxFilter.policy,
            trust,
        ) { (limit, stored), blocked, _, _ ->
            val shown = stored.filter {
                it.senderId !in blocked && it.recipientId !in blocked && inboxFilter.allowsInbox(it)
            }
            if (shown.size < target && stored.size >= limit && limit < MAX_WINDOW) {
                window.value = minOf(limit * 4, MAX_WINDOW)
                null
            } else {
                shown.take(target)
            }
        }.filterNotNull()
    }

    companion object {
        /** Bounds the rows held in memory for one screen. */
        const val MAX_WINDOW = 10_000
    }
}
