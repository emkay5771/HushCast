package app.hushpod.ui.component.media

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlaylistRemove
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.VerticalAlignTop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import app.hushpod.automute.dsp.ReadinessBadge
import app.hushpod.automute.storage.AutoMuteDatabase
import app.hushpod.automute.worker.EpisodeAnalysisWorker
import app.hushpod.R
import app.hushpod.background.HushCastEngineBridge
import app.hushpod.ui.helper.LocalDatabase
import app.hushpod.ui.theme.Typography
import app.hushpod.ui.vm.MediaPlayerViewModel
import app.hushpod.utils.getEpisodeId
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MediaItemListItem(
    modifier: Modifier = Modifier,
    dragModifier: Modifier = Modifier,
    mediaItem: MediaItem,
    index: Int = 0,
    count: Int = 0,
    onMoveToTop: (() -> Unit)? = null,
    onOpenDetails: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val vm = viewModel<MediaPlayerViewModel>()
    val context = LocalContext.current
    val appDb = LocalDatabase.current
    val scope = rememberCoroutineScope()
    val episodeId = remember(mediaItem) { mediaItem.getEpisodeId().orEmpty() }
    val autoMuteDb = remember(context) { AutoMuteDatabase.getInstance(context) }
    val statusMap by autoMuteDb.statusMapFlow.collectAsState()
    val analysisStatus = statusMap[episodeId]
    val readinessBadge = remember(analysisStatus?.badge) {
        runCatching {
            analysisStatus?.badge?.let { ReadinessBadge.valueOf(it) }
        }.getOrNull() ?: ReadinessBadge.NOT_PROCESSED
    }
    val isQueuedForWorker = readinessBadge == ReadinessBadge.ANALYZING &&
        (analysisStatus?.progressPercent ?: 0) == 0 &&
        analysisStatus?.stageLabel.orEmpty().startsWith("Queued", ignoreCase = true)

    SegmentedListItem(
        modifier = if(count == 1)
            modifier.clip(RoundedCornerShape(16.dp))
        else
            modifier,
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(
            index = index,
            count = count
        ),
        leadingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.DragHandle,
                    contentDescription = "Reorder episode",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = dragModifier.size(24.dp)
                )
                app.hushpod.ui.dialog.ShimmerAsyncImage(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    model = mediaItem.mediaMetadata.artworkUri ?: mediaItem.mediaMetadata.artworkData,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    contentDescription = "",
                    targetSizePx = 128
                )
            }
        },
        overlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    modifier = Modifier.weight(1f, fill = false),
                    text = mediaItem.mediaMetadata.artist.toString(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val badgeLabel = when (readinessBadge) {
                    ReadinessBadge.READY -> "Hushed"
                    ReadinessBadge.WORD_MUTE_READY -> "Word mute"
                    ReadinessBadge.ANALYZING -> when {
                        isQueuedForWorker -> "Queued"
                        (analysisStatus?.progressPercent ?: 0) > 0 -> "${analysisStatus?.progressPercent}%"
                        else -> "Processing"
                    }
                    ReadinessBadge.NOT_PROCESSED -> null
                }
                if (badgeLabel != null) {
                    val containerColor = when {
                        isQueuedForWorker -> MaterialTheme.colorScheme.surfaceContainerHighest
                        readinessBadge == ReadinessBadge.READY -> MaterialTheme.colorScheme.primaryContainer
                        readinessBadge == ReadinessBadge.WORD_MUTE_READY -> MaterialTheme.colorScheme.secondaryContainer
                        readinessBadge == ReadinessBadge.ANALYZING -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    val contentColor = when {
                        isQueuedForWorker -> MaterialTheme.colorScheme.onSurfaceVariant
                        readinessBadge == ReadinessBadge.READY -> MaterialTheme.colorScheme.onPrimaryContainer
                        readinessBadge == ReadinessBadge.WORD_MUTE_READY -> MaterialTheme.colorScheme.onSecondaryContainer
                        readinessBadge == ReadinessBadge.ANALYZING -> MaterialTheme.colorScheme.onTertiaryContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = containerColor
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                start = if (readinessBadge == ReadinessBadge.READY) 4.dp else 6.dp,
                                end = 6.dp,
                                top = 2.dp,
                                bottom = 2.dp
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (readinessBadge == ReadinessBadge.READY) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_hushcast_monochrome),
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = contentColor
                                )
                            }
                            Text(
                                text = badgeLabel,
                                style = Typography.labelSmall,
                                color = contentColor
                            )
                        }
                    }
                }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (readinessBadge) {
                    ReadinessBadge.ANALYZING -> {
                        if (isQueuedForWorker) {
                            Icon(
                                imageVector = Icons.Rounded.Schedule,
                                contentDescription = "Queued for HushPod worker",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(horizontal = 8.dp)
                                    .size(18.dp)
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(horizontal = 8.dp)
                                    .size(18.dp),
                                strokeWidth = 2.dp
                            )
                        }
                    }
                    ReadinessBadge.READY -> Unit
                    ReadinessBadge.WORD_MUTE_READY,
                    ReadinessBadge.NOT_PROCESSED -> {
                        var showAnalyzeDialog by remember { mutableStateOf(false) }

                        if (showAnalyzeDialog) {
                            HushCastAnalyzeDialog(
                                episodeTitle = mediaItem.mediaMetadata.title?.toString() ?: "this episode",
                                isDownloaded = false,
                                onDismiss = { showAnalyzeDialog = false },
                                onAnalyzeDesktop = {
                                    scope.launch {
                                        app.hushpod.manager.DownloadManager.downloadEpisode(
                                            context = context,
                                            db = appDb,
                                            episodeId = episodeId,
                                            downloadMethod = app.hushpod.automute.engine.DownloadAnalysisMethod.DESKTOP
                                        )
                                    }
                                },
                                onAnalyzeOnDevice = {
                                    scope.launch {
                                        app.hushpod.manager.DownloadManager.downloadEpisode(
                                            context = context,
                                            db = appDb,
                                            episodeId = episodeId,
                                            downloadMethod = app.hushpod.automute.engine.DownloadAnalysisMethod.ON_DEVICE
                                        )
                                    }
                                },
                                onDownloadAudioOnly = {
                                    scope.launch {
                                        app.hushpod.manager.DownloadManager.downloadEpisode(
                                            context = context,
                                            db = appDb,
                                            episodeId = episodeId,
                                            downloadMethod = app.hushpod.automute.engine.DownloadAnalysisMethod.SKIP_ANALYSIS
                                        )
                                    }
                                }
                            )
                        }

                        IconButton(
                            onClick = {
                                scope.launch {
                                    // Same routing as the player: worker if set up, else on the phone
                                    // (replacing any queued job), else offer a download.
                                    val outcome = app.hushpod.ui.hushcast.HushCastAnalyze.start(
                                        context = context,
                                        db = appDb,
                                        episodeId = episodeId,
                                        actionMode = HushCastEngineBridge.defaultActionMode
                                    )
                                    if (outcome == app.hushpod.ui.hushcast.HushCastAnalyze.Outcome.NEEDS_DOWNLOAD) {
                                        showAnalyzeDialog = true
                                    } else {
                                        Toast.makeText(
                                            context,
                                            app.hushpod.ui.hushcast.HushCastAnalyze.message(outcome),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = "Process with HushPod"
                            )
                        }
                    }
                }

                onOpenDetails?.let { openDetails ->
                    IconButton(onClick = openDetails) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = stringResource(R.string.common_info)
                        )
                    }
                }
            }
        }
    ) {
        Text(
            text = mediaItem.mediaMetadata.title.toString(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}