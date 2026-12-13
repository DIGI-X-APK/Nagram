package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The message input bar used by the Velo-AI chat page and the floating
 * popup: a rounded text field with a send button, styled like Telegram's
 * own input bar. While the agent is working the send button becomes Stop.
 */
public class VeloAiInputBar extends LinearLayout {

    public interface Listener {
        void onSend(String text);

        void onStop();
    }

    private final EditText input;
    private final ImageView sendButton;
    private final TextView stopButton;
    private Listener listener;
    private boolean working = false;

    public VeloAiInputBar(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        int pad = AndroidUtilities.dp(8);
        setPadding(pad, pad, pad, pad);
        setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        input = new EditText(context);
        input.setHint("Message Velo-AI...");
        input.setTextSize(16);
        input.setMaxLines(5);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setBackground(null);
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        input.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8),
                AndroidUtilities.dp(12), AndroidUtilities.dp(8));
        GradientDrawable fieldBackground = new GradientDrawable();
        fieldBackground.setColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fieldBackground.setCornerRadius(AndroidUtilities.dp(20));
        input.setBackground(fieldBackground);
        addView(input, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f));

        stopButton = new TextView(context);
        stopButton.setText("Stop");
        stopButton.setTextSize(15);
        stopButton.setTextColor(0xffe53935);
        stopButton.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8),
                AndroidUtilities.dp(4), AndroidUtilities.dp(8));
        stopButton.setVisibility(View.GONE);
        stopButton.setOnClickListener(v -> {
            if (listener != null) {
                listener.onStop();
            }
        });
        addView(stopButton, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        sendButton = new ImageView(context);
        sendButton.setImageResource(R.drawable.msg_send);
        sendButton.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        sendButton.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(10),
                AndroidUtilities.dp(6), AndroidUtilities.dp(10));
        sendButton.setOnClickListener(v -> send());
        addView(sendButton, LayoutHelper.createLinear(
                AndroidUtilities.dp(48), AndroidUtilities.dp(48)));

        input.setOnEditorActionListener((v, actionId, event) -> {
            send();
            return true;
        });
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setWorking(boolean working) {
        this.working = working;
        stopButton.setVisibility(working ? View.VISIBLE : View.GONE);
        sendButton.setVisibility(working ? View.GONE : View.VISIBLE);
    }

    public boolean isWorking() {
        return working;
    }

    public void focusInput() {
        input.requestFocus();
    }

    private void send() {
        if (working) {
            return;
        }
        String text = input.getText().toString().trim();
        if (text.isEmpty() || listener == null) {
            return;
        }
        input.setText("");
        listener.onSend(text);
    }
}
