package app.tg.extract;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the extraction keeps on the phone, and nowhere else: the waiting list, the accounts already checked, the
 * accounts already extracted (never twice), and the results file.
 */
final class Store {
    static final int QUEUE_MAX = 5000;
    private static final String[] HEADER = {
        "اليوزر", "الاسم", "النبذة", "الموقع", "الدولة", "رابط الحساب", "صورة الحساب", "وُجد عبر", "وقت الاستخراج"};
    private static final String[] CRYPTO_HEADER = {
        "اليوزر", "الاسم", "النبذة", "المتابعون", "يتابع", "رابط الحساب", "صورة الحساب", "وُجد عبر", "وقت الاستخراج"};
    private static Store instance;
    private static final String[] BUSINESS_HEADER = {
        "اليوزر", "الاسم", "النبذة", "المتابعون", "يتابع", "رابط الحساب", "صورة الحساب", "وُجد عبر", "وقت الاستخراج", "الدولة"};
    private static Store cryptoInstance;
    private static Store businessInstance;
    private static Store gulfInstance;

    private final String prefix;
    private final String[] header;

    private final File dir;
    private final ArrayList<String> queue = new ArrayList<>();
    private final HashSet<String> checked = new HashSet<>();
    private final HashSet<String> extracted = new HashSet<>();
    /** The verified accounts read from the lists, once each: username, name and bio (older files are left as they were). */
    private static final String COLLECTED = "verified_accounts_v2.csv";   // (v1: bios lost to X's new fields)
    private static final String[] COLLECTED_HEADER = {"اليوزر", "الاسم", "النبذة"};
    /** The usernames in COLLECTED (lower case). */
    private final HashSet<String> collected = new HashSet<>();
    /** Gold accounts whose country was read for sure (gold_checked.txt): only these are not read again. */
    private final HashSet<String> goldChecked = new HashSet<>();
    private int results;

    static synchronized Store get(Context context) {
        if (instance == null) {
            instance = new Store(context.getApplicationContext(), "", HEADER);
        }
        return instance;
    }

    /** The crypto task's own files (crypto_...), apart from the gold accounts'. */
    static synchronized Store crypto(Context context) {
        if (cryptoInstance == null) {
            cryptoInstance = new Store(context.getApplicationContext(), "crypto_", CRYPTO_HEADER);
        }
        return cryptoInstance;
    }

    /** The business people task's own files (exec_...). */
    static synchronized Store business(Context context) {
        if (businessInstance == null) {
            businessInstance = new Store(context.getApplicationContext(), "exec_", BUSINESS_HEADER);
        }
        return businessInstance;
    }

    /** The verified Gulf accounts task's own files (gulf_...): the business people's columns, country last. */
    static synchronized Store gulf(Context context) {
        if (gulfInstance == null) {
            gulfInstance = new Store(context.getApplicationContext(), "gulf_", BUSINESS_HEADER);
        }
        return gulfInstance;
    }

    private Store(Context app, String prefix, String[] header) {
        this.prefix = prefix;
        this.header = header;
        dir = app.getFilesDir();
        List<String> saved = readJsonList(file("queue.json"));
        if (saved == null) {
            saved = readJsonList(file("queue.json.bak"));     // (the list itself was lost or damaged)
        }
        if (saved != null) {
            queue.addAll(saved);
        }
        checked.addAll(readLines(file("checked.txt")));
        for (String name : readLines(file("extracted.txt"))) {
            extracted.add(name.toLowerCase(Locale.ROOT));
        }
        for (String line : readLines(file(COLLECTED))) {
            String name = usernameIn(line);
            if (name != null) {
                collected.add(name.toLowerCase(Locale.ROOT));
            }
        }
        for (String name : readLines(file("gold_checked.txt"))) {
            goldChecked.add(name.toLowerCase(Locale.ROOT));
        }
        results = resultUsernames().size();
    }

    private File file(String name) {
        return new File(dir, prefix + name);
    }

    // ---------------------------------------------------------------- the waiting list

    /** A task starts from this account: it goes first in the list (the list of an earlier task stays after it). */
    synchronized void prepare(String seed) {
        for (int i = queue.size() - 1; i >= 0; i--) {
            if (queue.get(i).equalsIgnoreCase(seed)) {
                queue.remove(i);
            }
        }
        queue.add(0, seed);
        saveQueue();
    }

    synchronized String poll() {
        if (queue.isEmpty()) {
            return null;
        }
        String next = queue.remove(0);
        saveQueue();
        return next;
    }

    synchronized void pushFront(String name) {
        queue.add(0, name);
        saveQueue();
    }

    /** Added at the end of the search list unless it is already there or the list has its size (max). */
    synchronized boolean addToQueue(String name, int max) {
        if (queue.size() >= Math.min(max, QUEUE_MAX)) {
            return false;
        }
        for (String waiting : queue) {
            if (waiting.equalsIgnoreCase(name)) {
                return false;
            }
        }
        queue.add(name);
        saveQueue();
        return true;
    }

    /**
     * An account into the search list ahead of the ones there only to fill it (fillers, in lower case): when the list
     * has its size, the last of them makes room. False when it is there already or no room could be made.
     */
    synchronized boolean addAhead(String name, int max, Set<String> fillers) {
        int first = -1;
        for (int i = 0; i < queue.size(); i++) {
            String waiting = queue.get(i);
            if (waiting.equalsIgnoreCase(name)) {
                return false;
            }
            if (first < 0 && fillers.contains(waiting.toLowerCase(Locale.ROOT))) {
                first = i;
            }
        }
        if (queue.size() >= Math.min(max, QUEUE_MAX)) {
            if (first < 0) {
                return false;
            }
            for (int i = queue.size() - 1; i >= first; i--) {
                if (fillers.remove(queue.get(i).toLowerCase(Locale.ROOT))) {
                    queue.remove(i);
                    break;
                }
            }
        }
        queue.add(first < 0 ? queue.size() : first, name);
        saveQueue();
        return true;
    }

    synchronized void saveQueue() {
        File list = file("queue.json");
        if (list.isFile() && list.length() > 2) {
            copy(list, file("queue.json.bak"));
        }
        writeAtomic(list, new JSONArray(queue).toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The search list as the user edited it, in their order (the list before stays in queue.json.bak). */
    synchronized void replaceQueue(List<String> names) {
        queue.clear();
        queue.addAll(names);
        saveQueue();
    }

    /** The search list's usernames, in their order (a copy). */
    synchronized List<String> queueSnapshot() {
        return new ArrayList<>(queue);
    }

    synchronized int queueSize() {
        return queue.size();
    }

    // ---------------------------------------------------------------- checked and extracted accounts

    synchronized boolean isChecked(String name) {
        return checked.contains(name);
    }

    synchronized void addChecked(String name) {
        if (checked.add(name)) {
            append(file("checked.txt"), name + "\n");
        }
    }

    synchronized int checkedCount() {
        return checked.size();
    }

    synchronized boolean isGoldChecked(String name) {
        return goldChecked.contains(name.toLowerCase(Locale.ROOT));
    }

    synchronized void addGoldChecked(String name) {
        if (goldChecked.add(name.toLowerCase(Locale.ROOT))) {
            append(file("gold_checked.txt"), name.toLowerCase(Locale.ROOT) + "\n");
        }
    }

    synchronized boolean isExtracted(String name) {
        return extracted.contains(name.toLowerCase(Locale.ROOT));
    }

    synchronized int extractedCount() {
        return extracted.size();
    }

    // ---------------------------------------------------------------- every username read

    /** Adds the accounts ({username, name, bio}) not yet in the file, never twice whatever the case. How many were new. */
    synchronized int addCollected(List<String[]> accounts) {
        StringBuilder fresh = new StringBuilder();
        int added = 0;
        for (String[] account : accounts) {
            String name = account[0];
            if (name != null && !name.isEmpty() && collected.add(name.toLowerCase(Locale.ROOT))) {
                fresh.append(Text.csvRow(account));
                added++;
            }
        }
        if (added > 0) {
            File csv = file(COLLECTED);
            if (!csv.isFile() || csv.length() == 0) {
                fresh.insert(0, "\uFEFF" + Text.csvRow(COLLECTED_HEADER));   // (the mark lets Excel read the Arabic)
            }
            append(csv, fresh.toString());
        }
        return added;
    }

    synchronized int collectedCount() {
        return collected.size();
    }

    /** The verified accounts' file (CSV: username, name, bio), as it is. */
    synchronized void copyCollected(OutputStream out) throws IOException {
        try (InputStream in = new FileInputStream(file(COLLECTED))) {
            byte[] buffer = new byte[16 * 1024];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
        }
    }

    /** The username in a CSV row's first cell, or null (the header, a broken line). */
    private static String usernameIn(String line) {
        String row = line.startsWith("\uFEFF") ? line.substring(1) : line;
        int end = row.startsWith("\"") ? row.indexOf('"', 1) : -1;
        String name = end > 1 ? row.substring(1, end) : null;
        return name != null && name.matches("[A-Za-z0-9_]{1,15}") ? name : null;
    }

    // ---------------------------------------------------------------- results

    synchronized void addResult(String username, String name, String bio, String location, String country,
                                String image, String foundVia) {
        appendRow(username, username, name, bio, location, country, "https://x.com/" + username, image, foundVia, now());
    }

    /** A keyword task's account (crypto, business people); country is null when it was not read. */
    synchronized void addCryptoResult(String username, String name, String bio, long followers, long following,
                                      String image, String foundVia, String country) {
        if (country == null) {
            appendRow(username, username, name, bio, String.valueOf(followers), String.valueOf(following),
                "https://x.com/" + username, image, foundVia, now());
        } else {
            appendRow(username, username, name, bio, String.valueOf(followers), String.valueOf(following),
                "https://x.com/" + username, image, foundVia, now(), country);
        }
    }

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
    }

    private void appendRow(String username, String... cells) {
        File csv = file("results.csv");
        StringBuilder out = new StringBuilder();
        if (!csv.isFile() || csv.length() == 0) {
            out.append('﻿').append(Text.csvRow(header));       // (the mark lets Excel read the Arabic)
        }
        out.append(Text.csvRow(cells));
        append(csv, out.toString());
        results++;
        String key = username.toLowerCase(Locale.ROOT);
        if (extracted.add(key)) {
            append(file("extracted.txt"), key + "\n");
        }
    }

    synchronized int resultCount() {
        return results;
    }

    /**
     * The results as the user edited them, in their order: the rows of the names kept stay as they are, names that
     * were not in the results are added with their link ("يدوي"), and removed ones go (they stay extracted, so they are
     * not extracted again). results.csv.bak keeps the file before. Gives {kept, added}.
     */
    synchronized int[] replaceResults(List<String> names) {
        File csv = file("results.csv");
        Map<String, String> rows = new LinkedHashMap<>();
        for (String line : readLines(csv)) {
            String row = line.startsWith("\uFEFF") ? line.substring(1) : line;
            int end = row.startsWith("\"") ? row.indexOf('"', 1) : -1;
            if (end > 1) {
                String name = row.substring(1, end);
                if (name.matches("[A-Za-z0-9_]{1,15}")) {
                    rows.put(name.toLowerCase(Locale.ROOT), row);
                }
            }
        }
        StringBuilder out = new StringBuilder().append('\uFEFF').append(Text.csvRow(header));
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
        int kept = 0;
        int added = 0;
        for (String name : names) {
            String key = name.toLowerCase(Locale.ROOT);
            String row = rows.remove(key);
            if (row != null) {
                out.append(row).append("\r\n");
                kept++;
            } else {
                out.append(Text.csvRow(name, "", "", "", "", "https://x.com/" + name, "", "يدوي", time));
                added++;
                if (extracted.add(key)) {
                    append(file("extracted.txt"), key + "\n");
                }
            }
        }
        if (csv.isFile()) {
            copy(csv, file("results.csv.bak"));
        }
        writeAtomic(csv, out.toString().getBytes(StandardCharsets.UTF_8));
        results = kept + added;
        return new int[] {kept, added};
    }

    /** The usernames in the results file, in their order. */
    synchronized List<String> resultUsernames() {
        List<String> names = new ArrayList<>();
        for (String line : readLines(file("results.csv"))) {
            String row = line.startsWith("﻿") ? line.substring(1) : line;
            int end = row.startsWith("\"") ? row.indexOf('"', 1) : -1;
            if (end > 1) {
                String name = row.substring(1, end);
                if (name.matches("[A-Za-z0-9_]{1,15}")) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    synchronized void copyResults(OutputStream out) throws IOException {
        try (InputStream in = new FileInputStream(file("results.csv"))) {
            byte[] buffer = new byte[16 * 1024];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
        }
    }

    /** A copy of the results to share, under a name with the date (the shared folder keeps only this one). */
    synchronized File shareCopy(String base) throws IOException {
        File folder = ResultsProvider.folder(dir);
        File[] old = folder.listFiles();
        if (old != null) {
            for (File f : old) {
                f.delete();
            }
        }
        File copy = new File(folder, base + "-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".csv");
        try (OutputStream out = new FileOutputStream(copy)) {
            copyResults(out);
        }
        return copy;
    }

    /** The results go (and these accounts may be extracted again later). */
    synchronized void clearResults() {
        file("results.csv").delete();
        file("extracted.txt").delete();
        extracted.clear();
        results = 0;
    }

    /** The waiting list and the checked accounts go: the next task searches from the start. */
    synchronized void clearSearch() {
        queue.clear();
        checked.clear();
        goldChecked.clear();
        file("queue.json").delete();
        file("queue.json.bak").delete();
        file("checked.txt").delete();
        file("gold_checked.txt").delete();
    }

    // ---------------------------------------------------------------- files

    private static List<String> readJsonList(File f) {
        if (!f.isFile()) {
            return null;
        }
        try {
            JSONArray a = new JSONArray(new String(readAll(f), StandardCharsets.UTF_8));
            List<String> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return out;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<>();
        if (!f.isFile()) {
            return out;
        }
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (!line.trim().isEmpty()) {
                    out.add(line.trim());
                }
            }
        } catch (IOException ignore) {
            // (what was read stays)
        }
        return out;
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int at = 0;
            for (int n; at < data.length && (n = in.read(data, at, data.length - at)) > 0; ) {
                at += n;
            }
            return data;
        }
    }

    private static void append(File f, String text) {
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            Engine.log("⚠️ تعذّر الحفظ في " + f.getName() + ": " + e.getMessage());
        }
    }

    /** Written beside, then put in place: a cut in the middle never leaves half a file. */
    private static void writeAtomic(File f, byte[] data) {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        } catch (IOException e) {
            Engine.log("⚠️ تعذّر حفظ " + f.getName() + ": " + e.getMessage());
            return;
        }
        if (!tmp.renameTo(f)) {
            Engine.log("⚠️ تعذّر حفظ " + f.getName());
        }
    }

    private static void copy(File from, File to) {
        try {
            writeAtomic(to, readAll(from));
        } catch (IOException ignore) {
            // (only the backup copy)
        }
    }
}
