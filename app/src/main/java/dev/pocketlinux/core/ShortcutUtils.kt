package dev.pocketlinux.core

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.pocketlinux.MainActivity
import dev.pocketlinux.data.model.InstalledSystem

object ShortcutUtils {
    fun createShortcut(context: Context, system: InstalledSystem) {
        if (ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra("LAUNCH_SYSTEM_ID", system.id)
            }

            val shortcut = ShortcutInfoCompat.Builder(context, "system_${system.id}")
                .setShortLabel(system.getDisplayName())
                .setLongLabel("启动 ${system.getDisplayName()}")
                .setIcon(IconCompat.createWithResource(context, android.R.drawable.ic_menu_compass))
                .setIntent(intent)
                .build()

            ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
        }
    }
}
