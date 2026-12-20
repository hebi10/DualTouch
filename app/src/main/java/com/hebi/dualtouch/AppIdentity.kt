package com.hebi.dualtouch

import android.content.Context
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import com.hebi.dualtouch.core.SplitOrientation

private fun splitIcon(context: Context, color: Int, orientation: SplitOrientation) =
    UiKit.iconView(context, LineIcon.SPLIT, color, 28).apply {
        if (orientation == SplitOrientation.VERTICAL) rotation = 90f
    }

private fun visibleApplication(context: Context, packageName: String) = try {
    context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: RuntimeException) {
    null
}

internal fun appDisplayLabel(context: Context, packageName: String): String {
    val application = visibleApplication(context, packageName) ?: return packageName
    return try {
        application.loadLabel(context.packageManager).toString()
            .replace(Regex("\\s+"), " ").trim().take(80).ifBlank { packageName }
    } catch (_: RuntimeException) {
        packageName
    }
}

internal fun appIdentityRow(
    context: Context,
    palette: UiPalette,
    position: String,
    packageName: String,
    label: String,
    split: SplitOrientation,
): LinearLayout {
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(UiKit.dp(context, 10), UiKit.dp(context, 8), UiKit.dp(context, 10), UiKit.dp(context, 8))
    }
    val application = visibleApplication(context, packageName)
    val drawable = try {
        application?.loadIcon(context.packageManager)
    } catch (_: RuntimeException) {
        null
    }
    val icon = if (drawable != null) {
        ImageView(context).apply {
            setImageDrawable(drawable)
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    } else splitIcon(context, palette.text, split)
    row.addView(icon, LinearLayout.LayoutParams(UiKit.dp(context, 36), UiKit.dp(context, 36)).apply {
        marginEnd = UiKit.dp(context, 10)
    })
    val text = UiKit.column(context)
    val heading = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    heading.addView(UiKit.text(context, palette, position, 12f, bold = true).apply {
        background = UiKit.rounded(context, palette.inset, 8)
        setPadding(UiKit.dp(context, 6), UiKit.dp(context, 2), UiKit.dp(context, 6), UiKit.dp(context, 2))
    }, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    if (label != packageName) {
        heading.addView(UiKit.text(context, palette, label, 15f, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(context, 7)
            })
    }
    UiKit.add(text, heading)
    UiKit.add(text, UiKit.text(context, palette, packageName, 12f, secondary = true), topDp = 3)
    row.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    return row
}


internal fun appIdentityTile(
    context: Context, palette: UiPalette, packageName: String, role: String, orientation: SplitOrientation,
): LinearLayout {
    val tile = UiKit.column(context, 8).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        background = UiKit.rounded(context, palette.inset, 12)
    }
    val application = visibleApplication(context, packageName)
    val drawable = try { application?.loadIcon(context.packageManager) } catch (_: RuntimeException) { null }
    if (drawable != null) {
        tile.addView(ImageView(context).apply {
            setImageDrawable(drawable)
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(UiKit.dp(context, 32), UiKit.dp(context, 32)))
    } else {
        tile.addView(splitIcon(context, palette.secondary, orientation),
            LinearLayout.LayoutParams(UiKit.dp(context, 32), UiKit.dp(context, 32)))
    }
    UiKit.add(tile, UiKit.centeredLabel(context, appDisplayLabel(context, packageName), palette.text, 13f), topDp = 6)
    UiKit.add(tile, UiKit.centeredLabel(context, role, palette.secondary, 12f), topDp = 4)
    return tile
}
