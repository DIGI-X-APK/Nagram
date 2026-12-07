package tw.nekomimi.nekogram.settings;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

import tw.nekomimi.nekogram.utils.CountryUtil;

/**
 * Profile Generator page: import photos, pick accounts, run one-click setup.
 * All run state lives in {@link ProfileSetupController}, so leaving and
 * re-entering this page (or minimizing the app) keeps the real progress.
 */
public class ProfileGeneratorActivity extends UniversalFragment implements ProfileSetupController.Listener {

    private static final int ID_IMPORT_ZIP = 2;
    private static final int ID_SELECT_ALL = 3;
    private static final int ID_APPLY = 4;
    private static final int ID_API_KEY = 5;
    private static final int ID_ACCOUNT_BASE = 1000;
    private static final int REQ_PICK_ZIP = 41;

    private final ProfileSetupController controller = ProfileSetupController.getInstance();

    private LinearLayout progressCard;
    private TextView progressCount;
    private TextView progressStatus;
    private ProgressBar progressBar;
    private TextView applyButton;

    @Override
    protected CharSequence getTitle() {
        return "Profile Generator";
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
            updateProgressCard();
            updateApplyButton();
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        });
    }

    private View progressCard(Context context) {
        if (progressCard == null) {
            progressCard = new LinearLayout(context);
            progressCard.setOrientation(LinearLayout.VERTICAL);
            int pad = AndroidUtilities.dp(16);
            progressCard.setPadding(pad, AndroidUtilities.dp(14), pad, AndroidUtilities.dp(14));
            GradientDrawable background = new GradientDrawable();
            background.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            background.setCornerRadius(AndroidUtilities.dp(14));
            progressCard.setBackground(background);

            LinearLayout titleRow = new LinearLayout(context);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(context);
            title.setText("Progress");
            title.setTextSize(16);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            titleRow.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f));

            progressCount = new TextView(context);
            progressCount.setTextSize(16);
            progressCount.setTypeface(Typeface.DEFAULT_BOLD);
            progressCount.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
            titleRow.addView(progressCount, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            progressCard.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            progressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(100);
            progressBar.setProgressTintList(ColorStateList.valueOf(
                    Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader)));
            progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(
                    Theme.getColor(Theme.key_windowBackgroundGray)));
            LinearLayout.LayoutParams barParams = LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, 8);
            barParams.topMargin = AndroidUtilities.dp(10);
            progressCard.addView(progressBar, barParams);

            progressStatus = new TextView(context);
            progressStatus.setTextSize(14);
            progressStatus.setMaxLines(2);
            progressStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
            progressStatus.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            LinearLayout.LayoutParams statusParams = LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT);
            statusParams.topMargin = AndroidUtilities.dp(8);
            progressCard.addView(progressStatus, statusParams);
        }
        updateProgressCard();
        return progressCard;
    }

    private void updateProgressCard() {
        if (progressCard == null) {
            return;
        }
        int total = controller.getTotal();
        int finished = controller.getFinishedCount();
        progressCount.setText(finished + " / " + total);
        progressBar.setMax(Math.max(total, 1));
        int progress = Math.min(finished, Math.max(total, 1));
        if (Build.VERSION.SDK_INT >= 24) {
            progressBar.setProgress(progress, true);
        } else {
            progressBar.setProgress(progress);
        }
        String status = controller.getStatus();
        if (status == null || status.isEmpty()) {
            status = controller.isRunning() ? "Working..." : "Ready. Import photos, select accounts, then apply.";
        }
        progressStatus.setText(status);
    }

    private View applyButtonView(Context context) {
        if (applyButton == null) {
            applyButton = new TextView(context);
            applyButton.setGravity(Gravity.CENTER);
            applyButton.setTextSize(16);
            applyButton.setTypeface(Typeface.DEFAULT_BOLD);
            applyButton.setTextColor(0xffffffff);
            applyButton.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14),
                    AndroidUtilities.dp(16), AndroidUtilities.dp(14));
            GradientDrawable background = new GradientDrawable();
            background.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
            background.setCornerRadius(AndroidUtilities.dp(12));
            applyButton.setBackground(background);
            applyButton.setOnClickListener(v -> {
                if (controller.isRunning()) {
                    controller.stop();
                    return;
                }
                String error = controller.start();
                if (error != null) {
                    Toast.makeText(ApplicationLoader.applicationContext, error, Toast.LENGTH_LONG).show();
                }
            });
        }
        updateApplyButton();
        android.widget.FrameLayout container = new android.widget.FrameLayout(context);
        container.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10),
                AndroidUtilities.dp(14), AndroidUtilities.dp(10));
        if (applyButton.getParent() != null) {
            ((android.view.ViewGroup) applyButton.getParent()).removeView(applyButton);
        }
        container.addView(applyButton, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return container;
    }

    private void updateApplyButton() {
        if (applyButton == null) {
            return;
        }
        if (controller.isRunning()) {
            applyButton.setText("Stop");
            applyButton.setAlpha(1.0f);
            applyButton.setEnabled(true);
        } else {
            applyButton.setText("Apply to selected accounts (" + controller.getSelected().size() + ")");
            applyButton.setAlpha(1.0f);
            applyButton.setEnabled(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        Context context = getContext();
        if (context == null) {
            context = ApplicationLoader.applicationContext;
        }
        items.add(UItem.asHeader("Profile Generator"));
        items.add(UItem.asCustom(progressCard(context), 120));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Photos and AI"));
        items.add(UItem.asButton(ID_IMPORT_ZIP, R.drawable.filled_add_photo,
                "Import profile photos (.zip)",
                String.valueOf(controller.photoFiles().size())));
        items.add(UItem.asButton(ID_API_KEY, R.drawable.baseline_vpn_key_24,
                "Set AI API key",
                controller.getApiKey().isEmpty() ? "not set" : "set"));
        items.add(UItem.asShadow("Photos are used randomly and deleted after each successful setup. Import a new .zip when they run out."));

        List<Integer> pending = controller.pendingAccounts();
        items.add(UItem.asHeader("Accounts to set up (" + pending.size() + ")"));
        items.add(UItem.asButton(ID_SELECT_ALL, R.drawable.msg_select, "Select all",
                controller.getSelected().size() + " selected"));
        items.add(UItem.asCustom(applyButtonView(context), 68));
        for (int account : pending) {
            String phone = UserConfig.getInstance(account).getClientPhone();
            CountryUtil.Country country = CountryUtil.byPhone(phone);
            String label = (country == null ? "" : country.flag() + " ") + "+" + phone;
            UItem item = UItem.asCheck(ID_ACCOUNT_BASE + account, label);
            item.checked = controller.getSelected().contains(account);
            items.add(item);
        }
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_IMPORT_ZIP) {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            startActivityForResult(intent, REQ_PICK_ZIP);
        } else if (item.id == ID_API_KEY) {
            askApiKey();
        } else if (item.id == ID_SELECT_ALL) {
            controller.toggleSelectAll();
        } else if (item.id == ID_APPLY) {
            String error = controller.start();
            if (error != null) {
                Toast.makeText(ApplicationLoader.applicationContext, error, Toast.LENGTH_LONG).show();
            }
        } else if (item.id >= ID_ACCOUNT_BASE) {
            controller.toggleSelected(item.id - ID_ACCOUNT_BASE);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item.id < ID_ACCOUNT_BASE || getParentActivity() == null) {
            return false;
        }
        int account = item.id - ID_ACCOUNT_BASE;
        String phone = UserConfig.getInstance(account).getClientPhone();
        ItemOptions.makeOptions(this, view)
                .add(R.drawable.msg_delete, "Remove from this list", () -> {
                    controller.hideAccount(account);
                    Toast.makeText(ApplicationLoader.applicationContext,
                            "Removed +" + (phone == null ? "" : phone), Toast.LENGTH_SHORT).show();
                    if (listView != null && listView.adapter != null) {
                        listView.adapter.update(true);
                    }
                })
                .show();
        return true;
    }

    private void askApiKey() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        EditText input = new EditText(context);
        input.setHint("API key");
        input.setText(controller.getApiKey());
        new android.app.AlertDialog.Builder(context)
                .setTitle("AI API key")
                .setView(input)
                .setPositiveButton("Save", (dialog, which) ->
                        controller.setApiKey(input.getText().toString()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_ZIP || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        controller.importZip(data.getData());
    }
}
