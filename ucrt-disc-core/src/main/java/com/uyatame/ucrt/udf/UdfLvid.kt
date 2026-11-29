package com.uyatame.ucrt.udf

/**
 * UDF Logical Volume Integrity Descriptor (tag 9) 的统一构造。
 *
 * 布局依据 Linux UDF 使用的 ECMA-167/UDF 结构:
 * tag(16) + timestamp(12) + integrityType(4) + nextIntegrityExt(8) +
 * logicalVolContentsUse(32) + numOfPartitions(4) + lengthOfImpUse(4) +
 * freeSpaceTable[n] + sizeTable[n] + logicalVolIntegrityDescImpUse。
 */
internal object UdfLvid {
    const val IMPL_ID = "*MOBURN UDF"
    private const val TAG_LVID = 9

    /** 一个逻辑分区对应的 free/size 表项。 */
    internal data class Partition(val freeBlocks: Long, val usedBlocks: Long)

    fun build(
        tagVersion: Int,
        location: Long,
        timestamp: UdfTimestamp,
        partitions: List<Partition>,
        numFiles: Int,
        numDirs: Int,
        revision: UdfRevision,
        impIdent: String = IMPL_ID,
    ): ByteArray {
        require(partitions.isNotEmpty()) { "LVID needs at least one partition" }
        val impUse = ByteArray(32 + 4 + 4 + 2 + 2 + 2)
        UdfEntityId(identifier = impIdent).toBytes().copyInto(impUse, 0)
        put32(impUse, 32, numFiles)
        put32(impUse, 36, numDirs)
        val revisionCode = (revision.major shl 8) or revision.minor
        put16(impUse, 40, revisionCode) // minimum UDF read revision
        put16(impUse, 42, revisionCode) // minimum UDF write revision
        put16(impUse, 44, revisionCode) // maximum UDF write revision

        val tableBytes = partitions.size * 4 * 2
        val payload = ByteArray(12 + 4 + 8 + 32 + 4 + 4 + tableBytes + impUse.size)
        timestamp.toBytes().copyInto(payload, 0)
        put32(payload, 12, 1) // integrity type: closed
        put32(payload, 16, 0) // next integrity extent length
        put32(payload, 20, 0) // next integrity extent location
        // logicalVolContentsUse 的 32 字节保持 0。
        put32(payload, 56, partitions.size)
        put32(payload, 60, impUse.size)
        partitions.forEachIndexed { index, partition ->
            put32(payload, 64 + index * 4, partition.freeBlocks.toInt())
            put32(payload, 64 + partitions.size * 4 + index * 4, partition.usedBlocks.toInt())
        }
        impUse.copyInto(payload, 64 + tableBytes)
        return UdfTag.wrap(TAG_LVID, tagVersion, 1, location, payload)
    }

    private fun put16(d: ByteArray, off: Int, value: Int) {
        d[off] = (value and 0xFF).toByte()
        d[off + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun put32(d: ByteArray, off: Int, value: Int) {
        d[off] = (value and 0xFF).toByte()
        d[off + 1] = ((value shr 8) and 0xFF).toByte()
        d[off + 2] = ((value shr 16) and 0xFF).toByte()
        d[off + 3] = ((value shr 24) and 0xFF).toByte()
    }
}
