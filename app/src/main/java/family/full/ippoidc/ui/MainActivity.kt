package family.full.ippoidc.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import family.full.ippoidc.R
import family.full.ippoidc.appContainer
import family.full.ippoidc.auth.AuthSessionState
import family.full.ippoidc.auth.Pkce
import family.full.ippoidc.discovery.DiscoveredPrintServer
import family.full.ippoidc.discovery.LanServerBrowser
import family.full.ippoidc.ipp.AlertSeverity
import family.full.ippoidc.ipp.CupsPrinterSummary
import family.full.ippoidc.ipp.IppProtocol
import family.full.ippoidc.ipp.PrinterAlert
import family.full.ippoidc.ipp.PrinterMarker
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Settings and OAuth redirect activity for configuring the CUPS/IPP print server. */
class MainActivity : ComponentActivity() {
    private val statusMessage = MutableStateFlow<StatusBanner?>(null)
    private val isExchangingToken = MutableStateFlow(false)
    private val focusedQueueName = MutableStateFlow<String?>(null)
    private val lanServerBrowser: LanServerBrowser by lazy { LanServerBrowser(applicationContext) }
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Non-blocking: printing still works even if sign-in expiry alerts are denied.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            IppOidcTheme {
                val container = appContainer()
                val session by container.authManager.session.collectAsState()
                val banner by statusMessage.collectAsState()
                val exchanging by isExchangingToken.collectAsState()
                val discoveredServers by lanServerBrowser.servers.collectAsState()
                val focusedQueue by focusedQueueName.collectAsState()

                SettingsScreen(
                    session = session,
                    banner = banner,
                    isExchangingToken = exchanging,
                    discoveredServers = discoveredServers,
                    focusedQueueName = focusedQueue,
                    onSignIn = ::startOAuthFlow,
                    onSignOut = {
                        lifecycleScope.launch {
                            container.authManager.signOut()
                            statusMessage.value = StatusBanner("Signed out.", isError = false)
                        }
                    },
                    onRefreshPrinters = ::loadDetailedPrinters,
                    onOpenPrintSettings = {
                        startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
                    },
                    onClearBanner = { statusMessage.value = null },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lanServerBrowser.start()
    }

    override fun onStop() {
        lanServerBrowser.stop()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    //#region OAuth Custom Tabs flow and printer detail loading
    private suspend fun loadDetailedPrinters(serverUrl: String): List<CupsPrinterSummary> {
        val ippClient = appContainer().ippClient
        val summaries = ippClient.getPrinters(serverUrl)
        return coroutineScope {
            summaries.map { summary ->
                async {
                    if (!summary.isCupsQueue) {
                        return@async summary
                    }
                    val attrs = runCatching {
                        ippClient.getPrinterAttributes(
                            serverUrl = serverUrl,
                            queueName = summary.queueName,
                            endpointPath = summary.endpointPath,
                        )
                    }.getOrNull()
                    if (attrs != null) {
                        summary.copy(
                            displayName = attrs.displayName,
                            location = attrs.location ?: summary.location,
                            makeAndModel = attrs.makeAndModel ?: summary.makeAndModel,
                            state = attrs.state,
                            stateReasons = attrs.stateReasons,
                            isAcceptingJobs = attrs.isAcceptingJobs,
                            markers = attrs.markers.ifEmpty { summary.markers },
                            alerts = attrs.alerts.ifEmpty { summary.alerts },
                            endpointPath = attrs.endpointPath,
                        )
                    } else {
                        summary
                    }
                }
            }.awaitAll()
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val queueFromInfo = intent?.getStringExtra(EXTRA_QUEUE_NAME)?.takeIf { it.isNotBlank() }
        if (queueFromInfo != null) {
            focusedQueueName.value = queueFromInfo
        }
        if (intent?.getBooleanExtra(EXTRA_SESSION_EXPIRED, false) == true) {
            intent.removeExtra(EXTRA_SESSION_EXPIRED)
            if (!appContainer().authManager.isSignedIn()) {
                statusMessage.value = StatusBanner(
                    text = getString(R.string.banner_session_expired),
                    isError = true,
                )
            }
        }
        handleOAuthIntent(intent)
    }

    private fun startOAuthFlow(serverUrl: String, manualClientId: String?) {
        val container = appContainer()
        statusMessage.value = null
        isExchangingToken.value = true
        lifecycleScope.launch {
            try {
                val authUrl = container.authManager.beginSignIn(
                    rawServerUrl = serverUrl,
                    manualClientId = manualClientId,
                    redirectUri = Pkce.DEFAULT_REDIRECT_URI,
                )
                isExchangingToken.value = false
                val customTabs = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                customTabs.launchUrl(this@MainActivity, Uri.parse(authUrl))
            } catch (exc: Exception) {
                isExchangingToken.value = false
                statusMessage.value = StatusBanner(
                    text = exc.message ?: "OIDC discovery failed",
                    isError = true,
                )
            }
        }
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "ippoidc" || data.host != "oauth") return
        val container = appContainer()
        isExchangingToken.value = true
        statusMessage.value = null
        lifecycleScope.launch {
            try {
                val tokens = container.authManager.completeSignIn(data.toString())
                val who = tokens.username ?: tokens.email ?: "account"
                statusMessage.value = StatusBanner("Signed in as $who.", isError = false)
                requestNotificationPermissionIfNeeded()
            } catch (exc: Exception) {
                statusMessage.value = StatusBanner(
                    text = exc.message ?: "Sign-in failed",
                    isError = true,
                )
            } finally {
                isExchangingToken.value = false
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        const val EXTRA_SESSION_EXPIRED: String = "family.full.ippoidc.extra.SESSION_EXPIRED"
        const val EXTRA_QUEUE_NAME: String = "family.full.ippoidc.extra.QUEUE_NAME"
    }
    //#endregion
}

//#region Compose UI
private data class StatusBanner(val text: String, val isError: Boolean)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    session: AuthSessionState,
    banner: StatusBanner?,
    isExchangingToken: Boolean,
    discoveredServers: List<DiscoveredPrintServer>,
    focusedQueueName: String?,
    onSignIn: (serverUrl: String, manualClientId: String?) -> Unit,
    onSignOut: () -> Unit,
    onRefreshPrinters: suspend (serverUrl: String) -> List<CupsPrinterSummary>,
    onOpenPrintSettings: () -> Unit,
    onClearBanner: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var serverUrl by remember(session.serverUrl) { mutableStateOf(session.serverUrl) }
    var hasAutoFilledLanServer by remember(session.isSignedIn) { mutableStateOf(false) }
    var manualClientId by remember(session.clientId) { mutableStateOf(session.clientId) }
    var showAdvanced by remember { mutableStateOf(false) }

    LaunchedEffect(discoveredServers, session.isSignedIn) {
        if (!session.isSignedIn &&
            !hasAutoFilledLanServer &&
            serverUrl.isBlank() &&
            discoveredServers.size == 1
        ) {
            serverUrl = discoveredServers.first().url
            hasAutoFilledLanServer = true
        }
    }

    var printers by remember { mutableStateOf<List<CupsPrinterSummary>>(emptyList()) }
    var printersLoading by remember { mutableStateOf(false) }
    var printersError by remember { mutableStateOf<String?>(null) }

    fun loadPrinters() {
        val url = session.serverUrl
        if (!session.isSignedIn || url.isBlank()) return
        scope.launch {
            printersLoading = true
            printersError = null
            try {
                printers = onRefreshPrinters(url)
            } catch (exc: Exception) {
                printersError = exc.message ?: "Failed to query CUPS queues"
            } finally {
                printersLoading = false
            }
        }
    }

    LaunchedEffect(session.isSignedIn, session.serverUrl, focusedQueueName) {
        if (session.isSignedIn && session.serverUrl.isNotBlank()) {
            loadPrinters()
        } else {
            printers = emptyList()
            printersError = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("IPP OIDC") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (banner != null) {
                BannerCard(banner = banner, onDismiss = onClearBanner)
            }

            if (session.isSignedIn) {
                SignedInCard(
                    session = session,
                    onOpenPrintSettings = onOpenPrintSettings,
                    onSignOut = onSignOut,
                )
                PrintersCard(
                    printers = printers,
                    focusedQueueName = focusedQueueName,
                    isLoading = printersLoading,
                    error = printersError,
                    onRefresh = ::loadPrinters,
                )
            } else {
                SignInCard(
                    serverUrl = serverUrl,
                    onServerUrlChange = { serverUrl = it },
                    discoveredServers = discoveredServers,
                    onSelectDiscoveredServer = { serverUrl = it.url },
                    manualClientId = manualClientId,
                    onManualClientIdChange = { manualClientId = it },
                    showAdvanced = showAdvanced,
                    onToggleAdvanced = { showAdvanced = !showAdvanced },
                    isBusy = isExchangingToken,
                    onSubmit = {
                        onSignIn(serverUrl, manualClientId.takeIf { showAdvanced })
                    },
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SignInCard(
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    discoveredServers: List<DiscoveredPrintServer>,
    onSelectDiscoveredServer: (DiscoveredPrintServer) -> Unit,
    manualClientId: String,
    onManualClientIdChange: (String) -> Unit,
    showAdvanced: Boolean,
    onToggleAdvanced: () -> Unit,
    isBusy: Boolean,
    onSubmit: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Connect Print Server",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "Enter your HTTPS CUPS/IPP server URL. " +
                    "OIDC endpoints are discovered via RFC 9728 and sign-in opens in Chrome Custom Tabs " +
                    "so passkeys work natively.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = serverUrl,
                onValueChange = onServerUrlChange,
                label = { Text("Server URL") },
                placeholder = { Text("https://print.example.com") },
                singleLine = true,
                enabled = !isBusy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { if (!isBusy) onSubmit() }),
                modifier = Modifier.fillMaxWidth(),
            )

            if (discoveredServers.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Discovered on local network",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    for (discovered in discoveredServers) {
                        val isSelected = serverUrl.trim().trimEnd('/')
                            .equals(discovered.url, ignoreCase = true)
                        OutlinedCard(
                            onClick = { if (!isBusy) onSelectDiscoveredServer(discovered) },
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth(),
                            border = if (isSelected) {
                                BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                CardDefaults.outlinedCardBorder()
                            },
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = discovered.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = discovered.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            TextButton(onClick = onToggleAdvanced) {
                Text(if (showAdvanced) "Hide advanced" else "Advanced")
            }

            if (showAdvanced) {
                OutlinedTextField(
                    value = manualClientId,
                    onValueChange = onManualClientIdChange,
                    label = { Text("Client ID (optional override)") },
                    supportingText = { Text("Auto-discovered from /.well-known/oauth-protected-resource when present.") },
                    singleLine = true,
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Redirect URI: ${Pkce.DEFAULT_REDIRECT_URI}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Button(
                onClick = onSubmit,
                enabled = !isBusy && serverUrl.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Sign in with SSO")
                }
            }
        }
    }
}

@Composable
private fun SignedInCard(
    session: AuthSessionState,
    onOpenPrintSettings: () -> Unit,
    onSignOut: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = "Connected", style = MaterialTheme.typography.titleMedium)
            DetailRow("Server", session.serverUrl)
            val account = listOfNotNull(session.username, session.email)
                .distinct()
                .joinToString(" · ")
                .ifBlank { "Authenticated" }
            DetailRow("Account", account)
            if (session.clientId.isNotBlank()) {
                DetailRow("Client ID", session.clientId)
            }
            DetailRow(
                "Offline refresh",
                if (session.hasRefreshToken) "Enabled" else "Unavailable (session will expire)",
            )

            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onOpenPrintSettings,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Print Settings")
                }
                OutlinedButton(
                    onClick = onSignOut,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Sign out")
                }
            }
        }
    }
}

@Composable
private fun PrintersCard(
    printers: List<CupsPrinterSummary>,
    focusedQueueName: String?,
    isLoading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
) {
    val orderedPrinters = remember(printers, focusedQueueName) {
        if (focusedQueueName.isNullOrBlank()) {
            printers
        } else {
            printers.sortedByDescending {
                it.queueName == focusedQueueName || it.endpointPath == focusedQueueName
            }
        }
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "Discovered Queues", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onRefresh, enabled = !isLoading) {
                    Text(if (isLoading) "Refreshing..." else "Refresh")
                }
            }

            if (error != null) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (isLoading && orderedPrinters.isEmpty()) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            } else if (orderedPrinters.isEmpty()) {
                Text(
                    text = "No queues returned by CUPS-Get-Printers.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                orderedPrinters.forEachIndexed { index, printer ->
                    if (index > 0) HorizontalDivider()
                    PrinterQueueDetails(
                        printer = printer,
                        isFocused = printer.queueName == focusedQueueName ||
                            printer.endpointPath == focusedQueueName,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrinterQueueDetails(
    printer: CupsPrinterSummary,
    isFocused: Boolean,
) {
    Column(
        modifier = if (isFocused) {
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(8.dp),
                )
                .padding(10.dp)
        } else {
            Modifier.fillMaxWidth()
        },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = printer.displayName, style = MaterialTheme.typography.bodyLarge)
            val meta = buildList {
                add(printer.queueName)
                add(formatPrinterState(printer.state, printer.isAcceptingJobs))
                printer.location?.let { add(it) }
            }.joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (printer.alerts.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (alert in printer.alerts) {
                    PrinterAlertChip(alert = alert)
                }
            }
        }

        if (printer.markers.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (marker in printer.markers) {
                    MarkerLevelRow(marker = marker)
                }
            }
        }
    }
}

@Composable
private fun PrinterAlertChip(alert: PrinterAlert) {
    val (containerColor, contentColor) = when (alert.severity) {
        AlertSeverity.ERROR -> MaterialTheme.colorScheme.errorContainer to
            MaterialTheme.colorScheme.onErrorContainer
        AlertSeverity.WARNING -> MaterialTheme.colorScheme.tertiaryContainer to
            MaterialTheme.colorScheme.onTertiaryContainer
        AlertSeverity.INFO -> MaterialTheme.colorScheme.secondaryContainer to
            MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(8.dp),
    ) {
        Text(
            text = alert.label,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun MarkerLevelRow(marker: PrinterMarker) {
    val shape = RoundedCornerShape(4.dp)
    val percent = marker.percent
    val fraction = (percent ?: 0) / 100f
    val statusText = when {
        marker.isUnknown -> "Unknown"
        marker.isLow -> "$percent% · Low"
        else -> "$percent%"
    }
    val statusColor = if (marker.isLow) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = marker.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (marker.isLow) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = statusColor,
                fontWeight = if (marker.isLow) FontWeight.SemiBold else FontWeight.Normal,
            )
        }

        val trackColor = MaterialTheme.colorScheme.surfaceVariant
        val onDarkTrackColor = MaterialTheme.colorScheme.onSurface
            .copy(alpha = 0.85f)
            .compositeOver(trackColor)
        val adaptedColors = MarkerColorContrast.adaptColors(
            colors = marker.colorArgbValues,
            trackArgb = trackColor.toArgb().toLong() and 0xFFFFFFFFL,
            onDarkTrackArgb = onDarkTrackColor.toArgb().toLong() and 0xFFFFFFFFL,
        ).map { Color(it) }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(shape)
                .background(trackColor)
                .border(
                    width = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = shape,
                ),
        ) {
            if (!marker.isUnknown && fraction > 0f) {
                val fillModifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0.02f, 1f))
                    .fillMaxHeight()
                    .clip(shape)
                when {
                    adaptedColors.size >= 2 -> Box(
                        modifier = fillModifier.background(Brush.horizontalGradient(adaptedColors)),
                    )
                    adaptedColors.size == 1 -> Box(
                        modifier = fillModifier.background(adaptedColors.single()),
                    )
                    else -> Box(
                        modifier = fillModifier.background(
                            if (marker.isLow) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun BannerCard(banner: StatusBanner, onDismiss: () -> Unit) {
    val containerColor = if (banner.isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (banner.isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = banner.text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text("Dismiss", color = contentColor)
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun formatPrinterState(state: Int, accepting: Boolean): String {
    if (!accepting) return "Not accepting jobs"
    return when (state) {
        IppProtocol.PRINTER_STATE_IDLE -> "Idle"
        IppProtocol.PRINTER_STATE_PROCESSING -> "Printing"
        IppProtocol.PRINTER_STATE_STOPPED -> "Stopped"
        else -> "State $state"
    }
}

@Composable
private fun IppOidcTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val context = LocalContext.current
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}
//#endregion
