package com.example.iptvplayer

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

fun isTvDevice(context: android.content.Context): Boolean {
    val uiModeManager = context.getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager
    if (uiModeManager?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) {
        return true
    }
    return context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
}

private data class StreamAttempt(
    val url: String,
    val userAgent: String,
    val useNativeHttp: Boolean,
    val useHttp11: Boolean,
    val label: String,
    val explicitMime: String?
)

private fun guessMimeType(url: String, allowExplicit: Boolean = true): String? {
    if (!allowExplicit) return null
    val path = url.substringBefore("?").lowercase()
    return when {
        path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
        path.endsWith(".ts") -> MimeTypes.VIDEO_MP2T
        else -> null
    }
}

private fun extractHttpStatusCode(error: PlaybackException): Int? {
    var cur: Throwable? = error.cause
    var depth = 0
    while (cur != null && depth < 6) {
        if (cur is HttpDataSource.InvalidResponseCodeException) {
            return cur.responseCode
        }
        cur = cur.cause
        depth++
    }
    return null
}

private fun describePlaybackFailure(error: PlaybackException, attempt: StreamAttempt?): String {
    val httpCode = extractHttpStatusCode(error)
    val baseMsg = if (httpCode != null) {
        val desc = when (httpCode) {
            401 -> "Yetkisiz (şifre/hesap sorunu)"
            403 -> "Erişim reddedildi (User-Agent/IP/bölge)"
            404 -> "Yayın sunucuda bulunamadı"
            406 -> "Sunucu isteği kabul etmedi"
            429 -> "Çok fazla istek"
            458 -> "Bağlantı limiti dolu veya cihaz engeli"
            520 -> "Cloudflare / sunucu geçersiz yanıt"
            521 -> "Sunucu çevrimdışı"
            522, 524 -> "Sunucu zaman aşımı"
            525, 526 -> "SSL hatası"
            else -> "Sunucu HTTP hatası"
        }
        "Yayın açılamadı: HTTP $httpCode\n$desc"
    } else {
        when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "Ağ bağlantısı kurulamadı"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Bağlantı zaman aşımına uğradı"
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "HTTP bağlantısına izin verilmedi"
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "Yayın formatı çözülemedi"
            else -> "Yayın açılamadı (${error.errorCodeName})"
        }
    }
    val detail = attempt?.let { "\nDenenen: ${it.label}" }.orEmpty()
    return baseMsg + detail
}

@OptIn(UnstableApi::class)
@Composable
fun IptvPlayerView(
    channel: Channel?,
    httpClient: OkHttpClient,
    http11Client: OkHttpClient,
    settings: PlayerSettings,
    preferredAutoUa: String?,
    isFullscreen: Boolean,
    hasPrevious: Boolean,
    hasNext: Boolean,
    onToggleFullscreen: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    allowDpadControl: Boolean = true,
    useNativeController: Boolean = true
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var manualFormatSwapped by remember(channel?.id) { mutableStateOf(false) }
    var attemptIndex by remember(channel?.id, manualFormatSwapped, settings) { mutableIntStateOf(0) }
    var manualRetryTick by remember { mutableIntStateOf(0) }
    var isBuffering by remember { mutableStateOf(false) }
    val repo = remember(context) { IptvRepository(context) }
    var resizeMode by remember { mutableIntStateOf(repo.getResizeMode()) }
    var playbackError by remember(channel?.id, manualFormatSwapped) { mutableStateOf<String?>(null) }
    var statusLabel by remember(channel?.id, manualFormatSwapped) { mutableStateOf<String?>(null) }

    var controlsVisible by remember(channel?.id) { mutableStateOf(true) }
    var controlTimerTick by remember(channel?.id) { mutableIntStateOf(0) }

    LaunchedEffect(controlsVisible, controlTimerTick, channel?.id) {
        if (controlsVisible && channel != null) {
            delay(4_000L)
            controlsVisible = false
        }
    }

    val primaryUrl = remember(channel?.streamUrl, manualFormatSwapped) {
        val raw = channel?.streamUrl.orEmpty()
        if (manualFormatSwapped) raw.swapStreamExtension() ?: raw else raw
    }

    val attempts = remember(
        primaryUrl,
        channel?.userAgent,
        settings,
        preferredAutoUa
    ) {
        if (primaryUrl.isBlank()) {
            emptyList()
        } else {
            val list = mutableListOf<StreamAttempt>()
            val primaryUa = channel?.userAgent?.takeIf { it.isNotBlank() }
                ?: settings.resolveUserAgent(preferredAutoUa)
            val extLabel = when {
                primaryUrl.substringBefore("?").endsWith(".ts", true) -> "TS"
                primaryUrl.substringBefore("?").endsWith(".m3u8", true) -> "HLS"
                else -> "Yayın"
            }

            fun addUnique(attempt: StreamAttempt) {
                if (list.none {
                        it.url == attempt.url &&
                            it.userAgent == attempt.userAgent &&
                            it.useNativeHttp == attempt.useNativeHttp &&
                            it.useHttp11 == attempt.useHttp11 &&
                            it.explicitMime == attempt.explicitMime
                    }
                ) {
                    list.add(attempt)
                }
            }

            addUnique(
                StreamAttempt(
                    url = primaryUrl,
                    userAgent = primaryUa,
                    useNativeHttp = settings.useNativeHttp,
                    useHttp11 = settings.forceHttp11,
                    label = "$extLabel • ${settings.userAgentPreset.label.substringBefore(" ")}",
                    explicitMime = guessMimeType(primaryUrl)
                )
            )

            if (settings.autoRetryStream) {
                val altUrl = if (channel?.kind == ContentKind.LIVE) primaryUrl.swapStreamExtension() else null
                val altExtLabel = when {
                    altUrl?.substringBefore("?")?.endsWith(".ts", true) == true -> "TS"
                    altUrl?.substringBefore("?")?.endsWith(".m3u8", true) == true -> "HLS"
                    else -> extLabel
                }

                if (altUrl != null) {
                    addUnique(
                        StreamAttempt(
                            url = altUrl,
                            userAgent = primaryUa,
                            useNativeHttp = false,
                            useHttp11 = true,
                            label = "$altExtLabel • HTTP/1.1",
                            explicitMime = guessMimeType(altUrl)
                        )
                    )
                }

                addUnique(
                    StreamAttempt(
                        url = primaryUrl,
                        userAgent = UserAgentPreset.VLC.value,
                        useNativeHttp = false,
                        useHttp11 = true,
                        label = "$extLabel • VLC (HTTP/1.1)",
                        explicitMime = guessMimeType(primaryUrl)
                    )
                )
                addUnique(
                    StreamAttempt(
                        url = altUrl ?: primaryUrl,
                        userAgent = UserAgentPreset.SMARTERS.value,
                        useNativeHttp = true,
                        useHttp11 = true,
                        label = "${if (altUrl != null) altExtLabel else extLabel} • Yerleşik HTTP + Smarters",
                        explicitMime = null
                    )
                )
                addUnique(
                    StreamAttempt(
                        url = primaryUrl,
                        userAgent = UserAgentPreset.CHROME.value,
                        useNativeHttp = true,
                        useHttp11 = true,
                        label = "$extLabel • Yerleşik HTTP + Chrome",
                        explicitMime = null
                    )
                )
                val swappedScheme = primaryUrl.toggleHttpScheme()
                if (swappedScheme != null && channel?.kind == ContentKind.LIVE) {
                    val schemeLabel = if (swappedScheme.startsWith("http://")) "http://" else "https://"
                    addUnique(
                        StreamAttempt(
                            url = swappedScheme,
                            userAgent = UserAgentPreset.IBO.value,
                            useNativeHttp = true,
                            useHttp11 = true,
                            label = "$extLabel • $schemeLabel + IBO",
                            explicitMime = null
                        )
                    )
                }
            }
            list
        }
    }

    val resumePrefs = remember(context) { context.getSharedPreferences("iptv_resume_prefs", android.content.Context.MODE_PRIVATE) }
    var didSeekResume by remember(channel?.id) { mutableStateOf(false) }

    val currentAttemptList by rememberUpdatedState(attempts)
    val currentAttemptIdx by rememberUpdatedState(attemptIndex)

    val exoPlayer = remember {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,
                50_000,
                2_000,
                4_000
            )
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()
    }

    LaunchedEffect(channel?.id, exoPlayer) {
        if (channel != null && channel.kind != ContentKind.LIVE) {
            while (true) {
                delay(5_000L)
                val pos = exoPlayer.currentPosition
                val dur = exoPlayer.duration
                if (dur > 60_000L && pos > 10_000L) {
                    if (pos < dur - 30_000L) {
                        resumePrefs.edit().putLong("pos_${channel.id}", pos).apply()
                    } else {
                        resumePrefs.edit().remove("pos_${channel.id}").apply()
                    }
                }
            }
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    playbackError = null
                    statusLabel = currentAttemptList.getOrNull(currentAttemptIdx)?.label
                    if (!didSeekResume && channel != null && channel.kind != ContentKind.LIVE) {
                        val savedPos = resumePrefs.getLong("pos_${channel.id}", 0L)
                        if (savedPos > 10_000L && exoPlayer.duration > savedPos + 15_000L) {
                            exoPlayer.seekTo(savedPos)
                            Toast.makeText(context, "Kaldığınız yerden devam ediliyor", Toast.LENGTH_SHORT).show()
                        }
                        didSeekResume = true
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                val list = currentAttemptList
                val curIdx = currentAttemptIdx
                val nextIdx = curIdx + 1
                if (nextIdx < list.size) {
                    attemptIndex = nextIdx
                    statusLabel = "Alternatif deneniyor (${nextIdx + 1}/${list.size}): ${list[nextIdx].label}"
                } else {
                    statusLabel = null
                    playbackError = describePlaybackFailure(error, list.getOrNull(curIdx))
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(attempts, attemptIndex, manualRetryTick) {
        val attempt = attempts.getOrNull(attemptIndex)
        if (channel == null || attempt == null) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            playbackError = null
            statusLabel = null
            isBuffering = false
            return@LaunchedEffect
        }
        if (attemptIndex > 0) {
            delay(350L)
        }
        playbackError = null
        isBuffering = true

        val referer = channel.referer?.takeIf { it.isNotBlank() } ?: settings.customReferer.trim()

        val dataSourceFactory: DataSource.Factory = if (attempt.useNativeHttp) {
            DefaultHttpDataSource.Factory()
                .setUserAgent(attempt.userAgent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(18000)
                .setReadTimeoutMs(30000)
                .apply {
                    if (referer.isNotEmpty()) {
                        setDefaultRequestProperties(mapOf("Referer" to referer))
                    }
                }
        } else {
            val client = if (attempt.useHttp11) http11Client else httpClient
            OkHttpDataSource.Factory(client)
                .setUserAgent(attempt.userAgent)
                .apply {
                    if (referer.isNotEmpty()) {
                        setDefaultRequestProperties(mapOf("Referer" to referer))
                    }
                }
        }

        val itemBuilder = MediaItem.Builder().setUri(attempt.url)
        if (attempt.explicitMime != null) {
            itemBuilder.setMimeType(attempt.explicitMime)
        }

        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(itemBuilder.build())

        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    fun openInExternalPlayer(targetUrl: String, title: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(targetUrl), "video/*")
                putExtra("title", title)
            }
            context.startActivity(Intent.createChooser(intent, "Dış oynatıcı seç (VLC / MX Player)"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "Dış oynatıcı bulunamadı (VLC veya MX Player kurabilirsiniz).", Toast.LENGTH_SHORT).show()
        }
    }

    val canSwapExt = channel?.kind == ContentKind.LIVE && channel.streamUrl.swapStreamExtension() != null
    val currentExtBadge = when {
        primaryUrl.substringBefore("?").endsWith(".ts", true) -> ".ts"
        primaryUrl.substringBefore("?").endsWith(".m3u8", true) -> ".m3u8"
        else -> null
    }

    LaunchedEffect(playbackError, channel?.id) {
        if (playbackError != null && channel?.kind == ContentKind.LIVE && settings.autoRetryStream) {
            delay(2500L)
            playbackError = null
            attemptIndex = 0
            manualRetryTick++
        }
    }

    val playerFocusRequester = remember { FocusRequester() }
    var lastPlayerView by remember { mutableStateOf<PlayerView?>(null) }

    LaunchedEffect(channel?.id, isFullscreen, allowDpadControl) {
        if (channel != null && allowDpadControl) {
            try { playerFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    val tapInteractionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .background(Color.Black)
            .clickable(
                interactionSource = tapInteractionSource,
                indication = null
            ) {
                if (controlsVisible) {
                    controlsVisible = false
                } else {
                    controlsVisible = true
                    controlTimerTick++
                }
            }
            .then(
                if (allowDpadControl) {
                    Modifier
                        .focusRequester(playerFocusRequester)
                        .focusable()
                        .onPreviewKeyEvent { ev ->
                            if (ev.type != KeyEventType.KeyDown || channel == null) return@onPreviewKeyEvent false
                            when (ev.key) {
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.MediaPlayPause, Key.Spacebar -> {
                                    if (exoPlayer.isPlaying) {
                                        exoPlayer.pause()
                                    } else {
                                        exoPlayer.play()
                                    }
                                    controlsVisible = true
                                    controlTimerTick++
                                    lastPlayerView?.showController()
                                    true
                                }
                                Key.MediaPlay -> {
                                    exoPlayer.play()
                                    controlsVisible = true
                                    controlTimerTick++
                                    lastPlayerView?.showController()
                                    true
                                }
                                Key.MediaPause -> {
                                    exoPlayer.pause()
                                    controlsVisible = true
                                    controlTimerTick++
                                    lastPlayerView?.showController()
                                    true
                                }
                                Key.DirectionRight, Key.MediaFastForward -> {
                                    val dur = exoPlayer.duration
                                    val target = (exoPlayer.currentPosition + 15_000L).let {
                                        if (dur > 0) it.coerceAtMost(dur) else it
                                    }
                                    exoPlayer.seekTo(target)
                                    controlsVisible = true
                                    controlTimerTick++
                                    lastPlayerView?.showController()
                                    true
                                }
                                Key.DirectionLeft, Key.MediaRewind -> {
                                    val target = (exoPlayer.currentPosition - 15_000L).coerceAtLeast(0L)
                                    exoPlayer.seekTo(target)
                                    controlsVisible = true
                                    controlTimerTick++
                                    lastPlayerView?.showController()
                                    true
                                }
                                else -> false
                            }
                        }
                } else {
                    Modifier.focusProperties { canFocus = false }
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        if (channel != null) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        useController = useNativeController
                        keepScreenOn = true
                        controllerShowTimeoutMs = 4000
                        isFocusable = allowDpadControl
                        isFocusableInTouchMode = false
                        descendantFocusability = if (allowDpadControl) {
                            ViewGroup.FOCUS_AFTER_DESCENDANTS
                        } else {
                            ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        }
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        lastPlayerView = this
                    }
                },
                update = { view ->
                    view.useController = useNativeController
                    view.isFocusable = allowDpadControl
                    view.descendantFocusability = if (allowDpadControl) {
                        ViewGroup.FOCUS_AFTER_DESCENDANTS
                    } else {
                        ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    }
                    if (!allowDpadControl) {
                        view.hideController()
                        view.clearFocus()
                    }
                    view.resizeMode = when (resizeMode) {
                        1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                        2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .focusProperties { canFocus = allowDpadControl }
            )
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.LiveTv,
                    contentDescription = null,
                    tint = Color(0xFF475569),
                    modifier = Modifier.size(42.dp)
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "İzlemek için bir kanal seçin",
                    color = Color(0xFF94A3B8),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        if (isBuffering && playbackError == null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color(0xFF22D3EE))
                statusLabel?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = it,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }

        playbackError?.let { msg ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xD9090C16))
                    .padding(14.dp)
            ) {
                Text(
                    text = msg,
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            playbackError = null
                            attemptIndex = 0
                            manualRetryTick++
                            controlsVisible = true
                            controlTimerTick++
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Tekrar", style = MaterialTheme.typography.labelMedium)
                    }
                    if (canSwapExt) {
                        OutlinedButton(
                            onClick = {
                                playbackError = null
                                manualFormatSwapped = !manualFormatSwapped
                                controlsVisible = true
                                controlTimerTick++
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                if (currentExtBadge == ".ts") ".m3u8 Dene" else ".ts Dene",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                    channel?.let { ch ->
                        OutlinedButton(
                            onClick = { openInExternalPlayer(primaryUrl.ifBlank { ch.streamUrl }, ch.name) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Dış", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        val isTv = remember(context) { isTvDevice(context) }
        AnimatedVisibility(
            visible = !isTv && controlsVisible && (channel != null || isFullscreen),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.55f), shape = RoundedCornerShape(10.dp))
                    .padding(horizontal = 2.dp)
            ) {
                if (canSwapExt && currentExtBadge != null) {
                    TextButton(
                        onClick = {
                            manualFormatSwapped = !manualFormatSwapped
                            controlTimerTick++
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text(
                            text = currentExtBadge,
                            color = Color(0xFF22D3EE),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                if (hasPrevious) {
                    IconButton(
                        onClick = {
                            controlTimerTick++
                            onPrevious()
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "Önceki", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
                if (hasNext) {
                    IconButton(
                        onClick = {
                            controlTimerTick++
                            onNext()
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Sonraki", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
                if (channel != null) {
                    IconButton(
                        onClick = {
                            controlTimerTick++
                            openInExternalPlayer(primaryUrl.ifBlank { channel.streamUrl }, channel.name)
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Default.OpenInNew, contentDescription = "Dış oynatıcı", tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                }
                IconButton(
                    onClick = {
                        resizeMode = (resizeMode + 1) % 3
                        repo.saveResizeMode(resizeMode)
                        controlTimerTick++
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AspectRatio,
                        contentDescription = "Ekran Oranı",
                        tint = if (resizeMode == 0) Color.White else Color(0xFF22D3EE),
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = {
                        controlTimerTick++
                        onOpenSettings()
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Default.Tune, contentDescription = "Ayarlar", tint = Color.White, modifier = Modifier.size(18.dp))
                }
                IconButton(
                    onClick = {
                        controlTimerTick++
                        onToggleFullscreen()
                    },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                        contentDescription = if (isFullscreen) "Tam ekrandan çık" else "Tam ekran",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
