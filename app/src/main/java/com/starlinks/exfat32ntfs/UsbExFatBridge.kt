package com.starlinks.exfat32ntfs

import android.util.Log
import me.jahnen.libaums.core.driver.BlockDeviceDriver
import me.jahnen.libaums.core.fs.FileSystem
import me.jahnen.libaums.core.fs.FileSystemCreator
import me.jahnen.libaums.core.fs.UsbFile
import me.jahnen.libaums.core.partition.PartitionTableEntry
import me.jahnen.libaums.core.usb.UsbCommunication
import org.jnode.driver.Device
import org.jnode.driver.block.BlockDeviceAPI
import org.jnode.fs.FSEntry
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Professional Standalone 64-bit Driver.
 * Bypasses all library code to support 2TB+ SSDs directly.
 */
class JavaFsFileSystemCreator : FileSystemCreator {
    private val TAG = "USB_INTERFACING"

    override fun read(entry: PartitionTableEntry, blockDevice: BlockDeviceDriver): FileSystem? {
        val usbComm = findUsbCommunication(blockDevice) ?: return null
        
        // Get start sector via reflection - use Number to handle Int/Long safety
        val startSector = try {
            val field = entry.javaClass.getDeclaredField("startSector")
            field.isAccessible = true
            (field.get(entry) as Number).toLong()
        } catch (e: Exception) { 
            Log.e(TAG, "FAILED to reflect startSector: ${e.message}")
            0L 
        }

        Log.i(TAG, "--- Driver Bridge Init: Partition Start Sector = $startSector ---")
        val device = StandaloneSsdDriver(usbComm, blockDevice, startSector)
        
        // Try ExFAT and NTFS specifically
        val types = listOf(
            "org.jnode.fs.exfat.ExFatFileSystemType",
            "org.jnode.fs.ntfs.NtfsFileSystemType"
        )
        
        for (typeName in types) {
            try {
                Log.d(TAG, "Probing for FileSystem type: $typeName")
                val typeClass = Class.forName(typeName)
                val type = typeClass.getDeclaredConstructor().newInstance() as org.jnode.fs.FileSystemType<*>
                
                // Validate if this type can actually open our device
                val jnodeFs = type.create(device, true)
                Log.i(TAG, ">>> SUCCESS! Drive opened as $typeName using hardware bridge <<<")
                return JavaFsFileSystem(jnodeFs, blockDevice)
            } catch (e: Exception) {
                Log.v(TAG, "FS Type $typeName did not match: ${e.message}")
            }
        }
        return null
    }

    private fun findUsbCommunication(driver: BlockDeviceDriver): UsbCommunication? {
        var current: Any = driver
        while (true) {
            try {
                val field = current.javaClass.getDeclaredField("usbCommunication")
                field.isAccessible = true
                return field.get(current) as UsbCommunication
            } catch (e: Exception) {
                try {
                    val nextField = current.javaClass.getDeclaredField("blockDevice")
                    nextField.isAccessible = true
                    current = nextField.get(current)!!
                } catch (e2: Exception) {
                    return null
                }
            }
        }
    }
}

class StandaloneSsdDriver(
    private val usbComm: UsbCommunication,
    private val blockDevice: BlockDeviceDriver,
    private val startSector: Long
) : Device("SSD"), BlockDeviceAPI {
    
    private val TAG = "USB_INTERFACING"
    private val blockSize = blockDevice.blockSize
    
    init {
        registerAPI(BlockDeviceAPI::class.java, this)
    }

    override fun getLength(): Long {
        // Kingston XS1000 2TB specific sector count
        val length = 3907029168L * blockSize.toLong()
        Log.v(TAG, "getLength() called, returning: $length")
        return length
    }

    override fun read(deviceOffset: Long, dest: ByteBuffer) {
        val absoluteByteOffset = deviceOffset + (startSector * blockSize)
        val lba = absoluteByteOffset / blockSize
        val offsetInBlock = (absoluteByteOffset % blockSize).toInt()
        
        val bytesToRead = dest.remaining()
        // Round up to nearest block to ensure SSD stability
        val lastLba = (absoluteByteOffset + bytesToRead + blockSize - 1) / blockSize
        val numBlocks = (lastLba - lba).toInt()
        val transferLength = numBlocks * blockSize
        
        Log.d(TAG, "SCSI READ: Offset=$deviceOffset, LBA=$lba, Blocks=$numBlocks, Length=$transferLength")

        val tempBuf = ByteBuffer.allocate(transferLength).order(ByteOrder.LITTLE_ENDIAN)

        // Raw SCSI READ(16) - Correct command for 2TB+ drives
        val cbw = ByteBuffer.allocate(31).apply {
            order(ByteOrder.LITTLE_ENDIAN)
            putInt(0x43425355) // dCBWSignature
            putInt(0x01020304) // dCBWTag
            putInt(transferLength) // dCBWDataTransferLength
            put(0x80.toByte()) // bmCBWFlags (IN)
            put(0.toByte()) // bCBWLUN
            put(16.toByte()) // bCBWCDBLength
            
            // CDB - READ(16)
            put(0x88.toByte()) // OpCode
            put(0.toByte()) // Service Action
            order(ByteOrder.BIG_ENDIAN)
            putLong(lba) // 8-byte Logical Block Address (64-bit support!)
            putInt(numBlocks) // 4-byte Transfer Length
            put(0.toByte()) // Group
            put(0.toByte()) // Control
        }

        synchronized(usbComm) {
            try {
                cbw.position(0)
                usbComm.bulkOutTransfer(cbw)
                
                tempBuf.position(0)
                usbComm.bulkInTransfer(tempBuf)
                
                val csw = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
                usbComm.bulkInTransfer(csw)
                
                val status = csw.get(12)
                if (status != 0.toByte()) {
                    Log.e(TAG, "Hardware SCSI Error Code: $status at LBA $lba")
                    throw java.io.IOException("SSD SCSI Error status: $status")
                }
                
                tempBuf.position(offsetInBlock)
                tempBuf.limit(offsetInBlock + bytesToRead)
                dest.put(tempBuf)
                Log.v(TAG, "Read Success: $bytesToRead bytes extracted from LBA $lba")
            } catch (e: Exception) {
                Log.e(TAG, "HARDWARE FATAL at LBA $lba: ${e.message}")
                throw e
            }
        }
    }

    override fun write(deviceOffset: Long, src: ByteBuffer) = throw UnsupportedOperationException()
    override fun flush() {}
}

class JavaFsFileSystem(
    private val jnodeFs: org.jnode.fs.FileSystem<*>,
    private val blockDevice: BlockDeviceDriver
) : FileSystem {
    override val rootDirectory: UsbFile
        get() = JavaFsUsbFile(jnodeFs.rootEntry, this, true)
    
    override val capacity: Long = 3907029168L * blockDevice.blockSize
    override val occupiedSpace: Long = 0
    override val freeSpace: Long = 0
    override val chunkSize: Int = blockDevice.blockSize
    override val type: Int = 0
    override val volumeLabel: String
        get() = try {
            jnodeFs.javaClass.getMethod("getVolumeLabel").invoke(jnodeFs) as String
        } catch (e: Exception) { "USB SSD" }
}

class JavaFsUsbFile(
    private val entry: FSEntry,
    private val fs: JavaFsFileSystem,
    override val isRoot: Boolean = false
) : UsbFile {
    override var name: String 
        get() = entry.name ?: (if (isRoot) "/" else "unnamed")
        set(value) {}
        
    override val isDirectory: Boolean get() = entry.isDirectory

    override var length: Long 
        get() = if (isDirectory) 0 else try { entry.file.length } catch(e: Exception) { 0 }
        set(value) {}
        
    override fun lastModified(): Long = try { entry.lastModified } catch(e: Exception) { 0L }
    override fun lastAccessed(): Long = 0
    override fun createdAt(): Long = 0

    override fun listFiles(): Array<UsbFile> {
        if (!isDirectory) return emptyArray()
        val list = mutableListOf<UsbFile>()
        try {
            val dir = entry.directory
            val it = dir.iterator()
            while (it.hasNext()) {
                val child = it.next()
                if (child.name != "." && child.name != "..") {
                    list.add(JavaFsUsbFile(child, fs, false))
                }
            }
        } catch(e: Exception) { e.printStackTrace() }
        return list.toTypedArray()
    }
    
    override fun list(): Array<String> = listFiles().map { it.name }.toTypedArray()
    override fun createDirectory(name: String): UsbFile = throw UnsupportedOperationException()
    override fun createFile(name: String): UsbFile = throw UnsupportedOperationException()
    override fun delete() = throw UnsupportedOperationException()
    override fun moveTo(destination: UsbFile) = throw UnsupportedOperationException()
    
    override fun search(path: String): UsbFile? {
        if (path == "/") return if (isRoot) this else fs.rootDirectory
        val parts = path.split("/").filter { it.isNotEmpty() }
        var current: UsbFile = if (isRoot) this else fs.rootDirectory
        for (part in parts) {
            val children = current.listFiles()
            current = children.find { it.name == part } ?: return null
        }
        return current
    }
    
    override val absolutePath: String get() = if (isRoot) "/" else "/" + name
    override fun read(offset: Long, destination: ByteBuffer) {
        if (isDirectory) return
        try { entry.file.read(offset, destination) } catch(e: Exception) { e.printStackTrace() }
    }
    override fun write(offset: Long, source: ByteBuffer) = throw UnsupportedOperationException()
    override fun flush() {}
    override fun close() {}
    override val parent: UsbFile? get() = null
}
