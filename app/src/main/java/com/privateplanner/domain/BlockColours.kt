package com.privateplanner.domain

import kotlin.math.roundToInt

private const val ColoursPerPeriod = 3
private val BlockColours = intArrayOf(
    0x6F7772, 0x64717A, 0x7B7068,
    0xC38A24, 0xB97820, 0xD49D35,
    0x6F9B72, 0x5F8D68, 0x84A87C,
    0x5E9AC2, 0x4B88B7, 0x77ACCB,
    0xC06D4F, 0xAE5B42, 0xD08368,
    0x816097, 0x73578E, 0x9270A7,
    0x637F92, 0x557386, 0x7891A0
)

internal fun blockBackgroundArgb(startMinutes: Int, variant: Int): Int {
    val hour = (startMinutes / TimeSnapper.MinutesPerHour).coerceAtLeast(0).coerceAtMost(23)
    val period = (hour / 3 - 1).coerceAtLeast(0)
    return BlockColours[period * ColoursPerPeriod + variant.mod(ColoursPerPeriod)] or 0xFF000000.toInt()
}

// تولید ۳ طیف پاستیلی مجزا با کنتراست و تمایز بالا برای هر باکس
internal fun getPastelTrio(startMinutes: Int, id: Long = 0L): IntArray {
    // ایجاد تنوع رنگی بالا حتی برای تسک‌های نزدیک به هم
    val baseHue = ((startMinutes * 1.8f) + (id * 53f)).mod(360f)

    fun hslToArgb(h: Float, s: Float, l: Float): Int {
        val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
        val p = 2f * l - q
        fun hueToRgb(tInput: Float): Float {
            var t = tInput
            if (t < 0f) t += 1f
            if (t > 1f) t -= 1f
            return when {
                t < 1f / 6f -> p + (q - p) * 6f * t
                t < 1f / 2f -> q
                t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
                else -> p
            }
        }
        val r = (hueToRgb(h / 360f + 1f / 3f) * 255f).roundToInt().coerceIn(0, 255)
        val g = (hueToRgb(h / 360f) * 255f).roundToInt().coerceIn(0, 255)
        val b = (hueToRgb(h / 360f - 1f / 3f) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    // پارت ۱ (عنوان): پاستیلی باطراوت
    val c1 = hslToArgb(baseHue, 0.55f, 0.84f)
    // پارت ۲ (لوکیشن): تغییر زاویه نرم و گرم‌تر
    val c2 = hslToArgb((baseHue + 45f).mod(360f), 0.50f, 0.88f)
    // پارت ۳ (کیف و وسایل): پاستیلی روشن‌تر در انتها
    val c3 = hslToArgb((baseHue + 90f).mod(360f), 0.48f, 0.91f)

    return intArrayOf(c1, c2, c3)
}
