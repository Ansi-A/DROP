package dev.drop.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.drop.app.benchmark.DropBenchmarkHarness
import dev.drop.app.ui.DropAppRoot
import dev.drop.app.ui.DropTheme
import dev.drop.app.viewmodel.DropViewModel
import dev.drop.app.viewmodel.SystemActionKind
import dev.drop.discovery.DropPermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val viewModel: DropViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        viewModel.handleIncomingDeepLink(intent?.data)

        setContent {
            DropTheme {
                val state by viewModel.uiState.collectAsState()

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions(),
                ) {
                    viewModel.refreshPermissionIndicators()
                    viewModel.refreshMediaAfterPermissionGrant()
                }

                var hasCameraPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED,
                    )
                }

                val cameraPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    hasCameraPermission = granted
                    viewModel.setQrScannerOpen(granted)
                }

                // Auto-request camera permission the instant Sender enters Connect screen so QR scanner opens hands-free
                LaunchedEffect(state.screen, state.role) {
                    if (state.screen == dev.drop.app.viewmodel.DropScreen.DISCOVERY &&
                        state.role == dev.drop.app.viewmodel.DropRole.SENDER
                    ) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                        hasCameraPermission = granted
                        if (granted) {
                            viewModel.setQrScannerOpen(true)
                        } else {
                            viewModel.setQrScannerOpen(false)
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    }
                }

                val filePickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenMultipleDocuments(),
                ) { uris ->
                    viewModel.addSelectedUris(uris)
                }

                LaunchedEffect(Unit) {
                    val perms = DropPermissions.requiredRuntimePermissions()
                    if (perms.isNotEmpty()) {
                        permissionLauncher.launch(perms.toTypedArray())
                    }
                }

                // Keep screen awake during QR display, WebDrop & active transfers; handle hardware Back cleanly
                LaunchedEffect(state.screen) {
                    val keepOn = state.screen == dev.drop.app.viewmodel.DropScreen.DISCOVERY ||
                        state.screen == dev.drop.app.viewmodel.DropScreen.TRANSFER_PROGRESS ||
                        state.screen == dev.drop.app.viewmodel.DropScreen.CONFIRM_CONNECTION ||
                        state.screen == dev.drop.app.viewmodel.DropScreen.WEBDROP
                    if (keepOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                BackHandler(enabled = state.screen != dev.drop.app.viewmodel.DropScreen.HOME) {
                    when (state.screen) {
                        dev.drop.app.viewmodel.DropScreen.TRANSFER_PROGRESS,
                        dev.drop.app.viewmodel.DropScreen.CONFIRM_CONNECTION,
                        -> viewModel.cancelActiveTransfer()
                        else -> viewModel.returnHome()
                    }
                }

                DropAppRoot(
                    state = state,
                    onStartSend = viewModel::startSendFlow,
                    onStartReceive = viewModel::startReceiveFlow,
                    onStartSendToPcWifi = viewModel::startSendToPcWifiFlow,
                    onStartSendToPcUsb = viewModel::startSendToPcUsbFlow,
                    onStartReceiveFromPc = viewModel::startReceiveFromPcFlow,
                    onOpenReceived = viewModel::openReceivedScreen,
                    onSelectChunkSize = viewModel::setChunkSize,
                    onSelectCategory = viewModel::selectShareCategory,
                    onToggleSystemApps = viewModel::toggleIncludeSystemApps,
                    onRefreshCategory = viewModel::refreshActiveCategory,
                    onSearchQueryChange = viewModel::updateSearchQuery,
                    onToggleItem = viewModel::toggleShareableItem,
                    onClearSelection = viewModel::clearSelection,
                    onRequestMediaPermission = {
                        permissionLauncher.launch(DropPermissions.requiredMediaPermissions().toTypedArray())
                    },
                    onLoadAppIcon = viewModel.mediaRepository::loadAppIcon,
                    onLoadMediaThumbnail = viewModel.mediaRepository::loadMediaThumbnail,
                    onPickFiles = { filePickerLauncher.launch(arrayOf("*/*")) },
                    onProceedToDiscovery = viewModel::proceedToSenderDiscovery,
                    onStartInstantHotspot = { viewModel.startInstantHotspot(silentOnFail = false) },
                    onToggleAutoAccept = viewModel::toggleAutoAccept,
                    onToggleExtremeTurbo = viewModel::toggleExtremeTurbo,
                    onOpenExtremeTurbo = viewModel::openExtremeTurboScreen,
                    onEstablishExtremeTurbo = viewModel::establishExtremeTurboLink,
                    onExtremeTurboSend = viewModel::startExtremeTurboSend,
                    onExtremeTurboReceive = viewModel::startExtremeTurboReceive,
                    onOpenQrScanner = {
                        if (hasCameraPermission) {
                            viewModel.setQrScannerOpen(true)
                        } else {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    onCloseQrScanner = { viewModel.setQrScannerOpen(false) },
                    onSelectPeer = viewModel::connectToPeer,
                    onConnectBootstrap = viewModel::connectViaBootstrapInput,
                    onApproveIncoming = viewModel::respondToApproval,
                    onCancelTransfer = viewModel::cancelActiveTransfer,
                    onOpenOrInstallFile = viewModel::openOrInstallReceivedFile,
                    onDeleteReceivedFile = viewModel::deleteReceivedFile,
                    onStatusAction = { kind ->
                        when (kind) {
                            SystemActionKind.ENABLE_WIFI -> {
                                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    Intent(Settings.Panel.ACTION_WIFI)
                                } else {
                                    Intent(Settings.ACTION_WIFI_SETTINGS)
                                }
                                runCatching { startActivity(intent) }
                            }

                            SystemActionKind.ENABLE_BLUETOOTH -> {
                                runCatching { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                            }

                            SystemActionKind.OPEN_HOTSPOT_SETTINGS -> {
                                val directHotspot = Intent().setClassName(
                                    "com.android.settings",
                                    "com.android.settings.TetherSettings",
                                )
                                runCatching { startActivity(directHotspot) }
                                    .onFailure {
                                        runCatching { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
                                    }
                            }

                            SystemActionKind.OPEN_LOCATION_SETTINGS -> {
                                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                            }

                            SystemActionKind.RETRY_CONNECT -> {
                                viewModel.retryLastTransfer()
                            }
                        }
                    },
                    onRequestAllPermissions = {
                        val allPerms = (DropPermissions.requiredRuntimePermissions() + Manifest.permission.CAMERA).distinct()
                        permissionLauncher.launch(allPerms.toTypedArray())
                    },
                    onSendMore = viewModel::sendMoreOnActiveConnection,
                    onStayReadyReceive = viewModel::readyForNextReceive,
                    onStartWebDrop = viewModel::startWebDropSession,
                    onStopWebDrop = viewModel::stopWebDropSession,
                    onReturnHome = viewModel::returnHome,
                    onDismissError = viewModel::clearError,
                    benchmarkSlot = if (BuildConfig.BENCHMARK_ENABLED) {
                        {
                            val scope = rememberCoroutineScope()
                            var running by remember { mutableStateOf(false) }
                            var summary by remember { mutableStateOf<String?>(null) }
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Benchmark Harness (debug/benchmark only)",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        DropBenchmarkHarness.PayloadTier.entries.forEach { tier ->
                                            OutlinedButton(
                                                enabled = !running,
                                                onClick = {
                                                    running = true
                                                    summary = "Running ${tier.label}…"
                                                    scope.launch {
                                                        val report = withContext(Dispatchers.IO) {
                                                            DropBenchmarkHarness.runTier(
                                                                tier = tier,
                                                                chunkSizeBytes = state.chunkSizeBytes,
                                                                requireTls13 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                                                            )
                                                        }
                                                        summary = report.formatSummary()
                                                        running = false
                                                    }
                                                },
                                            ) {
                                                Text(tier.label)
                                            }
                                        }
                                    }
                                    summary?.let {
                                        Text(
                                            text = it,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleIncomingDeepLink(intent.data)
    }
}
