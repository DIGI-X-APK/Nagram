package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import tw.nekomimi.nekogram.utils.CountryUtil;

/**
 * Process-wide state and worker for the Profile Generator.
 *
 * <p>The run used to live in the settings fragment instance, so leaving the page
 * lost the progress UI and re-entering could start a second run. This singleton
 * owns the whole run (selection, status, counters) and keeps a foreground
 * service alive while it works, so minimizing the app does not stop it and any
 * page can re-attach and show the real progress.
 */
public class ProfileSetupController {

    public interface Listener {
        void onProfileSetupChanged();
    }

    private static final ProfileSetupController INSTANCE = new ProfileSetupController();

    public static ProfileSetupController getInstance() {
        return INSTANCE;
    }

    private static final String API_BASE = "https://api.sabz.loc.cc:9090/v1";
    private static final String API_MODEL = "velo/river/deepseek-ai/DeepSeek-V4.1-Flash-1017";

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Set<Integer> selected = new HashSet<>();

    private volatile boolean running = false;
    private volatile boolean stopRequested = false;
    private volatile boolean importing = false;
    private volatile int total = 0;
    private volatile int current = 0;
    private volatile int doneCount = 0;
    private volatile int failedCount = 0;
    private volatile String status = "";

    private ProfileSetupController() {
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void notifyChanged() {
        for (Listener listener : listeners) {
            try {
                listener.onProfileSetupChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isImporting() {
        return importing;
    }

    public int getTotal() {
        return total;
    }

    /** 1-based index of the account being set up, 0 while asking the AI. */
    public int getCurrent() {
        return current;
    }

    public int getDoneCount() {
        return doneCount;
    }

    public int getFailedCount() {
        return failedCount;
    }

    /** Accounts finished either way; drives the determinate progress bar. */
    public int getFinishedCount() {
        return doneCount + failedCount;
    }

    public String getStatus() {
        return status;
    }

    public Set<Integer> getSelected() {
        return selected;
    }

    public SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("ia_profile_setup", Context.MODE_PRIVATE);
    }

    public String getApiKey() {
        return prefs().getString("api_key", "");
    }

    public void setApiKey(String key) {
        prefs().edit().putString("api_key", key == null ? "" : key.trim()).apply();
        notifyChanged();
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

    public List<File> photoFiles() {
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

    public List<Integer> pendingAccounts() {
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

    /** Long-press remove in the Profile Generator: hide this account from the
     * list for good (it will not be offered again). */
    public void hideAccount(int account) {
        String phone = UserConfig.getInstance(account).getClientPhone();
        if (phone != null && !phone.isEmpty()) {
            Set<String> done = donePhones();
            done.add(phone);
            prefs().edit().putStringSet("done_phones", done).apply();
        }
        selected.remove(account);
        notifyChanged();
    }

    public void toggleSelected(int account) {
        if (selected.contains(account)) {
            selected.remove(account);
        } else {
            selected.add(account);
        }
        notifyChanged();
    }

    public void toggleSelectAll() {
        List<Integer> pending = pendingAccounts();
        if (!pending.isEmpty() && selected.containsAll(pending)) {
            selected.clear();
        } else {
            selected.addAll(pending);
        }
        notifyChanged();
    }

    private void toast(String text) {
        AndroidUtilities.runOnUIThread(() ->
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show());
    }

    public void importZip(Uri uri) {
        if (importing) {
            return;
        }
        importing = true;
        status = "importing photos...";
        notifyChanged();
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
                importing = false;
                status = "import failed: " + e.getMessage();
                notifyChanged();
                return;
            }
            importing = false;
            status = "imported " + added + " photos, total " + photoFiles().size();
            notifyChanged();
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
        boolean hasPhoto = false;
        boolean hasUsername = false;
    }

    /** Starts a run for the current selection. Returns an error message, or null if started. */
    public synchronized String start() {
        if (running) {
            return "Profile Generator is already running";
        }
        List<Integer> accounts = new ArrayList<>();
        for (int account : pendingAccounts()) {
            if (selected.contains(account)) {
                accounts.add(account);
            }
        }
        if (accounts.isEmpty()) {
            return "No account selected";
        }
        if (getApiKey().isEmpty()) {
            return "Set the AI API key first";
        }
        List<File> photos = photoFiles();
        int photosNeeded = 0;
        for (int account : accounts) {
            if (!accountHasPhoto(account)) {
                photosNeeded++;
            }
        }
        if (photos.size() < photosNeeded) {
            return "Not enough photos: " + photos.size() + " photos, " + photosNeeded + " accounts without a photo";
        }
        running = true;
        stopRequested = false;
        total = accounts.size();
        current = 0;
        doneCount = 0;
        failedCount = 0;
        status = "asking AI for " + accounts.size() + " profiles (1 request)...";
        // Keep the process alive in the background for the whole run.
        try {
            ContextCompat.startForegroundService(ApplicationLoader.applicationContext,
                    new Intent(ApplicationLoader.applicationContext, ProfileSetupService.class));
        } catch (Throwable ignored) {
            // The run still works in-process; the service is a safety net.
        }
        notifyChanged();
        new Thread(() -> {
            try {
                List<ProfileData> profiles = requestProfiles(accounts, null);
                total = profiles.size();
                Collections.shuffle(photos);
                AndroidUtilities.runOnUIThread(() -> applyNext(profiles, photos, 0));
            } catch (Exception e) {
                finish("AI failed: " + e.getMessage());
            }
        }).start();
        return null;
    }

    public void stop() {
        if (!running) {
            return;
        }
        stopRequested = true;
        finish("stopped: " + doneCount + " of " + total + " accounts set up");
    }

    private void finish(String finalStatus) {
        running = false;
        current = 0;
        status = finalStatus;
        notifyChanged();
        toast(finalStatus);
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
        conn.setRequestProperty("Authorization", "Bearer " + getApiKey());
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

    private boolean accountHasPhoto(int account) {
        TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        return user != null && user.photo != null
                && !(user.photo instanceof TLRPC.TL_userProfilePhotoEmpty);
    }

    private void applyNext(List<ProfileData> profiles, List<File> photos, int index) {
        if (stopRequested) {
            return;
        }
        if (index >= profiles.size()) {
            finish("done: " + doneCount + " of " + profiles.size() + " accounts set up, "
                    + photoFiles().size() + " photos left");
            return;
        }
        ProfileData p = profiles.get(index);
        // Sleeping accounts have no live connection yet; wake this one first,
        // otherwise its requests never complete and the run looks stuck.
        ApplicationLoader.ensureAccountLoaded(p.account);
        current = index + 1;
        status = "setting up " + (index + 1) + " of " + profiles.size() + " (+" + p.phone + ")...";
        notifyChanged();

        // Smart check first: keep an existing photo and an existing bio.
        // Name and last name are always changed.
        TLRPC.TL_users_getFullUser fullReq = new TLRPC.TL_users_getFullUser();
        fullReq.id = new TLRPC.TL_inputUserSelf();
        ConnectionsManager.getInstance(p.account).sendRequest(fullReq, (fullResponse, fullError) ->
                AndroidUtilities.runOnUIThread(() -> {
                    boolean hasBio = false;
                    p.hasPhoto = accountHasPhoto(p.account);
                    TLRPC.User self = UserConfig.getInstance(p.account).getCurrentUser();
                    p.hasUsername = self != null && ((self.username != null && !self.username.isEmpty())
                            || (self.usernames != null && !self.usernames.isEmpty()));
                    if (fullError == null && fullResponse instanceof TLRPC.TL_users_userFull) {
                        TLRPC.TL_users_userFull full = (TLRPC.TL_users_userFull) fullResponse;
                        if (full.full_user != null && full.full_user.about != null
                                && !full.full_user.about.trim().isEmpty()) {
                            hasBio = true;
                        }
                        for (TLRPC.User u : full.users) {
                            if (u != null && u.self) {
                                if (u.photo != null
                                        && !(u.photo instanceof TLRPC.TL_userProfilePhotoEmpty)) {
                                    p.hasPhoto = true;
                                }
                                if ((u.username != null && !u.username.isEmpty())
                                        || (u.usernames != null && !u.usernames.isEmpty())) {
                                    p.hasUsername = true;
                                }
                            }
                        }
                    }
                    TL_account.updateProfile req = new TL_account.updateProfile();
                    req.first_name = p.firstName;
                    req.last_name = p.lastName;
                    req.flags |= 1 | 2;
                    if (!hasBio) {
                        req.about = p.bio;
                        req.flags |= 4;
                    }
                    ConnectionsManager.getInstance(p.account).sendRequest(req, (response, error) ->
                            AndroidUtilities.runOnUIThread(() -> {
                                if (error != null) {
                                    failedCount++;
                                    applyNext(profiles, photos, index + 1);
                                    return;
                                }
                                tryUsername(profiles, photos, index, 0, 0);
                            }));
                }));
    }

    private void tryUsername(List<ProfileData> profiles, List<File> photos, int index,
                             int usernameIndex, int round) {
        if (stopRequested) {
            return;
        }
        ProfileData p = profiles.get(index);
        if (p.hasUsername) {
            // Already has a username: keep it.
            setPhoto(profiles, photos, index);
            return;
        }
        if (usernameIndex >= p.usernames.size()) {
            if (round >= 2) {
                failedCount++;
                applyNext(profiles, photos, index + 1);
                return;
            }
            new Thread(() -> {
                try {
                    List<ProfileData> fresh = requestProfiles(
                            Collections.singletonList(p.account), Collections.singletonList(p));
                    p.usernames = fresh.get(0).usernames;
                    AndroidUtilities.runOnUIThread(() ->
                            tryUsername(profiles, photos, index, 0, round + 1));
                } catch (Exception e) {
                    AndroidUtilities.runOnUIThread(() -> {
                        failedCount++;
                        applyNext(profiles, photos, index + 1);
                    });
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
                                        setPhoto(profiles, photos, index);
                                    } else {
                                        tryUsername(profiles, photos, index, usernameIndex + 1, round);
                                    }
                                }));
                    } else {
                        tryUsername(profiles, photos, index, usernameIndex + 1, round);
                    }
                }));
    }

    private void markDone(List<ProfileData> profiles, List<File> photos, int index) {
        ProfileData p = profiles.get(index);
        Set<String> done = donePhones();
        done.add(p.phone);
        prefs().edit().putStringSet("done_phones", done).apply();
        selected.remove(p.account);
        doneCount++;
        applyNext(profiles, photos, index + 1);
    }

    private void setPhoto(List<ProfileData> profiles, List<File> photos, int index) {
        if (stopRequested) {
            return;
        }
        ProfileData p = profiles.get(index);
        if (p.hasPhoto) {
            // Already has a profile photo: keep it, do not consume an imported photo.
            markDone(profiles, photos, index);
            return;
        }
        if (photos.isEmpty()) {
            failedCount++;
            applyNext(profiles, photos, index + 1);
            return;
        }
        File source = photos.get(0);
        File temp;
        try {
            temp = prepareSquareJpeg(source);
        } catch (Exception e) {
            photos.remove(0);
            source.delete();
            setPhoto(profiles, photos, index);
            return;
        }
        FileLoader.getInstance(p.account).uploadFile(temp.getAbsolutePath(), inputFile ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (inputFile == null) {
                        temp.delete();
                        failedCount++;
                        applyNext(profiles, photos, index + 1);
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
                                    markDone(profiles, photos, index);
                                } else {
                                    failedCount++;
                                    applyNext(profiles, photos, index + 1);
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
