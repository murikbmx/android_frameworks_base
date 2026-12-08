/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.data.quickaffordance

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import com.android.launcher3.icons.MonochromeIconFactory
import com.android.systemui.animation.Expandable
import com.android.systemui.common.shared.model.ContentDescription
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.ui.KeyguardAppShortcutPickerActivity
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.res.R
import com.android.systemui.settings.UserTracker
import com.android.systemui.shade.ShadeDisplayAware
import com.android.systemui.utils.coroutines.flow.conflatedCallbackFlow
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Lock screen shortcut that opens an app, or one of its app shortcuts (the ones the launcher shows
 * on long press), chosen by the user. The choice is stored in [settingName], see [Target]. On the
 * lock screen the monochrome (themed) icon is shown, tinted like the other shortcuts.
 */
abstract class AppShortcutQuickAffordanceConfig(
    private val context: Context,
    private val userTracker: UserTracker,
    private val activityStarter: ActivityStarter,
    private val backgroundDispatcher: CoroutineDispatcher,
    private val index: Int,
) : KeyguardQuickAffordanceConfig {

    private val settingName = settingName(index)
    private val launcherApps = context.getSystemService(LauncherApps::class.java)

    /** What the shortcut opens, with the label and icon it shows. */
    private class Resolved(val label: String, val icon: Drawable?, val launch: () -> Unit)

    // ThemePicker shows all app shortcuts as one "+ App" item, choosing the app per slot, and
    // shows the chosen app's name and icon for each slot.
    override val pickerIconResourceId: Int
        get() = R.drawable.ic_keyguard_app_shortcut_add

    override fun pickerName(): String =
        resolve()?.label ?: context.getString(R.string.keyguard_app_shortcut_add)

    override val lockScreenState: Flow<KeyguardQuickAffordanceConfig.LockScreenState>
        get() =
            conflatedCallbackFlow {
                    val observer =
                        object : ContentObserver(null) {
                            override fun onChange(selfChange: Boolean) {
                                trySend(Unit)
                            }
                        }
                    context.contentResolver.registerContentObserver(
                        Settings.Secure.getUriFor(settingName),
                        false,
                        observer,
                        UserHandle.USER_ALL,
                    )
                    // Apps and their shortcuts can only be looked up once the user is unlocked,
                    // and they can be updated, disabled or removed later.
                    val unlockReceiver =
                        object : BroadcastReceiver() {
                            override fun onReceive(context: Context, intent: Intent) {
                                trySend(Unit)
                            }
                        }
                    context.registerReceiverAsUser(
                        unlockReceiver,
                        UserHandle.ALL,
                        IntentFilter(Intent.ACTION_USER_UNLOCKED),
                        null,
                        null,
                        Context.RECEIVER_EXPORTED,
                    )
                    val launcherAppsCallback =
                        object : LauncherApps.Callback() {
                            override fun onPackageRemoved(packageName: String, user: UserHandle) {
                                trySend(Unit)
                            }

                            override fun onPackageAdded(packageName: String, user: UserHandle) {
                                trySend(Unit)
                            }

                            override fun onPackageChanged(packageName: String, user: UserHandle) {
                                trySend(Unit)
                            }

                            override fun onPackagesAvailable(
                                packageNames: Array<out String>,
                                user: UserHandle,
                                replacing: Boolean,
                            ) {
                                trySend(Unit)
                            }

                            override fun onPackagesUnavailable(
                                packageNames: Array<out String>,
                                user: UserHandle,
                                replacing: Boolean,
                            ) {
                                trySend(Unit)
                            }

                            override fun onShortcutsChanged(
                                packageName: String,
                                shortcuts: MutableList<ShortcutInfo>,
                                user: UserHandle,
                            ) {
                                trySend(Unit)
                            }
                        }
                    launcherApps?.registerCallback(
                        launcherAppsCallback,
                        Handler(Looper.getMainLooper()),
                    )
                    trySend(Unit)
                    awaitClose {
                        context.contentResolver.unregisterContentObserver(observer)
                        context.unregisterReceiver(unlockReceiver)
                        launcherApps?.unregisterCallback(launcherAppsCallback)
                    }
                }
                .map { withContext(backgroundDispatcher) { loadLockScreenState() } }

    override suspend fun getPickerScreenState(): KeyguardQuickAffordanceConfig.PickerScreenState {
        return KeyguardQuickAffordanceConfig.PickerScreenState.Default(
            configureIntent = pickerIntent()
        )
    }

    override fun onTriggered(
        expandable: Expandable?
    ): KeyguardQuickAffordanceConfig.OnTriggeredResult {
        val resolved =
            resolve() ?: return KeyguardQuickAffordanceConfig.OnTriggeredResult.Handled(false)
        activityStarter.dismissKeyguardThenExecute(
            {
                resolved.launch()
                false
            },
            /* cancel= */ null,
            /* afterKeyguardGone= */ true,
        )
        return KeyguardQuickAffordanceConfig.OnTriggeredResult.Handled(true)
    }

    private fun pickerIntent(): Intent =
        Intent(context, KeyguardAppShortcutPickerActivity::class.java)
            .putExtra(KeyguardAppShortcutPickerActivity.EXTRA_INDEX, index)

    /** The chosen app or app shortcut, or null if none is chosen or it no longer exists. */
    private fun resolve(): Resolved? {
        val value =
            Settings.Secure.getStringForUser(
                context.contentResolver,
                settingName,
                userTracker.userId,
            )
        return when (val target = Target.parse(value)) {
            is Target.App -> resolveApp(target.component)
            is Target.Shortcut -> resolveShortcut(target.packageName, target.id)
            null -> null
        }
    }

    private fun resolveApp(component: ComponentName): Resolved? {
        val pm = context.packageManager
        val activity =
            try {
                pm.getActivityInfo(component, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                return null
            }
        val appIcon = activity.loadIcon(pm)
        return Resolved(activity.loadLabel(pm).toString(), monochromeIcon(appIcon)) {
            context.startActivityAsUser(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(component)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    ),
                userTracker.userHandle,
            )
        }
    }

    private fun resolveShortcut(packageName: String, id: String): Resolved? {
        val launcherApps = launcherApps ?: return null
        val user = userTracker.userHandle
        val shortcut =
            try {
                launcherApps
                    .getShortcuts(
                        LauncherApps.ShortcutQuery()
                            .setPackage(packageName)
                            .setShortcutIds(listOf(id))
                            .setQueryFlags(SHORTCUT_QUERY_FLAGS),
                        user,
                    )
                    ?.firstOrNull { it.isEnabled }
            } catch (e: Exception) {
                null
            } ?: return null
        val label = (shortcut.shortLabel ?: shortcut.longLabel)?.toString() ?: return null
        val icon =
            monochromeIcon(launcherApps.getShortcutIconDrawable(shortcut, 0))
                ?: monochromeIcon(
                    try {
                        context.packageManager.getApplicationIcon(packageName)
                    } catch (e: PackageManager.NameNotFoundException) {
                        null
                    }
                )
        return Resolved(label, icon) {
            try {
                launcherApps.startShortcut(packageName, id, null, null, user)
            } catch (e: Exception) {
                // The shortcut went away or got disabled in the meantime.
            }
        }
    }

    private fun loadLockScreenState(): KeyguardQuickAffordanceConfig.LockScreenState {
        val resolved = resolve() ?: return KeyguardQuickAffordanceConfig.LockScreenState.Hidden
        val label = resolved.label
        val description = ContentDescription.Loaded(label)
        val monochrome = resolved.icon
        return KeyguardQuickAffordanceConfig.LockScreenState.Visible(
            icon =
                if (monochrome != null) {
                    Icon.Loaded(monochrome, description)
                } else {
                    Icon.Resource(R.drawable.ic_keyguard_app_shortcut, description)
                }
        )
    }

    /** What a shortcut opens, stored as text in the setting. */
    sealed class Target {
        data class App(val component: ComponentName) : Target()

        data class Shortcut(val packageName: String, val id: String) : Target()

        fun flatten(): String =
            when (this) {
                is App -> PREFIX_APP + component.flattenToString()
                is Shortcut -> "$PREFIX_SHORTCUT$packageName:$id"
            }

        companion object {
            private const val PREFIX_APP = "app:"
            private const val PREFIX_SHORTCUT = "shortcut:"

            fun parse(value: String?): Target? {
                if (value.isNullOrEmpty()) return null
                if (value.startsWith(PREFIX_SHORTCUT)) {
                    // Package names never contain ':', shortcut ids may.
                    val rest = value.removePrefix(PREFIX_SHORTCUT)
                    val separator = rest.indexOf(':')
                    if (separator <= 0 || separator == rest.length - 1) return null
                    return Shortcut(rest.substring(0, separator), rest.substring(separator + 1))
                }
                return ComponentName.unflattenFromString(value.removePrefix(PREFIX_APP))?.let {
                    App(it)
                }
            }
        }
    }

    companion object {
        const val SHORTCUT_QUERY_FLAGS =
            LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED

        fun settingName(index: Int) = "lockscreen_app_shortcut_$index"

        private const val GENERATED_ICON_SIZE = 192

        /**
         * The monochrome (themed) icon of an app, cropped to the visible part of the icon
         * (adaptive icon layers carry extra space around it). For an app without one, a
         * monochrome icon is made from its colored icon, the way the launcher does it.
         */
        fun monochromeIcon(icon: Drawable?): Drawable? {
            if (icon == null) return null
            val adaptive =
                icon as? AdaptiveIconDrawable
                    ?: AdaptiveIconDrawable(
                        ColorDrawable(Color.WHITE),
                        InsetDrawable(icon, AdaptiveIconDrawable.getExtraInsetFraction()),
                    )
            adaptive.monochrome?.let {
                return InsetDrawable(it.mutate(), -AdaptiveIconDrawable.getExtraInsetFraction())
            }
            return MonochromeIconFactory(GENERATED_ICON_SIZE).wrap(adaptive)
        }
    }
}

@SysUISingleton
class AppShortcut1QuickAffordanceConfig
@Inject
constructor(
    @ShadeDisplayAware context: Context,
    userTracker: UserTracker,
    activityStarter: ActivityStarter,
    @Background backgroundDispatcher: CoroutineDispatcher,
) : AppShortcutQuickAffordanceConfig(
        context,
        userTracker,
        activityStarter,
        backgroundDispatcher,
        1,
    ) {
    override val key: String
        get() = BuiltInKeyguardQuickAffordanceKeys.APP_SHORTCUT_1
}

@SysUISingleton
class AppShortcut2QuickAffordanceConfig
@Inject
constructor(
    @ShadeDisplayAware context: Context,
    userTracker: UserTracker,
    activityStarter: ActivityStarter,
    @Background backgroundDispatcher: CoroutineDispatcher,
) : AppShortcutQuickAffordanceConfig(
        context,
        userTracker,
        activityStarter,
        backgroundDispatcher,
        2,
    ) {
    override val key: String
        get() = BuiltInKeyguardQuickAffordanceKeys.APP_SHORTCUT_2
}
