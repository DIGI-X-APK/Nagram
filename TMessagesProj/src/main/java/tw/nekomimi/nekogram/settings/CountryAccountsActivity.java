package tw.nekomimi.nekogram.settings;

import android.view.View;

import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import tw.nekomimi.nekogram.utils.CountryUtil;

/** Accounts of one country; tapping an account switches to it. */
public class CountryAccountsActivity extends UniversalFragment {

    private static final int ID_ACCOUNT_BASE = 1000;

    private final String iso;
    private final String title;

    public CountryAccountsActivity(String iso, String title) {
        this.iso = iso;
        this.title = title;
    }

    @Override
    protected CharSequence getTitle() {
        return title;
    }

    private static class Entry {
        int account;
        String phone;
        String name;
    }

    private List<Entry> entries() {
        List<Entry> result = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated()) {
                continue;
            }
            String phone = config.getClientPhone();
            if (phone == null || phone.isEmpty()) {
                continue;
            }
            CountryUtil.Country country = CountryUtil.byPhone(phone);
            String accountIso = country == null ? "?" : country.iso;
            if (!accountIso.equals(iso)) {
                continue;
            }
            Entry entry = new Entry();
            entry.account = a;
            entry.phone = phone;
            TLRPC.User user = config.getCurrentUser();
            if (user != null) {
                String first = user.first_name == null ? "" : user.first_name;
                String last = user.last_name == null ? "" : user.last_name;
                entry.name = (first + " " + last).trim();
                if (entry.name.isEmpty() && user.username != null && !user.username.isEmpty()) {
                    entry.name = "@" + user.username;
                }
            }
            result.add(entry);
        }
        Collections.sort(result, (e1, e2) -> e1.phone.compareTo(e2.phone));
        return result;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        List<Entry> entries = entries();
        items.add(UItem.asHeader(title + " (" + entries.size() + ")"));
        int current = UserConfig.selectedAccount;
        for (Entry entry : entries) {
            String label = "+" + entry.phone;
            if (entry.name != null && !entry.name.isEmpty()) {
                label = entry.name + "  " + label;
            }
            UItem item = UItem.asButton(ID_ACCOUNT_BASE + entry.account, label,
                    entry.account == current ? "current" : "");
            item.object = entry.account;
            items.add(item);
        }
        items.add(UItem.asShadow("Tap an account to switch to it."));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id >= ID_ACCOUNT_BASE && item.object instanceof Integer) {
            int account = (Integer) item.object;
            if (LaunchActivity.instance != null) {
                LaunchActivity.instance.switchToAccount(account, true);
            }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
