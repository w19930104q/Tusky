package com.keylesspalace.tusky.db.dao

import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.keylesspalace.tusky.db.AppDatabase
import com.keylesspalace.tusky.db.Converters
import com.keylesspalace.tusky.db.entity.DraftAttachment
import com.keylesspalace.tusky.db.entity.DraftEntity
import com.keylesspalace.tusky.di.NetworkModule
import com.keylesspalace.tusky.entity.NewPoll
import com.keylesspalace.tusky.entity.Status
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@Config(sdk = [34])
@RunWith(AndroidJUnit4::class)
class DraftDaoTest {
    private lateinit var draftDao: DraftDao
    private lateinit var db: AppDatabase

    private val moshi = NetworkModule.providesMoshi()

    @Before
    fun createDb() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addTypeConverter(Converters(moshi))
            .allowMainThreadQueries()
            .build()
        draftDao = db.draftDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun draftsAreLoadedOnlyForRequestedAccount() = runTest {
        val firstDraft = draftDao.insertOrReplace(
            draft(
                accountId = 1,
                content = "first",
                inReplyToId = "reply-1",
                attachments = listOf(
                    DraftAttachment(
                        uriString = "content://media/account-1-image",
                        description = "first image description",
                        focus = null,
                        type = DraftAttachment.Type.IMAGE
                    )
                )
            )
        )
        draftDao.insertOrReplace(draft(accountId = 2, content = "second", inReplyToId = "reply-2"))

        val drafts = draftDao.loadDrafts(1)

        assertEquals(listOf(firstDraft.toInt()), drafts.map { it.id })
        assertEquals(listOf("first"), drafts.map { it.content })
        assertEquals(listOf("reply-1"), drafts.map { it.inReplyToId })
        assertEquals("content://media/account-1-image", drafts.single().attachments.single().uriString)
        assertEquals("first image description", drafts.single().attachments.single().description)
        assertEquals(NewPoll(options = listOf("option"), expiresIn = 300, multiple = false), drafts.single().poll)
    }

    @Test
    fun pagingSourceIsScopedToRequestedAccount() = runTest {
        draftDao.insertOrReplace(draft(accountId = 1, content = "first"))
        draftDao.insertOrReplace(draft(accountId = 2, content = "second"))

        val loadResult = draftDao.draftsPagingSource(1)
            .load(PagingSource.LoadParams.Refresh(null, 20, false))

        assertEquals(listOf("first"), (loadResult as PagingSource.LoadResult.Page).data.map { it.content })
    }

    @Test
    fun findAndDeleteRequireMatchingAccount() = runTest {
        val firstDraftId = draftDao.insertOrReplace(draft(accountId = 1, content = "first"))
        val secondDraftId = draftDao.insertOrReplace(draft(accountId = 2, content = "second"))

        assertNull(draftDao.find(firstDraftId.toInt(), accountId = 2))
        assertEquals(0, draftDao.delete(firstDraftId.toInt(), accountId = 2))
        assertEquals(secondDraftId, draftDao.find(secondDraftId.toInt(), accountId = 2)?.id?.toLong())

        assertEquals(1, draftDao.delete(firstDraftId.toInt(), accountId = 1))

        assertNull(draftDao.find(firstDraftId.toInt(), accountId = 1))
        assertEquals(secondDraftId, draftDao.find(secondDraftId.toInt(), accountId = 2)?.id?.toLong())
    }

    private fun draft(
        accountId: Long,
        content: String,
        inReplyToId: String? = "reply-$accountId",
        attachments: List<DraftAttachment> = emptyList()
    ) = DraftEntity(
        accountId = accountId,
        inReplyToId = inReplyToId,
        content = content,
        contentWarning = "warning-$accountId",
        sensitive = false,
        visibility = Status.Visibility.PUBLIC,
        attachments = attachments,
        poll = NewPoll(options = listOf("option"), expiresIn = 300, multiple = false),
        failedToSend = false,
        failedToSendNew = false,
        scheduledAt = null,
        language = null,
        statusId = null
    )
}
