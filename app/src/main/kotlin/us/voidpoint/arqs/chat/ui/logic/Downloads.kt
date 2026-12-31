package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.contract.DownloadLimits

/** Whether using [size] bytes on this network is over the mobile limit and worth asking about once. */
fun asksForMobileData(metered: Boolean, size: Long, limits: DownloadLimits): Boolean = metered && size > limits.mobile

/** "1.5" GB or "25" MB as bytes; null for anything that is not a positive size. */
fun sizeBytes(amount: String, gigabytes: Boolean): Long? {
    val number = amount.trim().replace(',', '.').toDoubleOrNull() ?: return null
    if (!(number > 0) || number > 1_000_000) return null
    return (number * if (gigabytes) 1L shl 30 else 1L shl 20).toLong()
}

/** The number and whether it is in GB, for a stored size. */
fun sizeParts(bytes: Long): Pair<String, Boolean> {
    val gigabytes = bytes >= 1L shl 30
    val number = bytes.toDouble() / if (gigabytes) 1L shl 30 else 1L shl 20
    val text = if (number == Math.floor(number)) number.toLong().toString() else "%.2f".format(java.util.Locale.US, number)
    return text to gigabytes
}

/** Whether [value] is a size, and not "never" or "no limit". */
fun isSize(value: Long) = value != DownloadLimits.NEVER && value != DownloadLimits.NO_LIMIT

/** For one line: "Wi-Fi 1 GB · Mobile 25 MB". */
fun limitsText(limits: DownloadLimits): String {
    fun one(value: Long) = when (value) {
        DownloadLimits.NEVER -> "never"
        DownloadLimits.NO_LIMIT -> "no limit"
        else -> sizeParts(value).let { (amount, gigabytes) -> amount + if (gigabytes) " GB" else " MB" }
    }
    return "Wi-Fi ${one(limits.wifi)} · Mobile ${one(limits.mobile)}"
}
