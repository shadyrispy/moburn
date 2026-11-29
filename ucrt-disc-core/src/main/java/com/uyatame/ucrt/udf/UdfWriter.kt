package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.SectorDevice
import com.uyatame.ucrt.iso.IsoDir

/**
 * 从应用生成 UDF 镜像的公开入口。
 * 写入目标为 [SectorDevice]（实机上是 USB 光驱，测试中是 SparseDiscDevice）。
 */
object UdfWriter {
    fun write(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        revision: UdfRevision = UdfRevision.UDF_1_02,
    ) {
        UdfImageBuilder.writeTree(device, volumeId, timestamp, root, revision)
    }

    /** 面向 write-once 介质的 Virtual Partition + VAT 镜像。 */
    fun writeVat(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        revision: UdfRevision = UdfRevision.UDF_2_01,
    ) {
        UdfVatWriter.write(device, volumeId, timestamp, root, revision)
    }

    /** ISO9660 + Joliet + Rock Ridge + UDF 1.02 bridge。支持目录树和共享 extent。 */
    fun writeBridge(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
    ) {
        UdfBridgeWriter.write(device, volumeId, timestamp, root)
    }

    /** 面向 BD-RE/BD-R 的 UDF 2.50/2.60 Metadata Partition 镜像。 */
    fun writeMetadata(
        device: SectorDevice,
        volumeId: String,
        timestamp: UdfTimestamp,
        root: IsoDir,
        revision: UdfRevision = UdfRevision.UDF_2_50,
    ) {
        UdfMetadataWriter.writeTree(device, volumeId, timestamp, root, revision)
    }
}