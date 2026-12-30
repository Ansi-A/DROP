package dev.drop.app.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.drop.app.transfer.DropErrorTranslator
import dev.drop.app.transfer.ReceivedFileItem
import dev.drop.app.transfer.ShareCategory
import dev.drop.app.transfer.ShareableItem
import dev.drop.app.transfer.TransferResult
import dev.drop.app.viewmodel.DropRole
import dev.drop.app.viewmodel.DropScreen
import dev.drop.app.viewmodel.DropUiState
import dev.drop.app.viewmodel.SystemActionKind
import dev.drop.discovery.DiscoveredPeer
import dev.drop.discovery.QrMatrixEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun DropAppRoot(
    state: DropUiState,
    onStartSend: () -> Unit,
    onStartReceive: () -> Unit,
    onStartSendToPcWifi: () -> Unit,
    onStartSendToPcUsb: () -> Unit,
    onStartReceiveFromPc: () -> Unit,
    onOpenReceived: () -> Unit,
    onSelectChunkSize: (Int) -> Unit,
    onSelectCategory: (ShareCategory) -> Unit,
    onToggleSystemApps: () -> Unit,
    onRefreshCategory: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleItem: (ShareableItem) -> Unit,
    onClearSelection: () -> Unit,
    onRequestMediaPermission: () -> Unit,
    onLoadAppIcon: (String) -> Bitmap?,
    onLoadMediaThumbnail: (Uri) -> Bitmap?,
    onPickFiles: () -> Unit,
    onProceedToDiscovery: () -> Unit,
    onStartInstantHotspot: () -> Unit,
    onToggleAutoAccept: () -> Unit,
    onToggleExtremeTurbo: () -> Unit = {},
    onOpenExtremeTurbo: () -> Unit = {},
    onEstablishExtremeTurbo: () -> Unit = {},
    onExtremeTurboSend: () -> Unit = {},
    onExtremeTurboReceive: () -> Unit = {},
    onOpenQrScanner: () -> Unit,
    onCloseQrScanner: () -> Unit,
    onSelectPeer: (DiscoveredPeer) -> Unit,
    onConnectBootstrap: (String) -> Unit,
    onApproveIncoming: (Boolean) -> Unit,
    onCancelTransfer: () -> Unit,
    onOpenOrInstallFile: (File) -> Unit,
    onDeleteReceivedFile: (File) -> Unit,
    onStatusAction: (SystemActionKind) -> Unit,
    onRequestAllPermissions: () -> Unit,
    onSendMore: () -> Unit,
    onStayReadyReceive: () -> Unit,
    onStartWebDrop: () -> Unit = {},
    onStopWebDrop: () -> Unit = {},
    onReturnHome: () -> Unit,
    onDismissError: () -> Unit,
    benchmarkSlot: (@Composable () -> Unit)? = null,
) {
    var showSplash by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    var showPrivacySheet by remember { mutableStateOf(false) }
    var showPcSheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        delay(650L)
        showSplash = false
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                if (state.screen != DropScreen.HOME && (state.liveStatus.isNotBlank() || state.statusAction != null)) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = state.liveStatus.ifBlank { "Ready" },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            state.statusAction?.let { action ->
                                Button(
                                    onClick = { onStatusAction(action.kind) },
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(action.label, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                state.errorBanner?.let { err ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "NOTICE",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.2.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = err,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            TextButton(onClick = onDismissError) {
                                Text("OK", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                AnimatedContent(
                    targetState = state.screen,
                    transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                    label = "drop-screen-transition",
                    modifier = Modifier.weight(1f),
                ) { targetScreen ->
                    when (targetScreen) {
                        DropScreen.HOME -> HomeScreen(
                            state = state,
                            onStartSend = onStartSend,
                            onStartReceive = onStartReceive,
                            onOpenReceived = onOpenReceived,
                            onSelectChunkSize = onSelectChunkSize,
                            onRequestAllPermissions = onRequestAllPermissions,
                            onOpenPcTransfer = { showPcSheet = true },
                            onStartWebDrop = onStartWebDrop,
                            onToggleAutoAccept = onToggleAutoAccept,
                            onToggleExtremeTurbo = onToggleExtremeTurbo,
                            onOpenExtremeTurbo = onOpenExtremeTurbo,
                            onOpenPrivacyInfo = { showPrivacySheet = true },
                            benchmarkSlot = benchmarkSlot,
                        )

                        DropScreen.FILE_SELECTION -> FileSelectionScreen(
                            state = state,
                            onSelectCategory = onSelectCategory,
                            onToggleSystemApps = onToggleSystemApps,
                            onRefreshCategory = onRefreshCategory,
                            onSearchQueryChange = onSearchQueryChange,
                            onToggleItem = onToggleItem,
                            onClearSelection = onClearSelection,
                            onRequestMediaPermission = onRequestMediaPermission,
                            onLoadAppIcon = onLoadAppIcon,
                            onLoadMediaThumbnail = onLoadMediaThumbnail,
                            onPickFiles = onPickFiles,
                            onContinue = onProceedToDiscovery,
                            onBack = onReturnHome,
                        )

                        DropScreen.DISCOVERY -> DiscoveryScreen(
                            state = state,
                            onStartInstantHotspot = onStartInstantHotspot,
                            onToggleAutoAccept = onToggleAutoAccept,
                            onOpenQrScanner = onOpenQrScanner,
                            onCloseQrScanner = onCloseQrScanner,
                            onSelectPeer = onSelectPeer,
                            onConnectBootstrap = onConnectBootstrap,
                            onSendToPairedPc = onSendMore,
                            onBack = onReturnHome,
                        )

                        DropScreen.CONFIRM_CONNECTION -> ConnectionConfirmationScreen(
                            state = state,
                            onApprove = onApproveIncoming,
                            onCancel = onCancelTransfer,
                        )

                        DropScreen.TRANSFER_PROGRESS -> TransferProgressScreen(
                            state = state,
                            onCancel = onCancelTransfer,
                        )

                        DropScreen.TRANSFER_DONE -> TransferCompletedScreen(
                            state = state,
                            onOpenOrInstallFile = onOpenOrInstallFile,
                            onOpenReceived = onOpenReceived,
                            onSendMore = onSendMore,
                            onStayReadyReceive = onStayReadyReceive,
                            onDone = onReturnHome,
                        )

                        DropScreen.RECEIVED_FILES -> ReceivedFilesScreen(
                            files = state.receivedFiles,
                            onOpenOrInstall = onOpenOrInstallFile,
                            onDelete = onDeleteReceivedFile,
                            onStartReceive = onStartReceive,
                            onBack = onReturnHome,
                        )

                        DropScreen.WEBDROP -> WebDropScreen(
                            state = state,
                            onAddFiles = onPickFiles,
                            onOpenReceived = onOpenReceived,
                            onStop = onStopWebDrop,
                        )

                        DropScreen.EXTREME_TURBO -> ExtremeTurboScreen(
                            state = state,
                            onEstablish = onEstablishExtremeTurbo,
                            onSend = onExtremeTurboSend,
                            onReceive = onExtremeTurboReceive,
                            onBack = onReturnHome,
                        )
                    }
                }
            }
        }

        // Smooth animated monochrome splash overlay on cold start
        AnimatedVisibility(
            visible = showSplash,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(260)),
        ) {
            DropSplashScreen()
        }

        if (showPrivacySheet) {
            PrivacyAndAboutDialog(onDismiss = { showPrivacySheet = false })
        }

        if (showPcSheet) {
            PcTransferDialog(
                onSendWifi = {
                    showPcSheet = false
                    onStartSendToPcWifi()
                },
                onSendUsb = {
                    showPcSheet = false
                    onStartSendToPcUsb()
                },
                onReceiveFromPc = {
                    showPcSheet = false
                    onStartWebDrop()
                },
                onDismiss = { showPcSheet = false },
            )
        }
    }
}

@Composable
private fun DropSplashScreen() {
    var appeared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { appeared = true }
    val scale by animateFloatAsState(
        targetValue = if (appeared) 1f else 0.90f,
        animationSpec = tween(durationMillis = 360),
        label = "splash-scale",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.scale(scale),
        ) {
            Icon(
                imageVector = DropIcons.DropLogo,
                contentDescription = "DROP",
                tint = Color.White,
                modifier = Modifier.size(92.dp),
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "DROP",
                color = Color.White,
                fontSize = 40.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 9.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "OFFLINE · DIRECT · ZERO TRACKING",
                color = Color(0xFF9E9E9E),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 2.sp,
            )
        }
    }
}

@Composable
private fun PrivacyAndAboutDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(DropIcons.Info, contentDescription = null, modifier = Modifier.size(22.dp))
                        Column {
                            Text(
                                text = "ABOUT DROP",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 1.5.sp,
                            )
                            Text(
                                text = "v${dev.drop.app.BuildConfig.VERSION_NAME} · GNU GPLv3",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(DropIcons.Close, contentDescription = "Close", modifier = Modifier.size(20.dp))
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("DIRECT OFFLINE TRANSFERS", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    Text(
                        text = "Sends files, folders, and installed apps directly between Android, Windows, Linux, macOS, and any browser over Wi-Fi Direct, Mobile Hotspot, LAN, USB-C cable, or Extreme Turbo dual-pipe bonding.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("TRANSPORT & VERIFICATION", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    Text(
                        text = "Native transfers use up to 4 parallel TLS 1.3 streams with 6-digit SAS pairing and per-chunk SHA-256 verification. Interrupted transfers resume from the last verified chunk.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("STORAGE & SOURCE", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    Text(
                        text = "Received files are saved to Downloads/DROP. No accounts, cloud relays, or analytics. Source code: github.com/Ansi-A/DROP",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Button(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("CLOSE", fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                }
            }
        }
    }
}

@Composable
private fun PcTransferDialog(
    onSendWifi: () -> Unit,
    onSendUsb: () -> Unit,
    onReceiveFromPc: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(DropIcons.Laptop, contentDescription = null, modifier = Modifier.size(22.dp))
                        Column {
                            Text(
                                text = "PC TRANSFER",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 1.5.sp,
                            )
                            Text(
                                text = "WINDOWS · LINUX · MACOS",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(DropIcons.Close, contentDescription = "Close", modifier = Modifier.size(20.dp))
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                Button(
                    onClick = onSendWifi,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                    ) {
                        Text("CONNECT TO PC · WI-FI / HOTSPOT", fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                        Text(
                            "2-way session · Scan PC QR once, then send & receive freely (use 5 GHz Hotspot for 30+ MB/s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.82f),
                        )
                    }
                }

                OutlinedButton(
                    onClick = onSendUsb,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                    ) {
                        Text("CONNECT TO PC · USB-C CABLE", fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                        Text(
                            "2-way cable turbo · Works offline even in Airplane Mode (click Activate on PC)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                TextButton(
                    onClick = onReceiveFromPc,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Share via Browser / iPhone (WebDrop · No App Needed)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(
    state: DropUiState,
    onStartSend: () -> Unit,
    onStartReceive: () -> Unit,
    onOpenReceived: () -> Unit,
    onSelectChunkSize: (Int) -> Unit,
    onRequestAllPermissions: () -> Unit,
    onOpenPcTransfer: () -> Unit,
    onStartWebDrop: () -> Unit,
    onToggleAutoAccept: () -> Unit,
    onToggleExtremeTurbo: () -> Unit,
    onOpenExtremeTurbo: () -> Unit,
    onOpenPrivacyInfo: () -> Unit,
    benchmarkSlot: (@Composable () -> Unit)?,
) {
    @Suppress("UNUSED_VARIABLE")
    val unusedSelect = onSelectChunkSize

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = DropIcons.DropLogo,
                    contentDescription = "DROP Logo",
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(44.dp),
                )
                Column {
                    Text(
                        text = "DROP",
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 5.sp,
                        maxLines = 1,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "OFFLINE · DIRECT · GPLv3",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Top-right compact PC transfer chip + About (i) button — guaranteed visible on all widths
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    onClick = onOpenPcTransfer,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.height(38.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = DropIcons.Laptop,
                            contentDescription = "Send or Receive with PC",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "PC",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                        )
                    }
                }

                Surface(
                    onClick = onOpenPrivacyInfo,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = CircleShape,
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = DropIcons.Info,
                            contentDescription = "About DROP",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            // Primary hero SEND card — pure stark contrast
            Surface(
                onClick = onStartSend,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(98.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "SEND",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 3.sp,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Apps · Photos · Videos · Files",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.72f),
                        )
                    }
                    Icon(
                        imageVector = DropIcons.Send,
                        contentDescription = "Send",
                        modifier = Modifier.size(30.dp),
                    )
                }
            }

            // Secondary hero RECEIVE card — crisp 1.5dp outline
            Surface(
                onClick = onStartReceive,
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(98.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "RECEIVE",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 3.sp,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Create direct link · Show QR",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = DropIcons.Receive,
                        contentDescription = "Receive",
                        modifier = Modifier.size(30.dp),
                    )
                }
            }

            // Prominent third hero card: WEB DROP (iPhone / iPad / Laptop / Any Browser — No App Needed)
            Surface(
                onClick = onStartWebDrop,
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(82.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "WEB DROP",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 2.5.sp,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "iPhone · iPad · Laptop · Any Browser (No App)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = DropIcons.QrCode,
                        contentDescription = "WebDrop Browser Mode",
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Instant Auto-Accept toggle right on HomeScreen (applies to USB-C, PC, and Phone transfers)
            Surface(
                onClick = onToggleAutoAccept,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (state.autoAcceptIncoming) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "AUTO-ACCEPT INCOMING",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                        )
                        Text(
                            text = if (state.autoAcceptIncoming) "ON · USB-C, PC & Phone transfers start immediately"
                            else "OFF · Ask before receiving from new devices",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = state.autoAcceptIncoming,
                        onCheckedChange = { onToggleAutoAccept() },
                    )
                }
            }

            // Circular Animated EXTREME TURBO DROP Entry Card (USB-C + Hotspot / Wi-Fi / Wi-Fi Direct)
            Surface(
                onClick = onOpenExtremeTurbo,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    TurboPulseRing(
                        active = true,
                        modifier = Modifier.size(44.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "EXTREME TURBO DROP",
                            style = MaterialTheme.typography.labelLarge,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.4.sp,
                        )
                        Text(
                            text = "Bond USB-C + Hotspot / Wi-Fi / Direct · Dual-pipe speed",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "OPEN >",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Surface(
                onClick = onOpenReceived,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = DropIcons.Folder,
                            contentDescription = "Received",
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = "RECEIVED FILES & APPS",
                            style = MaterialTheme.typography.labelLarge,
                            letterSpacing = 1.2.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "${state.receivedFiles.size}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                        Icon(
                            imageVector = DropIcons.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            // Minimal monochrome permission status lights (solid dot = granted, hollow ring = tap to allow)
            val perms = state.permissions
            Surface(
                onClick = onRequestAllPermissions,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PermissionLight("Wi-Fi", perms.wifi)
                    PermissionLight("BT", perms.bluetooth)
                    PermissionLight("Cam", perms.camera)
                    PermissionLight("Files", perms.media)
                    PermissionLight("Notif", perms.notifications)
                }
            }
            Text(
                text = state.deviceName,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            benchmarkSlot?.invoke()
        }
    }
}

@Composable
private fun PermissionLight(label: String, granted: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Surface(
            color = if (granted) MaterialTheme.colorScheme.onBackground else Color.Transparent,
            border = BorderStroke(
                width = 1.5.dp,
                color = if (granted) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            shape = CircleShape,
            modifier = Modifier.size(8.dp),
        ) {}
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = if (granted) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FileSelectionScreen(
    state: DropUiState,
    onSelectCategory: (ShareCategory) -> Unit,
    onToggleSystemApps: () -> Unit,
    onRefreshCategory: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleItem: (ShareableItem) -> Unit,
    onClearSelection: () -> Unit,
    onRequestMediaPermission: () -> Unit,
    onLoadAppIcon: (String) -> Bitmap?,
    onLoadMediaThumbnail: (Uri) -> Bitmap?,
    onPickFiles: () -> Unit,
    onContinue: () -> Unit,
    onBack: () -> Unit,
) {
    val activeCategory = state.activeCategory
    val rawItems = state.catalogByCategory[activeCategory].orEmpty()
    val filteredItems = remember(rawItems, state.searchQuery) {
        val q = state.searchQuery.trim()
        if (q.isEmpty()) rawItems
        else rawItems.filter {
            it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
        }
    }
    val needsMediaPerm = activeCategory != ShareCategory.APPS && !state.hasMediaPermission

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            ScreenHeader(title = "SEND", onBack = onBack)
            TextButton(onClick = onPickFiles) {
                Icon(DropIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("STORAGE")
            }
        }

        val monoChipColors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surface,
            labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            iconColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedContainerColor = MaterialTheme.colorScheme.onBackground,
            selectedLabelColor = MaterialTheme.colorScheme.background,
            selectedLeadingIconColor = MaterialTheme.colorScheme.background,
        )
        val monoChipBorder = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = false,
            borderColor = MaterialTheme.colorScheme.outline,
            selectedBorderColor = MaterialTheme.colorScheme.onBackground,
            borderWidth = 1.dp,
            selectedBorderWidth = 1.5.dp,
        )

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        ) {
            items(ShareCategory.entries) { category ->
                val catIcon = when (category) {
                    ShareCategory.APPS -> DropIcons.Apps
                    ShareCategory.PHOTOS -> DropIcons.Photo
                    ShareCategory.VIDEOS -> DropIcons.Video
                    ShareCategory.AUDIO -> DropIcons.Audio
                    ShareCategory.FILES -> DropIcons.FileDoc
                }
                val isSelected = activeCategory == category
                FilterChip(
                    selected = isSelected,
                    onClick = { onSelectCategory(category) },
                    colors = monoChipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = isSelected,
                        borderColor = MaterialTheme.colorScheme.outline,
                        selectedBorderColor = MaterialTheme.colorScheme.onBackground,
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.5.dp,
                    ),
                    leadingIcon = {
                        Icon(catIcon, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(
                            category.label,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        )
                    },
                )
            }
        }

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchQueryChange,
            leadingIcon = {
                Icon(DropIcons.Search, contentDescription = "Search", modifier = Modifier.size(18.dp))
            },
            trailingIcon = if (state.searchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(DropIcons.Close, contentDescription = "Clear search", modifier = Modifier.size(18.dp))
                    }
                }
            } else null,
            placeholder = { Text("Search ${activeCategory.label.lowercase()}…") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
        )

        if (activeCategory == ShareCategory.APPS) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = state.includeSystemApps,
                    onClick = onToggleSystemApps,
                    colors = monoChipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = state.includeSystemApps,
                        borderColor = MaterialTheme.colorScheme.outline,
                        selectedBorderColor = MaterialTheme.colorScheme.onBackground,
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.5.dp,
                    ),
                    label = {
                        Text(
                            "System Apps",
                            fontWeight = if (state.includeSystemApps) FontWeight.Bold else FontWeight.Medium,
                        )
                    },
                )
                TextButton(onClick = onRefreshCategory) {
                    Icon(DropIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("${filteredItems.size}")
                }
            }
        }

        if (needsMediaPerm) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Allow media access to browse ${activeCategory.label.lowercase()}.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onRequestMediaPermission) {
                        Text("Allow")
                    }
                }
            }
        } else if (state.hasPartialMediaAccess && (activeCategory == ShareCategory.PHOTOS || activeCategory == ShareCategory.VIDEOS)) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Selected ${activeCategory.label.lowercase()} only — add more anytime.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onRequestMediaPermission) {
                        Text("Manage")
                    }
                }
            }
        }

        if (activeCategory == ShareCategory.FILES) {
            OutlinedButton(
                onClick = onPickFiles,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
            ) {
                Icon(DropIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Browse Any Folder / File")
            }
        }

        when {
            state.loadingCategory == activeCategory -> {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp)
                        Text(
                            text = "Loading ${activeCategory.label.lowercase()}…",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            filteredItems.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = if (state.searchQuery.isNotBlank()) {
                                "No matches for \"${state.searchQuery}\""
                            } else {
                                "No ${activeCategory.label.lowercase()} found."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.searchQuery.isNotBlank()) {
                            OutlinedButton(onClick = { onSearchQueryChange("") }) {
                                Text("CLEAR SEARCH")
                            }
                        } else {
                            OutlinedButton(onClick = onPickFiles) {
                                Text("BROWSE STORAGE")
                            }
                        }
                    }
                }
            }

            activeCategory == ShareCategory.APPS -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    gridItems(filteredItems, key = { it.id }) { item ->
                        ShareableAppGridTile(
                            item = item,
                            selected = item.id in state.selectedItemIds,
                            onLoadAppIcon = onLoadAppIcon,
                            onClick = { onToggleItem(item) },
                        )
                    }
                }
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(filteredItems, key = { it.id }) { item ->
                        ShareableItemRow(
                            item = item,
                            selected = item.id in state.selectedItemIds,
                            onLoadAppIcon = onLoadAppIcon,
                            onLoadMediaThumbnail = onLoadMediaThumbnail,
                            onClick = { onToggleItem(item) },
                        )
                    }
                }
            }
        }

        val selectedApps = remember(rawItems, state.selectedItemIds, activeCategory) {
            if (activeCategory == ShareCategory.APPS) {
                rawItems.filter { it.id in state.selectedItemIds }
            } else emptyList()
        }
        if (selectedApps.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            ) {
                items(selectedApps, key = { "sel_${it.id}" }) { selItem ->
                    SelectedAppChipCircle(
                        item = selItem,
                        onLoadAppIcon = onLoadAppIcon,
                        onRemove = { onToggleItem(selItem) },
                    )
                }
            }
        }

        val totalBytes = state.selectedFiles.sumOf { it.sizeBytes }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "${state.selectedFiles.size} SELECTED · ${Formatters.formatBytes(totalBytes)}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
            )
            if (state.selectedFiles.isNotEmpty()) {
                TextButton(onClick = onClearSelection) { Text("Clear") }
            }
        }
        Button(
            onClick = onContinue,
            enabled = state.selectedFiles.isNotEmpty(),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Icon(DropIcons.QrCode, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                text = if (state.selectedFiles.isEmpty()) "SELECT ITEMS TO SEND"
                else "SEND (${state.selectedFiles.size})",
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp,
            )
        }
    }
}

@Composable
private fun ShareableAppGridTile(
    item: ShareableItem,
    selected: Boolean,
    onLoadAppIcon: (String) -> Bitmap?,
    onClick: () -> Unit,
) {
    val iconBmp by produceState<Bitmap?>(initialValue = null, key1 = item.id) {
        value = withContext(Dispatchers.IO) {
            item.packageName?.let(onLoadAppIcon)
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp, horizontal = 2.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(62.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(
                        width = if (selected) 2.dp else 1.dp,
                        color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outline,
                        shape = CircleShape,
                    ),
            ) {
                val bmp = iconBmp
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape),
                    )
                } else {
                    Icon(
                        DropIcons.Apps,
                        contentDescription = item.title,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
            if (selected) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onBackground)
                        .border(1.5.dp, MaterialTheme.colorScheme.background, CircleShape),
                ) {
                    Text(
                        text = "✓",
                        color = MaterialTheme.colorScheme.background,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Black,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = item.title,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Text(
            text = Formatters.formatBytes(item.sizeBytes),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SelectedAppChipCircle(
    item: ShareableItem,
    onLoadAppIcon: (String) -> Bitmap?,
    onRemove: () -> Unit,
) {
    val iconBmp by produceState<Bitmap?>(initialValue = null, key1 = item.id) {
        value = withContext(Dispatchers.IO) {
            item.packageName?.let(onLoadAppIcon)
        }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(40.dp)
            .clickable(onClick = onRemove),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.onBackground, CircleShape),
        ) {
            val bmp = iconBmp
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Remove ${item.title}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape),
                )
            } else {
                Icon(DropIcons.Apps, contentDescription = "Remove ${item.title}", modifier = Modifier.size(16.dp))
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(15.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onBackground),
        ) {
            Text(
                text = "×",
                color = MaterialTheme.colorScheme.background,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun ShareableItemRow(
    item: ShareableItem,
    selected: Boolean,
    onLoadAppIcon: (String) -> Bitmap?,
    onLoadMediaThumbnail: (Uri) -> Bitmap?,
    onClick: () -> Unit,
) {
    val thumb by produceState<Bitmap?>(initialValue = null, key1 = item.id) {
        value = withContext(Dispatchers.IO) {
            when {
                item.packageName != null -> onLoadAppIcon(item.packageName)
                item.contentUri != null && (item.category == ShareCategory.PHOTOS || item.category == ShareCategory.VIDEOS) ->
                    onLoadMediaThumbnail(item.contentUri)
                else -> null
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outline,
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val bmp = thumb
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            } else {
                val catIcon = when (item.category) {
                    ShareCategory.APPS -> DropIcons.Apps
                    ShareCategory.PHOTOS -> DropIcons.Photo
                    ShareCategory.VIDEOS -> DropIcons.Video
                    ShareCategory.AUDIO -> DropIcons.Audio
                    ShareCategory.FILES -> DropIcons.FileDoc
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.size(42.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = catIcon,
                            contentDescription = item.category.label,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${Formatters.formatBytes(item.sizeBytes)} · ${item.subtitle}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Checkbox(
                checked = selected,
                onCheckedChange = { onClick() },
            )
        }
    }
}

@Composable
private fun DiscoveryScreen(
    state: DropUiState,
    onStartInstantHotspot: () -> Unit,
    onToggleAutoAccept: () -> Unit,
    onToggleExtremeTurbo: () -> Unit = {},
    onOpenExtremeTurbo: () -> Unit = {},
    onEstablishExtremeTurbo: () -> Unit = {},
    onExtremeTurboSend: () -> Unit = {},
    onExtremeTurboReceive: () -> Unit = {},
    onOpenQrScanner: () -> Unit,
    onCloseQrScanner: () -> Unit,
    onSelectPeer: (DiscoveredPeer) -> Unit,
    onConnectBootstrap: (String) -> Unit,
    onSendToPairedPc: () -> Unit,
    onBack: () -> Unit,
) {
    val discovery = state.discovery
    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = if (state.role == DropRole.RECEIVER) "RECEIVE" else "CONNECT",
            onBack = onBack,
        )
        Spacer(Modifier.height(8.dp))

        if (state.role == DropRole.RECEIVER && state.pcMode == dev.drop.app.viewmodel.PcTransferMode.PC_WIFI) {
            // Direct Receive-from-PC flow: scan Desktop QR once to unlock PC -> Phone drop zone immediately!
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.isSessionConnected) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "PAIRED · ${state.connectedPeerName ?: "PC"}",
                                style = MaterialTheme.typography.titleMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Black,
                            )
                            Text(
                                text = "Drop files on DROP Desktop to receive here — or tap below to send files to your PC.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(6.dp))
                            Button(
                                onClick = onSendToPairedPc,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp),
                            ) {
                                Icon(DropIcons.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("SEND FILES TO PC", fontWeight = FontWeight.Black)
                            }
                        }
                    }
                } else {
                    Text(
                        text = "SCAN DESKTOP QR TO CONNECT (2-WAY)",
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    if (state.isQrScannerOpen) {
                        QrCameraScannerView(
                            onQrDetected = onConnectBootstrap,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    } else {
                        Button(
                            onClick = onOpenQrScanner,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                        ) {
                            Icon(DropIcons.QrCode, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("SCAN DESKTOP QR", fontWeight = FontWeight.Black)
                        }
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-accept transfers", fontWeight = FontWeight.Medium)
                            Text(
                                "Save incoming files immediately without popup",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.autoAcceptIncoming,
                            onCheckedChange = { onToggleAutoAccept() },
                        )
                    }
                }
            }
        } else if (state.role == DropRole.RECEIVER) {
            val uri = discovery.bootstrapUri
            val hs = discovery.hotspot
            val clipboard = LocalClipboardManager.current

            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (!uri.isNullOrBlank()) {
                        QrCodeCanvas(payload = uri, modifier = Modifier.size(240.dp))
                    } else {
                        Box(
                            modifier = Modifier.size(240.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.dp)
                        }
                    }

                    Text(
                        text = "SCAN THIS QR ON SENDER",
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.5.sp,
                        fontWeight = FontWeight.Bold,
                    )

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (hs != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(DropIcons.Hotspot, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text(
                                        text = "${hs.bandLabel.uppercase()} ACTIVE",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Text(
                                    text = "SSID: ${hs.ssid}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Text(
                                    text = "PASS: ${hs.passphrase}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Text(
                                    text = "SAME WI-FI MODE · ${discovery.localHost ?: "local"}:${discovery.localPort}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Spacer(Modifier.height(4.dp))
                                OutlinedButton(
                                    onClick = onStartInstantHotspot,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Start Direct Hotspot (20+ MB/s)")
                                }
                            }
                        }
                    }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Auto-accept transfers", fontWeight = FontWeight.Medium)
                                Text(
                                    "Instant start when QR is scanned",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.autoAcceptIncoming,
                                onCheckedChange = { onToggleAutoAccept() },
                            )
                        }
                    }
                }

                if (!uri.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = { clipboard.setText(AnnotatedString(uri)) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(DropIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Copy Link")
                    }
                }
            }
        } else {
            var showManual by remember { mutableStateOf(false) }
            var manualInput by remember { mutableStateOf("") }

            // Auto-discovered nearby peers (BLE / Wi-Fi) appear right at the top for 1-tap connect
            if (discovery.peers.isNotEmpty()) {
                Text(
                    text = "NEARBY — TAP TO SEND (${discovery.peers.size})",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height((discovery.peers.size * 72).coerceAtMost(150).dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(discovery.peers, key = { it.id }) { peer ->
                        Surface(
                            onClick = { onSelectPeer(peer) },
                            color = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(peer.deviceName, fontWeight = FontWeight.Black)
                                    Text(
                                        text = if (peer.hotspotSsid.isNotBlank()) "5 GHz Direct · Instant Join" else "${peer.backend.label} · ${peer.host}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.75f),
                                    )
                                }
                                Icon(
                                    imageVector = DropIcons.Send,
                                    contentDescription = "Send to peer",
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            if (state.isQrScannerOpen) {
                QrCameraScannerView(
                    onQrDetected = onConnectBootstrap,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            } else {
                Button(
                    onClick = onOpenQrScanner,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp),
                ) {
                    Icon(DropIcons.QrCode, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "ALLOW CAMERA TO SCAN QR",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.5.sp,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { showManual = !showManual }) {
                    Text(if (showManual) "Hide Manual" else "Manual IP / Link")
                }
            }

            if (showManual) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        placeholder = { Text("drop://v1?... or IP:port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onConnectBootstrap(manualInput) },
                        enabled = manualInput.isNotBlank(),
                    ) {
                        Text("Go")
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionConfirmationScreen(
    state: DropUiState,
    onApprove: (Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val info = state.pendingConnection ?: return
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                text = if (info.isReceiver) "CONFIRM TRANSFER" else "VERIFY PAIRING",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.5.sp,
            )
            Text(
                text = "${info.peerName} · ${info.tlsProtocol}",
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "PAIRING CODE (SAS)",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = info.sasCode.numeric,
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = info.sasCode.formattedWords,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Verify this 6-digit code matches the other device before accepting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = "${info.files.size} FILE(S) · ${Formatters.formatBytes(info.totalBytes)}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
            )
            LazyColumn(
                modifier = Modifier.height(150.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(info.files, key = { it.fileIndex }) { f ->
                    Text(
                        text = "• ${f.relativePath} (${Formatters.formatBytes(f.sizeBytes)})",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (info.isReceiver) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { onApprove(false) },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp),
                ) {
                    Text("DECLINE")
                }
                Button(
                    onClick = { onApprove(true) },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp),
                ) {
                    Text("ACCEPT", fontWeight = FontWeight.Bold)
                }
            }
        } else {
            OutlinedButton(
                onClick = onCancel,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Text("CANCEL")
            }
        }
    }
}

@Composable
private fun TransferProgressScreen(
    state: DropUiState,
    onCancel: () -> Unit,
) {
    val prog = state.progress
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val dirLabel = if (state.role == DropRole.SENDER) "SENDING" else "RECEIVING"
            val peerSuffix = state.connectedPeerName?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            Text(
                text = "$dirLabel$peerSuffix",
                style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 2.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (prog != null) {
                val animatedProgress by animateFloatAsState(
                    targetValue = prog.fraction,
                    animationSpec = tween(durationMillis = 140),
                    label = "drop-progress",
                )
                Text(
                    text = Formatters.formatSpeed(prog.speedBytesPerSec),
                    fontSize = 48.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                )

                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${(prog.fraction * 100f).toInt()}%",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (prog.etaSeconds >= 0L) "~${Formatters.formatDuration(prog.etaSeconds * 1000L)} left" else "Calculating…",
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                Text(
                    text = "${prog.currentFileName} (${prog.currentFileIndex + 1}/${prog.totalFiles})",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "${Formatters.formatBytes(prog.bytesTransferred)} / ${Formatters.formatBytes(prog.totalBytes)}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Verified · ${prog.verifiedChunks} / ${prog.totalChunks} chunks",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (prog.resumedBytes > 0L) {
                    Text(
                        text = "Resumed ${Formatters.formatBytes(prog.resumedBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (prog.isDualBonded) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "EXTREME TURBO · USB ${Formatters.formatSpeed(prog.wiredBytesPerSec)} + Wi-Fi ${Formatters.formatSpeed(prog.wirelessBytesPerSec)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                } else if (state.extremeTurboEnabled) {
                    val singlePipeLabel = if (prog.wiredBytesPerSec > 0L) {
                        "USB-C CONNECTED · Wi-Fi / Hotspot NOT bonded"
                    } else {
                        "WI-FI / HOTSPOT CONNECTED · USB-C NOT connected"
                    }
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = singlePipeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
                if (state.linkSummary.isNotBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = state.linkSummary,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                            if (state.linkHint.isNotBlank()) {
                                Text(
                                    text = state.linkHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                )
                Text(
                    text = "Securing encrypted TLS 1.3 stream…",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        OutlinedButton(
            onClick = onCancel,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onBackground),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
        ) {
            Text("CANCEL TRANSFER", letterSpacing = 1.sp)
        }
    }
}

@Composable
private fun TransferCompletedScreen(
    state: DropUiState,
    onOpenOrInstallFile: (File) -> Unit,
    onOpenReceived: () -> Unit,
    onSendMore: () -> Unit,
    onStayReadyReceive: () -> Unit,
    onDone: () -> Unit,
) {
    val result = state.result
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val (title, subtitle) = when (result) {
                is TransferResult.Completed -> "DONE" to "${result.totalFiles} file(s) verified via SHA-256"
                is TransferResult.Rejected -> "DECLINED" to result.reason
                is TransferResult.Cancelled -> "CANCELLED" to result.reason
                is TransferResult.Failed -> "INTERRUPTED" to "${result.message} (resume checkpoint saved)"
                null -> "DONE" to ""
            }

            Text(
                text = title,
                fontSize = 36.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 3.sp,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (result is TransferResult.Failed) {
                val friendly = DropErrorTranslator.explain(
                    rawMessage = result.message,
                    isUsbC = state.pcMode == dev.drop.app.viewmodel.PcTransferMode.PC_USB,
                )
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = friendly.title.uppercase(),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 1.sp,
                        )
                        Text(
                            text = friendly.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                        Text(
                            text = "WHAT TO DO NOW",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                        )
                        Text(
                            text = friendly.actionHint,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            if (result is TransferResult.Completed) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatRow("SIZE", Formatters.formatBytes(result.totalBytes))
                        StatRow("AVG SPEED", Formatters.formatSpeed(result.averageBytesPerSec))
                        StatRow("TIME", Formatters.formatDuration(result.elapsedMs))
                        StatRow("CHUNKS", "${result.chunksVerified} verified")
                        if (result.resumedBytes > 0L) {
                            StatRow("RESUMED", Formatters.formatBytes(result.resumedBytes))
                        }
                    }
                }

                if (result.savedPaths.isNotEmpty()) {
                    Text(
                        text = "TAP TO INSTALL OR OPEN",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(result.savedPaths) { path ->
                            val file = File(path)
                            val isApk = file.extension.equals("apk", ignoreCase = true)
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = file.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = Formatters.formatBytes(file.length()),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Button(onClick = { onOpenOrInstallFile(file) }) {
                                        Icon(
                                            imageVector = if (isApk) DropIcons.Install else DropIcons.OpenExternal,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (isApk) "INSTALL" else "OPEN", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.role == DropRole.SENDER && state.isSessionConnected) {
                Button(
                    onClick = onSendMore,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                ) {
                    Icon(DropIcons.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("SEND MORE FILES", fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                }
            } else if (state.role == DropRole.RECEIVER) {
                Button(
                    onClick = onStayReadyReceive,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                ) {
                    Icon(DropIcons.Receive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("READY FOR NEXT FILE", fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                }
                OutlinedButton(
                    onClick = onOpenReceived,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("ALL RECEIVED FILES")
                }
            }
            OutlinedButton(
                onClick = onDone,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                Text(
                    text = if (state.isSessionConnected) "DISCONNECT & HOME" else "HOME",
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp,
                )
            }
        }
    }
}

@Composable
private fun ReceivedFilesScreen(
    files: List<ReceivedFileItem>,
    onOpenOrInstall: (File) -> Unit,
    onDelete: (File) -> Unit,
    onStartReceive: () -> Unit,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(title = "RECEIVED (${files.size})", onBack = onBack)
        Spacer(Modifier.height(8.dp))

        if (files.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 24.dp),
                ) {
                    Icon(
                        imageVector = DropIcons.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(44.dp),
                    )
                    Text(
                        text = "NO RECEIVED FILES YET",
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp,
                    )
                    Text(
                        text = "Files received via Wi-Fi, USB-C, or WebDrop are saved to Downloads/DROP and appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = onStartReceive,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("RECEIVE FILES", fontWeight = FontWeight.Bold)
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(files, key = { it.file.absolutePath }) { item ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.size(42.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = if (item.isApk) "APK" else item.file.extension.uppercase().take(4).ifBlank { "FILE" },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = Formatters.formatBytes(item.sizeBytes),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { onDelete(item.file) }) {
                                Icon(
                                    imageVector = DropIcons.Delete,
                                    contentDescription = "Delete",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Button(onClick = { onOpenOrInstall(item.file) }) {
                                Icon(
                                    imageVector = if (item.isApk) DropIcons.Install else DropIcons.OpenExternal,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (item.isApk) "INSTALL" else "OPEN", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WebDropScreen(
    state: DropUiState,
    onAddFiles: () -> Unit,
    onOpenReceived: () -> Unit,
    onStop: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = LocalClipboardManager.current
    val webUrl = state.webDropUrl.orEmpty()
    val snap = state.webDropState
    val browsers = snap?.activeBrowsers ?: 0
    val phase = snap?.phase ?: dev.drop.app.transfer.WebDropServer.WebDropPhase.WAITING_FOR_BROWSER
    val statusBadge = when (phase) {
        dev.drop.app.transfer.WebDropServer.WebDropPhase.UPLOADING ->
            "RECEIVING FROM BROWSER · ${snap?.activeTransfer?.percent ?: 0}%"
        dev.drop.app.transfer.WebDropServer.WebDropPhase.DOWNLOADING ->
            "SENDING TO BROWSER · ${snap?.activeTransfer?.percent ?: 0}%"
        dev.drop.app.transfer.WebDropServer.WebDropPhase.BROWSER_CONNECTED,
        dev.drop.app.transfer.WebDropServer.WebDropPhase.COMPLETED ->
            if (browsers > 0) "$browsers BROWSER${if (browsers == 1) "" else "S"} CONNECTED" else "SERVER ACTIVE · WAITING FOR BROWSER"
        dev.drop.app.transfer.WebDropServer.WebDropPhase.ERROR ->
            "LAST TRANSFER FAILED · READY"
        else -> "SERVER ACTIVE · WAITING FOR BROWSER"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ScreenHeader(title = "WEBDROP · BROWSER", onBack = onStop)

            // Live honest connection state pill
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (browsers > 0) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(999.dp),
            ) {
                Text(
                    text = statusBadge,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "OPEN ON IPHONE, IPAD, OR ANY LAPTOP BROWSER",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Open this link on your other device, or scan this QR code using its camera. Both devices must be on the same Hotspot or Wi-Fi.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (webUrl.isNotBlank()) {
                QrCodeCanvas(payload = webUrl, modifier = Modifier.size(186.dp))
                Text(
                    text = "Scan QR on iPhone/Android for instant 1-tap open",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Easy Laptop Access card: short <IP>:8080 address + big 6-digit PIN
            val shortAddr = state.webDropShortAddress.orEmpty()
            val pin = state.webDropPin.orEmpty()
            if (shortAddr.isNotBlank() && pin.isNotBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onBackground),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "ON LAPTOP BROWSER (NO CAMERA NEEDED)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = shortAddr,
                            fontSize = 18.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Black,
                        )
                        Text(
                            text = "PIN: $pin",
                            fontSize = 24.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 3.sp,
                        )
                    }
                }
            }

            // Live transfer progress bar when a browser is actively uploading or downloading
            snap?.activeTransfer?.let { tp ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onBackground),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "${if (tp.direction == "UPLOAD") "↓ Receiving" else "↑ Sending"}: ${tp.fileName} (${tp.percent}%)",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LinearProgressIndicator(
                            progress = { (tp.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Text(
                text = if (state.selectedFiles.isEmpty()) "0 FILES SHARED TO BROWSER · TAP ADD FILES BELOW"
                else "${state.selectedFiles.size} FILE(S) READY FOR BROWSER DOWNLOAD",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Folder destination + quick link to open received files
            Surface(
                onClick = onOpenReceived,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(DropIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Column {
                            Text(
                                text = "SAVES TO: Downloads/DROP",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "Tap to view ${state.receivedFiles.size} received file(s)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        text = "OPEN >",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            // Recent browser transfer activity log
            val events = snap?.recentEvents.orEmpty().take(3)
            if (events.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "RECENT ACTIVITY",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        events.forEach { ev ->
                            Text(
                                text = ev,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Text(
                text = "Local HTTP mode — use only on your own Hotspot or trusted Wi-Fi.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onAddFiles,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Icon(DropIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("ADD FILES TO SHARE IN BROWSER", fontWeight = FontWeight.Black)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { if (webUrl.isNotBlank()) clipboard.setText(AnnotatedString(webUrl)) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("COPY LINK")
                }
                OutlinedButton(
                    onClick = {
                        if (webUrl.isNotBlank()) {
                            val sendIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(android.content.Intent.EXTRA_TEXT, webUrl)
                            }
                            runCatching {
                                context.startActivity(
                                    android.content.Intent.createChooser(sendIntent, "Share WebDrop Link"),
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("SHARE")
                }
                OutlinedButton(
                    onClick = onStop,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("STOP")
                }
            }
        }
    }
}

@Composable
private fun TurboPulseRing(
    active: Boolean,
    modifier: Modifier = Modifier,
    showCenterDot: Boolean = true,
) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "turbo-pulse")
    val pulse by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(1400),
            repeatMode = androidx.compose.animation.core.RepeatMode.Restart,
        ),
        label = "turbo-ring-radius",
    )
    val ringColor = MaterialTheme.colorScheme.onBackground
    androidx.compose.foundation.Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val maxR = (minOf(size.width, size.height) / 2f) - 2f
        drawCircle(
            color = ringColor.copy(alpha = 0.28f),
            radius = maxR,
            center = androidx.compose.ui.geometry.Offset(cx, cy),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5f),
        )
        if (active) {
            drawCircle(
                color = ringColor.copy(alpha = (1f - pulse) * 0.9f),
                radius = maxR * pulse,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f),
            )
            val pulse2 = (pulse + 0.5f) % 1f
            drawCircle(
                color = ringColor.copy(alpha = (1f - pulse2) * 0.7f),
                radius = maxR * pulse2,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f),
            )
        }
        if (showCenterDot) {
            drawCircle(
                color = ringColor,
                radius = maxR * 0.26f,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
        }
    }
}

@Composable
private fun ExtremeTurboScreen(
    state: DropUiState,
    onEstablish: () -> Unit,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onBack: () -> Unit,
) {
    val usbMBs = state.turboUsbCapacityMbps / 8
    val wifiMBs = state.turboWifiCapacityMbps / 8
    val combinedMBs = usbMBs + wifiMBs
    val bothReady = state.turboUsbReady && state.turboWifiReady

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ScreenHeader(title = "EXTREME TURBO DROP", onBack = onBack)

            // Circular Animated Combined Capacity Dial
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(164.dp),
            ) {
                TurboPulseRing(
                    active = state.turboUsbReady || state.turboWifiReady,
                    modifier = Modifier.fillMaxSize(),
                    showCenterDot = false,
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (combinedMBs > 0) "~$combinedMBs MB/s" else "0 MB/s",
                        fontSize = 22.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Black,
                    )
                    Text(
                        text = if (bothReady) "DUAL-PIPE BONDED" else "COMBINED CAP",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Independent Tunnel Capacity Readout (Pipe 1 USB + Pipe 2 Hotspot/Wi-Fi/Direct)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, if (state.turboUsbReady) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outline),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "TUNNEL 1 · USB-C",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (state.turboUsbReady) "~$usbMBs MB/s" else "OFFLINE",
                            fontSize = 18.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Black,
                        )
                        Text(
                            text = if (state.turboUsbReady) "Cable Ready" else "Plug in USB-C",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, if (state.turboWifiReady) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outline),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "TUNNEL 2 · WIRELESS",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (state.turboWifiReady) "~$wifiMBs MB/s" else "OFFLINE",
                            fontSize = 18.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Black,
                        )
                        Text(
                            text = state.turboWifiLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Text(
                text = "Works with USB-C + Mobile Hotspot, Wi-Fi Direct, OR same Wi-Fi. If one tunnel drops mid-transfer, the other finishes automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(14.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onEstablish,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text("ESTABLISH / REFRESH TUNNELS", fontWeight = FontWeight.Bold)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onSend,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                ) {
                    Text("SEND", fontWeight = FontWeight.Black, letterSpacing = 1.5.sp)
                }
                OutlinedButton(
                    onClick = onReceive,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                ) {
                    Text("RECEIVE", fontWeight = FontWeight.Black, letterSpacing = 1.5.sp)
                }
            }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun ScreenHeader(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = DropIcons.Back,
                contentDescription = "Back",
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(Modifier.width(2.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Black,
            letterSpacing = 2.sp,
        )
    }
}

@Composable
private fun QrCodeCanvas(payload: String, modifier: Modifier = Modifier) {
    val matrix = remember(payload) { runCatching { QrMatrixEncoder.encode(payload) }.getOrNull() }
    if (matrix == null) return
    Surface(
        color = Color.White,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp)
                .background(Color.White),
        ) {
            val cellSize = size.minDimension / matrix.size.toFloat()
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix.get(x, y)) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(x * cellSize, y * cellSize),
                            size = Size(cellSize, cellSize),
                        )
                    }
                }
            }
        }
    }
}
