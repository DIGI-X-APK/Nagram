package tw.nekomimi.nekogram.settings;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/**
 * [VELO-AI] Internal floating bubble + popup chat.
 *
 * The bubble is a plain view inside LaunchActivity's own content frame
 * (LaunchActivity.frameLayout, a sibling above the fragment container), so
 * it is visible on every in-app screen (chat list, chats, settings), it
 * survives fragment navigation untouched, and it can never appear over
 * other apps: there is no SYSTEM_ALERT_WINDOW overlay and no foreground
 * service anymore.
 *
 * Tapping the bubble opens a compact popup window over the current screen.
 * The popup hosts the REAL Velo-AI ChatActivity fragment inside its own
 * INavigationLayout (the same pattern as OverlayActionBarLayoutDialog and
 * BubbleActivity: newLayout(activity, false) + setInBubbleMode(true) +
 * setRemoveActionBarExtraHeight(true)), so message bubbles, the input bar,
 * markdown rendering and the send intercept are exactly Telegram's own and
 * the popup and the full chat page read/write the same local dialog.
 *
 * Sending a message in the popup starts the agent; the popup then collapses
 * back into the bubble (working dot pulsing) so it is out of the way.
 * Tapping the bubble again reopens the popup with the progress/reply.
 */
public class VeloAiBubble implements VeloAiController.Listener,
        NotificationCenter.NotificationCenterDelegate {

    // Lazily created on first attach, so the app-start applyBubble() call
    // from ApplicationLoader does not load the agent history on its thread.
    private static VeloAiBubble instance;

    private static VeloAiBubble getInstance() {
        if (instance == null) {
            instance = new VeloAiBubble();
        }
        return instance;
    }

    private static final int BUBBLE_SIZE_DP = 56;
    private static final int EDGE_MARGIN_DP = 8;

    private WeakReference<LaunchActivity> activityRef;
    private WeakReference<FrameLayout> bubbleRef;
    private WeakReference<View> dotRef;
    private WeakReference<FrameLayout> parentRef;
    private PopupDialog popup;

    private ObjectAnimator pulseAnimator;
    private boolean dragging;
    private boolean wasWorking;
    private int lastQueuedCount;
    private boolean replyReady;
    private Runnable pendingCollapse;

    private VeloAiBubble() {
        VeloAiController.getInstance().addListener(this);
        wasWorking = VeloAiController.getInstance().isWorking();
        try {
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.passcodeDismissed);
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didSetPasscode);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle entry points called from LaunchActivity
    // ------------------------------------------------------------------

    /** Attaches the bubble to this activity's content frame. Idempotent. */
    public static void attach(LaunchActivity activity) {
        getInstance().attachInternal(activity);
    }

    public static void onActivityResume(LaunchActivity activity) {
        getInstance().attachInternal(activity);
        getInstance().refresh();
    }

    public static void onActivityPause(LaunchActivity activity) {
        // Nothing to hide: the bubble lives in the activity window, so it is
        // automatically invisible whenever VeloGram is not in the foreground.
        // The popup dialog is left as-is and is still there on return.
    }

    public static void onConfigurationChanged(LaunchActivity activity) {
        // The parent layout-change listener re-clamps the bubble to its edge
        // and saved height fraction; the popup card resizes the same way.
        getInstance().refresh();
    }

    /** Removes the bubble and dismisses the popup for a dying activity. */
    public static void detach(LaunchActivity activity) {
        if (instance != null) {
            instance.detachInternal(activity);
        }
    }

    /**
     * Re-applies the saved on/off preference. Called from the settings
     * toggle and once at app start (ApplicationLoader); with no activity
     * attached yet it is a no-op and attach() picks the preference up.
     */
    public static void refreshVisibility() {
        if (instance != null) {
            AndroidUtilities.runOnUIThread(instance::refresh);
        }
    }

    /** Opens the popup (used by the legacy "velo_ai_open" intent extra). */
    public static void openPopup(LaunchActivity activity) {
        getInstance().attachInternal(activity);
        getInstance().openPopupInternal();
    }

    /**
     * Dismisses the popup chat if it is showing (velo24). Agent navigation
     * calls this before presenting a chat, since navigation behind the
     * popup would be invisible. Safe from any thread; on the UI thread it
     * dismisses synchronously.
     */
    public static void dismissPopup() {
        if (instance == null) {
            return;
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            instance.dismissPopupInternal();
        } else {
            AndroidUtilities.runOnUIThread(instance::dismissPopupInternal);
        }
    }

    private void dismissPopupInternal() {
        cancelPendingCollapse();
        if (popup != null && popup.isShowing()) {
            popup.dismiss();
        }
    }

    // ------------------------------------------------------------------
    // Bubble view
    // ------------------------------------------------------------------

    private void attachInternal(LaunchActivity activity) {
        if (activity == null || activity.frameLayout == null) {
            return;
        }
        LaunchActivity current = activityRef != null ? activityRef.get() : null;
        FrameLayout bubble = bubbleRef != null ? bubbleRef.get() : null;
        if (current == activity && bubble != null) {
            if (bubble.getParent() != activity.frameLayout) {
                AndroidUtilities.removeFromParent(bubble);
                activity.frameLayout.addView(bubble,
                        LayoutHelper.createFrame(BUBBLE_SIZE_DP, BUBBLE_SIZE_DP,
                                Gravity.TOP | Gravity.START));
                bubble.post(() -> positionBubble(false));
            }
            bubble.bringToFront();
            refresh();
            return;
        }
        if (current != null && current != activity) {
            detachInternal(current);
        }
        activityRef = new WeakReference<>(activity);
        parentRef = new WeakReference<>(activity.frameLayout);

        int size = AndroidUtilities.dp(BUBBLE_SIZE_DP);
        FrameLayout root = new FrameLayout(activity);
        root.setContentDescription("Velo-AI");
        root.setElevation(AndroidUtilities.dp(6));
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_velo_ai);
        root.addView(icon, new FrameLayout.LayoutParams(size, size));

        View dot = new View(activity);
        int dotSize = AndroidUtilities.dp(12);
        GradientDrawable dotBackground = new GradientDrawable();
        dotBackground.setShape(GradientDrawable.OVAL);
        dotBackground.setColor(0xff7dd3fc);
        dotBackground.setStroke(AndroidUtilities.dp(2), 0xffffffff);
        dot.setBackground(dotBackground);
        FrameLayout.LayoutParams dotParams = new FrameLayout.LayoutParams(dotSize, dotSize);
        dotParams.gravity = Gravity.BOTTOM | Gravity.END;
        root.addView(dot, dotParams);
        dot.setVisibility(View.GONE);

        root.setOnTouchListener(new BubbleTouchListener());
        activity.frameLayout.addView(root,
                LayoutHelper.createFrame(BUBBLE_SIZE_DP, BUBBLE_SIZE_DP, Gravity.TOP | Gravity.START));
        bubbleRef = new WeakReference<>(root);
        dotRef = new WeakReference<>(dot);

        // Keep the bubble glued to its edge at its saved height fraction
        // across rotation, multi-window and keyboard resizes of the frame.
        activity.frameLayout.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (!dragging && (right - left != oldRight - oldLeft
                            || bottom - top != oldBottom - oldTop)) {
                        positionBubble(false);
                    }
                });
        root.post(() -> positionBubble(false));
        refresh();
    }

    private void detachInternal(LaunchActivity activity) {
        if (popup != null) {
            try {
                popup.dismiss();
            } catch (Throwable ignored) {
            }
            popup = null;
        }
        cancelPendingCollapse();
        stopPulse();
        FrameLayout bubble = bubbleRef != null ? bubbleRef.get() : null;
        if (bubble != null) {
            AndroidUtilities.removeFromParent(bubble);
        }
        LaunchActivity current = activityRef != null ? activityRef.get() : null;
        if (current == activity) {
            activityRef = null;
            bubbleRef = null;
            dotRef = null;
            parentRef = null;
        }
    }

    private void refresh() {
        FrameLayout bubble = bubbleRef != null ? bubbleRef.get() : null;
        LaunchActivity activity = activityRef != null ? activityRef.get() : null;
        if (bubble == null || activity == null) {
            return;
        }
        boolean locked = SharedConfig.appLocked
                && SharedConfig.passcodeHash != null && SharedConfig.passcodeHash.length() > 0;
        boolean activated = false;
        try {
            activated = UserConfig.getInstance(UserConfig.selectedAccount).isClientActivated();
        } catch (Throwable ignored) {
        }
        boolean visible = VeloAiConfig.isVeloAiEnabled()
                && VeloAiConfig.isBubbleEnabled() && activated && !locked
                && !activity.isFinishing();
        bubble.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) {
            bubble.bringToFront();
            positionBubble(false);
        }
        updateDot();
    }

    /** Places the bubble on its saved edge at its saved height fraction. */
    private void positionBubble(boolean animate) {
        FrameLayout bubble = bubbleRef != null ? bubbleRef.get() : null;
        FrameLayout parent = parentRef != null ? parentRef.get() : null;
        if (bubble == null || parent == null || dragging) {
            return;
        }
        int parentWidth = parent.getWidth();
        int parentHeight = parent.getHeight();
        if (parentWidth <= 0 || parentHeight <= 0) {
            return;
        }
        int size = AndroidUtilities.dp(BUBBLE_SIZE_DP);
        int margin = AndroidUtilities.dp(EDGE_MARGIN_DP);
        float x = VeloAiConfig.isBubbleOnRightEdge()
                ? parentWidth - size - margin
                : margin;
        float fraction = VeloAiConfig.getBubbleYFraction();
        float y = fraction * Math.max(0, parentHeight - size);
        y = Math.max(margin, Math.min(y, Math.max(margin, parentHeight - size - margin)));
        if (animate) {
            bubble.animate().x(x).y(y).setDuration(180).start();
        } else {
            bubble.animate().cancel();
            bubble.setX(x);
            bubble.setY(y);
        }
    }

    private class BubbleTouchListener implements View.OnTouchListener {
        private float downRawX;
        private float downRawY;
        private float startX;
        private float startY;
        private boolean moved;
        private boolean longPressFired;
        private Runnable longPressRunnable;

        private void cancelLongPress() {
            if (longPressRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(longPressRunnable);
                longPressRunnable = null;
            }
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            FrameLayout parent = parentRef != null ? parentRef.get() : null;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().cancel();
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = v.getX();
                    startY = v.getY();
                    moved = false;
                    longPressFired = false;
                    dragging = true;
                    // velo24: long-press (~450ms) while the agent works =
                    // real stop. Only armed while working, so a normal
                    // long-press otherwise does nothing.
                    cancelLongPress();
                    if (VeloAiController.getInstance().isWorking()) {
                        longPressRunnable = () -> {
                            longPressRunnable = null;
                            if (!moved && VeloAiController.getInstance().isWorking()) {
                                longPressFired = true;
                                v.performHapticFeedback(
                                        HapticFeedbackConstants.LONG_PRESS);
                                VeloAiController.getInstance().stop();
                                Toast.makeText(ApplicationLoader.applicationContext,
                                        "⏹ در حال توقف…", Toast.LENGTH_SHORT).show();
                            }
                        };
                        AndroidUtilities.runOnUIThread(longPressRunnable, 450);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (Math.abs(dx) + Math.abs(dy) > AndroidUtilities.dp(8)) {
                        moved = true;
                        cancelLongPress();
                    }
                    if (moved && parent != null) {
                        int size = AndroidUtilities.dp(BUBBLE_SIZE_DP);
                        float x = startX + dx;
                        float y = startY + dy;
                        x = Math.max(0, Math.min(x, Math.max(0, parent.getWidth() - size)));
                        y = Math.max(0, Math.min(y, Math.max(0, parent.getHeight() - size)));
                        v.setX(x);
                        v.setY(y);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    cancelLongPress();
                    if (longPressFired) {
                        // The long-press already stopped the agent; do not
                        // also open the popup on release.
                        longPressFired = false;
                        positionBubble(true);
                    } else if (!moved && event.getActionMasked() == MotionEvent.ACTION_UP) {
                        openPopupInternal();
                    } else if (parent != null && parent.getWidth() > 0) {
                        int size = AndroidUtilities.dp(BUBBLE_SIZE_DP);
                        boolean right = v.getX() + size / 2f >= parent.getWidth() / 2f;
                        VeloAiConfig.setBubbleOnRightEdge(right);
                        int available = Math.max(1, parent.getHeight() - size);
                        VeloAiConfig.setBubbleYFraction(v.getY() / available);
                        positionBubble(true);
                    }
                    return true;
                default:
                    return false;
            }
        }
    }

    // ------------------------------------------------------------------
    // Working / reply indicator
    // ------------------------------------------------------------------

    private void updateDot() {
        View dot = dotRef != null ? dotRef.get() : null;
        if (dot == null) {
            return;
        }
        boolean working = VeloAiController.getInstance().isWorking();
        if (working) {
            dot.setVisibility(View.VISIBLE);
            if (pulseAnimator == null) {
                pulseAnimator = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f, 1f);
                pulseAnimator.setDuration(1200);
                pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
                pulseAnimator.start();
            }
        } else {
            stopPulse();
            dot.setAlpha(1f);
            // Solid dot: a reply arrived while the popup was collapsed.
            dot.setVisibility(replyReady ? View.VISIBLE : View.GONE);
        }
    }

    private void stopPulse() {
        if (pulseAnimator != null) {
            pulseAnimator.cancel();
            pulseAnimator = null;
        }
    }

    @Override
    public void onVeloAiChanged() {
        AndroidUtilities.runOnUIThread(() -> {
            boolean working = VeloAiController.getInstance().isWorking();
            boolean popupOpen = popup != null && popup.isShowing();
            int queued = VeloAiController.getInstance().getQueuedCount();
            boolean queuedGrew = queued > lastQueuedCount;
            lastQueuedCount = queued;
            if (working && popupOpen && queuedGrew
                    && !VeloAiController.getInstance().isCompacting()) {
                // A follow-up message was queued from the popup while the
                // agent was already working: collapse the same way.
                cancelPendingCollapse();
                pendingCollapse = () -> {
                    pendingCollapse = null;
                    if (popup != null && popup.isShowing()
                            && VeloAiController.getInstance().isWorking()) {
                        popup.dismissAnimated();
                    }
                };
                AndroidUtilities.runOnUIThread(pendingCollapse, 400);
            }
            if (working && !wasWorking && popupOpen
                    && !VeloAiController.getInstance().isCompacting()) {
                // A message was just sent from the popup (the only way the
                // agent starts while the popup is open, apart from compact,
                // which is excluded above): collapse back into the bubble.
                // Small delay so the sent message bubble is seen first, and
                // so we never dismiss from inside the send call stack.
                cancelPendingCollapse();
                pendingCollapse = () -> {
                    pendingCollapse = null;
                    if (popup != null && popup.isShowing()
                            && VeloAiController.getInstance().isWorking()) {
                        popup.dismissAnimated();
                    }
                };
                AndroidUtilities.runOnUIThread(pendingCollapse, 400);
            }
            if (!working && wasWorking && !popupOpen && !isInVeloAiChat()) {
                replyReady = true;
            }
            wasWorking = working;
            updateDot();
        });
    }

    private void cancelPendingCollapse() {
        if (pendingCollapse != null) {
            AndroidUtilities.cancelRunOnUIThread(pendingCollapse);
            pendingCollapse = null;
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.passcodeDismissed || id == NotificationCenter.didSetPasscode) {
            AndroidUtilities.runOnUIThread(this::refresh);
        }
    }

    // ------------------------------------------------------------------
    // Popup
    // ------------------------------------------------------------------

    private boolean isInVeloAiChat() {
        BaseFragment top = LaunchActivity.getLastFragmentIncludeMainTabs();
        return top instanceof ChatActivity
                && VeloAiDialog.isVeloAiDialog(((ChatActivity) top).getDialogId());
    }

    private void openPopupInternal() {
        LaunchActivity activity = activityRef != null ? activityRef.get() : null;
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (popup != null && popup.isShowing()) {
            return;
        }
        // Already in the full Velo-AI chat: a second ChatActivity for the
        // same dialog would fight the first one, and the user is already
        // looking at the conversation.
        if (isInVeloAiChat()) {
            return;
        }
        try {
            // Remember which chat the user is in ("this chat") BEFORE the
            // popup covers it. (The old bubble-tap screenshot write was
            // removed: nothing ever read the pending screenshot back —
            // screenshot tools always capture fresh — so capturing and
            // hiding the bubble for it was wasted work on every tap.)
            VeloAiController.getInstance().captureCurrentChat();

            replyReady = false;
            updateDot();
            popup = new PopupDialog(activity, () -> {
                popup = null;
                cancelPendingCollapse();
                refresh();
            });
            if (popup.openChat(UserConfig.selectedAccount)) {
                popup.show();
            } else {
                popup = null;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            popup = null;
        }
    }

    /**
     * Compact popup window hosting the real Velo-AI ChatActivity.
     * Follows OverlayActionBarLayoutDialog (Dialog + own INavigationLayout)
     * and BubbleActivity (bubble mode, no action-bar extra height), sized
     * as a card over the current screen instead of full-screen.
     */
    private static class PopupDialog extends Dialog
            implements INavigationLayout.INavigationLayoutDelegate {

        private final INavigationLayout layout;
        private final FrameLayout root;
        private final FrameLayout card;
        private final Runnable onDismissed;
        private boolean cleanedUp;
        private boolean dismissAnimating;

        PopupDialog(LaunchActivity activity, Runnable onDismissed) {
            super(activity, R.style.TransparentDialog);
            this.onDismissed = onDismissed;

            layout = INavigationLayout.newLayout(activity, false);
            layout.setInBubbleMode(true);
            layout.setRemoveActionBarExtraHeight(true);
            layout.setFragmentStack(new ArrayList<>());
            layout.setDelegate(this);

            root = new FrameLayout(activity);
            root.setBackgroundColor(0x66000000);
            root.setClickable(true);
            root.setOnClickListener(v -> dismiss());

            card = new FrameLayout(activity);
            GradientDrawable cardBackground = new GradientDrawable();
            cardBackground.setShape(GradientDrawable.RECTANGLE);
            cardBackground.setCornerRadius(AndroidUtilities.dp(18));
            cardBackground.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            card.setBackground(cardBackground);
            card.setElevation(AndroidUtilities.dp(12));
            card.setClipToOutline(true);
            card.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                            AndroidUtilities.dp(18));
                }
            });
            card.setClickable(true);
            card.addView(layout.getView(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(card, cardParams(root.getWidth(), root.getHeight()));
            root.addOnLayoutChangeListener(
                    (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                        FrameLayout.LayoutParams params = cardParams(right - left, bottom - top);
                        FrameLayout.LayoutParams current =
                                (FrameLayout.LayoutParams) card.getLayoutParams();
                        if (current.width != params.width || current.height != params.height
                                || current.topMargin != params.topMargin
                                || current.bottomMargin != params.bottomMargin
                                || current.leftMargin != params.leftMargin
                                || current.rightMargin != params.rightMargin) {
                            card.setLayoutParams(params);
                        }
                    });

            setContentView(root);
            setCanceledOnTouchOutside(true);
        }

        /** Card size: near full width on phones, capped on tablets; top
         *  margin leaves the current screen visible above the popup and
         *  the card shrinks above the keyboard when it opens. */
        private FrameLayout.LayoutParams cardParams(int rootWidth, int rootHeight) {
            int width = rootWidth > 0
                    ? Math.min(rootWidth - AndroidUtilities.dp(24), AndroidUtilities.dp(430))
                    : ViewGroup.LayoutParams.MATCH_PARENT;
            int topMargin = rootHeight > 0
                    ? Math.max(AndroidUtilities.dp(56), (int) (rootHeight * 0.16f))
                    : AndroidUtilities.dp(96);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    width, ViewGroup.LayoutParams.MATCH_PARENT);
            params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            params.topMargin = topMargin;
            params.bottomMargin = AndroidUtilities.dp(12);
            params.leftMargin = AndroidUtilities.dp(12);
            params.rightMargin = AndroidUtilities.dp(12);
            return params;
        }

        boolean openChat(int account) {
            VeloAiDialog.maybeMigrateSharedHistory(account);
            VeloAiDialog.ensureVeloAiUser(account);
            Bundle args = new Bundle();
            args.putLong("user_id", VeloAiDialog.VELO_AI_USER_ID);
            ChatActivity fragment = new ChatActivity(args);
            fragment.setInBubbleMode(true);
            fragment.setCurrentAccount(account);
            return layout.presentFragment(
                    new INavigationLayout.NavigationParams(fragment).setNoAnimation(true));
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Window window = getWindow();
            if (window == null) {
                return;
            }
            window.setWindowAnimations(R.style.DialogNoAnimation);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = ViewGroup.LayoutParams.MATCH_PARENT;
            params.height = ViewGroup.LayoutParams.MATCH_PARENT;
            params.gravity = Gravity.TOP | Gravity.LEFT;
            params.dimAmount = 0;
            params.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
            window.setAttributes(params);
            layout.setWindow(window);
        }

        @Override
        protected void onStart() {
            super.onStart();
            card.setAlpha(0f);
            card.setTranslationY(AndroidUtilities.dp(24));
            card.animate().alpha(1f).translationY(0f).setDuration(180).start();
        }

        /** Collapse animation used after sending a message. */
        void dismissAnimated() {
            if (dismissAnimating || !isShowing()) {
                return;
            }
            dismissAnimating = true;
            card.animate().alpha(0f).translationY(AndroidUtilities.dp(24))
                    .scaleX(0.96f).scaleY(0.96f).setDuration(160)
                    .withEndAction(this::dismiss)
                    .start();
        }

        @Override
        public void onBackPressed() {
            // The layout asks the top fragment first (menus, emoji panel,
            // search, sheets close before the fragment does); closing the
            // last fragment reaches needCloseLastFragment, which dismisses
            // this popup.
            if (layout.getFragmentStack().isEmpty()) {
                dismiss();
            } else {
                layout.onBackPressed();
            }
        }

        @Override
        public void dismiss() {
            if (!cleanedUp) {
                cleanedUp = true;
                try {
                    // Same teardown as BaseFragment.showAsSheet's dismiss:
                    // pause + destroy every hosted fragment.
                    layout.onPause();
                    layout.removeAllFragments();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            super.dismiss();
            if (onDismissed != null) {
                onDismissed.run();
            }
        }

        // INavigationLayoutDelegate: fragments pushed from inside the popup
        // (e.g. Velo-AI settings from the chat header) stay in the popup;
        // closing the last one closes the popup instead.
        @Override
        public boolean needPresentFragment(INavigationLayout layout,
                                           INavigationLayout.NavigationParams params) {
            return true;
        }

        @Override
        public boolean needAddFragmentToStack(BaseFragment fragment, INavigationLayout layout) {
            return true;
        }

        @Override
        public boolean needCloseLastFragment(INavigationLayout layout) {
            if (layout.getFragmentStack().size() <= 1) {
                dismiss();
                return false;
            }
            return true;
        }
    }
}
