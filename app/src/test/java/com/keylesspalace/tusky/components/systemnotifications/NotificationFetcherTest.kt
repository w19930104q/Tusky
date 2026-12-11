package com.keylesspalace.tusky.components.systemnotifications

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.keylesspalace.tusky.appstore.EventHub
import com.keylesspalace.tusky.db.AccountManager
import com.keylesspalace.tusky.db.entity.AccountEntity
import com.keylesspalace.tusky.entity.Notification
import com.keylesspalace.tusky.network.MastodonApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.robolectric.annotation.Config
import retrofit2.Response

@Config(sdk = [34])
@RunWith(AndroidJUnit4::class)
class NotificationFetcherTest {

    private val accountA = AccountEntity(
        id = 1,
        domain = "a.example",
        accessToken = "token-a",
        clientId = "client-a",
        clientSecret = "secret-a",
        isActive = true,
        accountId = "server-a"
    )

    private val accountB = AccountEntity(
        id = 2,
        domain = "b.example",
        accessToken = "token-b",
        clientId = "client-b",
        clientSecret = "secret-b",
        isActive = false,
        accountId = "server-b"
    )

    private val api: MastodonApi = mock {
        onBlocking { markersWithAuth(any(), any(), any()) } doReturn emptyMap()
        onBlocking { notificationsWithAuth(any(), any(), anyOrNull()) } doReturn
            Response.success(emptyList<Notification>())
    }

    private val accountManager: AccountManager = mock {
        on { activeAccount } doReturn accountA
        on { getAccountById(accountA.id) } doReturn accountA
        on { getAccountById(accountB.id) } doReturn accountB
    }

    private val notificationService: NotificationService = mock {
        onBlocking { filterNotification(any(), any()) } doReturn true
    }

    private val eventHub: EventHub = mock()

    private val fetcher = NotificationFetcher(
        mastodonApi = api,
        accountManager = accountManager,
        eventHub = eventHub,
        notificationService = notificationService
    )

    @Test
    fun periodicFetchWithoutAccountIdOnlyUsesActiveAccount() = runTest {
        fetcher.fetchAndShow(accountId = null)

        verifyBlocking(api) {
            notificationsWithAuth(
                auth = eq("Bearer ${accountA.accessToken}"),
                domain = eq(accountA.domain),
                minId = anyOrNull()
            )
        }
        verifyBlocking(api, never()) {
            notificationsWithAuth(
                auth = eq("Bearer ${accountB.accessToken}"),
                domain = eq(accountB.domain),
                minId = anyOrNull()
            )
        }
        verifyBlocking(notificationService) { show(eq(accountA), any()) }
        verifyBlocking(notificationService, never()) { show(eq(accountB), any()) }
    }

    @Test
    fun oneTimePushFetchUsesTheAccountNamedByWorkInput() = runTest {
        fetcher.fetchAndShow(accountId = accountB.id)

        verifyBlocking(api) {
            notificationsWithAuth(
                auth = eq("Bearer ${accountB.accessToken}"),
                domain = eq(accountB.domain),
                minId = anyOrNull()
            )
        }
        verifyBlocking(notificationService) { show(eq(accountB), any()) }
        verifyBlocking(notificationService, never()) { show(eq(accountA), any()) }
    }
}
