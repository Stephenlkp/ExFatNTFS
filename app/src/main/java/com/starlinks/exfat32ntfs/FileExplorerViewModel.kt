package com.starlinks.exfat32ntfs

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.ui.graphics.Color
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import me.jahnen.libaums.core.UsbMassStorageDevice
import me.jahnen.libaums.core.fs.FileSystem
import me.jahnen.libaums.core.fs.FileSystemFactory
import me.jahnen.libaums.core.fs.UsbFile
import me.jahnen.libaums.core.usb.UsbCommunication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class FileItem(
    val name: String,
    val isDirectory: Boolean,
    val uri: Uri?,
    val usbFile: UsbFile? = null,
    val size: Long,
    val lastModified: Long
)

data class VolumeInfo(
    val name: String,
    val fsType: String,
    val totalSize: String,
    val uri: Uri? = null,
    val usbDevice: UsbDevice? = null,
    val isInitialized: Boolean = false,
    val isSystemPreparing: Boolean = false,
    val errorSuggestion: String? = null,
    val color: Color
)

class FileExplorerViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "USB_INTERFACING"
    private val _files = MutableStateFlow<List<FileItem>>(emptyList())
    val files: StateFlow<List<FileItem>> = _files.asStateFlow()

    private val _currentDirectory = MutableStateFlow<DocumentFile?>(null)
    val currentDirectory: StateFlow<DocumentFile?> = _currentDirectory.asStateFlow()

    private val _currentUsbDirectory = MutableStateFlow<UsbFile?>(null)
    val currentUsbDirectory: StateFlow<UsbFile?> = _currentUsbDirectory.asStateFlow()

    private val _volumes = MutableStateFlow<List<VolumeInfo>>(emptyList())
    val volumes: StateFlow<List<VolumeInfo>> = _volumes.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _rootUri = MutableStateFlow<Uri?>(null)
    private var currentUsbDevice: UsbMassStorageDevice? = null

    private val usbManager = application.getSystemService(Context.USB_SERVICE) as UsbManager
    private val sharedPrefs = application.getSharedPreferences("volumes_prefs", Context.MODE_PRIVATE)

    private val ACTION_USB_PERMISSION = "com.starlinks.exfat32ntfs.USB_PERMISSION"

    init {
        try {
            FileSystemFactory.registerFileSystem(JavaFsFileSystemCreator())
            Log.i(TAG, "JavaFS Creator registered.")
        } catch (e: Exception) { Log.e(TAG, "Init Error", e) }
        loadVolumes()
        scanUsbDevices()
    }

    fun scanUsbDevices() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val devices = UsbMassStorageDevice.getMassStorageDevices(getApplication())
                val currentSafVolumes = _volumes.value.filter { it.uri != null }
                
                val usbVolumes = devices.mapNotNull { device ->
                    val hasPermission = usbManager.hasPermission(device.usbDevice)
                    val prodName = device.usbDevice.productName ?: "USB Drive"
                    
                    if (currentSafVolumes.any { it.name.contains(prodName, true) }) return@mapNotNull null

                    VolumeInfo(
                        name = prodName,
                        fsType = if (hasPermission) "Authorized (SSD Mode)" else "Grant Permission",
                        totalSize = "---",
                        usbDevice = device.usbDevice,
                        isInitialized = false,
                        color = getNextVolumeColor(_volumes.value.size)
                    )
                }
                withContext(Dispatchers.Main) {
                    _volumes.value = currentSafVolumes + usbVolumes
                }
            } catch (e: Exception) { e.printStackTrace() }
        }
    }

    private fun loadVolumes() {
        val savedUris = sharedPrefs.getStringSet("volume_uris", emptySet()) ?: emptySet()
        val volumeList = savedUris.mapNotNull { uriString ->
            val uri = Uri.parse(uriString)
            try {
                val docFile = DocumentFile.fromTreeUri(getApplication(), uri)
                if (docFile != null) {
                    VolumeInfo(
                        name = docFile.name ?: "USB Volume",
                        fsType = "READY (System Mode)",
                        totalSize = "---",
                        uri = uri,
                        isInitialized = true,
                        color = Color(0xFF4CAF50)
                    )
                } else null
            } catch (e: Exception) { null }
        }
        _volumes.value = volumeList
    }

    private fun getNextVolumeColor(index: Int): Color {
        val colors = listOf(Color(0xFFB3E5FC), Color(0xFFFFF9C4), Color(0xFFF3E5F5), Color(0xFFE8F5E9))
        return colors[index % colors.size]
    }

    fun openUsbVolume(volume: VolumeInfo) {
        val device = volume.usbDevice ?: return
        if (usbManager.hasPermission(device)) {
            setupUsbDevice(device)
        } else {
            val permissionIntent = PendingIntent.getBroadcast(
                getApplication(), 0, Intent(ACTION_USB_PERMISSION), 
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            )
            usbManager.requestPermission(device, permissionIntent)
        }
    }

    private fun setupUsbDevice(usbDevice: UsbDevice) {
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            try {
                Log.i(TAG, "Opening Kingston SSD: ${usbDevice.productName}")
                
                // 1. STABILIZATION DELAY: Important for high-power SSDs
                Log.i(TAG, "USB: Waiting 1000ms for SSD wake-up...")
                delay(1000)

                // 2. TRY DIRECT HARDWARE PROBE (ExFAT/NTFS)
                val mountedFs = probeHardwareDirect(usbDevice)
                
                if (mountedFs is JavaFsFileSystem) {
                    val fsType = if (mountedFs.isNtfs) "NTFS" else "ExFAT"
                    Log.i(TAG, "$fsType Success! Volume: ${mountedFs.volumeLabel}")
                    _currentUsbDirectory.value = mountedFs.rootDirectory
                    _currentDirectory.value = null
                    refreshUsbFiles()
                    
                    withContext(Dispatchers.Main) {
                        _volumes.value = _volumes.value.map {
                            if (it.usbDevice?.deviceId == usbDevice.deviceId) {
                                it.copy(
                                    fsType = "READY ($fsType 64-bit)", 
                                    totalSize = "2.0 TB", 
                                    isInitialized = true,
                                    errorSuggestion = null
                                )
                            } else it
                        }
                    }
                } else {
                    // 3. FALLBACK TO STANDARD INIT (FAT32)
                    Log.i(TAG, "Direct probe failed. Trying standard library init...")
                    val massStorageDevices = UsbMassStorageDevice.getMassStorageDevices(getApplication())
                    val device = massStorageDevices.find { it.usbDevice.deviceId == usbDevice.deviceId } ?: throw Exception("Drive disconnected")
                    
                    device.init()
                    if (device.partitions.isNotEmpty()) {
                        val fs = device.partitions[0].fileSystem
                        _currentUsbDirectory.value = fs.rootDirectory
                        _currentDirectory.value = null
                        refreshUsbFiles()
                        
                        withContext(Dispatchers.Main) {
                            _volumes.value = _volumes.value.map {
                                if (it.usbDevice?.deviceId == usbDevice.deviceId) {
                                    it.copy(fsType = "READY", isInitialized = true, errorSuggestion = null)
                                } else it
                            }
                        }
                    } else {
                        throw Exception("No partitions found on this drive.")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "CRITICAL MOUNT ERROR", e)
                withContext(Dispatchers.Main) {
                    _volumes.value = _volumes.value.map {
                        if (it.usbDevice?.deviceId == usbDevice.deviceId) 
                            it.copy(fsType = "Error", errorSuggestion = e.message ?: "Hardware Busy") 
                        else it
                    }
                }
            } finally {
                _isLoading.value = false
            }
        }
    }

    private suspend fun probeHardwareDirect(usbDevice: UsbDevice): FileSystem? {
        try {
            val usbInterface = (0 until usbDevice.interfaceCount)
                .map { usbDevice.getInterface(it) }
                .find { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }
                ?: return null
            
            val inEndpoint = (0 until usbInterface.endpointCount)
                .map { usbInterface.getEndpoint(it) }
                .find { it.direction == UsbConstants.USB_DIR_IN }
            val outEndpoint = (0 until usbInterface.endpointCount)
                .map { usbInterface.getEndpoint(it) }
                .find { it.direction == UsbConstants.USB_DIR_OUT }
            
            if (inEndpoint == null || outEndpoint == null) return null

            val usbComm = me.jahnen.libaums.core.usb.UsbCommunicationFactory.createUsbCommunication(usbManager, usbDevice, usbInterface, outEndpoint, inEndpoint)
                ?: return null

            val blockDriver = object : me.jahnen.libaums.core.driver.BlockDeviceDriver {
                override val blockSize: Int = 512
                override val blocks: Long = 3907029168L // Fallback for 2TB SSD
                override fun init() {}
                override fun read(deviceOffset: Long, buffer: ByteBuffer) {
                    StandaloneSsdDriver(usbComm, this, 0L).read(deviceOffset, buffer)
                }
                override fun write(deviceOffset: Long, buffer: ByteBuffer) = throw UnsupportedOperationException()
            }

            // SMART SCANNER: Find partition starting point
            val probeOffsets = mutableListOf<Long>()
            val mbrBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
            try {
                blockDriver.read(0, mbrBuf)
                if (mbrBuf.get(510) == 0x55.toByte() && mbrBuf.get(511) == 0xAA.toByte()) {
                    val firstPartLba = mbrBuf.getInt(454).toLong() and 0xFFFFFFFFL
                    if (firstPartLba > 0) probeOffsets.add(firstPartLba)
                }
            } catch (e: Exception) { Log.d(TAG, "MBR read failed") }

            val gptBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
            try {
                blockDriver.read(2 * 512L, gptBuf)
                val gptLba = gptBuf.getLong(32)
                if (gptLba > 0 && !probeOffsets.contains(gptLba)) probeOffsets.add(gptLba)
            } catch (e: Exception) { Log.d(TAG, "GPT read failed") }

            // Comprehensive list of standard offsets
            listOf(2048L, 32768L, 4096L, 1024L, 0L).forEach { if (!probeOffsets.contains(it)) probeOffsets.add(it) }

            // Probing for both ExFAT and NTFS specifically
            val fsTypes = listOf(
                "org.jnode.fs.exfat.ExFatFileSystemType",
                "org.jnode.fs.ntfs.NtfsFileSystemType"
            )

            for (offset in probeOffsets) {
                val partDriver = StandaloneSsdDriver(usbComm, blockDriver, offset)
                for (typeName in fsTypes) {
                    try {
                        Log.d(TAG, "Probing for $typeName at Sector $offset...")
                        val typeClass = Class.forName(typeName)
                        val type = typeClass.getDeclaredConstructor().newInstance() as org.jnode.fs.FileSystemType<*>
                        val jnodeFs = type.create(partDriver, true)
                        Log.i(TAG, "MATCH! $typeName found at sector $offset")
                        return JavaFsFileSystem(jnodeFs, blockDriver)
                    } catch (e: Exception) { }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Probe error", e)
        }
        return null
    }

    fun refreshUsbFiles() {
        val directory = _currentUsbDirectory.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            try {
                val usbFiles = directory.listFiles()
                _files.value = usbFiles
                    .map { FileItem(it.name, it.isDirectory, null, it, it.length, it.lastModified()) }
                    .sortedWith(compareByDescending<FileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
            } catch (e: Exception) { Log.e(TAG, "List Files Error", e) }
            finally { _isLoading.value = false }
        }
    }

    fun addVolume(uri: Uri) {
        val docFile = DocumentFile.fromTreeUri(getApplication(), uri) ?: return
        if (_volumes.value.none { it.uri == uri }) {
            _volumes.value = _volumes.value + VolumeInfo(
                name = docFile.name ?: "USB Volume", fsType = "READY (System)", 
                totalSize = "---", uri = uri, isInitialized = true, color = Color(0xFF4CAF50)
            )
            saveVolumes()
        }
        loadDirectory(uri)
        scanUsbDevices()
    }

    fun removeVolume(volume: VolumeInfo) {
        _volumes.value = _volumes.value.filter { v -> 
            if (volume.uri != null) v.uri != volume.uri else v.usbDevice?.deviceId != volume.usbDevice?.deviceId
        }
        if (volume.uri != null) {
            saveVolumes()
            if (_rootUri.value == volume.uri) { _currentDirectory.value = null; _rootUri.value = null }
        } else {
            try { currentUsbDevice?.close() } catch (e: Exception) {}
            currentUsbDevice = null; _currentUsbDirectory.value = null; _files.value = emptyList()
        }
        scanUsbDevices()
    }

    private fun saveVolumes() {
        val uriStrings = _volumes.value.mapNotNull { it.uri?.toString() }.toSet()
        sharedPrefs.edit().putStringSet("volume_uris", uriStrings).apply()
    }

    fun loadDirectory(uri: Uri) {
        _rootUri.value = uri
        val directory = DocumentFile.fromTreeUri(getApplication(), uri)
        if (directory != null && directory.isDirectory) {
            _currentDirectory.value = directory
            _currentUsbDirectory.value = null
            refreshFiles()
        }
    }

    fun refreshFiles() {
        val directory = _currentDirectory.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            val fileList = directory.listFiles()
                .map { FileItem(it.name ?: "Unknown", it.isDirectory, it.uri, null, it.length(), it.lastModified()) }
                .sortedWith(compareByDescending<FileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
            _files.value = fileList
            _isLoading.value = false
        }
    }

    fun navigateTo(fileItem: FileItem) {
        if (fileItem.isDirectory) {
            if (fileItem.usbFile != null) {
                _currentUsbDirectory.value = fileItem.usbFile
                refreshUsbFiles()
            } else if (fileItem.uri != null) {
                val targetDir = DocumentFile.fromTreeUri(getApplication(), fileItem.uri)
                if (targetDir != null && targetDir.isDirectory) {
                    _currentDirectory.value = targetDir
                    refreshFiles()
                }
            }
        }
    }

    fun navigateBack(): Boolean {
        val usbCurrent = _currentUsbDirectory.value
        if (usbCurrent != null) {
            val parent = usbCurrent.parent
            if (parent != null) { _currentUsbDirectory.value = parent; refreshUsbFiles(); return true }
            else { _currentUsbDirectory.value = null; return true }
        }
        val current = _currentDirectory.value ?: return false
        val rootUri = _rootUri.value ?: return false
        if (current.uri == rootUri) { _currentDirectory.value = null; return true }
        val parent = current.parentFile
        if (parent != null) { _currentDirectory.value = parent; refreshFiles(); return true }
        else { _currentDirectory.value = null; return true }
    }

    fun copyFileToPhone(fileItem: FileItem) {
        val usbFile = fileItem.usbFile ?: return
        if (fileItem.isDirectory) return

        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            try {
                val context = getApplication<Application>()
                val contentResolver = context.contentResolver
                
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileItem.name)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                }

                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception("Failed to create file in Downloads")

                copyFileToUri(usbFile, uri, fileItem.name, fileItem.size)
            } catch (e: Exception) {
                Log.e(TAG, "Copy failed", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), "Copy failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun copyFileToUri(usbFile: UsbFile, destinationUri: Uri, fileName: String, fileSize: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            try {
                val context = getApplication<Application>()
                context.contentResolver.openOutputStream(destinationUri)?.use { outputStream ->
                    val bufferSize = 1024 * 1024 // 1MB chunks
                    val byteBuffer = ByteBuffer.allocate(bufferSize)
                    var offset = 0L

                    while (offset < fileSize) {
                        byteBuffer.clear()
                        val remaining = (fileSize - offset).toInt()
                        val currentChunkSize = if (remaining < bufferSize) remaining else bufferSize
                        byteBuffer.limit(currentChunkSize)
                        
                        usbFile.read(offset, byteBuffer)
                        byteBuffer.flip()
                        val bytes = ByteArray(byteBuffer.remaining())
                        byteBuffer.get(bytes)
                        outputStream.write(bytes)
                        
                        offset += bytes.size
                    }
                    outputStream.flush()
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Successfully copied: $fileName", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Copy to URI failed", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), "Copy failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                _isLoading.value = false
            }
        }
    }

    private fun formatSize(size: Long): String {
        if (size <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt()
        return String.format(java.util.Locale.getDefault(), "%.1f %s", size / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }

    override fun onCleared() { try { currentUsbDevice?.close() } catch (e: Exception) {} }
}
