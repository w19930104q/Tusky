package com.keylesspalace.tusky.appstore

import androidx.room.withTransaction
import com.keylesspalace.tusky.components.timeline.toEntity
import com.keylesspalace.tusky.db.AccountManager
import com.keylesspalace.tusky.db.AppDatabase
import com.keylesspalace.tusky.db.entity.HomeTimelineEntity
import com.keylesspalace.tusky.entity.Filter
import com.keylesspalace.tusky.entity.Status
import com.squareup.moshi.Moshi
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Updates the database cache in response to events.
 * This is important for the home timeline and notifications to be up to date.
 */
class CacheUpdater @Inject constructor(
    eventHub: EventHub,
    private val accountManager: AccountManager,
    private val appDatabase: AppDatabase,
    moshi: Moshi
) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val timelineDao = appDatabase.timelineDao()
    private val statusDao = appDatabase.timelineStatusDao()
    private val accountDao = appDatabase.timelineAccountDao()
    private val notificationsDao = appDatabase.notificationsDao()

    init {
        scope.launch {
            eventHub.events.collect { event ->
                val activeAccount = accountManager.activeAccount ?: return@collect
                val tuskyAccountId = activeAccount.id
                when (event) {
                    is StatusChangedEvent -> statusDao.update(tuskyAccountId = tuskyAccountId, status = event.status)
                    is StatusComposedEvent -> upsertComposedStatus(event.status, tuskyAccountId)
                    is UnfollowEvent -> timelineDao.removeStatusesAndReblogsByUser(tuskyAccountId, event.accountId)
                    is BlockEvent -> removeAllByUser(tuskyAccountId, event.accountId)
                    is MuteEvent -> removeAllByUser(tuskyAccountId, event.accountId)

                    is DomainMuteEvent -> {
                        timelineDao.deleteAllFromInstance(tuskyAccountId, event.instance)
                        notificationsDao.deleteAllFromInstance(tuskyAccountId, event.instance)
                    }

                    is StatusDeletedEvent -> {
                        timelineDao.deleteAllWithStatus(tuskyAccountId, event.statusId)
                        notificationsDao.deleteAllWithStatus(tuskyAccountId, event.statusId)
                    }

                    is PollVoteEvent -> statusDao.setVoted(tuskyAccountId, event.statusId, event.poll)
                    is PollShowResultsEvent -> statusDao.setShowResults(tuskyAccountId, event.statusId)
                }
            }
        }
    }

    private suspend fun upsertComposedStatus(status: Status, tuskyAccountId: Long) {
        val activeAccount = accountManager.activeAccount ?: return
        if (status.account.id != activeAccount.accountId) {
            return
        }

        val contentShowing = status.shouldShowContent(
            activeAccount.alwaysShowSensitiveMedia,
            Filter.Kind.HOME
        )

        appDatabase.withTransaction {
            accountDao.insert(status.account.toEntity(tuskyAccountId))
            status.reblog?.account?.let { reblogAccount ->
                accountDao.insert(reblogAccount.toEntity(tuskyAccountId))
            }
            statusDao.insert(
                status.actionableStatus.toEntity(
                    tuskyAccountId = tuskyAccountId,
                    expanded = activeAccount.alwaysOpenSpoiler,
                    contentShowing = contentShowing,
                    contentCollapsed = true
                )
            )
            timelineDao.insertHomeTimelineItem(
                HomeTimelineEntity(
                    tuskyAccountId = tuskyAccountId,
                    id = status.id,
                    statusId = status.actionableId,
                    reblogAccountId = if (status.reblog != null) {
                        status.account.id
                    } else {
                        null
                    }
                )
            )
        }
    }

    private suspend fun removeAllByUser(tuskyAccountId: Long, accountId: String) {
        timelineDao.removeAllByUser(tuskyAccountId, accountId)
        notificationsDao.removeAllByUser(tuskyAccountId, accountId)
    }

    fun stop() {
        this.scope.cancel()
    }
}
