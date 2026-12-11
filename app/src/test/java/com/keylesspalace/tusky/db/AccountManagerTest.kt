package com.keylesspalace.tusky.db

import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.keylesspalace.tusky.db.entity.AccountEntity
import com.keylesspalace.tusky.db.entity.DraftAttachment
import com.keylesspalace.tusky.db.entity.DraftEntity
import com.keylesspalace.tusky.di.NetworkModule
import com.keylesspalace.tusky.entity.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.annotation.Config

@Config(sdk = [34])
@RunWith(AndroidJUnit4::class)
class AccountManagerTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences: SharedPreferences = mock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var db: AppDatabase
    private lateinit var accountManager: AccountManager

    private val accountA = AccountEntity(
        id = 1,
        domain = "a.example",
        accessToken = "token-a",
        clientId = "client-a",
        clientSecret = "secret-a",
        isActive = true,
        accountId = "server-a",
        username = "alice"
    )

    private val accountB = AccountEntity(
        id = 2,
        domain = "b.example",
        accessToken = "token-b",
        clientId = "client-b",
        clientSecret = "secret-b",
        isActive = false,
        accountId = "server-b",
        username = "bob"
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addTypeConverter(Converters(NetworkModule.providesMoshi()))
            .build()

        runBlocking {
            db.accountDao().insertOrReplace(accountA)
            db.accountDao().insertOrReplace(accountB)
            db.draftDao().insertOrReplace(draft(id = 1, accountId = accountA.id, content = "A draft"))
            db.draftDao().insertOrReplace(draft(id = 2, accountId = accountB.id, content = "B draft"))
        }

        accountManager = AccountManager(db, preferences, scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun switchPublishesNewAccountBeforeActivityReadsManager() = runTest {
        val switchedAccount = accountManager.setActiveAccount(accountB.id)

        assertNotNull(switchedAccount)
        assertEquals(accountB.id, accountManager.activeAccount?.id)
        assertEquals(accountB.id, accountManager.activeAccountId.value)
        assertEquals(accountB.id, accountManager.accounts.first().id)
        assertEquals(
            listOf(accountB.id, accountA.id),
            accountManager.accounts.map { it.id }
        )

        val storedAccounts = db.accountDao().getAllAccounts()
        assertTrue(storedAccounts.single { it.id == accountB.id }.isActive)
        assertFalse(storedAccounts.single { it.id == accountA.id }.isActive)

        val currentDrafts = db.draftDao().loadDrafts(accountManager.activeAccount!!.id)
        assertEquals(listOf("B draft"), currentDrafts.map { it.content })
    }

    @Test
    fun switchingToUnknownAccountLeavesCurrentAccount() = runTest {
        assertNull(accountManager.setActiveAccount(99L))

        assertEquals(accountA.id, accountManager.activeAccount?.id)
        assertTrue(db.accountDao().getAllAccounts().single { it.id == accountA.id }.isActive)
    }

    @Test
    fun removingActiveAccountPublishesRemainingAccount() = runTest {
        val remainingAccount = accountManager.remove(accountA)

        assertEquals(accountB.id, remainingAccount?.id)
        assertEquals(accountB.id, accountManager.activeAccount?.id)
        assertEquals(
            listOf("B draft"),
            db.draftDao().loadDrafts(accountManager.activeAccount!!.id).map { it.content }
        )
    }

    private fun draft(id: Int, accountId: Long, content: String) = DraftEntity(
        id = id,
        accountId = accountId,
        inReplyToId = null,
        content = content,
        contentWarning = null,
        sensitive = false,
        visibility = Status.Visibility.PUBLIC,
        attachments = emptyList<DraftAttachment>(),
        poll = null,
        failedToSend = false,
        failedToSendNew = false,
        scheduledAt = null,
        language = null,
        statusId = null
    )
}
