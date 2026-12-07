package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    public static final String USED_ISO = "USED";

    public static Set<String> usedPhones() {
        SharedPreferences prefs = ApplicationLoader.applicationContext
                .getSharedPreferences("ia_profile_setup", Context.MODE_PRIVATE);
        return new HashSet<>(prefs.getStringSet("used_phones", new HashSet<>()));
    }

    public static void setUsed(String phone, boolean used) {
        Set<String> set = usedPhones();
        if (used) {
            set.add(phone);
        } else {
            set.remove(phone);
        }
        ApplicationLoader.applicationContext
                .getSharedPreferences("ia_profile_setup", Context.MODE_PRIVATE)
                .edit().putStringSet("used_phones", set).apply();
    }

    private static class Entry {
        int account;
        String phone;
        String name;
        String countryLabel;
        TLRPC.User user;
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
            boolean isUsed = usedPhones().contains(phone);
            if (USED_ISO.equals(iso)) {
                if (!isUsed) {
                    continue;
                }
            } else if (!accountIso.equals(iso) || isUsed) {
                continue;
            }
            Entry entry = new Entry();
            entry.account = a;
            entry.phone = phone;
            entry.countryLabel = country == null ? "Unknown"
                    : country.flag() + " " + country.name;
            TLRPC.User user = config.getCurrentUser();
            entry.user = user;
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
            UItem item;
            if (entry.user != null) {
                item = UItem.asProfileCell(entry.user);
                item.id = ID_ACCOUNT_BASE + entry.account;
                item.subtext = "+" + entry.phone
                        + (entry.account == current ? "  •  current" : "");
                item.object2 = entry;
            } else {
                item = UItem.asButton(ID_ACCOUNT_BASE + entry.account, "+" + entry.phone,
                        entry.account == current ? "current" : "");
                item.object = entry;
            }
            items.add(item);
        }
        items.add(UItem.asShadow("Tap an account to switch to it. Long-press to move it."));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        Object entryObject = item.object instanceof Entry ? item.object : item.object2;
        if (item.id >= ID_ACCOUNT_BASE && entryObject instanceof Entry) {
            int account = ((Entry) entryObject).account;
            if (LaunchActivity.instance != null) {
                LaunchActivity.instance.switchToAccount(account, true);
            }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        Object entryObject = item.object instanceof Entry ? item.object : item.object2;
        if (item.id < ID_ACCOUNT_BASE || !(entryObject instanceof Entry)
                || getParentActivity() == null) {
            return false;
        }
        Entry entry = (Entry) entryObject;
        boolean inUsed = USED_ISO.equals(iso);
        String moveLabel = inUsed
                ? "Move to " + entry.countryLabel
                : "⭐ Move to Used Accounts";
        ItemOptions.makeOptions(this, view)
                .add(R.drawable.msg_copy, "Copy number", () -> {
                    AndroidUtilities.addToClipboard("+" + entry.phone);
                    android.widget.Toast.makeText(ApplicationLoader.applicationContext,
                            "Copied +" + entry.phone, android.widget.Toast.LENGTH_SHORT).show();
                })
                .add(R.drawable.baseline_star_24, moveLabel, () -> {
                    setUsed(entry.phone, !inUsed);
                    if (listView != null && listView.adapter != null) {
                        listView.adapter.update(true);
                    }
                })
                .show();
        return true;
    }
}
