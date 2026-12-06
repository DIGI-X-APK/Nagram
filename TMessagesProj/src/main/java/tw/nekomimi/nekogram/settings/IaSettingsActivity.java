package tw.nekomimi.nekogram.settings;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.utils.PhotoUtilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import tw.nekomimi.nekogram.utils.CountryUtil;

/** IA page: export numbers, per-country counts, one-click profile setup. */
public class IaSettingsActivity extends UniversalFragment {

    private static final int ID_EXPORT = 1;
    private static final int ID_IMPORT_ZIP = 2;
    private static final int ID_SELECT_ALL = 3;
    private static final int ID_APPLY = 4;
    private static final int ID_API_KEY = 5;
    private static final int ID_ACCOUNT_BASE = 1000;
    private static final int REQ_PICK_ZIP = 41;

    private static final String API_BASE = "https://api.sabz.loc.cc:9090/v1";
    private static final String API_MODEL = "velo/river/deepseek-ai/DeepSeek-V4.1-Flash-1017";

    private final Set<Integer> selected = new HashSet<>();
    private String status = "";
    private boolean busy = false;

    @Override
    protected CharSequence getTitle() {
        return "IA";
    }

    private SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("ia_profile_setup", Context.MODE_PRIVATE);
    }

    private Set<String> donePhones() {
        return new HashSet<>(prefs().getStringSet("done_phones", new HashSet<>()));
    }

    private File photosDir() {
        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), "ia_profile_photos");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private List<File> photoFiles() {
        List<File> files = new ArrayList<>();
        File[] list = photosDir().listFiles();
        if (list != null) {
            for (File f : list) {
                if (f.isFile() && f.length() > 0) {
                    files.add(f);
                }
            }
        }
        Collections.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
        return files;
    }

    private List<Integer> pendingAccounts() {
        Set<String> done = donePhones();
        List<Integer> accounts = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated()) {
                String phone = config.getClientPhone();
                if (phone != null && !phone.isEmpty() && !done.contains(phone)) {
                    accounts.add(a);
                }
            }
        }
        return accounts;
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

    private void refresh() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void toast(String text) {
        AndroidUtilities.runOnUIThread(() ->
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show());
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asButton(ID_EXPORT, "export accounts number"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Profile setup"));
        items.add(UItem.asButton(ID_IMPORT_ZIP, "import profile photos (.zip)", String.valueOf(photoFiles().size())));
        items.add(UItem.asButton(ID_API_KEY, "set AI API key", prefs().getString("api_key", "").isEmpty() ? "not set" : "set"));
        items.add(UItem.asButton(ID_SELECT_ALL, "select all"));
        items.add(UItem.asButton(ID_APPLY, busy ? "working..." : "apply to selected accounts", String.valueOf(selected.size())));
        if (!status.isEmpty()) {
            items.add(UItem.asShadow(status));
        }
        List<Integer> pending = pendingAccounts();
        items.add(UItem.asHeader("Accounts to set up (" + pending.size() + ")"));
        for (int account : pending) {
            String phone = UserConfig.getInstance(account).getClientPhone();
            CountryUtil.Country country = CountryUtil.byPhone(phone);
            String label = (country == null ? "" : country.flag() + " ") + "+" + phone;
            UItem item = UItem.asCheck(ID_ACCOUNT_BASE + account, label);
            item.checked = selected.contains(account);
            items.add(item);
        }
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
        } else if (item.id == ID_IMPORT_ZIP) {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            startActivityForResult(intent, REQ_PICK_ZIP);
        } else if (item.id == ID_API_KEY) {
            askApiKey();
        } else if (item.id == ID_SELECT_ALL) {
            List<Integer> pending = pendingAccounts();
            if (selected.containsAll(pending) && !pending.isEmpty()) {
                selected.clear();
            } else {
                selected.addAll(pending);
            }
            refresh();
        } else if (item.id == ID_APPLY) {
            startApply();
        } else if (item.id >= ID_ACCOUNT_BASE) {
            int account = item.id - ID_ACCOUNT_BASE;
            if (selected.contains(account)) {
                selected.remove(account);
            } else {
                selected.add(account);
            }
            refresh();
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

    private void askApiKey() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        EditText input = new EditText(context);
        input.setHint("API key");
        input.setText(prefs().getString("api_key", ""));
        new android.app.AlertDialog.Builder(context)
                .setTitle("AI API key")
                .setView(input)
                .setPositiveButton("Save", (dialog, which) -> {
                    prefs().edit().putString("api_key", input.getText().toString().trim()).apply();
                    refresh();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_ZIP || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        status = "importing photos...";
        refresh();
        new Thread(() -> {
            int added = 0;
            try (InputStream in = ApplicationLoader.applicationContext.getContentResolver().openInputStream(uri);
                 ZipInputStream zip = new ZipInputStream(in)) {
                ZipEntry entry;
                byte[] buffer = new byte[8192];
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    String lower = name.toLowerCase(Locale.US);
                    if (entry.isDirectory() || name.contains("__MACOSX")
                            || !(lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp"))) {
                        continue;
                    }
                    String ext = lower.substring(lower.lastIndexOf('.'));
                    File out = new File(photosDir(), System.currentTimeMillis() + "_" + added + ext);
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int read;
                        while ((read = zip.read(buffer)) > 0) {
                            fos.write(buffer, 0, read);
                        }
                    }
                    if (out.length() > 0) {
                        added++;
                    } else {
                        out.delete();
                    }
                }
            } catch (Exception e) {
                status = "import failed: " + e.getMessage();
                AndroidUtilities.runOnUIThread(this::refresh);
                return;
            }
            status = "imported " + added + " photos, total " + photoFiles().size();
            AndroidUtilities.runOnUIThread(this::refresh);
        }).start();
    }

    private static class ProfileData {
        int account;
        String phone;
        String country;
        String firstName;
        String lastName;
        String bio;
        List<String> usernames = new ArrayList<>();
    }

    private void startApply() {
        if (busy) {
            return;
        }
        List<Integer> accounts = new ArrayList<>();
        for (int account : pendingAccounts()) {
            if (selected.contains(account)) {
                accounts.add(account);
            }
        }
        if (accounts.isEmpty()) {
            toast("No account selected");
            return;
        }
        if (prefs().getString("api_key", "").isEmpty()) {
            toast("Set the AI API key first");
            return;
        }
        List<File> photos = photoFiles();
        if (photos.size() < accounts.size()) {
            toast("Not enough photos: " + photos.size() + " photos, " + accounts.size() + " accounts");
            return;
        }
        busy = true;
        status = "asking AI for " + accounts.size() + " profiles (1 request)...";
        refresh();
        new Thread(() -> {
            try {
                List<ProfileData> profiles = requestProfiles(accounts, null);
                Collections.shuffle(photos);
                AndroidUtilities.runOnUIThread(() -> applyNext(profiles, photos, 0, 0));
            } catch (Exception e) {
                busy = false;
                status = "AI failed: " + e.getMessage();
                AndroidUtilities.runOnUIThread(this::refresh);
            }
        }).start();
    }

    private List<ProfileData> requestProfiles(List<Integer> accounts, List<ProfileData> onlyUsernamesFor) throws Exception {
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < accounts.size(); i++) {
            int account = accounts.get(i);
            String phone = UserConfig.getInstance(account).getClientPhone();
            CountryUtil.Country country = CountryUtil.byPhone(phone);
            list.append(i).append(": country=").append(country == null ? "unknown" : country.name).append('\n');
        }
        String prompt;
        if (onlyUsernamesFor == null) {
            prompt = "Generate Telegram profiles for " + accounts.size() + " accounts.\n"
                    + "Accounts (index: country of the phone number):\n" + list
                    + "Rules:\n"
                    + "- Every profile is a girl/woman. First and last names must be female names natural for that account's country.\n"
                    + "- All first+last name combinations must be different from each other, no repeats.\n"
                    + "- For each account give 5 username options. Most good usernames are already taken, so do NOT give plain common ones like sara, daniel, anna. Make realistic, pretty, uncommon combinations (name + a word, name + surname part, soft spelling variants, dots are NOT allowed, underscore allowed, letters/digits/underscore only, 5-32 chars, must start with a letter). All username options across all accounts must be different.\n"
                    + "- For each account a short, simple, nice bio, different for every account, in English or the country's language.\n"
                    + "Reply with ONLY a JSON array, no other text, exactly this shape:\n"
                    + "[{\"index\":0,\"first_name\":\"...\",\"last_name\":\"...\",\"bio\":\"...\",\"usernames\":[\"...\",\"...\",\"...\",\"...\",\"...\"]}]";
        } else {
            StringBuilder taken = new StringBuilder();
            for (ProfileData p : onlyUsernamesFor) {
                taken.append(p.firstName).append(' ').append(p.lastName)
                        .append(" (").append(p.country).append("), tried: ")
                        .append(String.join(", ", p.usernames)).append('\n');
            }
            prompt = "These Telegram usernames were all taken. For each person give 5 NEW username options, "
                    + "realistic, pretty and uncommon (plain common names are taken), letters/digits/underscore only, "
                    + "5-32 chars, start with a letter, all different:\n" + taken
                    + "Reply with ONLY a JSON array, no other text:\n"
                    + "[{\"index\":0,\"usernames\":[\"...\",\"...\",\"...\",\"...\",\"...\"]}]";
        }

        JSONObject body = new JSONObject();
        body.put("model", API_MODEL);
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "user").put("content", prompt));
        body.put("messages", messages);

        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + "/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(180000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + prefs().getString("api_key", ""));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder response = new StringBuilder();
        if (stream != null) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    response.append(line);
                }
            }
        }
        if (code < 200 || code >= 300) {
            throw new Exception("HTTP " + code);
        }
        String content = new JSONObject(response.toString())
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content").trim();
        int start = content.indexOf('[');
        int end = content.lastIndexOf(']');
        if (start < 0 || end < start) {
            throw new Exception("AI reply was not JSON");
        }
        JSONArray array = new JSONArray(content.substring(start, end + 1));

        List<ProfileData> result = new ArrayList<>();
        for (int i = 0; i < accounts.size(); i++) {
            JSONObject obj = null;
            for (int j = 0; j < array.length(); j++) {
                if (array.getJSONObject(j).optInt("index", j) == i) {
                    obj = array.getJSONObject(j);
                    break;
                }
            }
            if (obj == null && i < array.length()) {
                obj = array.getJSONObject(i);
            }
            if (obj == null) {
                continue;
            }
            ProfileData p = new ProfileData();
            p.account = accounts.get(i);
            p.phone = UserConfig.getInstance(p.account).getClientPhone();
            CountryUtil.Country country = CountryUtil.byPhone(p.phone);
            p.country = country == null ? "unknown" : country.name;
            if (onlyUsernamesFor != null) {
                ProfileData old = onlyUsernamesFor.get(i);
                p.firstName = old.firstName;
                p.lastName = old.lastName;
                p.bio = old.bio;
            } else {
                p.firstName = obj.optString("first_name").trim();
                p.lastName = obj.optString("last_name").trim();
                p.bio = obj.optString("bio").trim();
            }
            JSONArray usernames = obj.optJSONArray("usernames");
            if (usernames != null) {
                for (int j = 0; j < usernames.length(); j++) {
                    String username = usernames.getString(j).trim().replace("@", "").toLowerCase(Locale.US);
                    if (username.matches("[a-z][a-z0-9_]{4,31}")) {
                        p.usernames.add(username);
                    }
                }
            }
            result.add(p);
        }
        if (result.isEmpty()) {
            throw new Exception("AI returned no profiles");
        }
        return result;
    }

    private void applyNext(List<ProfileData> profiles, List<File> photos, int index, int doneCount) {
        if (index >= profiles.size()) {
            busy = false;
            status = "done: " + doneCount + " of " + profiles.size() + " accounts set up, "
                    + photoFiles().size() + " photos left";
            refresh();
            toast(status);
            return;
        }
        ProfileData p = profiles.get(index);
        status = "setting up " + (index + 1) + " of " + profiles.size() + " (+" + p.phone + ")...";
        refresh();

        TL_account.updateProfile req = new TL_account.updateProfile();
        req.first_name = p.firstName;
        req.last_name = p.lastName;
        req.about = p.bio;
        req.flags |= 1 | 2 | 4;
        ConnectionsManager.getInstance(p.account).sendRequest(req, (response, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (error != null) {
                        applyNext(profiles, photos, index + 1, doneCount);
                        return;
                    }
                    tryUsername(profiles, photos, index, doneCount, 0, 0);
                }));
    }

    private void tryUsername(List<ProfileData> profiles, List<File> photos, int index, int doneCount,
                             int usernameIndex, int round) {
        ProfileData p = profiles.get(index);
        if (usernameIndex >= p.usernames.size()) {
            if (round >= 2) {
                applyNext(profiles, photos, index + 1, doneCount);
                return;
            }
            new Thread(() -> {
                try {
                    List<ProfileData> fresh = requestProfiles(
                            Collections.singletonList(p.account), Collections.singletonList(p));
                    p.usernames = fresh.get(0).usernames;
                    AndroidUtilities.runOnUIThread(() ->
                            tryUsername(profiles, photos, index, doneCount, 0, round + 1));
                } catch (Exception e) {
                    AndroidUtilities.runOnUIThread(() ->
                            applyNext(profiles, photos, index + 1, doneCount));
                }
            }).start();
            return;
        }
        String username = p.usernames.get(usernameIndex);
        TL_account.checkUsername check = new TL_account.checkUsername();
        check.username = username;
        ConnectionsManager.getInstance(p.account).sendRequest(check, (response, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (error == null && response instanceof TLRPC.TL_boolTrue) {
                        TL_account.updateUsername update = new TL_account.updateUsername();
                        update.username = username;
                        ConnectionsManager.getInstance(p.account).sendRequest(update, (resp2, error2) ->
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (error2 == null || "USERNAME_NOT_MODIFIED".equals(error2.text)) {
                                        setPhoto(profiles, photos, index, doneCount);
                                    } else {
                                        tryUsername(profiles, photos, index, doneCount, usernameIndex + 1, round);
                                    }
                                }));
                    } else {
                        tryUsername(profiles, photos, index, doneCount, usernameIndex + 1, round);
                    }
                }));
    }

    private void setPhoto(List<ProfileData> profiles, List<File> photos, int index, int doneCount) {
        ProfileData p = profiles.get(index);
        if (photos.isEmpty()) {
            applyNext(profiles, photos, index + 1, doneCount);
            return;
        }
        File source = photos.get(0);
        File temp;
        try {
            temp = prepareSquareJpeg(source);
        } catch (Exception e) {
            photos.remove(0);
            source.delete();
            setPhoto(profiles, photos, index, doneCount);
            return;
        }
        FileLoader.getInstance(p.account).uploadFile(temp.getAbsolutePath(), inputFile ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (inputFile == null) {
                        temp.delete();
                        applyNext(profiles, photos, index + 1, doneCount);
                        return;
                    }
                    TLRPC.TL_photos_uploadProfilePhoto req = new TLRPC.TL_photos_uploadProfilePhoto();
                    req.file = inputFile;
                    req.flags |= 1;
                    ConnectionsManager.getInstance(p.account).sendRequest(req, (response, error) ->
                            AndroidUtilities.runOnUIThread(() -> {
                                temp.delete();
                                if (error == null && response instanceof TLRPC.TL_photos_photo) {
                                    TLRPC.TL_photos_photo photo = (TLRPC.TL_photos_photo) response;
                                    MessagesController.getInstance(p.account).putUsers(photo.users, false);
                                    TLRPC.User user = MessagesController.getInstance(p.account)
                                            .getUser(UserConfig.getInstance(p.account).clientUserId);
                                    if (user != null && photo.photo instanceof TLRPC.TL_photo) {
                                        PhotoUtilities.applyPhotoToUser(photo.photo, user, false);
                                        UserConfig.getInstance(p.account).setCurrentUser(user);
                                        UserConfig.getInstance(p.account).saveConfig(true);
                                    }
                                    photos.remove(0);
                                    source.delete();
                                    Set<String> done = donePhones();
                                    done.add(p.phone);
                                    prefs().edit().putStringSet("done_phones", done).apply();
                                    selected.remove(p.account);
                                    applyNext(profiles, photos, index + 1, doneCount + 1);
                                } else {
                                    applyNext(profiles, photos, index + 1, doneCount);
                                }
                            }));
                }));
    }

    private File prepareSquareJpeg(File source) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 800) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap bitmap = BitmapFactory.decodeFile(source.getAbsolutePath(), options);
        if (bitmap == null) {
            throw new Exception("bad image");
        }
        int size = Math.min(bitmap.getWidth(), bitmap.getHeight());
        Bitmap square = Bitmap.createBitmap(bitmap,
                (bitmap.getWidth() - size) / 2, (bitmap.getHeight() - size) / 2, size, size);
        if (size > 800) {
            square = Bitmap.createScaledBitmap(square, 800, 800, true);
        }
        File temp = new File(ApplicationLoader.applicationContext.getCacheDir(),
                "ia_avatar_" + System.currentTimeMillis() + ".jpg");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            square.compress(Bitmap.CompressFormat.JPEG, 88, out);
        }
        return temp;
    }
}
