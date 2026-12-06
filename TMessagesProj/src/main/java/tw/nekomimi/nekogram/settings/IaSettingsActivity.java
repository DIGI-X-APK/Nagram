package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.View;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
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

/** Velo-Config page: account export, per-country counts, Profile Generator entry. */
public class IaSettingsActivity extends UniversalFragment implements ProfileSetupController.Listener {

    private static final int ID_EXPORT = 1;
    private static final int ID_PROFILE_GENERATOR = 2;

    private final ProfileSetupController controller = ProfileSetupController.getInstance();

    @Override
    protected CharSequence getTitle() {
        return "Velo-Config";
    }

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
    public void onProfileSetupChanged() {
        AndroidUtilities.runOnUIThread(() -> {
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        });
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
        items.add(UItem.asHeader("Tools"));
        String generatorValue;
        if (controller.isRunning()) {
            generatorValue = "running " + controller.getFinishedCount() + "/" + controller.getTotal();
        } else {
            generatorValue = controller.pendingAccounts().size() + " to set up";
        }
        items.add(UItem.asButton(ID_PROFILE_GENERATOR, "Profile Generator", generatorValue));
        items.add(UItem.asShadow("Set name, username, bio and profile photo for many accounts at once."));

        items.add(UItem.asHeader("Accounts"));
        items.add(UItem.asButton(ID_EXPORT, "export accounts number"));
        items.add(UItem.asShadow(null));

        List<String> phones = loggedInPhones();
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
        if (item.id == ID_EXPORT) {
            exportNumbers();
        } else if (item.id == ID_PROFILE_GENERATOR) {
            presentFragment(new ProfileGeneratorActivity());
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private void exportNumbers() {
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
}
