package app.sabicord.manager;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.ProgressBar;
import android.view.Gravity;
import android.view.View;
import android.graphics.drawable.GradientDrawable;
import android.provider.DocumentsContract;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public final class ManagerActivity extends Activity {
    private static final List<String> PATCH_STAGES = List.of("Reading APK", "Injecting Sabicord",
        "Checking embedded loader", "Unlocking Phoenix", "Signing installation files");
    private static final int PICK_APKS = 1;
    private static final int PICK_FOLDER = 2;
    private static final String INSTALL_STATUS = "app.sabicord.manager.INSTALL_STATUS";
    private static WeakReference<ManagerActivity> current = new WeakReference<>(null);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView status;
    private Button files;
    private Button installedDiscord;
    private Button update;
    private Button retry;
    private TextView heading;
    private TextView history;
    private ImageView phoenix;
    private ImageView emblem;
    private LinearLayout facts;
    private android.widget.ImageButton refreshButton;
    private ProgressBar progress;
    private LinearLayout panel;
    private LoaderRelease release;
    private boolean updating;
    private boolean busy;
    private Button install;
    private StockPatcher patcher;
    private List<File> output = List.of();
    private String outputPackage;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        current = new WeakReference<>(this);
        patcher = new StockPatcher(this, step -> runOnUiThread(() -> patchStep(step)));
        int night = 0xff161122;
        getWindow().setStatusBarColor(night);
        getWindow().setNavigationBarColor(night);
        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(night);
        var header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(22), dp(14), dp(22), dp(14));
        header.addView(bird(), dp(42), dp(46));
        var title = label("Sabicord\nManager", 19, true);
        title.setPadding(dp(10), 0, 0, 0);
        title.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        var settings = new android.widget.ImageButton(this, null, android.R.attr.borderlessButtonStyle);
        settings.setImageResource(resource("settings"));
        settings.setContentDescription("Settings");
        settings.setOnClickListener(v -> showSettings());
        header.addView(settings, dp(48), dp(48));
        refreshButton = new android.widget.ImageButton(this, null, android.R.attr.borderlessButtonStyle);
        refreshButton.setImageResource(resource("refresh"));
        refreshButton.setContentDescription("Check installation and upstream release");
        refreshButton.setOnClickListener(v -> refresh());
        header.addView(refreshButton, dp(48), dp(48));
        root.addView(header);
        var body = new FrameLayout(this);
        body.setBackgroundColor(night);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        var landscape = new ImageView(this);
        landscape.setImageResource(resource("landscape"));
        landscape.setScaleType(ImageView.ScaleType.FIT_XY);
        int sceneHeight = dp(210);
        body.addView(landscape, new FrameLayout.LayoutParams(-1, sceneHeight, Gravity.BOTTOM));
        var sky = new View(this);
        // Both ends of the illustration meet the same surface as the header and navigation.
        sky.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{night, 0xef161122, 0x97161122, 0x38161122, 0x00161122,
                0x00161122, 0x00161122, 0x32161122, night}));
        body.addView(sky, new FrameLayout.LayoutParams(-1, sceneHeight, Gravity.BOTTOM));
        var scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        body.addView(scroll);
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(24), dp(20), dp(24), dp(135));
        scroll.addView(panel);
        phoenix = bird();
        var hero = new FrameLayout(this);
        panel.addView(hero, dp(148), dp(132));
        hero.addView(phoenix, new FrameLayout.LayoutParams(dp(110), dp(122), Gravity.CENTER));
        emblem = new ImageView(this);
        hero.addView(emblem, new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.RIGHT | Gravity.BOTTOM));
        heading = label("Checking installation", 25, true);
        heading.setPadding(0, dp(12), 0, dp(6));
        panel.addView(heading);
        status = label("", 15, false);
        status.setTextColor(0xffd2c5df);
        panel.addView(status);
        facts = new LinearLayout(this);
        facts.setOrientation(LinearLayout.VERTICAL);
        facts.setBackground(surface(0xf5252037, 0xff494058, 12));
        var card = new LinearLayout.LayoutParams(-1, -2);
        card.topMargin = dp(20);
        panel.addView(facts, card);
        facts.setVisibility(View.GONE);
        progress = new ProgressBar(this);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(0xff9867ff));
        hero.addView(progress, new FrameLayout.LayoutParams(dp(130), dp(130), Gravity.CENTER));
        installedDiscord = button(panel, "Use installed Discord", this::chooseInstalledDiscord);
        files = button(panel, "Choose APK", () -> new android.app.AlertDialog.Builder(this)
            .setTitle("Choose APK").setItems(new String[]{"APK or split files", "APK folder"}, (dialog, choice) -> {
                if (choice == 1) {
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER);
                } else {
                    var picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE);
                    picker.setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(picker, PICK_APKS);
                }
            }).show());
        update = button(panel, "Update", () -> patch(null, null));
        retry = button(panel, "Check again", this::refresh);
        install = button(panel, "Install", this::install);
        history = label("", 15, false);
        history.setGravity(Gravity.START);
        history.setPadding(dp(22), dp(22), dp(22), dp(100));
        var logScroll = new ScrollView(this);
        logScroll.addView(history);
        body.addView(logScroll);
        logScroll.setVisibility(View.GONE);
        var nav = new LinearLayout(this);
        nav.setGravity(Gravity.CENTER);
        nav.setBackgroundColor(night);
        for (String name : new String[]{"Home", "Logs"}) {
            var tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER);
            var icon = new ImageView(this);
            icon.setImageResource(resource(name.equals("Home") ? "home" : "logs"));
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            icon.setPadding(0, dp(4), 0, dp(4));
            var selected = new android.graphics.drawable.StateListDrawable();
            selected.addState(new int[]{android.R.attr.state_selected}, surface(0xff45305f, 0xff45305f, 18));
            selected.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(0));
            icon.setBackground(selected);
            icon.setDuplicateParentStateEnabled(true);
            tab.addView(icon, dp(64), dp(30));
            tab.addView(label(name, 12, false));
            tab.setSelected(name.equals("Home"));
            tab.setFocusable(true);
            tab.setOnClickListener(v -> {
                boolean logs = name.equals("Logs");
                logScroll.setVisibility(logs ? View.VISIBLE : View.GONE);
                scroll.setVisibility(logs ? View.GONE : View.VISIBLE);
                for (int i = 0; i < nav.getChildCount(); i++) nav.getChildAt(i).setSelected(nav.getChildAt(i) == tab);
            });
            nav.addView(tab, new LinearLayout.LayoutParams(0, dp(64), 1));
        }
        root.addView(nav);
        setContentView(root);
        refresh();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private GradientDrawable surface(int color, int stroke, int radius) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        shape.setStroke(dp(1), stroke);
        return shape;
    }
    private void fact(String icon, String key, String value) {
        var row = new LinearLayout(this);
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setGravity(Gravity.CENTER_VERTICAL);
        var glyph = new ImageView(this);
        glyph.setImageResource(resource(icon));
        row.addView(glyph, dp(17), dp(17));
        var caption = label(key, 14, false);
        caption.setPadding(dp(11), 0, 0, 0);
        caption.setGravity(Gravity.START);
        row.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(label(value, 14, true));
        facts.addView(row);
    }
    private int resource(String name) { return getResources().getIdentifier(name, "drawable", getPackageName()); }
    private ImageView bird() {
        var image = new ImageView(this);
        image.setImageResource(resource("phoenix"));
        return image;
    }
    private TextView label(String value, int size, boolean bold) {
        var text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(0xfff5efff);
        text.setGravity(Gravity.CENTER);
        if (bold) text.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return text;
    }

    private void actions(Button... visible) {
        var actions = java.util.Arrays.asList(visible);
        for (Button b : new Button[]{installedDiscord, files, update, retry, install})
            b.setVisibility(actions.contains(b) ? View.VISIBLE : View.GONE);
    }

    private void message(String title, String detail) {
        heading.setText(title);
        status.setText(detail);
        facts.setVisibility(View.GONE);
        boolean present = title.equals("Sabicord installed") || title.equals("Sabicord is up to date");
        emblem.setImageResource(resource(present ? "check" : title.equals("Sabicord not found") ? "spark" : "download"));
        emblem.setPadding(dp(5), dp(5), dp(5), dp(5));
        emblem.setBackground(surface(present ? 0xff356452 : 0xff453065, 0xff181122, 16));
        if (present) {
            facts.removeAllViews();
            fact("file", "Release source", "SabiCord · GitHub Pages");
            var line = new View(this);
            line.setBackgroundColor(0xff40374e);
            facts.addView(line, -1, dp(1));
            fact("download", "Latest loader", release == null ? "Unpublished" : release.version);
            facts.setVisibility(View.VISIBLE);
        }
        history.append(title + (detail.isEmpty() ? "" : "\n" + detail) + "\n\n");
        phoenix.setColorFilter(title.equals("Sabicord is up to date") ? 0xff62d5aa : 0xffaa86ff);
    }

    private void patchStep(String currentStep) {
        var stages = PATCH_STAGES;
        int index = stages.indexOf(currentStep);
        facts.removeAllViews();
        for (int i = 0; i < stages.size(); i++) {
            fact(i < index ? "check" : "file", stages.get(i), i == index ? "Active" : "");
        }
        status.setText("Step " + (index + 1) + " of " + stages.size());
        facts.setVisibility(View.VISIBLE);
        history.append(currentStep + "\n");
    }

    private String selectionHint() {
        return release == null ? "No loader published on GitHub Pages."
            : "Choose an original Discord APK or complete split set for build " + release.builds + ".";
    }

    private void refresh() {
        setBusy(true);
        actions();
        message("Checking installation", "");
        worker.execute(() -> {
            try {
                String digest = patcher.installedDigest();
                LoaderRelease latest = LoaderRelease.latest();
                boolean owned = latest != null && patcher.ownsInstallation();
                boolean reusable = owned && patcher.canReuseBase(latest);
                runOnUiThread(() -> {
                    setBusy(false);
                    release = latest;
                    if (digest == null) {
                        message("Sabicord not found", selectionHint());
                        showSources();
                    } else if (latest == null) {
                        message("Sabicord installed", "No loader published on GitHub Pages.");
                        actions();
                    } else if (digest.equals(latest.digest) && (!owned || reusable)) {
                        message("Sabicord is up to date", "Latest release · " + latest.version);
                        actions();
                    } else if (owned && !reusable) {
                        message("Choose a Discord APK", "Select a supported original APK or complete split set for this update.");
                        showSources();
                    } else if (owned) {
                        message("Published loader differs", "Update to the upstream release · " + latest.version);
                        actions(update);
                    } else {
                        message("Published loader differs", "Release " + latest.version + " is available. This installation requires an update signed by its original installer.");
                        actions(retry);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> { setBusy(false); message("Couldn’t check status", e.getMessage()); actions(retry); });
            }
        });
    }

    private void showSettings() {
        var dialog = new android.app.Dialog(this);
        var card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(16));
        card.setBackground(surface(0xff252037, 0xff494058, 16));

        var title = label("Settings", 21, true);
        title.setGravity(Gravity.START);
        card.addView(title);

        var toggle = new android.widget.Switch(this);
        toggle.setText("Allow any Discord build");
        toggle.setTextColor(0xfff3ebff);
        toggle.setTextSize(15);
        toggle.setMinHeight(dp(52));
        toggle.setSwitchPadding(dp(16));
        toggle.setChecked(patcher.anyBuild());
        toggle.setEnabled(!busy);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            getSharedPreferences("manager", MODE_PRIVATE).edit().putBoolean("anyBuild", checked).apply();
            if (files.getVisibility() == View.VISIBLE) status.setText(selectionHint());
        });
        toggle.setThumbTintList(new android.content.res.ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{0xffc9a8ff, 0xffb2a5c4}));
        toggle.setTrackTintList(new android.content.res.ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{0xff744cc1, 0xff494058}));
        card.addView(toggle, new LinearLayout.LayoutParams(-1, -2));

        var done = button(card, "Done", dialog::dismiss);
        done.setCompoundDrawables(null, null, null, null);
        done.setPadding(dp(16), 0, dp(16), 0);
        dialog.setContentView(card);
        dialog.show();
        var window = dialog.getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.setLayout(Math.min(dp(420), getResources().getDisplayMetrics().widthPixels - dp(48)), -2);
    }

    private Button button(LinearLayout column, String label, Runnable action) {
        var button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        button.setTextColor(0xffffffff);
        boolean secondary = label.equals("Choose APK") || label.equals("Check again");
        var fill = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, secondary
            ? new int[]{0xff2c243b, 0xff231c31} : new int[]{0xff8855fa, 0xff663bd9});
        fill.setStroke(dp(1), secondary ? 0xff696076 : 0xff946afa);
        String glyph = label.equals("Choose folder") ? "folder" : label.equals("Choose APK") ? "file" : label.equals("Check again") ? "refresh" : "download";
        button.setCompoundDrawablesWithIntrinsicBounds(resource(glyph), 0, 0, 0);
        button.setPadding(dp(19), 0, dp(41), 0);
        fill.setCornerRadius(dp(13));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x44ffffff), fill, null));
        var layout = new LinearLayout.LayoutParams(-1, dp(52));
        layout.topMargin = dp(12);
        column.addView(button, layout);
        return button;
    }

    @Override protected void onActivityResult(int request, int result, Intent intent) {
        super.onActivityResult(request, result, intent);
        if (result != RESULT_OK || intent == null || busy) return;
        if (request == PICK_FOLDER && intent.getData() != null) {
            patch(null, intent.getData());
            return;
        }
        if (request != PICK_APKS) return;
        var selection = new ArrayList<Uri>();
        var clips = intent.getClipData();
        if (clips != null) {
            for (int item = 0; item < clips.getItemCount(); item++) selection.add(clips.getItemAt(item).getUri());
        } else if (intent.getData() != null) {
            selection.add(intent.getData());
        }
        patch(selection, null);
    }

    private List<Uri> folderFiles(Uri tree) throws Exception {
        var id = DocumentsContract.getTreeDocumentId(tree);
        var children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        var keys = new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE};
        var result = new ArrayList<Uri>();
        try (var cursor = getContentResolver().query(children, keys, null, null, null)) {
            if (cursor == null) throw new java.io.IOException("Cannot open folder.");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2)) && name != null
                        && name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
                    result.add(DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)));
                    if (result.size() > StockPatcher.MAX_APKS) throw new java.io.IOException("Choose a folder containing one compatible APK set.");
                }
            }
        }
        return result;
    }

    private void showSources() {
        var apps = patcher.installedDiscord();
        if (apps.isEmpty()) {
            actions(files);
        } else {
            installedDiscord.setText(apps.size() == 1 ? "Use installed Discord · " + apps.get(0).versionName
                : "Choose installed Discord");
            actions(installedDiscord, files);
        }
    }

    private void chooseInstalledDiscord() {
        var apps = patcher.installedDiscord();
        if (apps.isEmpty()) { showSources(); return; }
        if (apps.size() == 1) {
            patch(null, null, apps.get(0).applicationInfo);
            return;
        }
        var labels = apps.stream().map(app -> app.versionName + " · " + app.packageName).toArray(String[]::new);
        new android.app.AlertDialog.Builder(this).setTitle("Choose installed Discord")
            .setItems(labels, (dialog, index) -> patch(null, null, apps.get(index).applicationInfo)).show();
    }

    private void patch(List<Uri> selection, Uri tree) {
        patch(selection, tree, null);
    }

    private void patch(List<Uri> selection, Uri tree, android.content.pm.ApplicationInfo source) {
        output = List.of();
        updating = source == null && selection == null && tree == null;
        actions();
        setBusy(true);
        message("Patching APK…", "Verifying Discord and preparing Sabicord.");
        patchStep("Reading APK");
        worker.execute(() -> {
            try {
                if (release == null) throw new java.io.IOException("No Sabicord loader is published on GitHub Pages.");
                var loader = release.download(getCacheDir().toPath());
                var patched = updating ? patcher.update(loader, release) : source != null ? patcher.patchInstalled(source, loader, release)
                    : patcher.patchFiles(tree == null ? selection : folderFiles(tree), loader, release);
                // StockPatcher verifies the output signature before returning it.
                var metadata = getPackageManager().getPackageArchiveInfo(patched.get(0).getPath(), 0);
                if (metadata == null) throw new java.io.IOException("Cannot read the patched APK package name.");
                var message = "Patched " + patched.size() + " APK files. Android must approve the installation.";
                runOnUiThread(() -> {
                    output = patched;
                    outputPackage = metadata.packageName;
                    if (hasSigningConflict()) showSigningConflict();
                    else message("Ready to install", message);
                    setBusy(false);
                    actions(install);
                });
            } catch (Exception | LinkageError error) {
                android.util.Log.e("SabicordManager", "Patch failed", error);
                runOnUiThread(() -> { message("Patching failed", error.getMessage()); setBusy(false); if (updating) actions(update); else showSources(); });
            }
        });
    }

    private boolean hasSigningConflict() {
        try {
            getPackageManager().getPackageInfo(outputPackage, 0);
            return !patcher.ownsInstallation(outputPackage);
        } catch (android.content.pm.PackageManager.NameNotFoundException absent) {
            return false;
        } catch (java.security.GeneralSecurityException | java.io.IOException error) {
            return false;
        }
    }

    private void showSigningConflict() {
        message("Discord signing conflict", "Uninstall the prior Discord build, then return here and tap Install. Uninstalling may delete local app data.");
    }

    private void install() {
        if (hasSigningConflict()) { showSigningConflict(); return; }
        if (!getPackageManager().canRequestPackageInstalls()) {
            status.setText("Allow installation from Sabicord Manager, then tap Install again.");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        setBusy(true);
        status.setText("Preparing Android installation…");
        worker.execute(() -> {
            var installer = getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                var params = new PackageInstaller.SessionParams(updating ? PackageInstaller.SessionParams.MODE_INHERIT_EXISTING
                    : PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(outputPackage);
                id = installer.createSession(params);
                try (var session = installer.openSession(id)) {
                    for (File file : output) {
                        try (var in = java.nio.file.Files.newInputStream(file.toPath());
                             var out = session.openWrite(file.getName(), 0, file.length())) {
                            StockPatcher.copy(in, out, file.length());
                            session.fsync(out);
                        }
                    }
                    var callback = new Intent(this, InstallResult.class).setAction(INSTALL_STATUS);
                    var receiver = PendingIntent.getBroadcast(this, id, callback, PendingIntent.FLAG_MUTABLE);
                    session.commit(receiver.getIntentSender());
                }
            } catch (Exception error) {
                if (id != -1) try { installer.abandonSession(id); }
                catch (SecurityException abandoned) { error.addSuppressed(abandoned); }
                runOnUiThread(() -> { status.setText("Installation failed. " + error.getMessage()); setBusy(false); });
            }
        });
    }

    public static final class InstallResult extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            var activity = current.get();
            if (activity != null) activity.receiveInstallStatus(intent);
        }
    }

    private void receiveInstallStatus(Intent intent) {
        if (intent == null || !INSTALL_STATUS.equals(intent.getAction())) return;
        int result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (result == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation != null) startActivity(confirmation);
        } else {
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (result == PackageInstaller.STATUS_FAILURE_CONFLICT && (hasSigningConflict()
                    || message != null && message.toLowerCase(java.util.Locale.ROOT).contains("signature"))) {
                showSigningConflict();
            } else {
                status.setText(result == PackageInstaller.STATUS_SUCCESS ? "Patched Discord installed."
                    : "Android declined the installation. " + (message == null ? "" : message));
            }
            setBusy(false);
            if (result == PackageInstaller.STATUS_SUCCESS) { output = List.of(); refresh(); }
        }
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        refreshButton.setEnabled(!busy && output.isEmpty());
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        phoenix.setScaleX(busy ? 0.7f : 1f);
        phoenix.setScaleY(busy ? 0.7f : 1f);
        emblem.setVisibility(busy ? View.GONE : View.VISIBLE);
        for (Button b : new Button[]{files, installedDiscord, update, retry}) b.setEnabled(!busy);
        install.setEnabled(!busy && !output.isEmpty());
    }

    @Override protected void onDestroy() {
        if (current.get() == this) current.clear();
        worker.shutdown();
        super.onDestroy();
    }
}
