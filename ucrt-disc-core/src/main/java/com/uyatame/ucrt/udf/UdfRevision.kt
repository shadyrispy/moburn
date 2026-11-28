package com.uyatame.ucrt.udf

/** UDF 的版本号及各版本对应的描述符版别与 VRS 标识符。 */
enum class UdfRevision(
    val minor: Int,
    val major: Int,
    val nsr: String,
    val tagVersion: Int,
) {
    UDF_1_02(minor = 0x02, major = 0x01, nsr = "NSR02", tagVersion = UdfTag.VERSION_1_02),
    UDF_2_01(minor = 0x01, major = 0x02, nsr = "NSR03", tagVersion = UdfTag.VERSION_2_00),
    UDF_2_50(minor = 0x50, major = 0x02, nsr = "NSR03", tagVersion = UdfTag.VERSION_2_00),
    UDF_2_60(minor = 0x60, major = 0x02, nsr = "NSR03", tagVersion = UdfTag.VERSION_2_00),
}