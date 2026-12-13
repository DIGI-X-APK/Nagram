package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

/**
 * The Velo-AI chat page. It looks like a normal Telegram bot chat: the same
 * message bubbles (ChatMessageCell), the chat wallpaper background, and an
 * input bar at the bottom. The conversation lives in {@link VeloAiController},
 * so leaving the page and coming back keeps everything.
 */
public class VeloAiChatActivity extends BaseFragment implements VeloAiController.Listener {

    private static final int MENU_SETTINGS = 1;
    private static final int MENU_CLEAR = 2;
    private static final int MENU_COMPACT = 3;

    private final VeloAiController controller = VeloAiController.getInstance();

    private RecyclerListView listView;
    private VeloAiChatAdapter adapter;
    private VeloAiInputBar inputBar;
    private TextView statusView;
    private TextView keyHintView;

    @Override
    public boolean onFragmentCreate() {
        controller.addListener(this);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        controller.removeListener(this);
        super.onFragmentDestroy();
    }

    @Override
    public void onVeloAiChanged() {
        AndroidUtilities.runOnUIThread(() -> {
            if (adapter != null) {
                adapter.setMessages(controller.getHistory());
                scrollToBottom(false);
            }
            updateStatus();
        });
    }

    @Override
    protected View createView(Context context) {
        actionBar.setTitle("Velo-AI");
        actionBar.setSubtitle("assistant");
        actionBar.createMenu().addItem(MENU_COMPACT, R.drawable.msg_select);
        actionBar.createMenu().addItem(MENU_CLEAR, R.drawable.msg_delete);
        actionBar.createMenu().addItem(MENU_SETTINGS, R.drawable.msg_settings);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == MENU_SETTINGS) {
                    presentFragment(new VeloAiSettingsActivity());
                } else if (id == MENU_CLEAR) {
                    controller.clearHistory();
                    Toast.makeText(context, "Memory cleared", Toast.LENGTH_SHORT).show();
                } else if (id == MENU_COMPACT) {
                    String error = controller.compactHistory();
                    if (error != null) {
                        Toast.makeText(context, error, Toast.LENGTH_LONG).show();
                    }
                }
            }
        });

        android.widget.LinearLayout root = new android.widget.LinearLayout(context);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundDrawable(Theme.getCachedWallpaper());

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context));
        listView.setVerticalScrollBarEnabled(true);
        adapter = new VeloAiChatAdapter(currentAccount);
        adapter.setMessages(controller.getHistory());
        listView.setAdapter(adapter);
        root.addView(listView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 0, 1.0f));
        statusView = new TextView(context);
        statusView.setTextSize(13);
        statusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        statusView.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(2),
                AndroidUtilities.dp(16), AndroidUtilities.dp(2));
        statusView.setVisibility(View.GONE);

        keyHintView = new TextView(context);
        keyHintView.setTextSize(14);
        keyHintView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
        keyHintView.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(6),
                AndroidUtilities.dp(16), AndroidUtilities.dp(6));
        keyHintView.setText("Set your AI API key in Velo-Ai settings first, then chat.");
        keyHintView.setOnClickListener(v -> presentFragment(new VeloAiSettingsActivity()));

        inputBar = new VeloAiInputBar(context);
        inputBar.setListener(new VeloAiInputBar.Listener() {
            @Override
            public void onSend(String text) {
                String error = controller.sendUserMessage(text);
                if (error != null) {
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show();
                }
            }

            @Override
            public void onStop() {
                controller.stop();
            }
        });

        android.widget.LinearLayout bottomColumn = new android.widget.LinearLayout(context);
        bottomColumn.setOrientation(android.widget.LinearLayout.VERTICAL);
        bottomColumn.addView(statusView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        bottomColumn.addView(keyHintView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        bottomColumn.addView(inputBar, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        root.addView(bottomColumn, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        updateStatus();
        scrollToBottom(true);
        return root;
    }

    private void updateStatus() {
        if (statusView == null || keyHintView == null || inputBar == null) {
            return;
        }
        boolean working = controller.isWorking();
        inputBar.setWorking(working);
        if (working) {
            String status = controller.getStatus();
            statusView.setText(status == null || status.isEmpty() ? "Working..." : status);
            statusView.setVisibility(View.VISIBLE);
        } else {
            statusView.setVisibility(View.GONE);
        }
        keyHintView.setVisibility(VeloAiConfig.hasKey() ? View.GONE : View.VISIBLE);
        if (actionBar != null) {
            actionBar.setSubtitle(working ? "working..." : "assistant");
        }
    }

    private void scrollToBottom(boolean immediate) {
        if (listView == null || adapter == null || adapter.getItemCount() == 0) {
            return;
        }
        if (immediate) {
            listView.scrollToPosition(adapter.getItemCount() - 1);
        } else {
            listView.smoothScrollToPosition(adapter.getItemCount() - 1);
        }
    }
}
