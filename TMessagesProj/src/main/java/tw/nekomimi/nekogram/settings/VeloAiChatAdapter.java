package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.Cells.ChatMessageCell;

import java.util.ArrayList;
import java.util.List;

/**
 * RecyclerView adapter for the Velo-AI conversation. Every row is a real
 * ChatMessageCell, so the chat looks exactly like a normal Telegram bot
 * chat. Shared by the full chat page and the floating popup.
 */
public class VeloAiChatAdapter extends RecyclerView.Adapter<VeloAiChatAdapter.Holder> {

    public static class Holder extends RecyclerView.ViewHolder {
        public final ChatMessageCell cell;

        public Holder(ChatMessageCell cell) {
            super(cell);
            this.cell = cell;
        }
    }

    private final int account;
    private List<VeloAiController.Msg> messages = new ArrayList<>();

    public VeloAiChatAdapter(int account) {
        this.account = account;
    }

    public VeloAiChatAdapter() {
        this(UserConfig.selectedAccount);
    }

    public void setMessages(List<VeloAiController.Msg> messages) {
        this.messages = messages == null ? new ArrayList<>() : new ArrayList<>(messages);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        Context context = parent.getContext();
        ChatMessageCell cell = new ChatMessageCell(context, account);
        cell.setLayoutParams(new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new Holder(cell);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        VeloAiController.Msg msg = messages.get(position);
        MessageObject messageObject = VeloAiMessageFactory.build(account, msg);
        holder.cell.setMessageObject(messageObject, null, false, false, false);
    }

    @Override
    public int getItemCount() {
        return messages.size();
    }
}
