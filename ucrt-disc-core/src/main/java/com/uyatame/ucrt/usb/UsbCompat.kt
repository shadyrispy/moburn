package com.uyatame.ucrt.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface

/**
 * USB API 的小型封装。minSdk 23 已覆盖所有使用的接口。
 */
object UsbCompat {
    /**
     * 从 buf 的 off 处开始发送/接收 len 字节。支持指定中间偏移的 bulkTransfer 从 Android 4.3 起可用
     * （更早的版本需要借助临时缓冲区拷贝）
     */
    fun bulk(c: UsbDeviceConnection, ep: UsbEndpoint, buf: ByteArray, off: Int, len: Int, timeout: Int): Int {
        // minSdk 23 已高于带 off 参数的 bulkTransfer(18)，无需临时缓冲区。
        return c.bulkTransfer(ep, buf, off, len, timeout)
    }

    fun productName(d: UsbDevice): String? = d.productName
    fun manufacturerName(d: UsbDevice): String? = d.manufacturerName
    fun alternate(f: UsbInterface): Int = f.alternateSetting
    fun setInterface(c: UsbDeviceConnection, f: UsbInterface) {
        runCatching { c.setInterface(f) }
    }
}
