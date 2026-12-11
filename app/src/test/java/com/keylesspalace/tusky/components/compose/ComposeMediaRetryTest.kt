package com.keylesspalace.tusky.components.compose

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.keylesspalace.tusky.components.drafts.DraftHelper
import com.keylesspalace.tusky.components.instanceinfo.InstanceInfo
import com.keylesspalace.tusky.components.instanceinfo.InstanceInfoRepository
import com.keylesspalace.tusky.db.AccountManager
import com.keylesspalace.tusky.db.entity.AccountEntity
import com.keylesspalace.tusky.entity.Attachment
import com.keylesspalace.tusky.network.MastodonApi
import com.keylesspalace.tusky.service.ServiceClient
import com.keylesspalace.tusky.service.StatusToSend
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.annotation.Config

@Config(sdk = [34])
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeMediaRetryTest {

    @Test
    fun failedFourImagesCanBeRetriedWithTextCaptionsAndSensitivity() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))

        try {
            val account = AccountEntity(
                id = 7L,
                domain = "example.test",
                accessToken = "token",
                clientId = null,
                clientSecret = null,
                isActive = true,
                accountId = "self",
                defaultMediaSensitivity = true
            )
            val accountManager = mock<AccountManager> {
                on { activeAccount } doReturn account
            }
            val instanceInfo = InstanceInfo(
                maxChars = 500,
                pollMaxOptions = 4,
                pollMaxLength = 50,
                pollMinDuration = 300,
                pollMaxDuration = 604_800,
                charactersReservedPerUrl = 23,
                videoSizeLimit = 40_000_000,
                imageSizeLimit = 10_000_000,
                imageMatrixLimit = 16_000_000,
                maxMediaAttachments = 4,
                maxFields = 4,
                maxFieldNameLength = null,
                maxFieldValueLength = null,
                version = null,
                translationEnabled = null,
                mastodonApiVersion = null
            )
            val instanceInfoRepository = mock<InstanceInfoRepository> {
                onBlocking { getUpdatedInstanceInfoOrFallback() } doReturn instanceInfo
            }

            val uploadAttempts = mutableMapOf<Int, Int>()
            val mediaUploader = mock<MediaUploader>()
            whenever(mediaUploader.uploadMedia(any(), any())).thenAnswer { invocation ->
                val media = invocation.getArgument<ComposeViewModel.QueuedMedia>(0)
                val attempt = (uploadAttempts[media.localId] ?: 0) + 1
                uploadAttempts[media.localId] = attempt

                if (attempt == 1) {
                    flow {
                        emit(UploadEvent.ErrorEvent(IOException("network interrupted for ${media.localId}")))
                    }
                } else {
                    flowOf(
                        UploadEvent.ProgressEvent(100),
                        UploadEvent.FinishedEvent("media-${media.localId}", processed = true)
                    )
                }
            }
            whenever(mediaUploader.getNewLocalMediaId()).thenReturn(1, 2, 3, 4)

            val serviceClient = mock<ServiceClient>()
            val viewModel = ComposeViewModel(
                api = mock<MastodonApi>(),
                accountManager = accountManager,
                mediaUploader = mediaUploader,
                serviceClient = serviceClient,
                draftHelper = mock<DraftHelper>(),
                instanceInfoRepo = instanceInfoRepository
            )

            val uploadErrors = mutableListOf<Throwable>()
            val uploadErrorCollector = launch {
                viewModel.uploadError.collect { error -> uploadErrors.add(error) }
            }

            viewModel.setup(null)
            viewModel.updateContent("四张高分辨率图片的正文")
            viewModel.contentWarningChanged(true)
            viewModel.updateContentWarning("内容警告")

            val captions = listOf("第一张：山顶", "第二张：湖面", "第三张：森林", "第四张：海边")
            val focuses = listOf(
                Attachment.Focus(0.1f, 0.2f),
                null,
                Attachment.Focus(0.5f, 0.5f),
                null
            )

            captions.indices.forEach { index ->
                viewModel.addMediaToQueue(
                    type = ComposeViewModel.QueuedMedia.Type.IMAGE,
                    uri = Uri.parse("content://samples/high-resolution-${index + 1}.jpg"),
                    mediaSize = 20_000_000L,
                    description = captions[index],
                    focus = focuses[index]
                )
            }
            advanceUntilIdle()

            assertEquals(4, viewModel.media.value.size)
            viewModel.media.value.forEachIndexed { index, media ->
                assertEquals(ComposeViewModel.QueuedMedia.State.ERROR, media.state)
                assertEquals(captions[index], media.description)
                assertEquals(focuses[index], media.focus)
                assertEquals(
                    "content://samples/high-resolution-${index + 1}.jpg",
                    media.uri.toString()
                )
            }
            assertTrue(viewModel.markMediaAsSensitive.value)
            assertTrue(uploadErrors.isNotEmpty())
            assertTrue(uploadErrors.any { it is IOException })
            uploadErrorCollector.cancel()

            viewModel.retryAllFailedMedia()
            advanceUntilIdle()

            assertEquals(4, viewModel.media.value.size)
            viewModel.media.value.forEachIndexed { index, media ->
                assertEquals(ComposeViewModel.QueuedMedia.State.PROCESSED, media.state)
                assertEquals("media-${index + 1}", media.id)
                assertEquals(captions[index], media.description)
                assertEquals(focuses[index], media.focus)
                assertEquals(null, media.errorMessage)
            }
            assertTrue(viewModel.markMediaAsSensitive.value)

            viewModel.sendStatus(
                content = "四张高分辨率图片的正文",
                spoilerText = "内容警告",
                accountId = account.id
            )

            val statusCaptor = argumentCaptor<StatusToSend>()
            verify(serviceClient).sendToot(statusCaptor.capture())
            val sentStatus = statusCaptor.firstValue

            assertEquals("四张高分辨率图片的正文", sentStatus.text)
            assertEquals("内容警告", sentStatus.warningText)
            assertTrue(sentStatus.sensitive)
            assertEquals(4, sentStatus.media.size)
            sentStatus.media.forEachIndexed { index, media ->
                assertEquals("media-${index + 1}", media.id)
                assertEquals(captions[index], media.description)
                assertEquals(focuses[index], media.focus)
                assertEquals(
                    "content://samples/high-resolution-${index + 1}.jpg",
                    media.uri
                )
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
