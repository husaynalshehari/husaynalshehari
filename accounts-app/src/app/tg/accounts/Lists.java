package app.tg.accounts;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reading and writing lists of accounts, with nothing of Android in it (so it is also checked on a computer). */
final class Lists {
    private Lists() {
    }

    /** An account of a list: its username, and its name and bio when the file had them. */
    static final class Account {
        final String username;
        String name = "";
        String bio = "";

        Account(String username) {
            this.username = username;
        }
    }

    private static final Pattern LINK =
        Pattern.compile("(?:x|twitter)\\.com/@?([A-Za-z0-9_]{1,15})(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,15}");
    /** X's own pages, never usernames in a link. */
    private static final Set<String> PAGES = new HashSet<>(Arrays.asList(
        "home", "i", "search", "explore", "settings", "messages", "notifications", "intent", "share", "hashtag", "login"));

    /** An X username from a cell or a line: "name", "@name" or a link to the account. Null when it is none. */
    static String handle(String text) {
        if (text == null) {
            return null;
        }
        String s = text.replace("﻿", "").trim();
        Matcher link = LINK.matcher(s);
        if (link.find()) {
            String name = link.group(1);
            return PAGES.contains(name.toLowerCase(Locale.ROOT)) ? null : name;
        }
        if (s.startsWith("@")) {
            s = s.substring(1);
        }
        return NAME.matcher(s).matches() ? s : null;
    }

    /** The username in a line of text: a link in it, else its first @name, else the whole line. Null when none. */
    static String handleInLine(String line) {
        String s = line.replace("﻿", "").trim();
        Matcher link = LINK.matcher(s);
        if (link.find()) {
            return handle(link.group());
        }
        for (String word : s.split("[\\s,،;|]+")) {
            if (word.startsWith("@")) {
                String name = handle(word.replaceAll("[^@A-Za-z0-9_]+$", ""));
                if (name != null) {
                    return name;
                }
            }
        }
        return handle(s);
    }

    /**
     * The accounts in a file's text, once each whatever the case, in their order: a CSV with a header (the
     * extractor's files, or any with a username or link column, and name and bio columns if it has them), or one
     * account a line (names, @names or links).
     */
    static List<Account> read(String text) {
        String all = text == null ? "" : text.replace("﻿", "");
        String first = "";
        for (String line : all.split("\r?\n")) {
            if (!line.trim().isEmpty()) {
                first = line;
                break;
            }
        }
        List<Account> accounts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        char separator = separatorOf(first);
        if (separator == 0) {
            for (String line : all.split("\r?\n")) {
                add(accounts, seen, handleInLine(line), "", "");
            }
            return accounts;
        }
        List<List<String>> rows = csv(all, separator);
        if (rows.isEmpty()) {
            return accounts;
        }
        int userCol = -1;
        int linkCol = -1;
        int nameCol = -1;
        int bioCol = -1;
        List<String> header = rows.get(0);
        for (int i = 0; i < header.size(); i++) {
            String h = header.get(i).trim().toLowerCase(Locale.ROOT);
            if (userCol < 0 && (h.contains("اليوزر") || h.contains("المستخدم") || h.equals("username") || h.equals("user")
                || h.contains("screen_name") || h.equals("handle"))) {
                userCol = i;
            } else if (linkCol < 0 && (h.contains("رابط") || h.contains("link") || h.contains("url"))) {
                linkCol = i;
            } else if (nameCol < 0 && (h.contains("الاسم") || h.equals("name") || h.equals("display name"))) {
                nameCol = i;
            } else if (bioCol < 0 && (h.contains("النبذة") || h.contains("البايو") || h.contains("الوصف") || h.contains("bio")
                || h.contains("description"))) {
                bioCol = i;
            }
        }
        boolean hasHeader = userCol >= 0 || linkCol >= 0 || nameCol >= 0 || bioCol >= 0;
        if (!hasHeader && rows.size() == 1) {                   // (one line of names, separated by commas)
            for (String cell : rows.get(0)) {
                add(accounts, seen, handleInLine(cell), "", "");
            }
            return accounts;
        }
        for (int r = hasHeader ? 1 : 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            String name = null;
            if (userCol >= 0) {
                name = handle(cell(row, userCol));
            }
            if (name == null && linkCol >= 0) {
                name = handle(cell(row, linkCol));
            }
            if (name == null && userCol < 0 && linkCol < 0) {
                name = handleInLine(cell(row, 0));
            }
            add(accounts, seen, name, nameCol >= 0 ? cell(row, nameCol) : "", bioCol >= 0 ? cell(row, bioCol) : "");
        }
        return accounts;
    }

    private static void add(List<Account> accounts, Set<String> seen, String username, String name, String bio) {
        if (username == null || !seen.add(username.toLowerCase(Locale.ROOT))) {
            return;
        }
        Account account = new Account(username);
        account.name = name == null ? "" : name.trim();
        account.bio = bio == null ? "" : bio.trim();
        accounts.add(account);
    }

    private static String cell(List<String> row, int i) {
        return i >= 0 && i < row.size() ? row.get(i) : "";
    }

    /** The separator of a CSV's first line (comma, semicolon or tab, outside quotes); 0 when it is plain lines. */
    static char separatorOf(String line) {
        int commas = 0;
        int semicolons = 0;
        int tabs = 0;
        boolean quoted = false;
        for (char c : line.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted) {
                if (c == ',') {
                    commas++;
                } else if (c == ';') {
                    semicolons++;
                } else if (c == '\t') {
                    tabs++;
                }
            }
        }
        if (commas == 0 && semicolons == 0 && tabs == 0) {
            return 0;
        }
        return commas >= semicolons && commas >= tabs ? ',' : semicolons >= tabs ? ';' : '\t';
    }

    /** A CSV's rows: quoted cells, doubled quotes inside them, separators and new lines inside quotes. */
    static List<List<String>> csv(String text, char separator) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == separator) {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(cell.toString());
                cell.setLength(0);
                if (!(row.size() == 1 && row.get(0).trim().isEmpty())) {
                    rows.add(row);
                }
                row = new ArrayList<>();
            } else {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    /** A list as a CSV that Excel reads in Arabic: username, name, bio and the account's link. */
    static String toCsv(List<Account> accounts) {
        StringBuilder out = new StringBuilder("﻿").append(row("اليوزر", "الاسم", "النبذة", "رابط الحساب"));
        for (Account a : accounts) {
            out.append(row(a.username, a.name, a.bio, "https://x.com/" + a.username));
        }
        return out.toString();
    }

    private static String row(String... cells) {
        StringBuilder row = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            String v = cells[i] == null ? "" : cells[i].replace("\r", " ").replace("\n", " ").trim();
            if (!v.isEmpty() && "=+-@".indexOf(v.charAt(0)) >= 0) {
                v = "'" + v;                                    // (never read as a formula)
            }
            row.append(i > 0 ? "," : "").append('"').append(v.replace("\"", "\"\"")).append('"');
        }
        return row.append("\r\n").toString();
    }
}
