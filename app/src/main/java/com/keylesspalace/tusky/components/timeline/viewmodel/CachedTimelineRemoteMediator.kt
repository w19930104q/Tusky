/* Copyright 2021 Tusky Contributors
 *
 * This file is a part of Tusky.
 *
 * This program is free software; you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation; either version 3 of the
 * License, or (at your option) any later version.
 *
 * Tusky is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even
 * the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Tusky; if not,
 * see <http://www.gnu.org/licenses>. */

package com.keylesspalace.tusky.components.timeline.viewmodel

import android.util.Log
import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.PagingState
import androidx.paging.RemoteMediator
import androidx.room.withTransaction
import com.keylesspalace.tusky.components.timeline.LoadMorePlaceholder
import com.keylesspalace.tusky.components.timeline.toEntity
import com.keylesspalace.tusky.components.timeline.util.ifExpected
import com.keylesspalace.tusky.db.AppDatabase
import com.keylesspalace.tusky.db.entity.AccountEntity
import com.keylesspalace.tusky.db.entity.HomeTimelineData
import com.keylesspalace.tusky.db.entity.HomeTimelineEntity
import com.keylesspalace.tusky.db.entity.TimelineStatusEntity
import com.keylesspalace.tusky.entity.Status
import com.keylesspalace.tusky.network.MastodonApi
import com.keylesspalace.tusky.util.isLessThan
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

@OptIn(ExperimentalPagingApi::class)
class CachedTimelineRemoteMediator(
    private val viewModel: CachedTimelineViewModel,
    private val api: MastodonApi,
    private val db: AppDatabase,
    private val operationMutex: Mutex = Mutex(),
) : RemoteMediator<Int, HomeTimelineData>() {

    private var initialRefresh = false

    private val timelineDao = db.timelineDao()
    private val statusDao = db.timelineStatusDao()
    private val accountDao = db.timelineAccountDao()

    override suspend fun load(
        loadType: LoadType,
        state: PagingState<Int, HomeTimelineData>
    ): MediatorResult {
        return operationMutex.withLock {
            val activeAccount = viewModel.activeAccountFlow.value
            if (activeAccount == null) {
                return MediatorResult.Success(endOfPaginationReached = true)
            }

            try {
                var dbEmpty = false

                val isFirstRefreshLoad = !initialRefresh && loadType == LoadType.REFRESH

            /* The id of the item at the top of the cache before a refresh. Needed to reconcile
               the cache with the server: everything cached above the newest fetched status was
               deleted on the server and must be removed. */
                var cachedTopId: String? = null

                val topPlaceholderId = if (loadType == LoadType.REFRESH) {
                    timelineDao.getTopPlaceholderId(activeAccount.id)
                } else {
                    null // don't execute the query if it is not needed
                }

                if (!initialRefresh && loadType == LoadType.REFRESH) {
                    val topId = timelineDao.getTopId(activeAccount.id)
                    topId?.let { topId ->
                        val statusResponse = api.homeTimeline(
                            maxId = topId,
                            // so already existing placeholders don't get accidentally overwritten
                            sinceId = topPlaceholderId,
                            limit = state.config.pageSize
                        )

                        val statuses = statusResponse.body()
                        if (statusResponse.isSuccessful && statuses != null) {
                            db.withTransaction {
                                replaceStatusRange(statuses, state, activeAccount)
                            }
                        }
                    }
                    initialRefresh = true
                    dbEmpty = topId == null
                }

                val statusResponse = when (loadType) {
                    LoadType.REFRESH -> {
                        cachedTopId = timelineDao.getTopId(activeAccount.id)
                        api.homeTimeline(sinceId = topPlaceholderId, limit = state.config.pageSize)
                    }
                    LoadType.PREPEND -> {
                        return MediatorResult.Success(endOfPaginationReached = true)
                    }
                    LoadType.APPEND -> {
                    /* The id of the last timeline item. This is always an id that exists on the
                       server, even when the item is a placeholder or a reblog (in which case
                       status?.serverId would be null or the id of the original status, both of
                       which would load the wrong page). */
                        val maxId = state.pages.findLast { it.data.isNotEmpty() }?.data?.lastOrNull()?.id
                        api.homeTimeline(maxId = maxId, limit = state.config.pageSize)
                    }
                }

                val statuses = statusResponse.body()
                if (!statusResponse.isSuccessful || statuses == null) {
                    return MediatorResult.Error(HttpException(statusResponse))
                }

                db.withTransaction {
                    val overlappedStatuses = replaceStatusRange(
                        statuses,
                        state,
                        activeAccount,
                        deleteUpTo = cachedTopId
                    )

                    if (loadType == LoadType.REFRESH && statuses.isEmpty() && !isFirstRefreshLoad) {
                        // A later refresh used the same newest-first query and the server has no
                        // items in the requested window. Reconcile the cached window instead of
                        // leaving deleted posts behind. The first mediator load keeps its existing
                        // two-call initialization behaviour, whose preceding call may still have
                        // reconciled the top of the cache.
                        if (topPlaceholderId == null) {
                            timelineDao.removeAllHomeTimelineItems(activeAccount.id)
                        } else {
                            cachedTopId?.let { topId ->
                                timelineDao.deleteRange(activeAccount.id, topPlaceholderId, topId)
                            }
                        }
                    }

                /* In case we loaded a whole page and there was no overlap with existing statuses,
                   we insert a placeholder because there might be even more unknown statuses */
                    if (loadType == LoadType.REFRESH && overlappedStatuses == 0 && statuses.size == state.config.pageSize && !dbEmpty) {
                    /* This overrides the last of the newly loaded statuses with a placeholder
                       to guarantee the placeholder has an id that exists on the server as not all
                       servers handle client generated ids as expected */
                        timelineDao.insertHomeTimelineItem(
                            LoadMorePlaceholder(statuses.last().id, loading = false).toEntity(activeAccount.id)
                        )
                    }
                }
                return MediatorResult.Success(endOfPaginationReached = statuses.isEmpty())
            } catch (e: Exception) {
                return ifExpected(e) {
                    Log.w(TAG, "Failed to load timeline", e)
                    MediatorResult.Error(e)
                }
            }
        }
    }

    /**
     * Deletes all statuses in a given range and inserts new statuses.
     * This is necessary so statuses that have been deleted on the server are cleaned up.
     * Should be run in a transaction as it executes multiple db updates
     * @param statuses the new statuses
     * @param deleteUpTo the id of the topmost cached item, if known. When it is higher than the
     * newest fetched status, the cached items above the fetched statuses were deleted on the
     * server, so the deletion range is extended up to this id. Placeholders are never affected
     * because they always have an id below the oldest fetched status.
     * @return the number of old statuses that have been cleared from the database
     */
    private suspend fun replaceStatusRange(
        statuses: List<Status>,
        state: PagingState<Int, HomeTimelineData>,
        activeAccount: AccountEntity,
        deleteUpTo: String? = null
    ): Int {
        val overlappedStatuses = if (statuses.isNotEmpty()) {
            val overlapped = timelineDao.deleteRange(activeAccount.id, statuses.last().id, statuses.first().id)
            if (deleteUpTo != null && statuses.first().id.isLessThan(deleteUpTo)) {
                /* Cached items above the fetched range are not on the server anymore (otherwise
                   they would have been part of the response), so they were deleted there and
                   have to be cleaned up here as well. Placeholders are never affected because
                   their ids are below the oldest fetched status. */
                timelineDao.deleteRange(activeAccount.id, statuses.first().id, deleteUpTo)
            }
            overlapped
        } else {
            0
        }

        // index the already cached statuses once so the loop below does not have to
        // scan all loaded pages for every new status (gets slow with big caches)
        val cachedStatuses: Map<String, TimelineStatusEntity> = state.pages.asSequence()
            .flatMap { page -> page.data.asSequence() }
            .mapNotNull { timelineData -> timelineData.status }
            .associateBy { status -> status.serverId }

        for (status in statuses) {
            accountDao.insert(status.account.toEntity(activeAccount.id))
            status.reblog?.account?.toEntity(activeAccount.id)?.let { rebloggedAccount ->
                accountDao.insert(rebloggedAccount)
            }

            // check if we already have one of the newly loaded statuses cached locally
            // in case we do, copy the local state (expanded, contentShowing, contentCollapsed) over so it doesn't get lost
            val oldStatus: TimelineStatusEntity? = cachedStatuses[status.actionableId]

            val expanded = oldStatus?.expanded ?: activeAccount.alwaysOpenSpoiler
            val contentShowing = oldStatus?.contentShowing ?: status.shouldShowContent(activeAccount.alwaysShowSensitiveMedia, viewModel.kind.toFilterKind())
            val contentCollapsed = oldStatus?.contentCollapsed != false

            statusDao.insert(
                status.actionableStatus.toEntity(
                    tuskyAccountId = activeAccount.id,
                    expanded = expanded,
                    contentShowing = contentShowing,
                    contentCollapsed = contentCollapsed
                )
            )
            timelineDao.insertHomeTimelineItem(
                HomeTimelineEntity(
                    tuskyAccountId = activeAccount.id,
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
        return overlappedStatuses
    }

    companion object {
        private const val TAG = "CachedTimelineRM"
    }
}
