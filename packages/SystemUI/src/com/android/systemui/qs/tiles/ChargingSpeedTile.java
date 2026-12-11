/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.qs.tiles;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemProperties;
import android.service.quicksettings.Tile;
import android.util.Log;
import android.util.SparseArray;
import android.view.LayoutInflater;
import android.widget.CheckedTextView;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import com.android.internal.jank.InteractionJankMonitor;
import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.systemui.animation.DialogCuj;
import com.android.systemui.animation.DialogTransitionAnimator;
import com.android.systemui.animation.Expandable;
import com.android.systemui.animation.TransitionAnimator;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.State;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.res.R;
import com.android.systemui.shade.domain.interactor.ShadeDialogContextInteractor;
import com.android.systemui.statusbar.phone.SystemUIDialog;

import lineageos.health.HealthInterface;
import lineageos.providers.LineageSettings;

import java.text.NumberFormat;

import javax.inject.Inject;

/**
 * Charging speed: slow charging (5V only) at a chosen input current, or fast charging.
 *
 * Dual target: the icon of a large tile, or a tap on a small one, steps to the next choice
 * (1 → 1.5 → 1.7 → 2 A → fast → 1 A); the rest of a large tile, or a long press on a small
 * one, opens a list of all choices. Reads and writes the same state as Settings › Battery
 * (LineageHealth's fast charge mode and persist.sys.slow_charge_ma), which persists across
 * reboots, so both always show the same choice.
 */
public class ChargingSpeedTile extends QSTileImpl<State> {

    public static final String TILE_SPEC = "charging_speed";

    private static final String INTERACTION_JANK_TAG = TILE_SPEC;

    /** vendor.lineage.health.FastChargeMode.NONE */
    private static final int FAST_CHARGE_MODE_NONE = 1;

    private static final String PROP_CURRENT_MA = "persist.sys.slow_charge_ma";
    private static final int DEFAULT_CURRENT_MA = 1500;
    /** Keep in sync with Settings' slow_charging_current_values. */
    private static final int[] CURRENTS_MA = {1000, 1500, 1700, 2000};

    private static final String SETTINGS_PACKAGE = "com.android.settings";
    private static final String SETTINGS_SHOW_CURRENT = "config_show_slow_charging_current";

    private final DialogTransitionAnimator mDialogTransitionAnimator;
    private final ShadeDialogContextInteractor mShadeDialogContextInteractor;

    private HealthInterface mHealthInterface;
    private Boolean mHasCurrentChoice;
    private final SparseArray<Icon> mCurrentIcons = new SparseArray<>();
    private Icon mFastIcon;

    @Inject
    public ChargingSpeedTile(
            QSHost host,
            QsEventLogger uiEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger,
            DialogTransitionAnimator dialogTransitionAnimator,
            ShadeDialogContextInteractor shadeDialogContextInteractor
    ) {
        super(host, uiEventLogger, backgroundLooper, mainHandler, falsingManager, metricsLogger,
                statusBarStateController, activityStarter, qsLogger);
        mDialogTransitionAnimator = dialogTransitionAnimator;
        mShadeDialogContextInteractor = shadeDialogContextInteractor;
    }

    @Override
    public State newTileState() {
        State state = new State();
        state.handlesSecondaryClick = true;
        state.handlesLongClick = true;
        return state;
    }

    @Override
    public boolean isAvailable() {
        HealthInterface health = getHealthInterface();
        return health != null && health.isFastChargeSupported();
    }

    @Override
    protected void handleSetListening(boolean listening) {
        super.handleSetListening(listening);
        if (listening) {
            // Settings may have changed the choice meanwhile.
            refreshState();
        }
    }

    /** Small tile tap, large tile icon: the next choice. */
    @Override
    protected void handleSecondaryClick(@Nullable Expandable expandable) {
        if (!isAvailable()) {
            return;
        }
        apply((currentChoice() + 1) % choiceCount());
        refreshState();
    }

    /** Large tile, small tile long press: the list of choices. */
    @Override
    protected void handleClick(@Nullable Expandable expandable) {
        if (!isAvailable()) {
            return;
        }
        final CharSequence[] labels = new CharSequence[choiceCount()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = choiceLabel(i);
        }
        final int checked = currentChoice();

        // Dialogs shown by the DialogTransitionAnimator must be created and shown on the main
        // thread.
        mUiHandler.post(() -> {
            // The rows are plain views, not setSingleChoiceItems(): SystemUI's dialog layout
            // sits in a NestedScrollView, where the dialog's ListView shows a single row.
            Context context = mShadeDialogContextInteractor.getContext();
            AlertDialog.Builder builder = new AlertDialog.Builder(
                    context, SystemUIDialog.DEFAULT_THEME);
            LinearLayout list = new LinearLayout(builder.getContext());
            list.setOrientation(LinearLayout.VERTICAL);
            AlertDialog dialog = builder
                    .setTitle(R.string.quick_settings_charging_speed_label)
                    .setView(list)
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();
            LayoutInflater inflater = LayoutInflater.from(builder.getContext());
            for (int i = 0; i < labels.length; i++) {
                final int which = i;
                CheckedTextView row = (CheckedTextView) inflater.inflate(
                        com.android.internal.R.layout.select_dialog_singlechoice_material,
                        list, false);
                row.setText(labels[i]);
                row.setChecked(i == checked);
                row.setOnClickListener(v -> {
                    mHandler.post(() -> {
                        apply(which);
                        refreshState();
                    });
                    dialog.dismiss();
                });
                list.addView(row);
            }
            // The same width as the other shade dialogs, not the width of the rows.
            SystemUIDialog.setDialogSize(dialog);
            SystemUIDialog.applyFlags(dialog);
            SystemUIDialog.setShowForAllUsers(dialog, true);
            SystemUIDialog.registerDismissListener(dialog);

            DialogTransitionAnimator.Controller controller = expandable == null ? null
                    : expandable.dialogTransitionController(new DialogCuj(
                            InteractionJankMonitor.CUJ_SHADE_DIALOG_OPEN,
                            INTERACTION_JANK_TAG));
            if (controller == null) {
                dialog.show();
            } else if (TransitionAnimator.Companion.dynamicTargetResolutionEnabled()) {
                mDialogTransitionAnimator.show(
                        dialog, expandable::dialogTransitionController, controller.getCuj());
            } else {
                mDialogTransitionAnimator.show(dialog, controller);
            }
        });
    }

    @Override
    public Intent getLongClickIntent() {
        return new Intent(Intent.ACTION_POWER_USAGE_SUMMARY);
    }

    @Override
    public CharSequence getTileLabel() {
        return mContext.getString(R.string.quick_settings_charging_speed_label);
    }

    @Override
    protected void handleUpdateState(State state, Object arg) {
        state.label = getTileLabel();
        state.handlesSecondaryClick = true;
        state.handlesLongClick = true;
        if (!isAvailable()) {
            state.state = Tile.STATE_UNAVAILABLE;
            state.secondaryLabel = null;
            state.icon = maybeLoadResourceIcon(R.drawable.ic_qs_charging_speed);
            return;
        }
        int choice = currentChoice();
        boolean fast = choice == choiceCount() - 1;
        state.state = fast ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
        state.secondaryLabel = choiceLabel(choice);
        state.stateDescription = state.secondaryLabel;
        state.contentDescription = state.label;
        state.icon = choiceIcon(choice);
    }

    @Override
    public int getMetricsCategory() {
        return MetricsEvent.VIEW_UNKNOWN;
    }

    // Choices: the slow charging currents followed by fast charging, or just slow and fast
    // where the current cannot be chosen.

    private int choiceCount() {
        return hasCurrentChoice() ? CURRENTS_MA.length + 1 : 2;
    }

    private int currentChoice() {
        if (getHealthInterface().getFastChargeMode() != FAST_CHARGE_MODE_NONE) {
            return choiceCount() - 1;
        }
        if (!hasCurrentChoice()) {
            return 0;
        }
        int current = SystemProperties.getInt(PROP_CURRENT_MA, DEFAULT_CURRENT_MA);
        int fallback = 0;
        for (int i = 0; i < CURRENTS_MA.length; i++) {
            if (CURRENTS_MA[i] == current) {
                return i;
            }
            if (CURRENTS_MA[i] == DEFAULT_CURRENT_MA) {
                fallback = i;
            }
        }
        return fallback;
    }

    private void apply(int choice) {
        HealthInterface health = getHealthInterface();
        if (choice == choiceCount() - 1) {
            int fastMode = fastChargeMode();
            if (fastMode != FAST_CHARGE_MODE_NONE) {
                setFastChargeMode(fastMode);
            }
            return;
        }
        if (hasCurrentChoice()) {
            // Set the current before switching to slow charging, so it applies at once.
            SystemProperties.set(PROP_CURRENT_MA, String.valueOf(CURRENTS_MA[choice]));
        }
        if (health.getFastChargeMode() != FAST_CHARGE_MODE_NONE) {
            setFastChargeMode(FAST_CHARGE_MODE_NONE);
        }
    }

    /**
     * Writes the mode LineageHealth applies. Not through HealthInterface.setFastChargeMode():
     * the service writes the setting under SystemUI's binder identity with the package
     * "android", which LineageSettingsProvider rejects for any caller but the system uid.
     */
    private void setFastChargeMode(int mode) {
        LineageSettings.System.putInt(mContext.getContentResolver(),
                LineageSettings.System.FAST_CHARGE_MODE, mode);
    }

    private CharSequence choiceLabel(int choice) {
        if (choice == choiceCount() - 1) {
            return mContext.getString(R.string.quick_settings_charging_speed_fast);
        }
        if (!hasCurrentChoice()) {
            return mContext.getString(R.string.quick_settings_charging_speed_slow_plain);
        }
        return mContext.getString(R.string.quick_settings_charging_speed_slow,
                formatAmps(CURRENTS_MA[choice]));
    }

    private Icon choiceIcon(int choice) {
        if (choice == choiceCount() - 1) {
            if (mFastIcon == null) {
                mFastIcon = maybeLoadResourceIcon(R.drawable.ic_qs_charging_fast);
            }
            return mFastIcon;
        }
        if (!hasCurrentChoice()) {
            return maybeLoadResourceIcon(R.drawable.ic_qs_charging_speed);
        }
        int current = CURRENTS_MA[choice];
        Icon icon = mCurrentIcons.get(current);
        if (icon == null) {
            icon = new DrawableIcon(new BitmapDrawable(mContext.getResources(),
                    drawCurrent(formatAmps(current),
                            mContext.getString(R.string.quick_settings_charging_speed_unit))));
            mCurrentIcons.put(current, icon);
        }
        return icon;
    }

    /** The current in amps as text, e.g. "1.5" ("1,5" in Russian). */
    private static String formatAmps(int milliamps) {
        NumberFormat format = NumberFormat.getNumberInstance();
        format.setMaximumFractionDigits(1);
        return format.format(milliamps / 1000f);
    }

    /** A 24dp tile icon showing the current, e.g. "1.5A", the unit smaller. Tinted by QS. */
    private Bitmap drawCurrent(String number, String unit) {
        float density = mContext.getResources().getDisplayMetrics().density;
        int size = Math.round(24 * density);
        float maxWidth = 22 * density;

        Paint numberPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        numberPaint.setTypeface(Typeface.create(Typeface.DEFAULT, 700, false));
        numberPaint.setColor(0xFFFFFFFF);
        Paint unitPaint = new Paint(numberPaint);
        unitPaint.setTypeface(Typeface.create(Typeface.DEFAULT, 600, false));

        float textSize = 16 * density;
        numberPaint.setTextSize(textSize);
        unitPaint.setTextSize(textSize * 0.62f);
        float width = numberPaint.measureText(number) + unitPaint.measureText(unit);
        if (width > maxWidth) {
            textSize *= maxWidth / width;
            numberPaint.setTextSize(textSize);
            unitPaint.setTextSize(textSize * 0.62f);
            width = numberPaint.measureText(number) + unitPaint.measureText(unit);
        }

        // Center the digits' ink vertically, the whole text horizontally.
        Rect bounds = new Rect();
        numberPaint.getTextBounds(number, 0, number.length(), bounds);
        float baseline = (size - bounds.height()) / 2f - bounds.top;
        float x = (size - width) / 2f;

        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawText(number, x, baseline, numberPaint);
        canvas.drawText(unit, x + numberPaint.measureText(number), baseline, unitPaint);
        return bitmap;
    }

    /** The fastest supported charging mode, NONE if there is no other. */
    private int fastChargeMode() {
        int best = FAST_CHARGE_MODE_NONE;
        for (int mode : getHealthInterface().getSupportedFastChargeModes()) {
            if (mode > best) {
                best = mode;
            }
        }
        return best;
    }

    /** Whether the device lets Settings choose the slow charging current. */
    private boolean hasCurrentChoice() {
        if (mHasCurrentChoice == null) {
            boolean show = false;
            try {
                Resources res = mContext.getPackageManager()
                        .getResourcesForApplication(SETTINGS_PACKAGE);
                int id = res.getIdentifier(SETTINGS_SHOW_CURRENT, "bool", SETTINGS_PACKAGE);
                show = id != 0 && res.getBoolean(id);
            } catch (PackageManager.NameNotFoundException | Resources.NotFoundException e) {
                Log.w(TAG, "Can't tell whether the charging current can be chosen", e);
            }
            mHasCurrentChoice = show;
        }
        return mHasCurrentChoice;
    }

    @Nullable
    private HealthInterface getHealthInterface() {
        if (mHealthInterface == null) {
            try {
                mHealthInterface = HealthInterface.getInstance(mContext);
            } catch (RuntimeException e) {
                // Not supported.
            }
        }
        return mHealthInterface;
    }
}
