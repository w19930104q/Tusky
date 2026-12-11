package com.keylesspalace.tusky.appstore

import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.keylesspalace.tusky.components.timeline.fakeStatus
import com.keylesspalace.tusky.db.AppDatabase
import com.keylesspalace.tusky.db.Converters
import com.keylesspalace.tusky.db.entity.AccountEntity
import com.keylesspalace.tusky.di.NetworkModule
import com.keylesspalace.tusky.entity.Attachment
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.annotation.Config

@Config(sdk = [34])
@RunWith(AndroidJUnit4::class)
class CacheUpdaterTest {

    private lateinit var db: AppDatabase

    private val moshi = NetworkModule.providesMoshi()

    @Before
    fun createDb() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addTypeConverter(Converters(moshi))
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun composedStatusIsInsertedAtHomeTopWithAllAttachments() = runBlocking {
        val account = AccountEntity(
            id = 1L,
            domain = "example.test",
            accessToken = "token",
            clientId = null,
            clientSecret = null,
            isActive = true,
            accountId = "100"
        )
        val accountManager = mock<com.keylesspalace.tusky.db.AccountManager> {
            on { activeAccount } doReturn account
        }
        val eventHub = EventHub()
        val cacheUpdater = CacheUpdater(
            eventHub = eventHub,
            accountManager = accountManager,
            appDatabase = db,
            moshi = moshi
        )

        val captions = listOf("caption one", "caption two", "caption three", "caption four")
        val attachments = captions.mapIndexed { index, caption ->
            Attachment(
                id = "media-${index + 1}",
                url = "https://example.test/media/${index + 1}.jpg",
                previewUrl = "https://example.test/media/${index + 1}-preview.jpg",
                type = Attachment.Type.IMAGE,
                description = caption
            )
        }
        val composedStatus = fakeStatus(
            id = "new-self-post",
            authorServerId = "100",
            domain = "example.test"
        ).copy(attachments = attachments)

        eventHub.dispatch(StatusComposedEvent(composedStatus))

        withTimeout(5_000) {
            while (db.timelineDao().getHomeTimelineItemCount(account.id) == 0) {
                delay(25)
            }
        }

        assertEquals("new-self-post", db.timelineDao().getTopId(account.id))

        val pagingSource = db.timelineDao().getHomeTimeline(account.id)
        val page = pagingSource.load(
            PagingSource.LoadParams.Refresh(null, 20, false)
        ) as PagingSource.LoadResult.Page

        assertEquals(1, page.data.size)
        val timelineItem = page.data.single()
        assertEquals("new-self-post", timelineItem.id)
        assertEquals(4, timelineItem.status?.attachments?.size)
        assertEquals(captions, timelineItem.status?.attachments?.map { it.description })
        assertEquals(
            "https://example.test/media/4.jpg",
            timelineItem.status?.attachments?.get(3)?.url
        )

        cacheUpdater.stop()
    }
}
