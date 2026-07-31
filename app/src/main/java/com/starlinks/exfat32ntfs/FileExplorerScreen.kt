package com.starlinks.exfat32ntfs

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileExplorerScreen(
    viewModel: FileExplorerViewModel = viewModel(),
    onOpenDrive: () -> Unit,
    onMenuClick: () -> Unit,
    onSaveAs: (FileItem) -> Unit
) {
    val files by viewModel.files.collectAsState()
    val currentDir by viewModel.currentDirectory.collectAsState()
    val currentUsbDir by viewModel.currentUsbDirectory.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val volumes by viewModel.volumes.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { 
                    Text(
                        when {
                            currentDir != null -> currentDir?.name ?: "Root"
                            currentUsbDir != null -> currentUsbDir?.name ?: "USB Root"
                            else -> "Volumes"
                        }
                    )
                },
                navigationIcon = {
                    if (currentDir != null || currentUsbDir != null) {
                        IconButton(onClick = { viewModel.navigateBack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else {
                        IconButton(onClick = onMenuClick) {
                            Icon(Icons.Default.Menu, contentDescription = "Menu")
                        }
                    }
                },
                actions = {
                    if (currentDir != null || currentUsbDir != null) {
                        IconButton(onClick = { 
                            if (currentDir != null) viewModel.refreshFiles() else viewModel.refreshUsbFiles()
                        }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    } else {
                        IconButton(onClick = { viewModel.scanUsbDevices() }) {
                            Icon(Icons.Default.Usb, contentDescription = "Scan USB")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF3F51B5),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White
                )
            )
        },
        floatingActionButton = {
            if (currentDir == null && currentUsbDir == null) {
                FloatingActionButton(
                    onClick = {
                        android.widget.Toast.makeText(context, "TIP: Swipe from the Left edge in the next screen to find your USB drive", android.widget.Toast.LENGTH_LONG).show()
                        onOpenDrive()
                    },
                    containerColor = Color(0xFFFF6D00),
                    contentColor = Color.White
                ) {
                    Icon(Icons.Default.CreateNewFolder, contentDescription = "Add Volume")
                }
            }
        }
    ) { innerPadding ->
        Column(modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)) {
            
            Column(modifier = Modifier.weight(1f)) {
                if (currentDir == null && currentUsbDir == null) {
                    WarningBanner()
                    
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        items(volumes) { volume ->
                            VolumeCard(
                                volume = volume,
                                onOpen = { 
                                    if (volume.uri != null) {
                                        viewModel.loadDirectory(volume.uri)
                                    } else if (volume.usbDevice != null) {
                                        viewModel.openUsbVolume(volume)
                                    }
                                },
                                onUnmount = { viewModel.removeVolume(volume) },
                                onReset = { 
                                    if (volume.usbDevice != null) viewModel.openUsbVolume(volume)
                                }
                            )
                        }
                    }
                } else {
                    if (isLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(files) { file ->
                            FileItemRow(
                                file = file, 
                                onClick = { viewModel.navigateTo(file) },
                                onDownload = { onSaveAs(file) }
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = Color.LightGray)
            Text(
                text = "Version 1.00 | Date: 31 July 2026 | Tropical Garden Software | +60167222208",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                fontSize = 10.sp,
                color = Color.Gray,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun WarningBanner() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFFFF6D00)
    ) {
        Text(
            text = "Please unmount volumes before disconnecting USB.",
            color = Color.White,
            fontSize = 12.sp,
            modifier = Modifier.padding(8.dp),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun VolumeCard(
    volume: VolumeInfo,
    onOpen: () -> Unit,
    onUnmount: () -> Unit,
    onReset: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    val infiniteTransition = rememberInfiniteTransition(label = "")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000),
            repeatMode = RepeatMode.Reverse
        ), label = ""
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        Row(
            modifier = Modifier
                .height(IntrinsicSize.Min)
                .fillMaxWidth()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(64.dp)
                    .background(if (volume.isInitialized) Color(0xFF4CAF50) else volume.color),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Usb,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = if (volume.isSystemPreparing) Color.White.copy(alpha = alpha) else Color.White
                )
            }

            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .weight(1f)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = volume.name,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Normal,
                        modifier = Modifier.weight(1f)
                    )
                    
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More")
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Force Hardware Reset") },
                                onClick = { showMenu = false; onReset() }
                            )
                        }
                    }
                }
                
                Text(
                    text = volume.fsType,
                    fontSize = 14.sp,
                    color = when {
                        volume.errorSuggestion != null -> Color.Red
                        volume.isInitialized -> Color(0xFF4CAF50)
                        else -> Color(0xFF1E88E5)
                    },
                    modifier = Modifier.padding(top = 4.dp)
                )

                if (volume.errorSuggestion != null) {
                    Text(
                        text = volume.errorSuggestion,
                        fontSize = 12.sp,
                        color = Color.DarkGray,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onOpen,
                        colors = ButtonDefaults.textButtonColors(containerColor = Color(0xFFE0E0E0)),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text("OPEN", color = Color.Black)
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onUnmount,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3F51B5)),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text("EJECT", color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
fun FileItemRow(file: FileItem, onClick: () -> Unit, onDownload: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(file.name) },
        supportingContent = { if (!file.isDirectory) Text(formatSize(file.size)) },
        leadingContent = {
            Icon(
                imageVector = if (file.isDirectory) Icons.Default.Folder else Icons.Default.Description,
                contentDescription = null
            )
        },
        trailingContent = {
            if (!file.isDirectory && file.usbFile != null) {
                IconButton(onClick = onDownload) {
                    Icon(Icons.Default.Download, contentDescription = "Copy to Phone")
                }
            }
        }
    )
}

fun formatSize(size: Long): String {
    if (size <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt()
    return String.format(Locale.getDefault(), "%.1f %s", size / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
}
