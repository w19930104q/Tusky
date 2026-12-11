package com.keylesspalace.tusky.components.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.keylesspalace.tusky.appstore.EventHub
import com.keylesspalace.tusky.components.drafts.DraftHelper
import com.keylesspalace.tusky.components.instanceinfo.InstanceInfoRepository
import com.keylesspalace.tusky.db.AccountManager
import com.keylesspalace.tusky.db.entity.AccountEntity
import com.keylesspalace.tusky.entity.Status
import com.keylesspalace.tusky.network.MastodonApi
import com.keylesspalace.tusky.service.ServiceClient
import com.keylesspalace.tusky.service.StatusToSend
import com.keylesspalace.tusky.settings.DefaultReplyVisibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.coEvery
import org.mockito.kotlin.coVerify
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.milliseconds

@Config(sdk = [34])
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeViewModelTest {

    private lateinit var api: MastodonApi
    private lateinit var accountManager: AccountManager
    private lateinit var mediaUploader: MediaUploader
    private lateinit var serviceClient: ServiceClient
    private lateinit var draftHelper: DraftHelper
    private lateinit var instanceInfoRepo: InstanceInfoRepository
    private lateinit var eventHub: EventHub
    private lateinit var viewModel: ComposeViewModel

    private fun setup(defaultReplyVisibility: DefaultReplyVisibility = DefaultReplyVisibility.UNLISTED) {
        api = mock()
        mediaUploader = mock()
        serviceClient = mock()
        draftHelper = mock()
        instanceInfoRepo = mock()
        accountManager = mock {
            on { activeAccount } doReturn
                AccountEntity(
                    id = 1,
                    domain = "test.domain",
                    accessToken = "fakeToken",
                    clientId = "fakeId",
                    clientSecret = "fakeSecret",
                    isActive = true,
                    defaultReplyPrivacy = defaultReplyVisibility
                )
        }
        eventHub = EventHub()

        viewModel = ComposeViewModel(
            api = api,
            accountManager = accountManager,
            mediaUploader = mediaUploader,
            serviceClient = serviceClient,
            draftHelper = draftHelper,
            instanceInfoRepo = instanceInfoRepo,
        )
    }

    @Test
    fun `startingVisibility initially set to defaultPostPrivacy for post`() {
        setup()
        viewModel.setup(null)

        assertEquals(Status.Visibility.PUBLIC, viewModel.statusVisibility.value)
    }

    @Test
    fun `startingVisibility initially set to replyPostPrivacy for reply`() {
        setup()
        viewModel.setup(ComposeActivity.ComposeOptions(inReplyToId = "123"))

        assertEquals(Status.Visibility.UNLISTED, viewModel.statusVisibility.value)
    }

    @Test
    fun `startingVisibility initially set to defaultPostPrivacy when replyPostPrivacy is MATCH_DEFAULT_POST_VISIBILITY for reply`() {
        setup(defaultReplyVisibility = DefaultReplyVisibility.MATCH_DEFAULT_POST_VISIBILITY)
        viewModel.setup(ComposeActivity.ComposeOptions(inReplyToId = "123"))

        assertEquals(Status.Visibility.PUBLIC, viewModel.statusVisibility.value)
    }

    @Test
    fun `saveDraft persists current content and reply target`() = runTest {
        setup()
        stubDraftSave(7)
        viewModel.setup(
            ComposeActivity.ComposeOptions(
                inReplyToId = "reply-123",
                content = "initial content"
            )
        )

        viewModel.saveDraft("updated content", "content warning")

        coVerify {
            draftHelper.saveDraft(
                draftId = eq(0),
                accountId = eq(1),
                inReplyToId = eq("reply-123"),
                content = eq("updated content"),
                contentWarning = eq("content warning"),
                sensitive = any(),
                visibility = any(),
                mediaUris = any(),
                mediaDescriptions = any(),
                mediaFocus = any(),
                poll = anyOrNull(),
                failedToSend = eq(false),
                failedToSendAlert = eq(false),
                scheduledAt = anyOrNull(),
                language = anyOrNull(),
                statusId = anyOrNull()
            )
        }
    }

    @Test
    fun `content changes are autosaved after debounce`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            setup()
            stubDraftSave(11)
            viewModel.setup(null)

            viewModel.updateContent("autosaved content")
            advanceTimeBy(350.milliseconds)
            advanceUntilIdle()

            coVerify {
                draftHelper.saveDraft(
                    draftId = eq(0),
                    accountId = eq(1),
                    inReplyToId = anyOrNull(),
                    content = eq("autosaved content"),
                    contentWarning = eq(""),
                    sensitive = any(),
                    visibility = any(),
                    mediaUris = any(),
                    mediaDescriptions = any(),
                    mediaFocus = any(),
                    poll = anyOrNull(),
                    failedToSend = eq(false),
                    failedToSendAlert = eq(false),
                    scheduledAt = anyOrNull(),
                    language = anyOrNull(),
                    statusId = anyOrNull()
                )
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendStatus uses the id returned when persisting the draft`() = runTest {
        setup()
        stubDraftSave(42)
        viewModel.setup(null)

        viewModel.sendStatus(content = "published content", spoilerText = "", accountId = 1)

        val statusCaptor = argumentCaptor<StatusToSend>()
        verify(serviceClient).sendToot(statusCaptor.capture())
        assertEquals(42, statusCaptor.firstValue.draftId)
        assertEquals("published content", statusCaptor.firstValue.text)
    }

    private fun stubDraftSave(draftId: Int) {
        coEvery {
            draftHelper.saveDraft(
                draftId = any(),
                accountId = any(),
                inReplyToId = anyOrNull(),
                content = any(),
                contentWarning = any(),
                sensitive = any(),
                visibility = any(),
                mediaUris = any(),
                mediaDescriptions = any(),
                mediaFocus = any(),
                poll = anyOrNull(),
                failedToSend = any(),
                failedToSendAlert = any(),
                scheduledAt = anyOrNull(),
                language = anyOrNull(),
                statusId = anyOrNull()
            )
        } returns draftId
    }
}
