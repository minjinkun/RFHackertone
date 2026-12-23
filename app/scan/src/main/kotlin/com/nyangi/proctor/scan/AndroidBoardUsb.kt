package com.nyangi.proctor.scan

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException

private const val ESPRESSIF = 0x303A

/** 보드의 "UART"나 "COM" 단자에 붙은 변환 칩(CP210x, CH34x)의 제조사 */
private val BRIDGES = setOf(0x10C4, 0x1A86)

private const val READ_WAIT_MS = 100
private const val WRITE_WAIT_MS = 500

/** USB 통신 규격(CDC-ACM)대로 읽고 쓴다. ESP32-S3의 USB 단자가 이 규격이다. */
internal class AndroidBoardUsb(private val context: Context) : BoardUsb {
    private val manager = context.getSystemService(UsbManager::class.java)
    private var asked: String? = null

    private fun boards() = manager?.deviceList?.values.orEmpty().filter { it.wire() != null }
    private fun board() = boards().run { firstOrNull { it.vendorId == ESPRESSIF } ?: firstOrNull { it.vendorId in BRIDGES } }

    override fun obstacle(): BoardState? {
        val board = board()
        if (board == null) {
            asked = null
            return if (manager?.deviceList?.values.orEmpty().any { it.vendorId in BRIDGES }) BoardState.WrongPort else BoardState.Unplugged
        }
        if (manager.hasPermission(board)) return null
        if (asked != board.deviceName) askPermission()
        return BoardState.NeedsPermission
    }

    override fun askPermission() {
        val board = board() ?: return
        asked = board.deviceName
        // 답은 obstacle()이 다시 확인하므로 받는 쪽이 없어도 된다.
        val answer = Intent("com.nyangi.proctor.scan.USB_PERMISSION").setPackage(context.packageName)
        manager.requestPermission(board, PendingIntent.getBroadcast(context, 0, answer, PendingIntent.FLAG_IMMUTABLE))
    }

    override fun open(): BoardPort {
        val board = board() ?: throw IOException("보드가 빠짐")
        val wire = board.wire() ?: throw IOException("보드가 빠짐")
        val connection = try {
            manager.openDevice(board)
        } catch (e: SecurityException) {
            throw IOException("USB 권한이 없음", e)
        } ?: throw IOException("보드를 열 수 없음")
        return try {
            UsbPort(connection, wire) { manager.deviceList.containsKey(board.deviceName) }
        } catch (e: IOException) {
            connection.close()
            throw e
        }
    }
}

private class Wire(val control: UsbInterface?, val data: UsbInterface, val input: UsbEndpoint, val output: UsbEndpoint)

private fun UsbDevice.wire(): Wire? {
    val all = (0 until interfaceCount).map(::getInterface)
    for (data in all.filter { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }) {
        val bulk = (0 until data.endpointCount).map(data::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val input = bulk.find { it.direction == UsbConstants.USB_DIR_IN } ?: continue
        val output = bulk.find { it.direction == UsbConstants.USB_DIR_OUT } ?: continue
        return Wire(all.find { it.interfaceClass == UsbConstants.USB_CLASS_COMM }, data, input, output)
    }
    return null
}

private class UsbPort(
    private val connection: UsbDeviceConnection,
    private val wire: Wire,
    private val attached: () -> Boolean,
) : BoardPort {
    init {
        wire.control?.let { connection.claimInterface(it, true) }
        if (!connection.claimInterface(wire.data, true)) throw IOException("다른 앱이 보드를 쓰고 있음")
        wire.control?.let {
            // 115200bps, 8비트. 진짜 USB 단자는 속도를 무시하지만 변환 칩은 필요하다.
            control(0x20, 0, it.id, byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0, 0, 8))
            // DTR과 RTS를 함께 켠다. 하나만 켜면 보드가 재시작하거나 굽기 모드로 들어간다.
            control(0x22, 3, it.id, null)
        }
    }

    private fun control(request: Int, value: Int, index: Int, data: ByteArray?) {
        connection.controlTransfer(0x21, request, value, index, data, data?.size ?: 0, WRITE_WAIT_MS)
    }

    override fun read(into: ByteArray): Int {
        // USB 묶음 하나씩 받는다. 크게 요청하면 다 찰 때까지 밀리거나, 시간이 지나면 받던 것이 버려진다.
        val count = connection.bulkTransfer(wire.input, into, minOf(into.size, wire.input.maxPacketSize), READ_WAIT_MS)
        if (count >= 0) return count
        // 온 것이 없을 때도 -1이라 선이 빠졌는지는 따로 확인한다.
        if (!attached()) throw IOException("보드가 빠짐")
        return 0
    }

    override fun write(bytes: ByteArray) {
        if (connection.bulkTransfer(wire.output, bytes, bytes.size, WRITE_WAIT_MS) != bytes.size) throw IOException("보드에 보내지 못함")
    }

    override fun close() {
        connection.releaseInterface(wire.data)
        wire.control?.let(connection::releaseInterface)
        connection.close()
    }
}
