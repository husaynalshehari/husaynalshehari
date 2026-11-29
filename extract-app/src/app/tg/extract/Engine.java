package app.tg.extract;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * One extraction task at a time, on its own thread: the original script's steps and pauses, in the app's browser,
 * with everything kept on the phone. From the start account, it opens its verified followers (scrolling down the
 * whole list), reads the country of the followers on their «About» page, and keeps the gold-verified ones of the
 * chosen countries. The search goes on from the followers of the accounts in the search list: a list of accounts of
 * those countries kept at its size (50 unless chosen otherwise). While the list is short of its size, every
 * follower's country is read to fill it; once it is full, only the gold-verified followers' «About» page is opened.
 * Each account the search takes from the list is made up for by the next one found.
 */
final class Engine {
    private Engine() {
    }

    // How far down a followers' page is read.
    /** The most accounts read from one list (the user's choice, 2000 unless changed). */
    static volatile int maxPerList = 2000;
    /** A gold account is kept only with fewer followers than this (0: no limit). */
    static volatile int goldMaxFollowers = 10_000;
    /** The followers counts read in this task (each account's is read once). */
    private static final Map<String, Long> followerCounts = new HashMap<>();
    private static final int QUIET_ROUNDS = 4;              // (scrolls in a row with no one new: the list's end)
    private static final int QUIET_ROUNDS_LOADING = 8;      // (the same while X still shows it is loading)

    // The original script's numbers.
    private static final long SCROLL_DELAY = 5_000;
    private static final int NO_LOCATION_PAUSE = 3;
    private static final int NO_LOCATION_CHECK = 5;
    private static final int NO_LOCATION_STOP = 10;
    private static final int NAV_FAIL_PAUSE = 3;
    private static final int NAV_FAIL_LONG_PAUSE = 6;
    private static final long NAV_FAIL_SHORT_WAIT = 60_000;
    private static final long NAV_FAIL_LONG_WAIT = 3_600_000;

    // What opening a page gave.
    private static final int OK = 0;
    private static final int EMPTY = 1;
    private static final int FAILED = 2;
    private static final int SIGNED_OUT = 3;
    private static final int LOCKED = 4;

    private static final String SIGNED_OUT_END = "🔴 الجلسة منتهية - سجّل الدخول من جديد ثم ابدأ";
    private static final String LOCKED_END = "🔴 طلبت X التحقق من الحساب - افتح «المتصفح» وأكمل التحقق، ثم ابدأ من جديد";

    static volatile boolean running;
    static volatile boolean stopping;
    static volatile Runnable listener;
    static volatile String status = "جاهز";
    static volatile int done;
    static volatile int target;
    /** The search list's size (the user's choice, 50 unless changed). */
    static volatile int pool = 50;
    /** Which list is read: 0 the verified followers, 1 whom the account follows, 2 all its followers. */
    static volatile int source;
    /** The running (or last) task's kind: 0 gold accounts, 1 crypto, 2 business people. */
    static volatile int taskKind;

    /** A keyword task's choices (Crypto, business people). */
    static final class KeywordJob {
        int kind = 1;                                           // (its page: 1 crypto, 2 business people, 3 verified)
        String title = "crypto";
        List<Pattern> words = new ArrayList<>();                // (none: any bio)
        long min;
        long max;                                               // (0: no limit)
        boolean followersMore;
        int badge;                                              // (0 any, 1 any verified, 2 blue, 3 gold)
        Set<String> countries = new HashSet<>();                // (empty: the country is not read)
    }

    private static KeywordJob job = new KeywordJob();
    /** The accounts one direct request asks for: 100 (X's most), 20 if X refuses as many. */
    private static int pageCap = 100;
    /** The log said once in the task that X sent the lists without bios. */
    private static boolean bioWarned;
    /** The pages X gave with 20 after refusing 100 (twice: 20 for the rest of the task). */
    private static int smallOnly;
    /** The lists read on the page since the direct way failed 3 times (it is tried again every 5). */
    private static int pageLists;
    /** The direct way's failures in a row (after 3 the page and its scrolling, the direct way tried again every 5 lists). */
    private static int directFails;
    /** How many accounts' countries are asked of X at once (halved, down to 1, when X asks to slow down). */
    private static int aboutParallel = 5;
    /** Countries asked ahead with the current account's, kept until their accounts come up (lower case; "" none). */
    private static final Map<String, String> aboutAhead = new HashMap<>();
    private static final String ABOUT_FAILED = "\u0000";       // (asked ahead, no answer: read on the page)
    /** The list being checked, the account at hand, and which of the next ones will need their country. */
    private static List<Cell> aheadCells;
    private static int aheadAt;
    private static java.util.function.Predicate<Cell> aheadWanted;
    /** X's numbers for the «About» requests from its last answers: its limit, what is left of it (-1: not known),
     *  and when it renews (epoch seconds). */
    private static long aboutLimit = -1;
    private static long aboutRemaining = -1;
    private static long aboutReset;
    /** The last country came from the ones asked ahead (no request for it: no pause after it). */
    private static boolean placeFromAhead;
    /** The direct «About» check's failures in a row (after 3 the task keeps to the «About» page). */
    private static int aboutFails;
    private static boolean aboutWorks;
    /** X's direct «no country»: 0-1 being checked against the page, 2 taken as is, -1 not trusted (task long). */
    private static int noneState;
    /** This task's query of each list (its id and features), and how many times its id was looked for. */
    private static final Map<String, JSONObject> ops = new HashMap<>();
    private static final Map<String, Integer> opTries = new HashMap<>();
    /** Failures in a row to open a list's page, in this task. */
    private static int navFails;
    private static Thread thread;
    private static Context app;
    private static final ArrayDeque<String> LOG = new ArrayDeque<>();
    private static final AtomicBoolean pendingChange = new AtomicBoolean();

    /** The task was stopped by the user: it unwinds from wherever it waits. */
    private static final class Stop extends RuntimeException {
        Stop() {
            super(null, null, false, false);
        }
    }

    private static final class Cell {
        String username;
        String name;
        String bio;
        String image;
        String badge;
        long followers = -1;                             // (-1: not known yet)
        long following = -1;
        boolean fromPage;                                // (read on the page: no bio nor counts)
        String location = "";                            // (what the profile itself says, not X's country)
    }

    /** Below this many accounts in its search list, a keyword task asks X the country of any account to fill it. */
    private static final int FILL_CHECK_BELOW = 5;

    /** The list with the accounts whose own written location names one of the countries first (likelier finds). */
    private static List<Cell> gulfFirst(List<Cell> cells, Set<String> countries) {
        List<Cell> first = new ArrayList<>();
        List<Cell> rest = new ArrayList<>();
        for (Cell cell : cells) {
            (Text.placeHint(cell.location, countries) != null ? first : rest).add(cell);
        }
        if (first.isEmpty()) {
            return cells;
        }
        log("      🧭 " + first.size() + " حساب موقعه المكتوب في الدول المختارة - يُفحصون أولًا");
        first.addAll(rest);
        return first;
    }

    // ---------------------------------------------------------------- start and stop

    static synchronized boolean start(Context context, Store store, String seed, int count, int listSize,
                                      Set<String> countries, boolean followingList, int perList, int maxFollowers) {
        if (running) {
            return false;
        }
        app = context.getApplicationContext();
        running = true;
        stopping = false;
        done = 0;
        target = count;
        pool = listSize;
        source = followingList ? 1 : 0;
        taskKind = 0;
        maxPerList = perList;
        goldMaxFollowers = maxFollowers;
        status = "يبدأ...";
        final Set<String> allowed = new HashSet<>(countries);
        thread = new Thread(() -> run(store, seed, count, listSize, allowed), "extract");
        thread.start();
        changed();
        return true;
    }

    /** A keyword task: accounts naming the words, with the badge, followers and (if chosen) countries asked. */
    static synchronized boolean startKeyword(Context context, Store store, String seed, int count, int listSize, int from,
                                             int perList, KeywordJob chosen) {
        if (running) {
            return false;
        }
        app = context.getApplicationContext();
        running = true;
        stopping = false;
        done = 0;
        target = count;
        pool = listSize;
        source = from;
        maxPerList = perList;
        job = chosen;
        taskKind = chosen.kind;
        status = "يبدأ...";
        thread = new Thread(() -> run(store, seed, count, listSize, new HashSet<String>()), "extract");
        thread.start();
        changed();
        return true;
    }

    /** Blue, gold or grey: any of X's badges. */
    private static boolean verified(String badge) {
        return "blue".equals(badge) || "gold".equals(badge) || "grey".equals(badge);
    }

    /** The list's verified accounts as their file keeps them: {username, name, bio}. */
    private static List<String[]> verifiedAccounts(List<Cell> cells) {
        List<String[]> accounts = new ArrayList<>();
        for (Cell cell : cells) {
            if (verified(cell.badge)) {
                accounts.add(new String[] {cell.username, cell.name, cell.bio});
            }
        }
        return accounts;
    }

    /** The account's followers within the keyword task's bounds (and above whom it follows, if asked). */
    private static boolean withinBounds(Cell user) {
        return user.followers >= job.min && (job.max <= 0 || user.followers <= job.max)
            && (!job.followersMore || user.followers > user.following);
    }

    private static boolean badgeWanted(String badge) {
        switch (job.badge) {
            case 1:
                return verified(badge);
            case 2:
                return "blue".equals(badge);
            case 3:
                return "gold".equals(badge);
            default:
                return true;
        }
    }

    private static String badgeRule() {
        return job.badge == 1 ? "موثّق فقط (أزرق أو ذهبي أو رمادي)" : job.badge == 2 ? "العلامة الزرقاء فقط"
            : job.badge == 3 ? "العلامة الذهبية فقط" : "الكل";
    }

    private static String countriesText(Set<String> codes) {
        StringBuilder names = new StringBuilder();
        for (String code : Text.CODES) {
            if (codes.contains(code)) {
                names.append(names.length() > 0 ? "، " : "").append(Text.nameOf(code));
            }
        }
        return names.toString();
    }

    /** What the location check of a keyword task's account told. */
    private static final class Place {
        String location;                                        // (null: it could not be told; "": none shown)
        String country;                                         // (the chosen country it names, or null)
        boolean crashed;                                        // (the browser was restarted: on to the next list)
        String end;                                             // (the task ends so)
    }

    /** The keyword task's accounts in a row whose location could not be told. */
    private static int placeMisses;

    /** A keyword task's account's country, with the gold task's care (a pause, the session's check, the stop). */
    private static Place placeOf(String user, Set<String> countries) {
        Place place = new Place();
        status("يفحص موقع @" + user);
        int before = Web.generation;
        String location = locationOf(user, false);
        if (Web.generation != before) {
            log("🔄 المتصفح انهار أثناء فحص الموقع - إعادة تشغيله...");
            log("✅ تم إعادة تشغيل المتصفح");
            placeMisses = 0;
            place.crashed = true;
            return place;
        }
        if (location != null) {
            placeMisses = 0;
            place.location = location;
            place.country = location.isEmpty() ? null : Text.countryOf(location, countries);
            return place;
        }
        placeMisses++;
        log("      ❌ @" + user + " - تعذّر قراءة الموقع (متتالي: " + placeMisses + ")");
        if (placeMisses >= NO_LOCATION_STOP) {
            log("🔴 إيقاف - " + placeMisses + " بدون موقع متتالية");
            place.end = "🔴 توقفت المهمة: " + placeMisses + " حسابات متتالية تعذّرت قراءة موقعها - " + done + "/" + target;
            return place;
        }
        if (placeMisses >= NO_LOCATION_CHECK) {
            log("⚠️ " + placeMisses + " بدون موقع - التحقق من الجلسة...");
            int session = checkSession();
            if (session == FAILED) {
                log("🔄 إعادة تشغيل المتصفح...");
                freshBrowser();
                placeMisses = 0;
                place.crashed = true;
                return place;
            }
            if (session == SIGNED_OUT || session == LOCKED) {
                place.end = session == LOCKED ? LOCKED_END : SIGNED_OUT_END;
                return place;
            }
            log("✅ الجلسة صالحة - متابعة");
            placeMisses = 0;
        } else if (placeMisses == NO_LOCATION_PAUSE) {
            log("⏸️ توقف دقيقة (" + NO_LOCATION_PAUSE + " بدون موقع)...");
            pause(60_000);
            log("▶️ استئناف...");
        }
        sleep(2_000);
        return place;
    }

    /**
     * A keyword task: from the list of each account in the search list, the accounts that name the words in their
     * username, name or bio, with the badge and followers asked; their country is read last (the slowest step), and
     * only when countries were chosen. Accounts that match widen the search. With countries, the matching ones go
     * first in the search list, and while it is short of its size any account of those countries fills it.
     */
    private static String extractKeyword(Store store, String seed, int count, int listSize) {
        boolean placed = !job.countries.isEmpty();
        log("🔍 بدء استخراج " + count + " حساب (" + job.title + ") من @" + seed + " (" + sourceName() + ")");
        log("📋 المفحوصون مسبقًا: " + store.checkedCount() + " | قائمة البحث: " + store.queueSize() + "/" + listSize
            + " | الحد لكل قائمة: " + maxPerList);
        log("📏 المتابعون من " + job.min + " إلى " + (job.max > 0 ? String.valueOf(job.max) : "بلا حد")
            + (job.followersMore ? " | ومتابعوه أكثر ممن يتابعهم" : ""));
        log("🔖 التوثيق: " + badgeRule() + (placed ? " | الدول: " + countriesText(job.countries) : ""));
        if (placed) {
            log("🔎 قائمة البحث: حسابات " + job.title + " المطابقة أولًا، وإن نقصت تُملأ بأي حساب من الدول المختارة");
        }
        if (!Web.onMain(Web::loggedIn, 5_000, false)) {
            return "🔴 لم تسجّل الدخول - اضغط «تسجيل الدخول» أولًا";
        }
        store.prepare(seed);
        resetTask();
        placeMisses = 0;
        Set<String> fillers = new HashSet<>();                  // (in the search list only to fill it, lower case)
        Boolean listFull = null;
        int checkedNow = 0;
        int duplicates = 0;
        int cached = 0;
        int notMatching = 0;
        int notVerified = 0;
        int outside = 0;
        int elsewhere = 0;
        int unknown = 0;
        int filled = 0;
        while (done < count) {
            checkStop();
            String current = store.poll();
            if (current == null) {
                break;
            }
            fillers.remove(current.toLowerCase(Locale.ROOT));
            ListRead read = readList(store, current);
            if (read.end != null) {
                return read.end;
            }
            if (read.crashed) {
                placeMisses = 0;
            }
            if (read.cells == null) {
                continue;
            }
            List<Cell> cells = read.cells;
            int fresh = store.addCollected(verifiedAccounts(cells));
            log("      📜 جُمع " + cells.size() + " حساب من القائمة | 🗂️ +" + fresh + " جديد في ملف الحسابات الموثّقة");
            int found = 0;
            if (placed) {
                cells = gulfFirst(cells, job.countries);
            }
            aboutAhead.clear();
            aheadCells = placed ? cells : null;
            aheadWanted = cell -> {                             // (what the loop below will ask the country of)
                if (store.isExtracted(cell.username) || store.isChecked(cell.username)) {
                    return false;
                }
                if (store.queueSize() < Math.min(listSize, FILL_CHECK_BELOW)) {
                    return true;
                }
                return badgeWanted(cell.badge) && !cell.fromPage && cell.followers >= 0 && withinBounds(cell)
                    && (job.words.isEmpty() || Text.mentions(cell.username + " " + cell.name + " " + cell.bio, job.words));
            };
            for (int index = 0; index < cells.size(); index++) {
                Cell user = cells.get(index);
                aheadAt = index;
                checkStop();
                if (store.isExtracted(user.username)) {
                    duplicates++;
                    continue;
                }
                if (store.isChecked(user.username)) {
                    cached++;
                    continue;
                }
                // While the search list is short of its size, accounts whose own written location names a chosen
                // country fill it (no request for them); X is asked the country of others only when it is nearly empty.
                boolean notFull = placed && store.queueSize() < listSize;
                boolean filling = placed && store.queueSize() < Math.min(listSize, FILL_CHECK_BELOW);
                if (placed && (listFull == null || listFull == filling)) {
                    listFull = !filling;
                    log(filling
                        ? "      🔎 قائمة البحث " + store.queueSize() + "/" + listSize + " تكاد تخلص - يُفحص موقع كل الحسابات لملئها"
                        : "      📋 قائمة البحث " + store.queueSize() + "/" + listSize + " - يُفحص موقع حسابات " + job.title
                            + " المطابقة فقط، وتُملأ القائمة بمن موقعه المكتوب في الدول المختارة");
                }
                boolean badgeOk = badgeWanted(user.badge);
                boolean needData = user.fromPage || user.followers < 0;
                boolean kept = true;
                if (!badgeOk && needData) {
                    notVerified++;                              // (nothing asked from X for one that cannot be kept)
                    if (!filling) {
                        continue;
                    }
                    kept = false;
                } else {
                    if (needData) {                             // (no bio nor counts in hand: the account's data)
                        status("يقرأ بيانات @" + user.username);
                        JSONObject data = userData(user.username);
                        sleep(1_000);
                        if (data == null || data.optLong("followers", -1) < 0) {
                            unknown++;                          // (not counted as checked: tried again later)
                            continue;
                        }
                        user.bio = data.optString("bio", "");
                        if (user.name == null || user.name.isEmpty()) {
                            user.name = data.optString("name", user.username);
                        }
                        user.followers = data.optLong("followers", -1);
                        user.following = data.optLong("following", -1);
                    }
                    if (!job.words.isEmpty() && !Text.mentions(user.username + " " + user.name + " " + user.bio, job.words)) {
                        notMatching++;
                        kept = false;
                    } else {
                        if (!placed && store.addToQueue(user.username, listSize)) {
                            log("      ➕ @" + user.username + " - أُضيف لقائمة البحث (" + store.queueSize() + "/" + listSize + ")");
                        }
                        if (!badgeOk) {
                            notVerified++;                      // (it may widen the search, but it is not kept)
                            kept = false;
                        } else if (!withinBounds(user)) {
                            outside++;
                            kept = false;
                            log("      ⏭️ @" + user.username + " - " + job.title + " | متابعوه " + user.followers + " | يتابع "
                                + user.following + " (خارج الشروط)");
                        }
                    }
                }
                checkedNow++;
                if (!kept) {
                    String written = notFull ? Text.placeHint(user.location, job.countries) : null;
                    if (written != null) {                      // (its own written location: nothing asked of X)
                        store.addChecked(user.username);
                        if (store.addToQueue(user.username, listSize)) {
                            fillers.add(user.username.toLowerCase(Locale.ROOT));
                            filled++;
                            log("      ➕ @" + user.username + " - موقعه المكتوب: " + user.location + "، أُضيف لملء قائمة البحث ("
                                + store.queueSize() + "/" + listSize + ")");
                        }
                        continue;
                    }
                    if (!filling) {
                        store.addChecked(user.username);
                        continue;
                    }
                    // The search list is nearly empty: an account of the chosen countries fills it, whatever it is.
                    Place place = placeOf(user.username, job.countries);
                    if (place.end != null) {
                        return place.end;
                    }
                    if (place.crashed) {
                        break;
                    }
                    if (place.location == null) {
                        continue;                               // (not counted as checked: read again later)
                    }
                    store.addChecked(user.username);
                    if (place.country != null && store.addToQueue(user.username, listSize)) {
                        fillers.add(user.username.toLowerCase(Locale.ROOT));
                        filled++;
                        log("      ➕ @" + user.username + " - من " + Text.nameOf(place.country) + "، أُضيف لملء قائمة البحث ("
                            + store.queueSize() + "/" + listSize + ")");
                    }
                    sleep(placeFromAhead ? 300 : 2_000);
                    continue;
                }
                String countryName = null;
                if (placed) {
                    Place place = placeOf(user.username, job.countries);
                    if (place.end != null) {
                        return place.end;
                    }
                    if (place.crashed) {
                        break;
                    }
                    if (place.location == null) {
                        continue;                               // (not counted as checked: read again later)
                    }
                    store.addChecked(user.username);
                    if (place.country == null) {
                        elsewhere++;
                        log("      ❌ @" + user.username + " - " + job.title + "، "
                            + (place.location.isEmpty() ? "لا يوجد موقع مذكور" : place.location));
                        sleep(placeFromAhead ? 300 : 2_000);
                        continue;
                    }
                    countryName = Text.nameOf(place.country);
                    if (store.addAhead(user.username, listSize, fillers)) {
                        log("      ➕ @" + user.username + " - أُضيف لقائمة البحث قبل حسابات الملء (" + store.queueSize() + "/"
                            + listSize + ")");
                    }
                } else {
                    store.addChecked(user.username);
                }
                if (done >= count) {
                    break;
                }
                store.addCryptoResult(user.username, user.name, user.bio, user.followers, user.following, user.image,
                    current, countryName);
                done++;
                found++;
                log("      ✅ @" + user.username + " - " + job.title + " " + badgeName(user.badge)
                    + (countryName != null ? " من " + countryName : "") + " | متابعوه " + user.followers + " | يتابع "
                    + user.following + " - تم الاستخراج (" + done + "/" + count + ")");
                if (placed) {
                    sleep(placeFromAhead ? 300 : 2_000);
                }
            }
            if (found > 0) {
                log("      ✅ الإجمالي: " + done + "/" + count);
            }
            log("   📊 قائمة البحث: " + store.queueSize() + "/" + listSize + " | مكرر: " + duplicates + " | لا يطابق: "
                + notMatching + " | غير موثّق: " + notVerified + " | خارج الشروط: " + outside
                + (placed ? " | خارج الدول: " + elsewhere + " | ملء القائمة: " + filled : "") + " | تعذّرت بياناته: " + unknown
                + " | مفحوص: " + store.checkedCount() + " | مؤقت: " + cached);
            sleep(SCROLL_DELAY);
        }
        if (done >= count) {
            return "✅ اكتملت - " + done + "/" + count + " من " + checkedNow + " مفحوص";
        }
        return "✅ انتهت قائمة البحث - " + done + "/" + count + " من " + checkedNow + " مفحوص";
    }

    static synchronized void stop() {
        if (!running || stopping) {
            return;
        }
        stopping = true;
        status = "يتوقف...";
        if (thread != null) {
            thread.interrupt();
        }
        changed();
    }

    private static void run(Store store, String seed, int count, int listSize, Set<String> allowed) {
        WorkService.start(app);
        Web.onMain(() -> {
            Web.taskStarted();
            return true;
        }, 5_000, false);
        String end;
        try {
            end = taskKind == 0 ? extract(store, seed, count, listSize, allowed) : extractKeyword(store, seed, count, listSize);
        } catch (Stop stop) {
            end = "⛔ أُوقفت المهمة - " + done + "/" + count;
        } catch (Throwable t) {
            end = "❌ خطأ في الاستخراج: " + t;
        }
        Thread.interrupted();                                   // (a stop's interruption is over)
        store.saveQueue();
        log(end);
        status = end;
        Web.onMain(() -> {
            Web.taskEnded();
            return true;
        }, 5_000, false);
        synchronized (Engine.class) {
            running = false;
            stopping = false;
            thread = null;
        }
        WorkService.stop(app);
        WorkService.done(app, end);
        changed();
    }

    // ---------------------------------------------------------------- the task (the script's extract_users)

    private static String extract(Store store, String seed, int count, int listSize, Set<String> allowed) {
        log("🔍 بدء استخراج " + count + " حساب ذهبي من @" + seed
            + " (" + sourceName() + ")");
        log("📋 المفحوصون مسبقًا: " + store.checkedCount() + " | قائمة البحث: " + store.queueSize() + "/" + listSize
            + " | الحد لكل قائمة: " + maxPerList);
        if (goldMaxFollowers > 0) {
            log("📏 تُحفظ الحسابات الذهبية التي متابعوها أقل من " + goldMaxFollowers + " فقط");
        }
        if (!Web.onMain(Web::loggedIn, 5_000, false)) {
            return "🔴 لم تسجّل الدخول - اضغط «تسجيل الدخول» أولًا";
        }
        store.prepare(seed);
        resetTask();
        int checkedNow = 0;
        int duplicates = 0;
        int notGold = 0;
        int cached = 0;
        int unopened = 0;
        int overLimit = 0;
        int noLocation = 0;
        Boolean listFull = null;                                // (the search list's state last told in the log)

        while (done < count) {
            checkStop();
            String current = store.poll();
            if (current == null) {
                break;
            }
            ListRead read = readList(store, current);
            if (read.end != null) {
                return read.end;
            }
            if (read.crashed) {
                noLocation = 0;
            }
            if (read.cells == null) {
                continue;
            }
            List<Cell> cells = read.cells;
            int gold = 0;
            int goldDone = 0;
            int goldSeen = 0;
            for (Cell cell : cells) {
                if ("gold".equals(cell.badge)) {
                    gold++;
                    if (store.isExtracted(cell.username)) {
                        goldDone++;
                    } else if (store.isGoldChecked(cell.username)) {
                        goldSeen++;
                    }
                }
            }
            log("      📜 جُمع " + cells.size() + " حساب من القائمة | 🟡 الذهبية: " + gold
                + (gold > 0 ? " (جديدة: " + (gold - goldDone - goldSeen) + "، مستخرجة سابقًا: " + goldDone
                + "، فُحص موقعها سابقًا: " + goldSeen + ")" : ""));
            int fresh = store.addCollected(verifiedAccounts(cells));
            log("      🗂️ ملف الحسابات الموثّقة: +" + fresh + " جديد (المجموع " + store.collectedCount() + " بلا تكرار)");

            int found = 0;
            int unopenedHere = 0;
            cells = gulfFirst(cells, allowed);
            aboutAhead.clear();
            aheadCells = cells;
            aheadWanted = cell -> {                             // (what the loop below will ask the country of)
                if (store.isExtracted(cell.username)) {
                    return false;
                }
                boolean goldCell = "gold".equals(cell.badge);
                if (goldCell ? store.isGoldChecked(cell.username) : store.isChecked(cell.username)) {
                    return false;
                }
                return store.queueSize() < listSize
                    || (goldCell && (goldMaxFollowers <= 0 || cell.followers < 0 || cell.followers < goldMaxFollowers));
            };
            for (int index = 0; index < cells.size(); index++) {
                Cell user = cells.get(index);
                aheadAt = index;
                checkStop();
                boolean filling = store.queueSize() < listSize;
                listFull = tellList(listFull, !filling, store.queueSize(), listSize);
                if (store.isExtracted(user.username)) {
                    duplicates++;
                    continue;
                }
                boolean isGold = "gold".equals(user.badge);
                if (isGold ? store.isGoldChecked(user.username) : store.isChecked(user.username)) {
                    cached++;
                    continue;
                }
                // A gold account is wanted only with fewer followers than the limit (when there is one).
                boolean wanted = isGold;
                long followers = -1;
                if (isGold && goldMaxFollowers > 0) {
                    followers = followersOf(user);
                    wanted = followers >= 0 && followers < goldMaxFollowers;
                    if (!wanted) {
                        overLimit++;
                        log(followers < 0
                            ? "      ⚠️ @" + user.username + " - ذهبي، تعذّر معرفة عدد متابعيه (تخطي)"
                            : "      ⏭️ @" + user.username + " - ذهبي متابعوه " + followers + " (الحد أقل من "
                                + goldMaxFollowers + ") - تخطي");
                    }
                }
                if (!filling && !wanted) {
                    if (!isGold) {
                        unopenedHere++;                         // (the list is full: only wanted gold ones are opened)
                    }
                    continue;
                }
                checkedNow++;
                status("يفحص @" + user.username);

                int before = Web.generation;
                String location = locationOf(user.username, wanted);
                if (Web.generation != before) {
                    log("🔄 المتصفح انهار أثناء فحص الموقع - إعادة تشغيله...");
                    log("✅ تم إعادة تشغيل المتصفح");
                    noLocation = 0;
                    break;
                }
                if (location != null) {                         // (read for sure: not asked again; else retried later)
                    store.addChecked(user.username);
                    if (wanted) {
                        store.addGoldChecked(user.username);
                    }
                }
                String country = location == null || location.isEmpty() ? null : Text.countryOf(location, allowed);

                if (country != null) {
                    noLocation = 0;
                    log("      ✓ @" + user.username + " - الموقع: " + location + " | الشارة: " + badgeName(user.badge));
                    // An account of the chosen countries joins the search list while the list is short of its size.
                    if (store.addToQueue(user.username, listSize)) {
                        log("      ➕ @" + user.username + " - أُضيف لقائمة البحث (" + store.queueSize() + "/" + listSize + ")");
                    }
                    if (!wanted) {
                        if (!isGold) {
                            notGold++;
                            log("      ⏭️ @" + user.username + " - ليس ذهبي (تخطي)");
                        }
                        sleep(placeFromAhead ? 300 : 3_000);
                        continue;
                    }
                    if (done >= count) {
                        break;
                    }
                    store.addResult(user.username, user.name, user.bio, location, Text.nameOf(country), user.image, current);
                    done++;
                    found++;
                    log("      ✅ @" + user.username + " - ذهبي من " + Text.nameOf(country) + " - تم الاستخراج (" + done + "/" + count + ")"
                        + (followers >= 0 ? " | متابعوه " + followers : ""));
                } else if (location != null && location.isEmpty()) {
                    noLocation = 0;                             // (X answered for it: the session is fine)
                    log("      ⚪ @" + user.username + " - لا يوجد موقع مذكور");
                } else if (location != null) {
                    noLocation = 0;
                    log("      ❌ @" + user.username + " - " + location);
                } else {
                    noLocation++;
                    log("      ❌ @" + user.username + " - تعذّر قراءة الموقع (متتالي: " + noLocation + ")");
                    if (noLocation >= NO_LOCATION_STOP) {
                        log("🔴 إيقاف - " + noLocation + " بدون موقع متتالية");
                        return "🔴 توقفت المهمة: " + noLocation + " حسابات متتالية بلا موقع - " + done + "/" + count;
                    } else if (noLocation >= NO_LOCATION_CHECK) {
                        log("⚠️ " + noLocation + " بدون موقع - التحقق من الجلسة...");
                        int session = checkSession();
                        if (session == FAILED) {
                            log("🔄 إعادة تشغيل المتصفح...");
                            freshBrowser();
                            noLocation = 0;
                            break;
                        }
                        if (session == SIGNED_OUT || session == LOCKED) {
                            log("🔴 الجلسة منتهية - إيقاف");
                            return session == LOCKED ? LOCKED_END : SIGNED_OUT_END;
                        }
                        log("✅ الجلسة صالحة - متابعة");
                        noLocation = 0;
                    } else if (noLocation == NO_LOCATION_PAUSE) {
                        log("⏸️ توقف دقيقة (" + NO_LOCATION_PAUSE + " بدون موقع)...");
                        pause(60_000);
                        log("▶️ استئناف...");
                    }
                }
                sleep(placeFromAhead ? 300 : 3_000);
            }

            if (unopenedHere > 0) {
                unopened += unopenedHere;
                log("      ⏭️ " + unopenedHere + " حساب غير ذهبي لم يُفتح موقعه (قائمة البحث مكتملة)");
            }
            if (found > 0) {
                log("      ✅ الإجمالي: " + done + "/" + count);
            }
            log("   📊 قائمة البحث: " + store.queueSize() + "/" + listSize + " | مكرر: " + duplicates
                + " | غير ذهبي: " + notGold + " | ذهبي فوق الحد: " + overLimit + " | بلا فتح: " + unopened + " | مفحوص: " + store.checkedCount()
                + " | مستخرج كليًا: " + store.extractedCount() + " | مؤقت: " + cached);
            sleep(SCROLL_DELAY);
        }
        if (done >= count) {
            return "✅ اكتملت - " + done + "/" + count + " من " + checkedNow + " مفحوص";
        }
        return "✅ انتهت قائمة البحث - " + done + "/" + count + " من " + checkedNow + " مفحوص";
    }

    /** The log says when the search list fills up and when it is short again (and what that changes). */
    private static Boolean tellList(Boolean before, boolean full, int size, int listSize) {
        if (before == null || before != full) {
            log(full
                ? "      📋 قائمة البحث مكتملة (" + size + "/" + listSize + ") - يُفتح موقع الحسابات الذهبية فقط"
                : "      🔎 قائمة البحث " + size + "/" + listSize + " - يُفحص موقع كل الحسابات حتى تكتمل");
        }
        return full;
    }

    // ---------------------------------------------------------------- pages

    /** The account's verified followers (the script: load, 7 s, then up to 60 s for the first account cell). */
    private static int openFollowers(String user) {
        String path = "/" + user + (source == 1 ? "/following" : source == 2 ? "/followers" : "/verified_followers");
        int opened = navigate("https://x.com" + path, path, 30_000);
        if (opened != OK) {
            return opened;
        }
        sleep(2_000);
        long end = SystemClock.elapsedRealtime() + 60_000;
        while (true) {
            Object value = evaluate(Scripts.CELLS, 5_000);
            if (value instanceof JSONObject) {
                JSONObject page = (JSONObject) value;
                int moved = signInState(page.optString("h"));
                if (moved != OK) {
                    return moved;
                }
                if (page.optInt("cells") > 0) {
                    return OK;
                }
                if (page.optBoolean("empty")) {
                    return EMPTY;
                }
            }
            if (SystemClock.elapsedRealtime() >= end) {
                return FAILED;
            }
            sleep(1_000);
        }
    }

    /**
     * The account's country, asked straight from X first and read on its «About» page if that does not tell. "" when
     * X shows no country for the account (nothing to wait for), null when it could not be told.
     */
    private static String locationOf(String user, boolean gold) {
        if (aboutFails < 3) {
            String direct = aboutDirect(user);
            if (direct != null && !direct.isEmpty()) {
                return direct;
            }
            if (direct != null && gold) {
                String page = locationFromPage(user);           // (what the task looks for: the page is read too)
                return page != null ? page : "";
            }
            if (direct != null) {                               // (X's data: no country for this account)
                if (noneState >= 2) {
                    return "";
                }
                if (noneState < 0) {
                    return locationFromPage(user);
                }
                // The task's first two such answers are checked against the page: if it shows a country after all,
                // a missing country is always checked on the page from then on.
                String page = locationFromPage(user);
                if (page != null && !page.isEmpty()) {
                    noneState = -1;
                    log("   ⚠️ صفحة «حول» أظهرت موقعًا لم يُظهره الفحص المباشر - تُفتح «حول» لكل حساب بلا موقع");
                    return page;
                }
                if (page != null && ++noneState == 2) {
                    log("   ✅ «لا يوجد موقع» من الفحص المباشر مطابق للصفحة - لا تُفتح «حول» لهذه الحسابات بعد الآن");
                }
                return "";
            }
        }
        return locationFromPage(user);
    }

    /**
     * The country from X's «About» data, asked with the page's session (no page load), together with the next
     * accounts of the list whose country will be needed (in parallel, aboutParallel at once): theirs are kept for when
     * they come up. X's own count of what is left of its limit is followed: at 0 the task waits for the limit to renew.
     * Null when X gave none for this account (then the «About» page is read). After 3 failures of every account asked,
     * in a row, it is not asked again in the task.
     */
    private static String aboutDirect(String user) {
        String key = user.toLowerCase(Locale.ROOT);
        placeFromAhead = aboutAhead.containsKey(key);
        if (placeFromAhead) {
            String known = aboutAhead.remove(key);
            return ABOUT_FAILED.equals(known) ? null : known;
        }
        for (int round = 0; ; round++) {
            if (aboutRemaining == 0) {                          // (X would refuse the next one: its limit renews first)
                waitForAboutLimit("   ⏸️ انتهى حد فحص الموقع عند X" + limitText());
            }
            int room = aboutRemaining > 0 ? (int) Math.min(aboutParallel, aboutRemaining) : aboutParallel;
            List<String> batch = new ArrayList<>();
            batch.add(user);
            if (aheadCells != null && aheadWanted != null) {
                for (int i = aheadAt + 1; i < aheadCells.size() && batch.size() < room; i++) {
                    Cell next = aheadCells.get(i);
                    String nextKey = next.username.toLowerCase(Locale.ROOT);
                    if (!nextKey.equals(key) && !aboutAhead.containsKey(nextKey) && !batch.contains(next.username)
                        && aheadWanted.test(next)) {
                        batch.add(next.username);
                    }
                }
            }
            status("يفحص موقع @" + user + (batch.size() > 1 ? " و" + (batch.size() - 1) + " بعده" : "")
                + (aboutRemaining >= 0 ? " | المتبقي من حد X: " + aboutRemaining : ""));
            JSONArray names = new JSONArray();
            for (String name : batch) {
                names.put(name);
            }
            evaluate(Scripts.START_FETCH_ABOUT_BATCH.replace("%USERNAMES%", names.toString()), 3_000);
            JSONObject results = null;
            for (int i = 0; i < 40; i++) {                      // (up to about 20 s)
                sleep(500);
                Object value = evaluate(Scripts.POLL_ABOUT_BATCH, 2_000);
                if (value instanceof String) {
                    try {
                        JSONObject poll = new JSONObject((String) value);
                        results = poll.optJSONObject("results");
                        if (poll.optInt("left", 1) <= 0) {
                            break;
                        }
                    } catch (JSONException e) {
                        // (asked again)
                    }
                }
            }
            int answered = 0;
            boolean slowDown = false;
            boolean mineKnown = false;
            String mine = null;
            String error = "لا رد";
            String said = "";
            long left = -1;
            for (String name : batch) {
                JSONObject result = results == null ? null : results.optJSONObject(name);
                if (result == null) {
                    continue;                                   // (no answer in time: asked again when it comes up)
                }
                JSONObject limits = result.optJSONObject("rl");
                if (limits != null) {
                    long remaining = limits.optLong("remaining", -1);
                    if (remaining >= 0 && (left < 0 || remaining < left)) {
                        left = remaining;
                        aboutReset = limits.optLong("reset", aboutReset);
                    }
                    if (limits.optLong("limit", -1) > 0) {
                        aboutLimit = limits.optLong("limit", -1);
                    }
                }
                boolean isMine = name.equalsIgnoreCase(user);
                if (!result.isNull("error")) {
                    error = result.optString("error", "خطأ");
                    if (error.contains("429")) {
                        slowDown = true;                        // (asked again after the wait)
                        said = xMessage(result.optString("detail", ""));
                    } else if (!isMine) {
                        aboutAhead.put(name.toLowerCase(Locale.ROOT), ABOUT_FAILED);
                    }
                    continue;
                }
                answered++;
                // (Android gives "null" as text for a JSON null: a missing country is never taken as a place)
                String country = result.isNull("country") ? "" : result.optString("country", "").trim();
                // X's «About» data without a country: none is shown for the account (""). Without the data at all,
                // the page is read instead (null).
                String place = !country.isEmpty() ? country : result.optBoolean("about") ? "" : null;
                if (isMine) {
                    mine = place;
                    mineKnown = true;
                } else {
                    aboutAhead.put(name.toLowerCase(Locale.ROOT), place == null ? ABOUT_FAILED : place);
                }
            }
            if (left >= 0) {
                aboutRemaining = left;
            }
            if (answered > 0) {
                aboutFails = 0;
                if (!aboutWorks) {
                    aboutWorks = true;
                    log("      ⚡ فحص الموقع المباشر يعمل (" + batch.size() + " حسابات في المرة)" + limitText());
                }
            }
            if (slowDown) {
                if (aboutRemaining == 0 && aboutReset > 0) {    // (X's limit is used up: wait until X renews it)
                    waitForAboutLimit("   ⏸️ X رفض: كثرة الطلبات (HTTP 429" + said + ")" + limitText());
                } else {                                        // (no numbers from X: fewer at once, after a minute)
                    aboutParallel = Math.max(1, aboutParallel / 2);
                    log("   ⏸️ X رفض: كثرة الطلبات (HTTP 429" + said + ")" + limitText() + " - توقف دقيقة، ثم "
                        + aboutParallel + " في المرة");
                    pause(60_000);
                    aboutRemaining = -1;
                }
                if (!mineKnown && round == 0) {
                    continue;                                   // (this account asked again, once)
                }
            }
            if (mineKnown) {
                return mine;
            }
            if (answered == 0 && !slowDown) {                   // (X asking to slow down is no failure of the way)
                aboutFails++;
                log("      ⚠️ فحص الموقع المباشر لـ @" + user + " فشل (" + error + ") - تُفتح صفحة «حول»");
                if (aboutFails == 3) {
                    log("   ↩️ فحص الموقع المباشر فشل 3 مرات متتالية - تُستخدم صفحة «حول» لبقية المهمة");
                }
            }
            return null;
        }
    }

    /** Waits until X's limit of «About» requests renews (X's time and 5 s, 1 to 16 minutes), then goes on. */
    private static void waitForAboutLimit(String why) {
        long wait = aboutReset > 0 ? aboutReset * 1000 - System.currentTimeMillis() + 5_000 : 60_000;
        wait = Math.max(60_000, Math.min(wait, 16 * 60_000));
        log(why + " - انتظار " + ((wait + 59_999) / 60_000) + " دقيقة حتى يتجدد الحد");
        pause(wait);
        aboutRemaining = -1;                                    // (known again from X's next answer)
    }

    /** X's numbers for the «About» requests, as the log shows them ("" when X gave none). */
    private static String limitText() {
        if (aboutLimit <= 0 && aboutRemaining < 0) {
            return "";
        }
        StringBuilder text = new StringBuilder(" | حد X: ").append(aboutLimit > 0 ? aboutLimit + " طلب" : "غير معروف");
        if (aboutRemaining >= 0) {
            text.append("، المتبقي ").append(aboutRemaining);
        }
        if (aboutReset > 0) {
            long minutes = Math.max(0, (aboutReset * 1000 - System.currentTimeMillis() + 59_999) / 60_000);
            text.append("، يتجدد بعد ").append(minutes).append(" دقيقة");
        }
        return text.toString();
    }

    /** X's message in an error's body ({"errors":[{"message":...}]}) as "، X: ..."; "" when there is none. */
    private static String xMessage(String body) {
        String message;
        try {
            JSONArray errors = new JSONObject(body).optJSONArray("errors");
            JSONObject first = errors == null ? null : errors.optJSONObject(0);
            message = first == null ? "" : first.optString("message", "");
        } catch (JSONException e) {
            message = body.trim();
        }
        message = message.replace('\n', ' ');
        if (message.length() > 80) {
            message = message.substring(0, 80);
        }
        return message.isEmpty() ? "" : "، X: " + message;
    }

    /**
     * The country on the account's «About» page, read as soon as the page shows it. "" when the page is there with
     * its details (the date joined...) but no country; null when it did not open or show its details in time.
     */
    private static String locationFromPage(String user) {
        placeFromAhead = false;
        String path = "/" + user + "/about";
        if (navigate("https://x.com" + path, path, 30_000) != OK) {
            return null;
        }
        long start = SystemClock.elapsedRealtime();
        int lastLength = -1;
        sleep(1_500);
        while (true) {
            Object value = evaluate(Scripts.LOCATION, 5_000);
            if (value instanceof JSONObject) {
                JSONObject page = (JSONObject) value;
                String location = page.isNull("loc") ? "" : page.optString("loc").trim();
                if (!location.isEmpty()) {
                    return location;
                }
                int length = page.optInt("len", -1);
                if (page.optBoolean("loaded") && length == lastLength) {
                    return "";                                  // (its details are there, no country: no use waiting)
                }
                lastLength = length;
            }
            if (SystemClock.elapsedRealtime() - start >= 8_000) {
                return null;
            }
            sleep(1_000);
        }
    }

    /** One account's list read: its accounts, or why there are none this time. */
    private static final class ListRead {
        List<Cell> cells;                                       // (null: nothing read from this account now)
        String end;                                             // (the task must end: signed out, locked)
        boolean crashed;                                        // (the browser was made anew meanwhile)
    }

    /** The account's list (the direct way first, else the page and its scrolling), with the original pauses. */
    private static ListRead readList(Store store, String current) {
        ListRead read = new ListRead();
        String listName = listName(current);
        List<Cell> cells = null;
        boolean again = directFails >= 3;
        if (!again || ++pageLists % 5 == 0) {                   // (after 3 failures in a row: tried again every 5 lists)
            log("   📂 استخراج " + listName + " (مباشر" + (again ? " - محاولة جديدة" : "") + ")...");
            status("يجلب " + listName + " مباشرة");
            cells = collectAllDirect(current);
            if (cells != null) {
                if (again) {
                    log("   ⚡ الطريقة المباشرة عادت تعمل");
                }
                directFails = 0;
            } else if (++directFails == 3) {
                log("   ↩️ الطريقة المباشرة فشلت 3 مرات متتالية - تُستخدم الصفحة والتمرير، وتُجرّب المباشرة كل 5 قوائم");
            }
        }
        if (cells == null) {
            // The page and its scrolling.
            log("   📂 استخراج " + listName + " (الصفحة والتمرير)...");
            status("يفتح " + listName);
            int generation = Web.generation;
            int page = openFollowers(current);
            if (Web.generation != generation) {
                log("🔄 المتصفح انهار - إعادة تشغيله...");
                log("✅ تم إعادة تشغيل المتصفح");
                store.pushFront(current);
                read.crashed = true;
                return read;
            }
            if (page == SIGNED_OUT || page == LOCKED) {
                store.pushFront(current);
                read.end = page == LOCKED ? LOCKED_END : SIGNED_OUT_END;
                return read;
            }
            if (page == EMPTY) {
                navFails = 0;
                log("      ⚪ القائمة فارغة: " + listName + " (تخطي)");
                sleep(SCROLL_DELAY);
                return read;
            }
            if (page == FAILED) {
                navFails++;
                log("      ⚠️ تخطي @" + current + " - فشل التحميل");
                log("      📉 فشل متتالي: " + navFails);
                if (navFails >= NAV_FAIL_LONG_PAUSE) {
                    log("🔴 " + navFails + " فشل متتالي - توقف ساعة كاملة...");
                    store.pushFront(current);
                    pause(NAV_FAIL_LONG_WAIT);
                    log("🔄 فتح متصفح جديد بعد التوقف الطويل...");
                    freshBrowser();
                    log("▶️ استئناف العمل...");
                    navFails = 0;
                } else if (navFails >= NAV_FAIL_PAUSE) {
                    log("⏸️ " + navFails + " فشل متتالي - توقف دقيقة + متصفح جديد...");
                    store.pushFront(current);
                    pause(NAV_FAIL_SHORT_WAIT);
                    freshBrowser();
                    log("▶️ استئناف العمل...");
                }
                return read;
            }
            navFails = 0;
            sleep(1_500);
            cells = collectAll(current, generation);
            if (Web.generation != generation) {
                log("🔄 المتصفح انهار أثناء الاستخراج - إعادة تشغيله...");
                store.pushFront(current);
                read.crashed = true;
                return read;
            }
            if (cells == null) {
                log("      ⚠️ تعذّر قراءة صفحة @" + current + " (تخطي)");
                return read;
            }
        } else if (cells.isEmpty()) {
            log("      ⚪ القائمة فارغة: " + listName + " (تخطي)");
            return read;
        }
        read.cells = cells;
        return read;
    }

    private static String listName(String user) {
        return source == 1 ? "من يتابعهم @" + user : source == 2 ? "كل متابعي @" + user : "متابعي @" + user + " الموثّقين";
    }

    private static String sourceName() {
        return source == 1 ? "ممن يتابعهم كل حساب" : source == 2 ? "من كل المتابعين" : "من المتابعين الموثّقين";
    }

    private static void resetTask() {
        directFails = 0;
        pageCap = 100;
        smallOnly = 0;
        aboutParallel = 5;
        aboutLimit = -1;
        aboutRemaining = -1;
        aboutReset = 0;
        aboutAhead.clear();
        aheadCells = null;
        aheadWanted = null;
        placeFromAhead = false;
        pageLists = 0;
        bioWarned = false;
        aboutFails = 0;
        aboutWorks = false;
        noneState = 0;
        navFails = 0;
        ops.clear();
        opTries.clear();
        followerCounts.clear();
    }

    /** The script's check_session: X's home page, and whether X sends it to signing in. */
    private static int checkSession() {
        log("🔐 جاري التحقق من صلاحية الجلسة...");
        int generation = Web.generation;
        if (!Web.onMain(Web::loggedIn, 5_000, false)) {
            log("❌ الجلسة منتهية");
            return SIGNED_OUT;
        }
        int opened = navigate("https://x.com/home", "/home", 30_000);
        if (Web.generation != generation) {
            log("🔴 المتصفح مغلق");
            return FAILED;
        }
        if (opened == SIGNED_OUT || opened == LOCKED) {
            log("❌ الجلسة منتهية");
            return opened;
        }
        sleep(5_000);
        Object value = evaluate(Scripts.READY, 3_000);
        String href = value instanceof JSONObject ? ((JSONObject) value).optString("h") : "";
        int state = signInState(href);
        if (state != OK) {
            log("❌ الجلسة منتهية");
            return state;
        }
        log("✅ الجلسة صالحة - " + href);
        return OK;
    }

    /** Loads the address and waits until the page there has loaded (or X sent it to signing in). */
    private static int navigate(String url, String path, long timeoutMs) {
        Web.load(url);
        String wanted = path.toLowerCase(Locale.ROOT);
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        sleep(500);
        while (true) {
            Object value = evaluate(Scripts.READY, 3_000);
            if (value instanceof JSONObject) {
                JSONObject page = (JSONObject) value;
                String href = page.optString("h");
                int moved = signInState(href);
                if (moved != OK) {
                    return moved;
                }
                String at = Web.pathOf(href);
                if (at != null && at.toLowerCase(Locale.ROOT).startsWith(wanted) && !"loading".equals(page.optString("s"))) {
                    return OK;
                }
            }
            if (SystemClock.elapsedRealtime() >= end) {
                return FAILED;
            }
            sleep(500);
        }
    }

    private static int signInState(String href) {
        String path = Web.pathOf(href);
        if (Web.isLockedPath(path)) {
            return LOCKED;
        }
        return Web.isSignInPath(path) ? SIGNED_OUT : OK;
    }

    private static List<Cell> collect() {
        Object value = evaluate(Scripts.COLLECT, 10_000);
        if (!(value instanceof JSONArray)) {
            return null;
        }
        JSONArray found = (JSONArray) value;
        List<Cell> cells = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < found.length(); i++) {
            JSONObject one = found.optJSONObject(i);
            if (one == null) {
                continue;
            }
            String username = one.optString("username");
            if (username.isEmpty() || !seen.add(username.toLowerCase(Locale.ROOT))) {
                continue;                                       // (once per page)
            }
            Cell cell = new Cell();
            cell.username = username;
            cell.name = one.optString("name", username);
            cell.bio = one.optString("bio");
            cell.image = one.optString("image");
            cell.badge = one.optString("badge", "none");
            cell.fromPage = true;
            cells.add(cell);
        }
        return cells;
    }

    /**
     * Every follower the page shows, scrolling down step by step until the list ends (no one new for a few steps) or
     * maxPerList are read. X keeps only the accounts near the screen in the page, so they are read at each step.
     * Null when the page could not be read at all (or the browser was made anew meanwhile).
     */

    /** Direct extraction of verified followers via GraphQL (no page load / scroll). Falls back if it fails. */
    private static List<Cell> collectAllDirect(String user) {
        JSONObject account = accountOf(user);
        if (account == null) {
            sleep(2_000);
            account = accountOf(user);                          // (once more: a slow answer is no failure)
        }
        if (account == null) {
            log("      ⚠️ تعذّر جلب معرف المستخدم لـ @" + user + " - سيتم استخدام الطريقة التقليدية");
            return null;
        }
        String userId = account.optString("id");
        boolean locked = account.optBoolean("protected");
        long expected = source == 1 ? account.optLong("following", -1) : source == 2 ? account.optLong("followers", -1) : -1;
        if ((source == 1 ? account.optLong("following", -1) : account.optLong("followers", -1)) == 0) {
            return new ArrayList<>();                           // (X counts no one in this list: nothing to read)
        }
        Map<String, Cell> all = new LinkedHashMap<>();
        String cursor = null;
        int requests = 0;
        String fields = "";
        for (int page = 0; page < maxPerList / 20 + 10 && all.size() < maxPerList; page++) {  // safety limit
            checkStop();
            int size = pageCap;
            JSONObject pageResult = fetchPage(userId, cursor, size);
            requests++;
            if (size > 20 && pageResult != null && failed(pageResult) && !locked) {
                JSONObject small = fetchPage(userId, cursor, 20);   // (the same page as X's own pages ask it: 20)
                requests++;
                if (!failed(small)) {
                    pageResult = small;
                    if (++smallOnly >= 2) {                     // (twice X took 20 where it refused 100: 20 from now)
                        pageCap = 20;
                        log("      ↩️ X يقبل 20 فقط في الطلب الواحد - يُكمل بـ 20 في الطلب");
                    }
                }
            }
            if (failed(pageResult)) {
                String why = pageResult == null ? "لا رد" : pageResult.optString("error");
                if (all.isEmpty() && locked) {
                    log("      🔒 @" + user + " حساب محمي - قائمته لا تظهر");
                    return new ArrayList<>();
                }
                if (all.isEmpty()) {
                    log("      ⚠️ فشل الجلب المباشر (" + why + ") - العودة للطريقة التقليدية");
                    return null;
                }
                log("      ⚠️ توقف الجلب المباشر عند " + all.size() + " (" + why + ") - يُكمل بما جُمع");
                break;
            }
            int before = all.size();
            if (fields.isEmpty()) {
                fields = pageResult.optString("fields", "");
            }
            JSONArray users = pageResult.optJSONArray("users");
            if (users != null) {
                for (int i = 0; i < users.length(); i++) {
                    JSONObject u = users.optJSONObject(i);
                    if (u == null) continue;
                    Cell cell = new Cell();
                    cell.username = u.optString("username");
                    cell.name = u.optString("name");
                    cell.bio = u.optString("bio");
                    cell.image = u.optString("image");
                    cell.badge = u.optString("badge");
                    cell.followers = u.optLong("followers", -1);
                    cell.following = u.optLong("following", -1);
                    cell.location = u.optString("location", "");
                    if (cell.username != null && !cell.username.isEmpty()) {
                        all.put(cell.username.toLowerCase(Locale.ROOT), cell);
                    }
                }
            }
            if (expected > 0 && all.size() >= expected) {
                break;                                          // (as many as X counts in the list: its end)
            }
            String next = pageResult.optString("cursor", null);
            if (next == null || next.isEmpty() || "null".equals(next) || next.equals(cursor)) {
                break;
            }
            if (all.size() == before) {
                break;                                          // (no one new: the list's end, no use asking on)
            }
            cursor = next;
            status("يجلب قائمة @" + user + " مباشرة - جُمع " + all.size());
            sleep(800);  // small delay between API pages to avoid rate limit
        }
        if (all.isEmpty() && locked) {
            log("      🔒 @" + user + " حساب محمي - قائمته لا تظهر");
            return new ArrayList<>();
        }
        if (all.isEmpty()) {
            log("      ⚠️ لم يُقرأ أحد بالطريقة المباشرة - العودة للطريقة التقليدية");
            return null;
        }
        log("      ⚡ جُلب " + all.size() + " حساب في " + requests + " طلب");
        int bios = 0;
        for (Cell cell : all.values()) {
            if (cell.bio != null && !cell.bio.trim().isEmpty()) {
                bios++;
            }
        }
        if (all.size() >= 20 && bios == 0 && !bioWarned) {
            bioWarned = true;                                   // (what X's objects hold, to find where the bio went)
            log("      ⚠️ X أرسل القائمة بدون البايو - حقول X: " + fields);
        }
        List<Cell> cells = new ArrayList<>(all.values());
        return cells.size() > maxPerList ? new ArrayList<>(cells.subList(0, maxPerList)) : cells;
    }

    /** One page of the list being read (source), asking X for count accounts. */
    private static JSONObject fetchPage(String userId, String cursor, int count) {
        return source == 1 ? fetchListPage("Following", userId, cursor, count)
            : source == 2 ? fetchListPage("Followers", userId, cursor, count) : fetchVerifiedPage(userId, cursor, count);
    }

    private static boolean failed(JSONObject page) {
        return page == null || (page.has("error") && !page.isNull("error"));
    }

    /** The account's data from X (its id, counts, whether it is protected); null when X did not give its id. */
    private static JSONObject accountOf(String screenName) {
        String script = Scripts.START_FETCH_USER_ID.replace("%SCREEN%", screenName.replace("'", "\'"));
        evaluate(script, 3_000);
        for (int i = 0; i < 20; i++) {  // poll up to ~10s
            sleep(500);
            Object val = evaluate(Scripts.POLL_GQL_RESULT, 2_000);
            if (val instanceof String) {
                try {
                    JSONObject obj = new JSONObject((String) val);
                    String id = obj.isNull("id") ? null : obj.optString("id", null);
                    return id == null || id.isEmpty() || "null".equals(id) ? null : obj;
                } catch (JSONException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /** X's «Following» query id (from the user; looked for in X's scripts if X answers 404 to it). */
    private static final String FOLLOWING_QUERY_ID = "9l9tzqLGQU9eutAJffqqMw";
    /** The features sent with «Following» (the followers' direct way's; any X says are missing are added). */
    private static final String FOLLOWING_FEATURES = "{\"articles_preview_enabled\":true,\"responsive_web_graphql_timeline_navigation_enabled\":true,\"verified_phone_label_enabled\":false,\"view_counts_everywhere_api_enabled\":true,\"responsive_web_graphql_exclude_directive_enabled\":true}";


    /** One page of an account's list (X's «Following» or «Followers» query), asked again when X names what it misses. */
    private static JSONObject fetchListPage(String op, String userId, String cursor, int count) {
        JSONObject state = ops.get(op);
        if (state == null) {
            try {
                if ("Following".equals(op)) {
                    state = new JSONObject().put("queryId", FOLLOWING_QUERY_ID).put("features", new JSONObject(FOLLOWING_FEATURES));
                } else {
                    if (tries(op) >= 2) {
                        return null;
                    }
                    JSONObject found = findOperation(op);
                    if (found == null) {
                        return null;
                    }
                    JSONObject features = found.optJSONObject("features");
                    if (features == null || features.length() == 0) {
                        features = new JSONObject(FOLLOWING_FEATURES);
                    }
                    state = new JSONObject().put("queryId", found.optString("queryId")).put("features", features);
                }
            } catch (JSONException e) {
                return null;
            }
            ops.put(op, state);
        }
        JSONObject result = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            JSONObject features = state.optJSONObject("features");
            String script = Scripts.START_FETCH_LIST
                .replace("%QID%", state.optString("queryId"))
                .replace("%OP%", op)
                .replace("%FEATURES%", features != null ? features.toString() : "{}")
                .replace("%USER_ID%", userId)
                .replace("%COUNT%", String.valueOf(count))
                .replace("%CURSOR%", cursor == null ? "null" : cursor);
            evaluate(script, 3_000);
            result = pollJson(Scripts.POLL_GQL_RESULT, 30);
            if (result == null || result.isNull("error")) {
                return result;
            }
            JSONArray missing = result.optJSONArray("missing");
            if (missing != null && missing.length() > 0 && features != null) {
                try {
                    for (int i = 0; i < missing.length(); i++) {
                        String name = missing.optString(i).trim();
                        if (!name.isEmpty()) {
                            features.put(name, true);
                        }
                    }
                } catch (JSONException e) {
                    return result;
                }
                log("      🔧 طلبت X ميزات ناقصة (" + missing.length() + ") - أُضيفت وأُعيد الطلب");
                continue;
            }
            if (result.optString("error").startsWith("HTTP 404") && tries(op) < 2) {
                JSONObject found = findOperation(op);           // (X may have changed the query id)
                if (found != null && !found.optString("queryId").equals(state.optString("queryId"))) {
                    try {
                        state.put("queryId", found.optString("queryId"));
                        JSONObject more = found.optJSONObject("features");
                        if (more != null && features != null) {
                            for (java.util.Iterator<String> it = more.keys(); it.hasNext(); ) {
                                String name = it.next();
                                features.put(name, more.opt(name));
                            }
                        }
                    } catch (JSONException e) {
                        return result;
                    }
                    continue;
                }
            }
            return result;
        }
        return result;
    }

    private static int tries(String op) {
        Integer n = opTries.get(op);
        return n == null ? 0 : n;
    }

    /** An operation's query id and features, looked for in the scripts X loaded in the page (two tries a task). */
    private static JSONObject findOperation(String operation) {
        opTries.put(operation, tries(operation) + 1);
        status("يبحث عن استعلام " + operation + " في سكربتات X");
        evaluate(Scripts.FIND_OPERATION.replace("%OP%", operation), 3_000);
        JSONObject found = pollJson(Scripts.POLL_OP_RESULT, 60);     // (up to about 30 s: X's scripts are big)
        if (found != null && found.isNull("error") && !found.optString("queryId").isEmpty()) {
            log("      🔑 وُجد استعلام " + operation + " في سكربتات X (" + found.optString("queryId") + ")");
            return found;
        }
        log("      ⚠️ لم يُعثر على استعلام " + operation + " في سكربتات X (" + (found == null ? "لا رد" : found.optString("error")) + ")");
        return null;
    }

    /** The account's own data from X (its counts, bio and name); null when X did not give it. */
    private static JSONObject userData(String user) {
        evaluate(Scripts.START_FETCH_USER_ID.replace("%SCREEN%", user), 3_000);
        return pollJson(Scripts.POLL_GQL_RESULT, 20);
    }

    /** The account's followers count: from the list's data, else asked from X, else read on its profile page. */
    private static long followersOf(Cell user) {
        if (user.followers >= 0) {
            return user.followers;
        }
        String key = user.username.toLowerCase(Locale.ROOT);
        Long known = followerCounts.get(key);
        if (known != null) {
            return known;
        }
        status("يقرأ عدد متابعي @" + user.username);
        long count = followersDirect(user.username);
        if (count < 0) {
            count = followersFromProfile(user.username);
        }
        if (count >= 0) {
            followerCounts.put(key, count);
        }
        return count;
    }

    private static long followersDirect(String user) {
        JSONObject data = userData(user);
        return data == null ? -1 : data.optLong("followers", -1);
    }

    /** The count on the account's profile page (its «Followers» link), up to about 8 s after it opens. */
    private static long followersFromProfile(String user) {
        String path = "/" + user;
        if (navigate("https://x.com" + path, path, 30_000) != OK) {
            return -1;
        }
        String script = Scripts.PROFILE_FOLLOWERS.replace("%USER%", user.toLowerCase(Locale.ROOT));
        long start = SystemClock.elapsedRealtime();
        while (true) {
            sleep(1_000);
            Object value = evaluate(script, 5_000);
            if (value instanceof JSONObject && !((JSONObject) value).isNull("text")) {
                long count = Text.parseCount(((JSONObject) value).optString("text"));
                if (count >= 0) {
                    return count;
                }
            }
            if (SystemClock.elapsedRealtime() - start >= 8_000) {
                return -1;
            }
        }
    }

    /** Polls a page's result (a JSON text the page keeps) every half second, at most this many times. */
    private static JSONObject pollJson(String pollScript, int tries) {
        for (int i = 0; i < tries; i++) {
            sleep(500);
            Object value = evaluate(pollScript, 2_000);
            if (value instanceof String) {
                try {
                    return new JSONObject((String) value);
                } catch (JSONException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static JSONObject fetchVerifiedPage(String userId, String cursor, int count) {
        String cur = (cursor == null) ? "null" : cursor.replace("'", "\'");
        String script = Scripts.START_FETCH_VERIFIED
            .replace("%USER_ID%", userId)
            .replace("%COUNT%", String.valueOf(count))
            .replace("%CURSOR%", cur);
        evaluate(script, 3_000);
        for (int i = 0; i < 30; i++) {  // poll up to ~15s
            sleep(500);
            Object val = evaluate(Scripts.POLL_GQL_RESULT, 2_000);
            if (val instanceof String) {
                try {
                    return new JSONObject((String) val);
                } catch (JSONException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static List<Cell> collectAll(String user, int generation) {
        Map<String, Cell> all = new LinkedHashMap<>();
        boolean readOnce = false;
        int quiet = 0;
        evaluate(Scripts.TOP, 5_000);
        sleep(800);
        for (int round = 0; round < maxPerList / 4 + 100; round++) {
            List<Cell> seen = collect();
            if (Web.generation != generation) {
                return null;
            }
            int before = all.size();
            if (seen != null) {
                readOnce = true;
                for (Cell cell : seen) {
                    String key = cell.username.toLowerCase(Locale.ROOT);
                    if (!all.containsKey(key)) {
                        all.put(key, cell);
                    }
                }
            }
            if (all.size() >= maxPerList) {
                break;
            }
            quiet = all.size() > before ? 0 : quiet + 1;
            Object scrolled = evaluate(Scripts.SCROLL, 5_000);
            boolean loading = scrolled instanceof JSONObject && ((JSONObject) scrolled).optBoolean("loading");
            boolean bottom = scrolled instanceof JSONObject && ((JSONObject) scrolled).optBoolean("bottom");
            if (quiet >= (loading ? QUIET_ROUNDS_LOADING : bottom ? 2 : QUIET_ROUNDS)) {
                break;                                          // (the list's end: no use waiting on)
            }
            status("يمرّر قائمة @" + user + " - جُمع " + all.size());
            sleep(1_500);
        }
        if (!readOnce) {
            return null;
        }
        List<Cell> cells = new ArrayList<>(all.values());
        return cells.size() > maxPerList ? new ArrayList<>(cells.subList(0, maxPerList)) : cells;
    }

    private static Object evaluate(String script, long timeoutMs) {
        String json = Web.js(script, timeoutMs);
        checkStop();
        if (json == null) {
            return null;
        }
        try {
            return new JSONTokener(json).nextValue();
        } catch (JSONException e) {
            return null;
        }
    }

    private static void freshBrowser() {
        Web.onMain(() -> {
            Web.recreate();
            Web.taskStarted();
            return true;
        }, 10_000, false);
        sleep(3_000);
    }

    // ---------------------------------------------------------------- waiting

    private static void checkStop() {
        if (stopping) {
            throw new Stop();
        }
    }

    /** Waits, and ends the task at once if the user stops it meanwhile. */
    private static void sleep(long ms) {
        long end = SystemClock.elapsedRealtime() + ms;
        while (true) {
            checkStop();
            long left = end - SystemClock.elapsedRealtime();
            if (left <= 0) {
                return;
            }
            try {
                Thread.sleep(Math.min(left, 250));
            } catch (InterruptedException e) {
                // (stop() interrupts: the check above ends the task)
            }
        }
    }

    private static void pause(long ms) {
        String until = new SimpleDateFormat("HH:mm", Locale.US).format(new Date(System.currentTimeMillis() + ms));
        status("⏸️ توقف مؤقت حتى " + until);
        sleep(ms);
    }

    // ---------------------------------------------------------------- what the page and the notification show

    private static String badgeName(String badge) {
        if ("gold".equals(badge)) {
            return "🟡 ذهبية";
        }
        if ("blue".equals(badge)) {
            return "🔵 زرقاء";
        }
        if ("grey".equals(badge)) {
            return "⚪ رمادية";
        }
        return "بدون توثيق";
    }

    private static void status(String now) {
        status = now;
        changed();
    }

    static void log(String line) {
        String stamped = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + line;
        synchronized (LOG) {
            LOG.addLast(stamped);
            while (LOG.size() > 600) {
                LOG.removeFirst();
            }
        }
        changed();
    }

    /** The last lines of the log, the newest first or last. */
    static String logText(int lines, boolean newestFirst) {
        List<String> copy;
        synchronized (LOG) {
            copy = new ArrayList<>(LOG);
        }
        int from = Math.max(0, copy.size() - lines);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < copy.size() - from; i++) {
            String line = copy.get(newestFirst ? copy.size() - 1 - i : from + i);
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(line);
        }
        return out.toString();
    }

    /** One kind of task's state for its page: its own progress, or that the other kind of task works. */
    static String progress(Store store, boolean mine, int listSize) {
        String head;
        if (running && mine) {
            head = (stopping ? "⏳ يتوقف..." : "🟢 يعمل - هذه المهمة: " + done + "/" + target) + "\n" + status;
        } else if (running) {
            head = "⏳ مهمة أخرى تعمل الآن";
        } else {
            head = mine ? status : "جاهز";
        }
        return head + "\nقائمة البحث: " + store.queueSize() + "/" + listSize + "  |  مفحوص: " + store.checkedCount();
    }

    /** The page and the notification are refreshed (at most a few times a second). */
    static void changed() {
        if (!pendingChange.compareAndSet(false, true)) {
            return;
        }
        Web.MAIN.postDelayed(() -> {
            pendingChange.set(false);
            Runnable now = listener;
            if (now != null) {
                now.run();
            }
            if (app != null) {
                WorkService.update(app);
            }
        }, 250);
    }
}
