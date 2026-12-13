package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/** Velo-Ai settings: AI provider (base URL, API key, model) and the floating bubble. */
public class VeloAiSettingsActivity extends UniversalFragment {

    private static final int ID_OPEN_CHAT = 1;
    private static final int ID_BASE_URL = 2;
    private static final int ID_API_KEY = 3;
    private static final int ID_MODEL = 4;
    private static final int ID_BUBBLE = 5;
    private static final int ID_CLEAR = 6;
    private static final int ID_COMPACT = 7;
    private static final int ID_OVERLAY = 8;

    @Override
    protected CharSequence getTitle() {
        return "Velo-Ai settings";
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader("Assistant"));
        items.add(UItem.asButton(ID_OPEN_CHAT, R.drawable.msg_settings, "Open Velo-Ai chat",
                VeloAiController.getInstance().getHistory().size() + " messages"));
        items.add(UItem.asShadow("Chat with Velo-AI. It works in your Telegram accounts: send messages, start bots, search, manage folders and more."));

        items.add(UItem.asHeader("AI provider"));
        items.add(UItem.asButton(ID_BASE_URL, R.drawable.baseline_vpn_key_24, "Base URL",
                VeloAiConfig.getBaseUrl()));
        items.add(UItem.asButton(ID_API_KEY, R.drawable.baseline_vpn_key_24, "API key",
                VeloAiConfig.hasKey() ? "set" : "not set"));
        items.add(UItem.asButton(ID_MODEL, R.drawable.baseline_vpn_key_24, "Model",
                VeloAiConfig.getModel()));
        items.add(UItem.asShadow("OpenAI-compatible API. The key is stored only on this phone, never in the app code."));

        items.add(UItem.asHeader("Floating bubble"));
        UItem bubble = UItem.asCheck(ID_BUBBLE, "Floating bubble");
        bubble.checked = VeloAiConfig.isBubbleEnabled();
        items.add(bubble);
        items.add(UItem.asButton(ID_OVERLAY, R.drawable.msg_settings, "Draw over other apps",
                isOverlayGranted() ? "granted" : "not granted"));
        items.add(UItem.asShadow("A small Velo-AI icon floating over the app. Tap it to chat anywhere; it hides itself while the agent works. Needs \"Draw over other apps\" permission."));

        items.add(UItem.asHeader("Memory"));
        items.add(UItem.asButton(ID_COMPACT, R.drawable.msg_select, "Compact memory",
                VeloAiController.getInstance().getHistory().size() + " messages"));
        items.add(UItem.asButton(ID_CLEAR, R.drawable.msg_delete, "Clear memory", ""));
        items.add(UItem.asShadow("Compact asks the AI to summarise the chat into a short memory note. Clear wipes everything."));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        Context context = getParentActivity();
        if (item.id == ID_OPEN_CHAT) {
            VeloAiDialog.openChat(this);
        } else if (item.id == ID_BASE_URL) {
            askText(context, "Base URL", VeloAiConfig.getBaseUrl(),
                    value -> VeloAiConfig.setBaseUrl(value));
        } else if (item.id == ID_API_KEY) {
            askText(context, "API key", VeloAiConfig.getApiKey(),
                    value -> VeloAiConfig.setApiKey(value));
        } else if (item.id == ID_MODEL) {
            askText(context, "Model", VeloAiConfig.getModel(),
                    value -> VeloAiConfig.setModel(value));
        } else if (item.id == ID_BUBBLE) {
            boolean enabled = !VeloAiConfig.isBubbleEnabled();
            VeloAiConfig.setBubbleEnabled(enabled);
            if (enabled && !isOverlayGranted()) {
                // Never start a service that would kill itself: send the user
                // to the system screen first; onResume starts it on return.
                if (context != null) {
                    Toast.makeText(context, "Allow \"Draw over other apps\" for VeloGram to show the Velo-AI bubble", Toast.LENGTH_LONG).show();
                }
                openOverlaySettings(context);
            } else {
                applyBubble(enabled);
            }
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_OVERLAY) {
            openOverlaySettings(context);
        } else if (item.id == ID_CLEAR) {
            VeloAiController.getInstance().clearHistory();
            VeloAiDialog.clearHistory(UserConfig.selectedAccount);
            Toast.makeText(ApplicationLoader.applicationContext, "Memory cleared", Toast.LENGTH_SHORT).show();
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_COMPACT) {
            String error = VeloAiController.getInstance().compactHistory();
            if (error != null && context != null) {
                Toast.makeText(context, error, Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // Returning from the overlay-permission screen: start the bubble now
        // if the toggle is ON and permission was just granted.
        if (VeloAiConfig.isBubbleEnabled() && isOverlayGranted()) {
            applyBubble(true);
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    /** Whether the app may draw over other apps (needed for the bubble). */
    public static boolean isOverlayGranted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return Settings.canDrawOverlays(ApplicationLoader.applicationContext);
        } catch (Throwable ignored) {
            return ApplicationLoader.canDrawOverlays;
        }
    }

    /** Opens the system "Draw over other apps" screen for this app. */
    public static void openOverlaySettings(Context context) {
        if (context == null) {
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + context.getPackageName()));
            context.startActivity(intent);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Starts or stops the floating bubble service. */
    public static void applyBubble(boolean enabled) {
        Context context = ApplicationLoader.applicationContext;
        try {
            if (enabled) {
                if (!isOverlayGranted()) {
                    // No activity exists to ask from here (e.g. app start):
                    // stay quiet, the settings page explains and asks.
                    FileLog.e("VeloAiSettingsActivity: overlay permission not granted, bubble not started");
                    return;
                }
                ContextCompat.startForegroundService(context,
                        new Intent(context, VeloAiFloatingService.class));
            } else {
                context.stopService(new Intent(context, VeloAiFloatingService.class));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private interface TextSaver {
        void save(String value);
    }

    private void askText(Context context, String title, String current,
                         TextSaver onSave) {
        if (context == null) {
            return;
        }
        EditText input = new EditText(context);
        input.setText(current);
        new android.app.AlertDialog.Builder(context)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("Save", (dialog, which) -> {
                    onSave.save(input.getText().toString());
                    AndroidUtilities.runOnUIThread(() -> {
                        if (listView != null && listView.adapter != null) {
                            listView.adapter.update(true);
                        }
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
