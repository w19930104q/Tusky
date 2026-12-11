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
import com.keylesspalace.tusky.components.timeline.util.ifExpected
import com.keylesspalace.tusky.util.HttpHeaderLink
import com.keylesspalace.tusky.util.isLessThanOrEqual
import com.keylesspalace.tusky.util.toViewData
import com.keylesspalace.tusky.viewdata.StatusViewData
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

@OptIn(ExperimentalPagingApi::class)
class NetworkTimelineRemoteMediator(
    private val viewModel: NetworkTimelineViewModel,
    private val operationMutex: Mutex = Mutex()
) : RemoteMediator<String, StatusViewData>() {

    private val statusIds = mutableSetOf<String>()

    init {
        if (viewModel.kind == TimelineViewModel.Kind.PUBLIC_TRENDING_STATUSES) {
            statusIds.addAll(viewModel.statusData.map { it.id })
        }
    }

    override suspend fun load(
        loadType: LoadType,
        state: PagingState<String, StatusViewData>
    ): MediatorResult {
        return operationMutex.withLock {
            try {
                val statusResponse = when (loadType) {
                    LoadType.REFRESH -> {
                        viewModel.fetchStatusesForKind(null, null, limit = state.config.pageSize)
                    }
                    LoadType.PREPEND -> {
                        return MediatorResult.Success(endOfPaginationReached = true)
                    }
                    LoadType.APPEND -> {
                        val maxId = viewModel.nextKey
                        if (maxId != null) {
                            viewModel.fetchStatusesForKind(maxId, null, limit = state.config.pageSize)
                        } else {
                            return MediatorResult.Success(endOfPaginationReached = true)
                        }
                    }
                }

                val statuses = statusResponse.body()
                if (!statusResponse.isSuccessful || statuses == null) {
                    return MediatorResult.Error(HttpException(statusResponse))
                }

                val activeAccount = viewModel.activeAccountFlow.value!!

                // index the already cached statuses once so the loop below does not have to
                // scan the whole list for every new status (gets slow with big lists)
                val cachedStatuses: Map<String, StatusViewData.Concrete> = viewModel.statusData
                    .asSequence()
                    .mapNotNull { statusViewData -> statusViewData.asStatusOrNull() }
                    .associateBy { status -> status.id }

                // make sure a status never appears twice, even when the server sends it twice
                val distinctStatuses = statuses.distinctBy { status -> status.id }

                val data = distinctStatuses.map { status ->

                    val oldStatus = cachedStatuses[status.id]

                    val filter = oldStatus?.filter ?: status.getApplicableFilter(viewModel.kind.toFilterKind())
                    val contentShowing = oldStatus?.isShowingContent ?: status.shouldShowContent(activeAccount.alwaysShowSensitiveMedia, viewModel.kind.toFilterKind())
                    val expanded = oldStatus?.isExpanded ?: activeAccount.alwaysOpenSpoiler
                    val contentCollapsed = oldStatus?.isCollapsed != false

                    status.toViewData(
                        isShowingContent = contentShowing,
                        isExpanded = expanded,
                        isCollapsed = contentCollapsed,
                        filter = filter,
                    )
                }

                if (loadType == LoadType.REFRESH && viewModel.statusData.isNotEmpty()) {
                    if (distinctStatuses.isNotEmpty()) {
                    /* Remove all cached items that are covered by the refreshed window, so items
                       that were deleted on the server disappear and nothing gets duplicated.
                       For timelines ordered by id this is everything from the oldest fetched
                       status upwards (placeholders in that window are covered by the fetch and
                       therefore removed as well). For timelines that are not ordered by id only
                       exact overlaps can be removed. */
                        val fetchedIds = distinctStatuses.mapTo(HashSet()) { status -> status.id }
                        val hadOverlap = viewModel.statusData.any { statusViewData ->
                            statusViewData.id in fetchedIds
                        }

                        if (viewModel.kind.isOrderedById) {
                            val oldestFetchedId = distinctStatuses.last().id
                            viewModel.statusData.removeAll { statusViewData ->
                                oldestFetchedId.isLessThanOrEqual(statusViewData.id)
                            }
                        } else {
                            viewModel.statusData.removeAll { statusViewData ->
                                statusViewData.id in fetchedIds
                            }
                        }

                        if (viewModel.kind == TimelineViewModel.Kind.PUBLIC_TRENDING_STATUSES) {
                            statusIds.addAll(data.map { it.id })
                        }

                        viewModel.statusData.addAll(0, data)

                        if (!hadOverlap) {
                            viewModel.statusData[data.size - 1] = StatusViewData.LoadMore(distinctStatuses.last().id, false)
                        }
                    } else {
                        // the server returned no statuses at all, so everything cached is stale
                        viewModel.statusData.clear()
                    }
                } else {
                    val linkHeader = statusResponse.headers()["Link"]
                    val links = HttpHeaderLink.parse(linkHeader)
                    val next = HttpHeaderLink.findByRelationType(links, "next")

                    // never insert statuses that are already in the timeline - some servers
                    // return overlapping pages, which would otherwise show posts twice
                    val existingIds = viewModel.statusData.mapTo(HashSet()) { statusViewData -> statusViewData.id }
                    var filteredData = data.filter { statusViewData -> statusViewData.id !in existingIds }

                    if (viewModel.kind == TimelineViewModel.Kind.PUBLIC_TRENDING_STATUSES) {
                        // Trending statuses use offset for paging, not IDs. If a new status has been added to the remote
                        // feed after we performed the initial fetch, then the feed will have moved, but our offset won't.
                        // As a result, we'd get repeat statuses. This addresses that.
                        filteredData = filteredData.filter { !statusIds.contains(it.id) }
                        statusIds.addAll(filteredData.map { it.id })

                        viewModel.nextKey = next?.uri?.getQueryParameter("offset")
                    } else {
                        viewModel.nextKey = next?.uri?.getQueryParameter("max_id")
                    }

                    viewModel.statusData.addAll(filteredData)
                }

                viewModel.currentSource?.invalidate()
                return MediatorResult.Success(endOfPaginationReached = statuses.isEmpty())
            } catch (e: Exception) {
                return ifExpected(e) {
                    Log.w(TAG, "Failed to load timeline", e)
                    MediatorResult.Error(e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "NetworkTimelineRM"
    }
}

/** Whether the timeline is sorted by status id, newest first. */
private val TimelineViewModel.Kind.isOrderedById: Boolean
    get() = when (this) {
        TimelineViewModel.Kind.HOME,
        TimelineViewModel.Kind.PUBLIC_LOCAL,
        TimelineViewModel.Kind.PUBLIC_FEDERATED,
        TimelineViewModel.Kind.TAG,
        TimelineViewModel.Kind.USER,
        TimelineViewModel.Kind.USER_WITH_REPLIES,
        TimelineViewModel.Kind.LIST -> true

        TimelineViewModel.Kind.USER_PINNED,
        TimelineViewModel.Kind.FAVOURITES,
        TimelineViewModel.Kind.BOOKMARKS,
        TimelineViewModel.Kind.PUBLIC_TRENDING_STATUSES -> false
    }
