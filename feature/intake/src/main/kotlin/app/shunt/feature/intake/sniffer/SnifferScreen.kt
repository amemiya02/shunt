package app.shunt.feature.intake.sniffer

import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.shunt.feature.intake.R
import app.shunt.feature.intake.SmartProbeSheet
import app.shunt.model.IntakeRequest
import app.shunt.model.IntakeSource
import app.shunt.model.RequestContext
import app.shunt.model.Shunt
import app.shunt.ui.tabular
import kotlinx.coroutines.launch

/**
 * Managed WebView that watches what a page loads and offers downloadable resources.
 * With [refreshTaskId] it runs in link-refresh mode: the first fitting capture can replace that task's link.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnifferScreen(initialUrl: String?, refreshTaskId: String?, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val controller = Shunt.controller
    val tasks by controller.tasks.collectAsStateWithLifecycle()
    val task = refreshTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
    val refresher = refreshTaskId?.let { id -> retain(id) { LinkRefresher(controller, id) } }

    val store = retain { CaptureStore() }
    val captures by store.items.collectAsStateWithLifecycle()
    val browser = remember { SnifferBrowserState() }
    val webViewAvailable = remember { WebView.getCurrentWebViewPackage() != null }
    var lastUrl by rememberSaveable { mutableStateOf(initialUrl?.takeIf { it.isNotBlank() } ?: task?.pageUrl.orEmpty()) }
    var probeRequests by retain { mutableStateOf<List<IntakeRequest>?>(null) }
    var showCaptures by rememberSaveable { mutableStateOf(false) }
    var showPaste by rememberSaveable { mutableStateOf(false) }
    var bannerExpanded by rememberSaveable { mutableStateOf(true) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val currentOnClose by rememberUpdatedState(onClose)

    val unreachableMessage = stringResource(R.string.intake_sniffer_blob)
    val addedMessage = stringResource(R.string.intake_sniffer_added)
    SideEffect {
        browser.events = object : SnifferEvents {
            override fun onDownload(resource: SniffedResource) {
                if (refresher == null) probeRequests = listOf(resource.toIntake())
                // In refresh mode the capture surfaces as the candidate card instead.
            }

            override fun onMagnet(uri: String) {
                if (refresher == null) {
                    probeRequests = listOf(IntakeRequest(RequestContext(uri), pageUrl = browser.pageUrl, source = IntakeSource.SNIFFER))
                }
            }

            override fun onUnreachableDownload() {
                scope.launch { snackbar.showSnackbar(unreachableMessage) }
            }
        }
    }

    LaunchedEffect(browser.url) { if (browser.url.isNotBlank()) lastUrl = browser.url }

    val refreshedMessage = stringResource(R.string.intake_refresh_accepted)
    LaunchedEffect(refresher?.result) {
        if (refresher?.result == RefreshResult.Accepted) {
            Toast.makeText(context.applicationContext, refreshedMessage, Toast.LENGTH_SHORT).show()
            currentOnClose()
        }
    }

    BackHandler {
        if (browser.canGoBack) browser.back() else currentOnClose()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, browser) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> browser.webView?.onResume()
                Lifecycle.Event.ON_PAUSE -> browser.webView?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                AddressBar(
                    currentUrl = browser.url.ifBlank { lastUrl },
                    loading = browser.loading,
                    autoFocus = lastUrl.isBlank() && refreshTaskId == null,
                    onSubmit = { input ->
                        when (input) {
                            is AddressInput.Load -> {
                                lastUrl = input.url
                                browser.load(input.url)
                            }
                            is AddressInput.Magnet -> if (refresher == null) {
                                probeRequests = listOf(IntakeRequest(RequestContext(input.uri), source = IntakeSource.SNIFFER))
                            }
                        }
                    },
                    onClose = onClose,
                )
                Box(Modifier.fillMaxWidth().height(3.dp)) {
                    if (browser.loading) {
                        LinearProgressIndicator(progress = { browser.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        bottomBar = {
            BottomAppBar(
                actions = {
                    IconButton(onClick = browser::back, enabled = browser.canGoBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.intake_sniffer_back))
                    }
                    IconButton(onClick = browser::forward, enabled = browser.canGoForward) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = stringResource(R.string.intake_sniffer_forward))
                    }
                    IconButton(onClick = browser::reloadOrStop, enabled = lastUrl.isNotBlank()) {
                        Icon(
                            if (browser.loading) Icons.Outlined.Close else Icons.Outlined.Refresh,
                            contentDescription = stringResource(if (browser.loading) R.string.intake_sniffer_stop else R.string.intake_sniffer_reload),
                        )
                    }
                    if (refresher != null) {
                        IconButton(onClick = { showPaste = true }) {
                            Icon(Icons.Outlined.ContentPaste, contentDescription = stringResource(R.string.intake_refresh_paste))
                        }
                    }
                },
                floatingActionButton = {
                    AnimatedVisibility(visible = captures.isNotEmpty(), enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
                        val description = pluralStringResource(R.plurals.intake_sniffer_found, captures.size, captures.size)
                        BadgedBox(badge = { Badge { Text(captures.size.toString(), style = MaterialTheme.typography.labelSmall.tabular) } }) {
                            FloatingActionButton(
                                onClick = { showCaptures = true },
                                elevation = FloatingActionButtonDefaults.bottomAppBarFabElevation(),
                            ) {
                                Icon(Icons.Outlined.Radar, contentDescription = description)
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (refreshTaskId != null) {
                RefreshBanner(
                    task = task,
                    expanded = bannerExpanded,
                    onToggle = { bannerExpanded = !bannerExpanded },
                    onPaste = { showPaste = true },
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                if (!webViewAvailable) {
                    UnavailableState(Modifier.align(Alignment.Center))
                    return@Box
                }
                // No WebView until there is something to load: a never-loaded WebView paints an opaque white
                // surface that escapes its bounds over the refresh banner, and it costs a renderer process.
                if (lastUrl.isNotBlank()) key(browser.generation) {
                    AndroidView(
                        factory = { viewContext ->
                            createSnifferWebView(viewContext, browser, store).also { view ->
                                if (lastUrl.isNotBlank()) view.loadUrl(lastUrl)
                            }
                        },
                        onRelease = { it.dispose(browser) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (lastUrl.isBlank()) EmptyState(Modifier.align(Alignment.Center))
                if (browser.rendererGone) CrashedState(onReload = browser::recover, modifier = Modifier.align(Alignment.Center))
                if (refresher != null && task != null) {
                    val candidate = LinkRefresher.candidate(task, captures, refresher.rejected)
                    RefreshCandidateCard(
                        candidate = candidate,
                        busy = refresher.busy,
                        result = refresher.result,
                        onUse = { capture -> refresher.use(capture.request, capture.id) },
                        onReject = { capture -> refresher.reject(capture.id) },
                        onDismissResult = refresher::clearResult,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                    )
                }
            }
        }
    }

    if (showCaptures) {
        CapturesSheet(
            captures = captures,
            refreshMode = refresher != null && task != null,
            onSelect = { capture ->
                showCaptures = false
                if (refresher != null && task != null) refresher.use(capture.request, capture.id)
                else probeRequests = listOf(capture.toIntake())
            },
            onClear = {
                store.clear()
                showCaptures = false
            },
            onDismiss = { showCaptures = false },
        )
    }

    if (showPaste && refresher != null) {
        PasteLinkDialog(
            onDismiss = { showPaste = false },
            onSubmit = { url ->
                showPaste = false
                refresher.use(pastedRequest(url, task?.request, task?.pageUrl, browser.userAgent), captureId = null)
            },
        )
    }

    probeRequests?.let { requests ->
        SmartProbeSheet(
            initial = requests,
            onDismiss = { probeRequests = null },
            onSubmitted = { scope.launch { snackbar.showSnackbar(addedMessage) } },
        )
    }
}

private fun SniffedResource.toIntake() = IntakeRequest(
    request = request,
    pageUrl = pageUrl,
    suggestedFileName = fileName.takeIf { fromDownload },
    source = IntakeSource.SNIFFER,
)

/** A link pasted from another browser carries none of the WebView's state, so reuse what the task already had. */
private fun pastedRequest(url: String, previous: RequestContext?, pageUrl: String?, userAgent: String?): RequestContext {
    val carried = buildMap {
        previous?.header("Referer")?.let { put("Referer", it) }
        previous?.header("User-Agent")?.let { put("User-Agent", it) }
    }
    return SnifferRequests.build(url, carried, CookieManager.getInstance().getCookie(url), pageUrl, userAgent)
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.TravelExplore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.intake_sniffer_empty_title), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.intake_sniffer_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}

@Composable
private fun UnavailableState(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.intake_sniffer_unavailable),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier.padding(32.dp),
    )
}

@Composable
private fun CrashedState(onReload: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Text(stringResource(R.string.intake_sniffer_crashed), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onReload) {
            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.intake_sniffer_reload))
        }
    }
}
