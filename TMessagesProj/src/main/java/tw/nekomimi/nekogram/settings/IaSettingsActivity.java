package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.View;

import androidx.core.content.FileProvider;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tw.nekomimi.nekogram.utils.CountryUtil;

/** IA page: export logged-in account numbers and per-country account counts. */
public class IaSettingsActivity extends UniversalFragment {

    private static final int ID_EXPORT = 1;

    @Override
    protected CharSequence getTitle() {
        return "IA";
    }

    private List<String> loggedInPhones() {
        List<String> phones = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated()) {
                String phone = config.getClientPhone();
                if (phone != null && !phone.isEmpty()) {
                    phones.add(phone);
                }
            }
        }
        Collections.sort(phones);
        return phones;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        List<String> phones = loggedInPhones();
        items.add(UItem.asButton(ID_EXPORT, "export accounts number"));
        items.add(UItem.asShadow(null));
        items.add(UItem.asHeader("Accounts by country (" + phones.size() + ")"));
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, CountryUtil.Country> byKey = new LinkedHashMap<>();
        for (String phone : phones) {
            CountryUtil.Country country = CountryUtil.byPhone(phone);
            String key = country == null ? "?" : country.iso;
            counts.put(key, counts.containsKey(key) ? counts.get(key) + 1 : 1);
            if (country != null) {
                byKey.put(key, country);
            }
        }
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        Collections.sort(entries, (e1, e2) -> e2.getValue().compareTo(e1.getValue()));
        for (Map.Entry<String, Integer> entry : entries) {
            CountryUtil.Country country = byKey.get(entry.getKey());
            String label = country == null ? "Unknown" : country.flag() + " " + country.name + " (+" + country.callingCode + ")";
            items.add(UItem.asButton(0, label, String.valueOf(entry.getValue())));
        }
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id != ID_EXPORT) {
            return;
        }
        try {
            List<String> phones = loggedInPhones();
            StringBuilder sb = new StringBuilder();
            for (String phone : phones) {
                sb.append('+').append(phone).append('\n');
            }
            File dir = ApplicationLoader.getFilesDirFixed("media");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File file = new File(dir, "accounts.txt");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            Context context = getContext();
            Uri uri = FileProvider.getUriForFile(context, ApplicationLoader.getApplicationId() + ".provider", file);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(Intent.createChooser(intent, "export accounts number"));
        } catch (Exception ignored) {
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
