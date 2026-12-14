package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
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
    private static final int ID_SHOW_WORK = 8;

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
        items.add(UItem.asShadow("A small Velo-AI icon floating inside VeloGram only, never over other apps. Drag it to move it; tap it to open a popup chat over the current screen. Sending a message collapses the popup back into the bubble while the agent works. Long-press the bubble while it works to stop the agent."));

        items.add(UItem.asHeader("Agent work"));
        UItem showWork = UItem.asCheck(ID_SHOW_WORK, "Show agent work on screen");
        showWork.checked = VeloAiConfig.isShowAgentWork();
        items.add(showWork);
        items.add(UItem.asShadow("When on, the agent opens chats visibly while it works, so you see what it is doing. When off, it works in the background without changing your screen."));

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
            applyBubble(enabled);
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_SHOW_WORK) {
            VeloAiConfig.setShowAgentWork(!VeloAiConfig.isShowAgentWork());
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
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
        applyBubble(VeloAiConfig.isBubbleEnabled());
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    /**
     * Shows or hides the in-app bubble. Kept with this exact signature
     * because ApplicationLoader calls it at app start; there is no service
     * and no "draw over other apps" permission anymore, the bubble is a
     * view inside LaunchActivity (see VeloAiBubble) and simply re-reads
     * the saved preference. Safe to call before any activity exists.
     */
    public static void applyBubble(boolean enabled) {
        VeloAiConfig.setBubbleEnabled(enabled);
        VeloAiBubble.refreshVisibility();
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
