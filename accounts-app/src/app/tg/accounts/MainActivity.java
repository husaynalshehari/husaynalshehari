package app.tg.accounts;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * «قائمة الحسابات»: a file of accounts is opened, its accounts are shown, and an account tapped opens in X and goes
 * to the other list («المنقولة»). Both lists are kept on the phone and can be saved as files.
 */
public final class MainActivity extends Activity {
    private static final int PICK = 1;
    private static final int SAVE = 2;
    private static final int GREEN = 0xFF065F46;
    private static final int PAPER = 0xFFF3F4F6;
    private static final int INK = 0xFF111827;
    private static final int MUTED = 0xFF6B7280;
    private static final int LINE = 0xFFE5E7EB;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final List<Lists.Account> pending = new ArrayList<>();
    private final List<Lists.Account> moved = new ArrayList<>();
    private final ExecutorService saver = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private int tab;                                            // (0 the accounts, 1 the moved ones)
    private int saving;                                         // (the list being saved as a file)
    private Button tabPending;
    private Button tabMoved;
    private CheckBox openOnTap;
    private TextView hint;
    private ListView list;
    private final Rows rows = new Rows();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("accounts", MODE_PRIVATE);
        read(file(0), pending);
        read(file(1), moved);
        drawBehindBars();
        setContentView(page());
        showTab(0);
        received(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        received(intent);
    }

    /** A file or text shared to the app, or a file opened with it: its accounts are added. */
    @SuppressWarnings("deprecation")
    private void received(Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (stream != null) {
                added(stream);
            } else if (text != null) {
                addedText(text);
            }
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            added(intent.getData());
        }
    }

    // ---------------------------------------------------------------- the page

    @SuppressWarnings("deprecation")
    private void drawBehindBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
    }

    @SuppressWarnings("deprecation")
    private View page() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(GREEN);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            }
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });

        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(10), dp(8), dp(10), dp(8));
        tabPending = tab();
        tabPending.setOnClickListener(v -> showTab(0));
        tabMoved = tab();
        tabMoved.setOnClickListener(v -> showTab(1));
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, dp(40), 1);
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, dp(40), 1);
        second.setMarginStart(dp(8));
        bar.addView(tabPending, first);
        bar.addView(tabMoved, second);
        root.addView(bar, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackgroundColor(PAPER);
        body.setPadding(dp(12), dp(10), dp(12), 0);
        root.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));

        LinearLayout actions = new LinearLayout(this);
        Button add = button("📂 إضافة ملف", true);
        add.setOnClickListener(v -> pick());
        Button save = button("💾 حفظ", false);
        save.setOnClickListener(v -> saveList());
        Button clear = button("🗑 مسح", false);
        clear.setOnClickListener(v -> clearList());
        actions.addView(add, new LinearLayout.LayoutParams(0, dp(44), 1.4f));
        LinearLayout.LayoutParams saveSize = new LinearLayout.LayoutParams(0, dp(44), 1);
        saveSize.setMarginStart(dp(8));
        actions.addView(save, saveSize);
        LinearLayout.LayoutParams clearSize = new LinearLayout.LayoutParams(0, dp(44), 1);
        clearSize.setMarginStart(dp(8));
        actions.addView(clear, clearSize);
        body.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));

        openOnTap = new CheckBox(this);
        openOnTap.setText("افتح الحساب في X عند النقر");
        openOnTap.setTextColor(INK);
        openOnTap.setTextSize(14);
        openOnTap.setButtonTintList(ColorStateList.valueOf(GREEN));
        openOnTap.setChecked(prefs.getBoolean("open", true));
        openOnTap.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean("open", on).apply());
        LinearLayout.LayoutParams checkSize = new LinearLayout.LayoutParams(MATCH, WRAP);
        checkSize.topMargin = dp(6);
        body.addView(openOnTap, checkSize);

        hint = new TextView(this);
        hint.setTextColor(MUTED);
        hint.setTextSize(12);
        hint.setPadding(0, 0, 0, dp(6));
        body.addView(hint, new LinearLayout.LayoutParams(MATCH, WRAP));

        FrameLayout holder = new FrameLayout(this);
        list = new ListView(this);
        list.setBackground(round(Color.WHITE, LINE, 12));
        list.setDivider(new android.graphics.drawable.ColorDrawable(LINE));
        list.setDividerHeight(1);
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, position, id) -> tapped(position));
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            held(position);
            return true;
        });
        holder.addView(list, new FrameLayout.LayoutParams(MATCH, MATCH));
        TextView empty = new TextView(this);
        empty.setText("لا توجد حسابات هنا.\nاضغط «📂 إضافة ملف» واختر ملف الحسابات (CSV أو TXT).");
        empty.setTextColor(MUTED);
        empty.setTextSize(15);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(24), dp(24), dp(24), dp(24));
        holder.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));
        list.setEmptyView(empty);
        LinearLayout.LayoutParams listSize = new LinearLayout.LayoutParams(MATCH, 0, 1);
        listSize.bottomMargin = dp(12);
        body.addView(holder, listSize);
        return root;
    }

    private void showTab(int which) {
        tab = which;
        paintTab(tabPending, which == 0);
        paintTab(tabMoved, which == 1);
        hint.setText(which == 0
            ? "انقر على الحساب ليُفتح ويُنقل إلى «المنقولة». اضغط مطوّلًا لنسخ اليوزر."
            : "انقر لفتح الحساب، واضغط مطوّلًا لإرجاعه إلى «الحسابات».");
        changedView();
        list.setSelection(0);
    }

    private void changedView() {
        tabPending.setText("الحسابات (" + pending.size() + ")");
        tabMoved.setText("المنقولة (" + moved.size() + ")");
        rows.notifyDataSetChanged();
    }

    private List<Lists.Account> shown() {
        return tab == 0 ? pending : moved;
    }

    // ---------------------------------------------------------------- tapping

    private void tapped(int position) {
        if (position < 0 || position >= shown().size()) {
            return;
        }
        if (tab == 0) {
            Lists.Account account = pending.remove(position);
            moved.add(0, account);
            changed();
            if (openOnTap.isChecked()) {
                open(account.username);
            } else {
                toast("نُقل @" + account.username + " إلى «المنقولة»");
            }
        } else {
            open(moved.get(position).username);
        }
    }

    private void held(int position) {
        if (position < 0 || position >= shown().size()) {
            return;
        }
        if (tab == 1) {
            Lists.Account account = moved.remove(position);
            pending.add(0, account);
            changed();
            toast("أُرجع @" + account.username + " إلى «الحسابات»");
        } else {
            String username = pending.get(position).username;
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("يوزر", "@" + username));
            toast("نُسخ @" + username);
        }
    }

    private void open(String username) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://x.com/" + username)));
        } catch (ActivityNotFoundException e) {
            toast("لا يوجد تطبيق يفتح الرابط");
        }
    }

    // ---------------------------------------------------------------- files

    private void pick() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"text/*", "application/csv", "application/vnd.ms-excel",
            "application/octet-stream"});
        try {
            startActivityForResult(intent, PICK);
        } catch (ActivityNotFoundException e) {
            toast("لا يوجد تطبيق لاختيار الملفات");
        }
    }

    private void saveList() {
        if (shown().isEmpty()) {
            toast("القائمة فارغة");
            return;
        }
        saving = tab;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/csv");
        intent.putExtra(Intent.EXTRA_TITLE, (tab == 0 ? "accounts-" : "moved-")
            + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".csv");
        try {
            startActivityForResult(intent, SAVE);
        } catch (ActivityNotFoundException e) {
            toast("لا يوجد تطبيق لحفظ الملفات");
        }
    }

    private void clearList() {
        final List<Lists.Account> accounts = shown();
        if (accounts.isEmpty()) {
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("مسح " + (tab == 0 ? "«الحسابات»" : "«المنقولة»"))
            .setMessage("يُمسح " + accounts.size() + " حساب من هذه القائمة. احفظها أولًا إن كنت تحتاجها.")
            .setPositiveButton("مسح", (dialog, which) -> {
                accounts.clear();
                changed();
            })
            .setNegativeButton("إلغاء", null)
            .show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri uri = data == null ? null : data.getData();
        if (result != RESULT_OK || uri == null) {
            return;
        }
        if (request == PICK) {
            added(uri);
        } else if (request == SAVE) {
            List<Lists.Account> accounts = saving == 0 ? pending : moved;
            try (OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
                if (out == null) {
                    throw new IOException("no file");
                }
                out.write(Lists.toCsv(accounts).getBytes(StandardCharsets.UTF_8));
                toast("✅ حُفظ " + accounts.size() + " حساب");
            } catch (IOException | RuntimeException e) {
                toast("تعذّر الحفظ: " + e.getMessage());
            }
        }
    }

    /** The accounts of the file picked join «الحسابات» (the ones already in either list are left). */
    private void added(Uri uri) {
        String text;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IOException("no file");
            }
            text = new String(readAll(in), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            toast("تعذّر فتح الملف: " + e.getMessage());
            return;
        }
        addedText(text);
    }

    private void addedText(String text) {
        List<Lists.Account> found = Lists.read(text);
        if (found.isEmpty()) {
            toast("لم يُعثر على حسابات في الملف");
            return;
        }
        Set<String> known = new HashSet<>();
        for (Lists.Account a : pending) {
            known.add(a.username.toLowerCase(Locale.ROOT));
        }
        for (Lists.Account a : moved) {
            known.add(a.username.toLowerCase(Locale.ROOT));
        }
        int added = 0;
        for (Lists.Account a : found) {
            if (known.add(a.username.toLowerCase(Locale.ROOT))) {
                pending.add(a);
                added++;
            }
        }
        changed();
        showTab(0);
        int there = found.size() - added;
        toast("✅ أُضيف " + added + " حساب" + (there > 0 ? "، وتُرك " + there + " موجود من قبل" : ""));
    }

    // ---------------------------------------------------------------- the lists on the phone

    private void changed() {
        changedView();
        final List<Lists.Account> a = new ArrayList<>(pending);
        final List<Lists.Account> b = new ArrayList<>(moved);
        final File fa = file(0);
        final File fb = file(1);
        saver.execute(() -> {
            write(fa, json(a));
            write(fb, json(b));
        });
    }

    private File file(int which) {
        return new File(getFilesDir(), which == 0 ? "accounts.json" : "moved.json");
    }

    private static void read(File f, List<Lists.Account> into) {
        if (!f.isFile()) {
            return;
        }
        try (InputStream in = new FileInputStream(f)) {
            JSONArray array = new JSONArray(new String(readAll(in), StandardCharsets.UTF_8));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null || o.optString("u", "").isEmpty()) {
                    continue;
                }
                Lists.Account account = new Lists.Account(o.optString("u"));
                account.name = o.optString("n", "");
                account.bio = o.optString("b", "");
                into.add(account);
            }
        } catch (IOException | JSONException e) {
            // (an unreadable list starts empty)
        }
    }

    private static String json(List<Lists.Account> accounts) {
        JSONArray array = new JSONArray();
        for (Lists.Account a : accounts) {
            JSONObject o = new JSONObject();
            try {
                o.put("u", a.username).put("n", a.name).put("b", a.bio);
            } catch (JSONException e) {
                continue;
            }
            array.put(o);
        }
        return array.toString();
    }

    /** Written beside, then put in place: a cut in the middle never leaves half a list. */
    private static void write(File f, String text) {
        File temp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            return;
        }
        if (!temp.renameTo(f)) {
            temp.delete();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        for (int n; (n = in.read(buffer)) > 0; ) {
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- the rows

    private final class Rows extends BaseAdapter {
        @Override
        public int getCount() {
            return shown().size();
        }

        @Override
        public Object getItem(int position) {
            return shown().get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            Holder h;
            if (convert == null) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(14), dp(10), dp(14), dp(10));
                h = new Holder();
                h.user = text(16, INK, true);
                h.name = text(14, INK, false);
                h.bio = text(13, MUTED, false);
                h.bio.setMaxLines(2);
                h.bio.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(h.user);
                row.addView(h.name);
                row.addView(h.bio);
                row.setTag(h);
                convert = row;
            } else {
                h = (Holder) convert.getTag();
            }
            Lists.Account a = shown().get(position);
            h.user.setText("@" + a.username);
            h.name.setText(a.name);
            h.name.setVisibility(a.name.isEmpty() ? View.GONE : View.VISIBLE);
            h.bio.setText(a.bio);
            h.bio.setVisibility(a.bio.isEmpty() ? View.GONE : View.VISIBLE);
            return convert;
        }
    }

    private static final class Holder {
        TextView user;
        TextView name;
        TextView bio;
    }

    // ---------------------------------------------------------------- small things

    private TextView text(int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private Button tab() {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setSingleLine(true);
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(6), 0, dp(6), 0);
        return b;
    }

    private void paintTab(Button b, boolean on) {
        b.setBackground(round(on ? 0x33FFFFFF : 0x00000000, 0x66FFFFFF, 20));
        b.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    private Button button(String label, boolean main) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setSingleLine(true);
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(6), 0, dp(6), 0);
        b.setTextColor(main ? Color.WHITE : GREEN);
        b.setBackground(round(main ? GREEN : Color.WHITE, GREEN, 10));
        return b;
    }

    private GradientDrawable round(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radius));
        d.setStroke(dp(1), stroke);
        return d;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
