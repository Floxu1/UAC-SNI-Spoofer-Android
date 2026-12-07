package com.uacspoofer.mobile.vpn

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import com.uacspoofer.mobile.R

internal data class VpnNotificationCountry(val name: String, @DrawableRes val flag: Int?)

internal fun NotificationCompat.Builder.setVpnContent(
    context: Context,
    status: String,
    country: VpnNotificationCountry?,
    traffic: NotificationTraffic?,
    showRates: Boolean,
): NotificationCompat.Builder {
    setContentTitle(country?.let { "${it.name} · $status" } ?: status)
    if (traffic == null) return this

    val down = NotificationTrafficMeter.downText(traffic, showRates)
    val up = NotificationTrafficMeter.upText(traffic, showRates)
    val views = RemoteViews(context.packageName, R.layout.notification_vpn_status).apply {
        setViewVisibility(R.id.notification_country_group, if (country == null) View.GONE else View.VISIBLE)
        if (country != null) {
            setTextViewText(R.id.notification_country, country.name)
            setViewVisibility(R.id.notification_flag, if (country.flag == null) View.GONE else View.VISIBLE)
            country.flag?.let { setImageViewResource(R.id.notification_flag, it) }
        }
        setTextViewText(R.id.notification_status, status)
        setTextViewText(R.id.notification_down, down)
        setTextViewText(R.id.notification_up, up)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            setLegacyVpnTextSizes(context, country, status, down, up)
        }
    }
    return setContentText("\u2066$down   $up\u2069")
        .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        .setCustomContentView(views)
        .setCustomBigContentView(views)
}

/** Android 7 uses the same weighted layout but has no framework TextView autosizing. */
private fun RemoteViews.setLegacyVpnTextSizes(
    context: Context,
    country: VpnNotificationCountry?,
    status: String,
    down: String,
    up: String,
) {
    val metrics = context.resources.displayMetrics
    val widthDp = context.resources.configuration.screenWidthDp
    if (widthDp <= 68) return
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = minOf(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, metrics),
            16 * metrics.density,
        )
    }

    fun rowSize(text: List<String>, reservedDp: Int, bold: Boolean): Float {
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val needed = text.sumOf { Layout.getDesiredWidth(it, paint).toDouble() }.toFloat()
        val available = (widthDp - 52 - reservedDp) * metrics.density
        return (paint.textSize * minOf(1f, available / needed))
            .coerceAtLeast(minOf(8 * metrics.density, paint.textSize))
    }

    val title = rowSize(listOfNotNull(country?.name, status), if (country?.flag != null) 24 else 4, bold = true)
    val transfer = rowSize(listOf(down, up), 4, bold = false)
    setTextViewTextSize(R.id.notification_country, TypedValue.COMPLEX_UNIT_PX, title)
    setTextViewTextSize(R.id.notification_status, TypedValue.COMPLEX_UNIT_PX, title)
    setTextViewTextSize(R.id.notification_down, TypedValue.COMPLEX_UNIT_PX, transfer)
    setTextViewTextSize(R.id.notification_up, TypedValue.COMPLEX_UNIT_PX, transfer)
}
