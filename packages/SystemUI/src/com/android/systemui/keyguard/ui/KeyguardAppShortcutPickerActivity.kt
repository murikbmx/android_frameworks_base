/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import com.android.systemui.keyguard.data.quickaffordance.AppShortcutQuickAffordanceConfig
import com.android.systemui.keyguard.data.quickaffordance.AppShortcutQuickAffordanceConfig.Target
import com.android.systemui.res.R
import com.android.systemui.shared.customization.data.content.CustomizationProviderContract as Contract
import java.text.Collator

/**
 * Lets the user choose the app, or one of its app shortcuts, opened by a lock screen app shortcut.
 * Started from the lock screen shortcut picker in Wallpaper & style.
 */
class KeyguardAppShortcutPickerActivity : Activity() {

    private class Row(val label: CharSequence, val icon: () -> Drawable?, val target: Target?)

    private val index by lazy { intent.getIntExtra(EXTRA_INDEX, 1) }
    private val launcherApps by lazy { getSystemService(LauncherApps::class.java) }
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showApps()
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun showApps() {
        val user = Process.myUserHandle()
        val collator = Collator.getInstance()
        val apps =
            launcherApps
                .getActivityList(null, user)
                .filter { it.componentName.packageName != packageName }
                .map { info ->
                    Row(
                        info.label,
                        { info.getIcon(0) },
                        Target.App(info.componentName),
                    )
                }
                .sortedWith { a, b -> collator.compare(a.label.toString(), b.label.toString()) }

        val rows = ArrayList<Row>()
        if (currentTarget() != null) {
            rows.add(
                Row(
                    getString(R.string.keyguard_app_shortcut_remove),
                    { getDrawable(R.drawable.ic_keyguard_app_shortcut_remove) },
                    null,
                )
            )
        }
        rows.addAll(apps)

        show(getString(R.string.keyguard_app_shortcut_picker_title), rows) { row ->
            val target = row.target
            if (target is Target.App) {
                val shortcuts = shortcutRows(target.component)
                if (shortcuts.isNotEmpty()) {
                    val openApp =
                        Row(getString(R.string.keyguard_app_shortcut_open_app), row.icon, target)
                    show(row.label, listOf(openApp) + shortcuts) { save(it.target) }
                    return@show
                }
            }
            save(target)
        }
    }

    private fun shortcutRows(component: ComponentName): List<Row> {
        if (!launcherApps.hasShortcutHostPermission()) return emptyList()
        val shortcuts =
            try {
                launcherApps.getShortcuts(
                    LauncherApps.ShortcutQuery()
                        .setPackage(component.packageName)
                        .setActivity(component)
                        .setQueryFlags(
                            LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST
                        ),
                    Process.myUserHandle(),
                )
            } catch (e: Exception) {
                null
            } ?: return emptyList()
        return shortcuts
            .filter { it.isEnabled }
            .sortedBy { it.rank }
            .mapNotNull { shortcut ->
                val label = shortcut.shortLabel ?: shortcut.longLabel ?: return@mapNotNull null
                Row(
                    label,
                    { launcherApps.getShortcutIconDrawable(shortcut, 0) },
                    Target.Shortcut(shortcut.`package`, shortcut.id),
                )
            }
    }

    private fun show(title: CharSequence, rows: List<Row>, onPicked: (Row) -> Unit) {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog =
            AlertDialog.Builder(this, R.style.Theme_SystemUI_Dialog_Alert)
                .setTitle(title)
                .setAdapter(RowAdapter(this, rows)) { _, which ->
                    // Go away at once: the dialog's own exit animation would run on top of the
                    // picker redrawing its preview with the new shortcut.
                    dialog?.window?.setWindowAnimations(0)
                    onPicked(rows[which])
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { finish() }
                .create()
                .also { it.show() }
    }

    private fun currentTarget(): Target? =
        Target.parse(
            Settings.Secure.getString(
                contentResolver,
                AppShortcutQuickAffordanceConfig.settingName(index),
            )
        )

    private fun save(target: Target?) {
        Settings.Secure.putString(
            contentResolver,
            AppShortcutQuickAffordanceConfig.settingName(index),
            target?.flatten() ?: "",
        )
        // Let the lock screen shortcut picker reload the names and states of the shortcuts.
        contentResolver.notifyChange(Contract.LockScreenQuickAffordances.AffordanceTable.URI, null)
        finish()
    }

    override fun finish() {
        super.finish()
        // This activity only hosts the dialog, there is nothing left to animate.
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    }

    private class RowAdapter(context: Context, private val rows: List<Row>) : BaseAdapter() {
        private val inflater = LayoutInflater.from(context)
        private val icons = HashMap<Int, Drawable?>()

        override fun getCount() = rows.size

        override fun getItem(position: Int) = rows[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view =
                convertView
                    ?: inflater.inflate(R.layout.keyguard_app_shortcut_picker_item, parent, false)
            val row = rows[position]
            view.requireViewById<TextView>(R.id.title).text = row.label
            view.requireViewById<ImageView>(R.id.icon).setImageDrawable(
                icons.getOrPut(position) { row.icon() }
            )
            return view
        }
    }

    companion object {
        const val EXTRA_INDEX = "index"
    }
}
