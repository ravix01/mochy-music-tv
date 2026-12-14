// TvYouTubeQrScreen.kt

package com.mochyy.mochymusic.ui.tv

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mochyy.mochymusic.App
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.constants.AccountChannelHandleKey
import com.mochyy.mochymusic.constants.AccountNameKey
import com.mochyy.mochymusic.constants.InnerTubeCookieKey
import com.mochyy.mochymusic.importer.MusicImportService
import com.mochyy.mochymusic.importer.YouTubeSyncManager
import com.mochyy.mochymusic.importer.YtSyncState
import com.mochyy.mochymusic.module.catalog.hasYouTubeAuthCookie
import com.mochyy.mochymusic.ui.component.LocalZoomOutOverlayState
import com.mochyy.mochymusic.ui.screens.settings.importsync.showYouTubeSignInSheet
import com.mochyy.mochymusic.utils.rememberPreference
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class TvYouTubeQrViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    importService: MusicImportService,
    private val youTubeSync: YouTubeSyncManager,
) : ViewModel() {
    val server = TvQrLoginServer(context, importService, youTubeSync)
    val syncState: StateFlow<YtSyncState> = youTubeSync.state
    val importProgress = importService.progress

    fun syncNow() = youTubeSync.syncNow()

    fun signOut() {
        viewModelScope.launch(Dispatchers.IO) {
            App.forgetAccount(context)
            youTubeSync.refreshMeta()
        }
    }

    override fun onCleared() {
        server.destroy()
        super.onCleared()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvYouTubeQrScreen(viewModel: TvYouTubeQrViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val overlay = LocalZoomOutOverlayState.current
    val session by viewModel.server.session.collectAsState()
    val syncState by viewModel.syncState.collectAsState()
    val importProgress by viewModel.importProgress.collectAsState()
    val cookie by rememberPreference(InnerTubeCookieKey, "")
    val accountName by rememberPreference(AccountNameKey, "")
    val accountHandle by rememberPreference(AccountChannelHandleKey, "")
    val signedIn = remember(cookie) { hasYouTubeAuthCookie(cookie) }

    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(signedIn) { runCatching { primaryFocus.requestFocus() } }

    DisposableEffect(Unit) {
        viewModel.server.start()
        onDispose { viewModel.server.stop() }
    }

    val qrBitmap = remember(session.url) {
        session.url?.let { renderQrBitmap(it, sizePx = 512) }
    }

    Row(
        Modifier
            .fillMaxSize()
            .padding(start = TvSpace.Start, end = TvSpace.End, top = TvSpace.Top, bottom = 36.dp),
        horizontalArrangement = Arrangement.spacedBy(32.dp),
    ) {
        Column(
            Modifier
                .weight(0.55f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
        ) {
            Text(stringResource(R.string.tv_yt_title), style = TvText.PageTitle)
            Spacer(Modifier.height(6.dp))
            Text(
                if (signedIn) {
                    val label = accountName.ifBlank { accountHandle.ifBlank { "YouTube Music" } }
                    stringResource(R.string.tv_yt_tile_signed_in, label)
                } else {
                    stringResource(R.string.tv_yt_qr_sub)
                },
                style = TvText.Body,
            )

            Spacer(Modifier.height(20.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(TvColors.Card)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.tv_yt_qr_heading), style = TvText.Item.copy(fontSize = 15.sp))
                Text(stringResource(R.string.tv_yt_step_1), style = TvText.Sub.copy(fontSize = 12.sp))
                Text(stringResource(R.string.tv_yt_step_2), style = TvText.Sub.copy(fontSize = 12.sp))
                Text(stringResource(R.string.tv_yt_step_3), style = TvText.Sub.copy(fontSize = 12.sp))
            }

            val importFeedback = if (importProgress.isRunning) {
                val total = importProgress.totalTracks.coerceAtLeast(1)
                val done = importProgress.processedTracks.coerceAtMost(total)
                "${importProgress.currentLabel.ifBlank { "Importing playlist" }} ($done/$total)…"
            } else null
            val feedback = importFeedback
                ?: syncState.label.takeIf { syncState.running }
                ?: session.statusMessage
                ?: syncState.message
            if (!feedback.isNullOrBlank()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    text = feedback,
                    style = TvText.Body.copy(
                        fontSize = 13.sp,
                        color = if (session.isError) Color(0xFFFF8A80) else Color(0xFF9AD0FF),
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(20.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (signedIn) {
                    TvPillButton(
                        text = stringResource(R.string.tv_yt_sync_now),
                        icon = R.drawable.sync,
                        bright = true,
                        onClick = viewModel::syncNow,
                        modifier = Modifier.focusRequester(primaryFocus),
                    )
                    TvPillButton(
                        text = stringResource(R.string.tv_yt_new_qr),
                        icon = R.drawable.refresh,
                        onClick = viewModel.server::refresh,
                    )
                    TvPillButton(
                        text = stringResource(R.string.tv_yt_sign_out),
                        icon = R.drawable.logout,
                        onClick = viewModel::signOut,
                    )
                } else {
                    TvPillButton(
                        text = stringResource(R.string.tv_yt_new_qr),
                        icon = R.drawable.refresh,
                        bright = true,
                        onClick = viewModel.server::refresh,
                        modifier = Modifier.focusRequester(primaryFocus),
                    )
                    TvPillButton(
                        text = stringResource(R.string.tv_yt_webview_btn),
                        icon = R.drawable.login,
                        onClick = {
                            overlay.showYouTubeSignInSheet {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.tv_yt_title),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }
            }
        }

        Box(
            Modifier
                .weight(0.45f)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .clip(RoundedCornerShape(28.dp))
                    .background(TvColors.Card)
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (qrBitmap != null) {
                    Box(
                        Modifier
                            .size(224.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.White)
                            .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            bitmap = qrBitmap,
                            contentDescription = stringResource(R.string.tv_yt_title),
                            contentScale = ContentScale.Fit,
                            filterQuality = FilterQuality.None,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Text(
                        text = session.url.orEmpty(),
                        style = TvText.Sub.copy(color = Color.White, fontSize = 11.sp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (session.starting) {
                    Text(
                        text = stringResource(R.string.tv_yt_starting),
                        style = TvText.Body,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.tv_yt_no_network),
                        style = TvText.Body,
                    )
                }
            }
        }
    }
}
