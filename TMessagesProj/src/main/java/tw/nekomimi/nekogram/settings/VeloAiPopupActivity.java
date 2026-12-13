package tw.nekomimi.nekogram.settings;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

/**
 * The floating popup chat: the same Velo-AI conversation in a compact
 * window, opened by tapping the floating bubble. When the user sends a
 * message and the agent starts working, the popup closes itself back to
 * the bubble (which shows a pulsing dot); tapping the bubble reopens the
 * popup to watch the progress.
 */
public class VeloAiPopupActivity extends Activity implements VeloAiController.Listener {

    private final VeloAiController controller = VeloAiController.getInstance();

    private RecyclerListView listView;
    private VeloAiChatAdapter adapter;
    private VeloAiInputBar inputBar;
    private TextView statusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        controller.addListener(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = new GradientDrawable();
        background.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        background.setCornerRadius(AndroidUtilities.dp(18));
        root.setBackground(background);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(10),
                AndroidUtilities.dp(8), AndroidUtilities.dp(10));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_velo_ai);
        header.addView(icon, LayoutHelper.createLinear(
                AndroidUtilities.dp(32), AndroidUtilities.dp(32)));

        TextView title = new TextView(this);
        title.setText("Velo-AI");
        title.setTextSize(17);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        title.setPadding(AndroidUtilities.dp(10), 0, 0, 0);
        header.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f));

        ImageView close = new ImageView(this);
        close.setImageResource(R.drawable.msg_delete);
        close.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        close.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(10),
                AndroidUtilities.dp(10), AndroidUtilities.dp(10));
        close.setOnClickListener(v -> finish());
        header.addView(close, LayoutHelper.createLinear(
                AndroidUtilities.dp(44), AndroidUtilities.dp(44)));
        root.addView(header, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        statusView.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(16), AndroidUtilities.dp(4));
        statusView.setVisibility(View.GONE);
        root.addView(statusView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        listView = new RecyclerListView(this);
        listView.setLayoutManager(new LinearLayoutManager(this));
        adapter = new VeloAiChatAdapter();
        adapter.setMessages(controller.getHistory());
        listView.setAdapter(adapter);
        root.addView(listView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 0, 1.0f));

        inputBar = new VeloAiInputBar(this);
        inputBar.setListener(new VeloAiInputBar.Listener() {
            @Override
            public void onSend(String text) {
                String error = controller.sendUserMessage(text);
                if (error != null) {
                    Toast.makeText(VeloAiPopupActivity.this, error, Toast.LENGTH_LONG).show();
                    return;
                }
                // The agent started working: collapse back to the bubble so
                // it is out of the way; the bubble shows the working state.
                finish();
            }

            @Override
            public void onStop() {
                controller.stop();
            }
        });
        root.addView(inputBar, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        setContentView(root);
        Window window = getWindow();
        WindowManager.LayoutParams params = window.getAttributes();
        params.width = (int) (AndroidUtilities.displaySize.x * 0.92);
        params.height = (int) (AndroidUtilities.displaySize.y * 0.72);
        params.gravity = Gravity.CENTER;
        window.setAttributes(params);
        updateStatus();
        scrollToBottom();
    }

    @Override
    protected void onDestroy() {
        controller.removeListener(this);
        super.onDestroy();
    }

    @Override
    public void onVeloAiChanged() {
        AndroidUtilities.runOnUIThread(() -> {
            if (adapter != null) {
                adapter.setMessages(controller.getHistory());
                scrollToBottom();
            }
            updateStatus();
        });
    }

    private void updateStatus() {
        if (statusView == null || inputBar == null) {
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
    }

    private void scrollToBottom() {
        if (listView != null && adapter != null && adapter.getItemCount() > 0) {
            listView.scrollToPosition(adapter.getItemCount() - 1);
        }
    }
}
