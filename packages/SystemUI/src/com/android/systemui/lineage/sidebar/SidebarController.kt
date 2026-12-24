/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.lineage.sidebar

import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.content.ComponentCallbacks
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.util.PathParser
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.window.WindowContainerTransaction
import android.window.WindowOrganizer
import com.android.launcher3.icons.BaseIconFactory
import com.android.launcher3.icons.BaseIconFactory.IconOptions
import com.android.launcher3.icons.BitmapInfo
import com.android.launcher3.icons.GraphicsUtils
import com.android.launcher3.icons.IconNormalizer.ICON_VISIBLE_AREA_FACTOR
import com.android.launcher3.icons.mono.MonoIconThemeController
import com.android.systemui.CoreStartable
import com.android.systemui.LauncherProxyService
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.settings.UserTracker
import com.android.systemui.shade.domain.interactor.ShadeInteractor
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.wm.shell.desktopmode.api.DesktopMode
import dagger.Lazy
import java.util.Optional
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlin.jvm.optionals.getOrNull
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Edge sidebar: a thin handle on the left edge opening a panel of app shortcuts that launch in
 * floating (freeform) windows. Enabled from the Launcher3 home settings.
 */
@SysUISingleton
class SidebarController
@Inject
constructor(
    private val context: Context,
    private val userTracker: UserTracker,
    private val keyguardStateController: KeyguardStateController,
    @Main private val mainHandler: Handler,
    @Main private val mainExecutor: Executor,
    @Background private val bgExecutor: Executor,
    private val desktopMode: Optional<DesktopMode>,
    private val shadeInteractor: Lazy<ShadeInteractor>,
    private val launcherProxyService: LauncherProxyService,
    @Application private val applicationScope: CoroutineScope,
) : CoreStartable {

    private val windowManager = context.getSystemService(WindowManager::class.java)!!
    private val launcherApps = context.getSystemService(LauncherApps::class.java)!!
    private val resolver = context.contentResolver
    private val density = context.resources.displayMetrics.density

    private val handleWidth = (20 * density).toInt()
    private val handleHeight = (104 * density).toInt()

    private var enabled = false
    private var shadeExpanded = false
    private var handleView: SidebarHandleView? = null
    private var handleParams: LayoutParams? = null
    private var panelView: SidebarPanelView? = null
    private var panelParams: LayoutParams? = null
    private var moveStartY = 0

    // Panel apps with their icons, kept so the panel opens at once: loading the icons on every
    // open took seconds after a long idle (cold icon caches, busy background thread).
    private var cachedApps: PanelApps? = null
    private var cacheGeneration = 0

    private val settingsObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) = refresh()
        }

    private val appsObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) = reloadApps {
                panelView?.updateIcons(it.current())
            }
        }

    /** Whether the all apps list of the launcher is on screen. */
    private var allAppsShown = false

    // The icons follow what is behind the panel: the all apps list may show the original icons
    // while the home screen and recents show the minimal ones.
    private val launcherListener =
        object : LauncherProxyService.LauncherProxyListener {
            override fun onAllAppsShown(shown: Boolean) {
                if (allAppsShown == shown) return
                allAppsShown = shown
                cachedApps?.let { panelView?.updateIcons(it.current()) }
            }

            override fun onConnectionChanged(isConnected: Boolean) {
                if (!isConnected) onAllAppsShown(false)
            }
        }

    private val packageCallback =
        object : LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String, user: UserHandle) = reloadApps()

            override fun onPackageAdded(packageName: String, user: UserHandle) = reloadApps()

            override fun onPackageChanged(packageName: String, user: UserHandle) = reloadApps()

            override fun onPackagesAvailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) = reloadApps()

            override fun onPackagesUnavailable(
                packageNames: Array<out String>,
                user: UserHandle,
                replacing: Boolean,
            ) = reloadApps()
        }

    private val keyguardCallback =
        object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() = refresh()
        }

    private val userCallback =
        object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                closePanel(animate = false)
                cachedApps = null
                cacheGeneration++
                refresh()
            }
        }

    private val configCallbacks =
        object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                closePanel()
                // The minimal icons follow the wallpaper colors and the dark theme
                if (SidebarSettings.themedIcons(resolver, userId)) reloadApps()
                handleParams?.let {
                    it.y = handleTop()
                    moveStartY = it.y
                    handleView?.let { view -> windowManager.updateViewLayout(view, it) }
                }
            }

            @Deprecated("Deprecated in Java") override fun onLowMemory() = Unit
        }

    override fun start() {
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(SidebarSettings.KEY_ENABLED),
            false,
            settingsObserver,
            UserHandle.USER_ALL,
        )
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(SidebarSettings.KEY_APPS),
            false,
            appsObserver,
            UserHandle.USER_ALL,
        )
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(SidebarSettings.KEY_THEMED_ICONS),
            false,
            appsObserver,
            UserHandle.USER_ALL,
        )
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(SidebarSettings.KEY_ICON_SHAPE),
            false,
            appsObserver,
            UserHandle.USER_ALL,
        )
        launcherProxyService.addCallback(launcherListener)
        launcherApps.registerCallback(packageCallback, mainHandler)
        keyguardStateController.addCallback(keyguardCallback)
        userTracker.addCallback(userCallback, mainExecutor)
        context.registerComponentCallbacks(configCallbacks)
        applicationScope.launch {
            shadeInteractor.get().isAnyExpanded.collect { expanded ->
                if (expanded != shadeExpanded) {
                    shadeExpanded = expanded
                    refresh()
                }
            }
        }
        refresh()
    }

    private val userId: Int
        get() = userTracker.userId

    private fun refresh() {
        val wasEnabled = enabled
        enabled = SidebarSettings.isEnabled(resolver, userId)
        if (enabled && !wasEnabled && isLargeScreen()) ensureFreeformSupport()
        val lockscreen = keyguardStateController.isShowing && !keyguardStateController.isOccluded
        // Out of the way while the shade or quick settings (and their editor) are pulled down
        if (enabled && !lockscreen && !shadeExpanded) showHandle() else hideAll()
    }

    /** Mini windows only make sense on tablets; on phones apps open fullscreen. */
    private fun isLargeScreen(): Boolean =
        context.resources.configuration.smallestScreenWidthDp >= LARGE_SCREEN_MIN_DP

    /** Freeform windows need the feature or the developer setting (read by the system at boot). */
    private fun ensureFreeformSupport() {
        if (isFreeformSupported()) return
        Log.i(TAG, "Enabling freeform window support, effective after reboot")
        Settings.Global.putInt(
            resolver,
            Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT,
            1,
        )
    }

    private fun isFreeformSupported(): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT) ||
            Settings.Global.getInt(
                resolver,
                Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT,
                0,
            ) != 0

    private fun screenBounds(): Rect = windowManager.maximumWindowMetrics.bounds

    private fun handleTop(): Int {
        val height = screenBounds().height()
        val center = (SidebarSettings.handleY(resolver, userId) * height).toInt()
        return (center - handleHeight / 2).coerceIn(0, height - handleHeight)
    }

    private fun showHandle() {
        if (handleView != null) return
        if (cachedApps == null) reloadApps()
        val view =
            SidebarHandleView(
                context,
                object : SidebarHandleView.Callbacks {
                    override fun onOpen() = openPanel()

                    override fun onMove(dy: Float) {
                        val params = handleParams ?: return
                        params.y =
                            (moveStartY + dy.toInt()).coerceIn(
                                0,
                                screenBounds().height() - handleHeight,
                            )
                        handleView?.let { windowManager.updateViewLayout(it, params) }
                    }

                    override fun onMoveFinished() {
                        val params = handleParams ?: return
                        val height = screenBounds().height().toFloat()
                        SidebarSettings.setHandleY(
                            resolver,
                            userId,
                            (params.y + handleHeight / 2f) / height,
                        )
                        moveStartY = params.y
                    }
                },
            )
        val params =
            LayoutParams(
                    handleWidth,
                    handleHeight,
                    LayoutParams.TYPE_NAVIGATION_BAR_PANEL,
                    LayoutParams.FLAG_NOT_FOCUSABLE or
                        LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                )
                .apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    x = 0
                    y = handleTop()
                    title = "LineageSidebarHandle"
                    layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    setFitInsetsTypes(0)
                }
        moveStartY = params.y
        runCatching { windowManager.addView(view, params) }
            .onSuccess {
                handleView = view
                handleParams = params
            }
            .onFailure { Log.e(TAG, "Unable to add sidebar handle", it) }
    }

    private fun hideAll() {
        closePanel(animate = false)
        handleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        handleView = null
        handleParams = null
    }

    private fun openPanel() {
        if (panelView != null) return
        val view =
            SidebarPanelView(
                ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault),
                object : SidebarPanelView.Callbacks {
                    override fun onLaunch(app: SidebarApp) = launchFreeform(app.component)

                    override fun onAppsChanged(apps: List<ComponentName>) {
                        SidebarSettings.setApps(resolver, userId, apps)
                    }

                    override fun loadAllApps(onLoaded: (List<SidebarApp>) -> Unit) {
                        val overAllApps = allAppsShown
                        bgExecutor.execute {
                            val all = queryApps(overAllApps).sortedBy { it.label.toString().lowercase() }
                            mainExecutor.execute { onLoaded(all) }
                        }
                    }

                    override fun onClosed() = removePanel()

                    override fun onFullscreenChanged(fullscreen: Boolean) {
                        val v = panelView ?: return
                        val p = panelParams ?: return
                        p.width = if (fullscreen) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
                        // Focusable only with the picker open, so the back gesture closes it
                        p.flags =
                            if (fullscreen) p.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                            else p.flags or LayoutParams.FLAG_NOT_FOCUSABLE
                        runCatching { windowManager.updateViewLayout(v, p) }
                    }
                },
            )
        val params =
            // Only a strip along the left edge, not focusable and without a scrim, so the rest of
            // the screen is untouched while the panel opens and closes (a full-screen focusable
            // window made the whole screen flash). Touches outside close the panel.
            LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.TYPE_NAVIGATION_BAR_PANEL,
                    LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        LayoutParams.FLAG_HARDWARE_ACCELERATED or
                        LayoutParams.FLAG_NOT_FOCUSABLE or
                        LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSLUCENT,
                )
                .apply {
                    gravity = Gravity.TOP or Gravity.START
                    title = "LineageSidebarPanel"
                    layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    setFitInsetsTypes(0)
                }
        runCatching { windowManager.addView(view, params) }
            .onFailure {
                Log.e(TAG, "Unable to add sidebar panel", it)
                return
            }
        panelView = view
        panelParams = params
        handleView?.dimmed = true
        val centerY = (handleParams?.y ?: handleTop()) + handleHeight / 2
        val cached = cachedApps
        if (cached != null) {
            view.show(cached.current(), centerY)
        } else {
            reloadApps { apps -> if (panelView === view) view.show(apps.current(), centerY) }
        }
    }

    /** The apps of the panel with the icons for each place it can be opened over. */
    private class PanelApps(val default: List<SidebarApp>, val overAllApps: List<SidebarApp>)

    private fun PanelApps.current() = if (allAppsShown) overAllApps else default

    private fun useThemedIcons(user: UserHandle, overAllApps: Boolean) =
        if (overAllApps) SidebarSettings.themedAllAppsIcons(resolver, user.identifier)
        else SidebarSettings.themedIcons(resolver, user.identifier)

    /** Loads the panel apps (only those, not every launcher app) into [cachedApps]. */
    private fun reloadApps(onLoaded: ((PanelApps) -> Unit)? = null) {
        val generation = ++cacheGeneration
        val user = userTracker.userHandle
        val components = SidebarSettings.apps(resolver, userId)
        bgExecutor.execute {
            fun load(themed: Boolean) =
                if (themed) {
                    ThemedIcons(user).use { icons ->
                        components.mapNotNull { resolveApp(it, user, icons) }
                    }
                } else {
                    components.mapNotNull { resolveApp(it, user) }
                }
            val themed = useThemedIcons(user, overAllApps = false)
            val themedOverAllApps = useThemedIcons(user, overAllApps = true)
            val default = load(themed)
            val apps =
                PanelApps(
                    default,
                    if (themedOverAllApps == themed) default else load(themedOverAllApps),
                )
            mainExecutor.execute {
                if (generation == cacheGeneration) cachedApps = apps
                onLoaded?.invoke(apps)
            }
        }
    }

    /** Makes the same minimal icons, in the same shape, as the home screen. */
    private inner class ThemedIcons(user: UserHandle) : AutoCloseable {
        // The visible part of the bitmap, without the margin for the shadow, fills the item
        private val size = (ICON_SIZE_DP * density / ICON_VISIBLE_AREA_FACTOR).roundToInt()
        private val margin = ((size - ICON_SIZE_DP * density) / 2).roundToInt()

        private val factory =
            BaseIconFactory(
                context,
                context.resources.configuration.densityDpi,
                size,
                themeController = MonoIconThemeController(shouldForceThemeIcon = true),
            )

        private val shape =
            SidebarSettings.iconShape(resolver, user.identifier)?.let { data ->
                runCatching {
                        val path = PathParser.createPathFromPathData(data)
                        val scale = size / SHAPE_PATH_SIZE
                        path.transform(Matrix().apply { setScale(scale, scale) })
                        GraphicsUtils.generateIconShape(size, path)
                    }
                    .getOrNull()
            }

        fun load(info: LauncherActivityInfo): Drawable {
            val icon =
                factory
                    .createBadgedIconBitmap(info.getIcon(0), IconOptions().setUser(info.user))
                    .newIcon(context, BitmapInfo.FLAG_THEMED, shape)
            return LayerDrawable(arrayOf(icon)).apply {
                setLayerInset(0, -margin, -margin, -margin, -margin)
            }
        }

        override fun close() = factory.close()
    }

    private fun resolveApp(
        component: ComponentName,
        user: UserHandle,
        themedIcons: ThemedIcons? = null,
    ): SidebarApp? =
        runCatching {
                val intent =
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(component)
                launcherApps.resolveActivity(intent, user)?.toSidebarApp(themedIcons)
            }
            .getOrNull()

    private fun LauncherActivityInfo.toSidebarApp(themedIcons: ThemedIcons? = null) =
        SidebarApp(
            componentName,
            label,
            themedIcons?.load(this) ?: getBadgedIcon(0),
            themed = themedIcons != null,
        )

    private fun closePanel(animate: Boolean = true) {
        val view = panelView ?: return
        if (animate) view.close() else removePanel()
    }

    private fun removePanel() {
        panelView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        panelView = null
        panelParams = null
        handleView?.dimmed = false
    }

    private fun queryApps(overAllApps: Boolean): List<SidebarApp> =
        runCatching {
                val user = userTracker.userHandle
                val activities = launcherApps.getActivityList(null, user)
                if (useThemedIcons(user, overAllApps)) {
                    ThemedIcons(user).use { icons ->
                        activities.map { it.toSidebarApp(icons) }
                    }
                } else {
                    activities.map { it.toSidebarApp() }
                }
            }
            .getOrDefault(emptyList())

    /**
     * Keeps at most [maxMiniWindows] mini windows: before opening a new one, the oldest floating
     * windows go back to fullscreen at the bottom of recents (minimized, not closed).
     */
    /** Two mini windows fit side by side in portrait, three in landscape. */
    private fun maxMiniWindows(): Int {
        val screen = screenBounds()
        return if (screen.width() > screen.height()) MAX_MINI_WINDOWS_LANDSCAPE
        else MAX_MINI_WINDOWS_PORTRAIT
    }

    private fun limitMiniWindows(launchingPackage: String) {
        runCatching {
                val freeform =
                    ActivityTaskManager.getInstance()
                        .getTasks(MAX_TASKS_QUERY)
                        .filter {
                            it.isVisible &&
                                it.configuration.windowConfiguration.windowingMode ==
                                    WINDOWING_MODE_FREEFORM
                        }
                // The launched window stays: the oldest of the others make room for it. Its
                // own task may already be open, then it is just brought to front.
                val others = freeform.filter { it.baseActivity?.packageName != launchingPackage }
                // getTasks() is ordered from the most recent task
                val toMinimize = others.drop(maxMiniWindows() - 1)
                if (toMinimize.isEmpty()) return
                // In desktop windowing the older windows are minimized to the taskbar
                val desktop = desktopMode.getOrNull()
                if (desktop != null && desktop.isDisplayInDesktopMode(context.displayId)) {
                    toMinimize.forEach { desktop.minimizeTask(it.taskId) }
                    return
                }
                val wct = WindowContainerTransaction()
                toMinimize.forEach {
                    wct.setWindowingMode(it.token, WINDOWING_MODE_FULLSCREEN)
                    wct.reorder(it.token, /* onTop= */ false)
                }
                WindowOrganizer().applyTransaction(wct)
            }
            .onFailure { Log.w(TAG, "Unable to limit mini windows", it) }
    }

    private fun launchFreeform(component: ComponentName) {
        val intent =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(component)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
        val options = ActivityOptions.makeBasic()
        if (isLargeScreen() && isFreeformSupported()) {
            limitMiniWindows(component.packageName)
            // Opening the first window restores the other windows of the desktop: check again
            // once they are shown
            mainHandler.postDelayed({ limitMiniWindows(component.packageName) }, RELIMIT_DELAY_MS)
            val screen = screenBounds()
            // Portrait-like window in both orientations
            val landscape = screen.width() > screen.height()
            val width = (screen.width() * if (landscape) 0.42f else 0.82f).toInt()
            val height = (screen.height() * if (landscape) 0.75f else 0.55f).toInt()
            val left = screen.left + (screen.width() - width) / 2
            val top = screen.top + (screen.height() - height) / 3
            options.setLaunchWindowingMode(WINDOWING_MODE_FREEFORM)
            options.setLaunchBounds(Rect(left, top, left + width, top + height))
        }
        runCatching {
                context.startActivityAsUser(intent, options.toBundle(), userTracker.userHandle)
            }
            .onFailure { Log.e(TAG, "Unable to launch $component", it) }
    }

    private companion object {
        const val ICON_SIZE_DP = 52
        const val SHAPE_PATH_SIZE = 100f
        private const val MAX_MINI_WINDOWS_PORTRAIT = 2
        private const val MAX_MINI_WINDOWS_LANDSCAPE = 3
        private const val LARGE_SCREEN_MIN_DP = 600
        private const val MAX_TASKS_QUERY = 20
        const val TAG = "SidebarController"
        private const val RELIMIT_DELAY_MS = 1000L
    }
}
