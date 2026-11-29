package app.tg.accounts;

import java.util.List;

/** Checks the file reading on a computer (no Android needed): run by build.sh before the app is packed. */
public final class ListsTest {
    private static int failures;

    public static void main(String[] args) {
        // The extractor's verified accounts file (username, name, bio).
        List<Lists.Account> a = Lists.read("﻿\"اليوزر\",\"الاسم\",\"النبذة\"\r\n\"ceo_one\",\"Ahmed\",\"Founder, CEO\"\r\n"
            + "\"Second\",\"سارة\",\"رائدة أعمال \"\"ناجحة\"\"\"\r\n\"ceo_ONE\",\"dup\",\"\"\r\n");
        same(names(a), "ceo_one|Second");
        same(a.get(0).name + "/" + a.get(0).bio, "Ahmed/Founder, CEO");
        same(a.get(1).bio, "رائدة أعمال \"ناجحة\"");

        // The extractor's results (link column after others).
        a = Lists.read("\"اليوزر\",\"الاسم\",\"النبذة\",\"الموقع\",\"الدولة\",\"رابط الحساب\"\n"
            + "\"gold_co\",\"Gold\",\"\",\"Riyadh\",\"السعودية\",\"https://x.com/gold_co\"\n");
        same(names(a), "gold_co");

        // A file of links, and one of @names (the extractor's downloads).
        same(names(Lists.read("https://x.com/one\nhttps://twitter.com/Two?s=21\n\nhttps://x.com/i/status/1\n")), "one|Two");
        same(names(Lists.read("@alpha\n@beta - note\nnot valid!\n@alpha\n")), "alpha|beta");

        // Only a link column; a semicolon CSV; one line of names.
        same(names(Lists.read("link,other\nhttps://x.com/linked,1\n")), "linked");
        same(names(Lists.read("username;name\nsemi;Semi Colon\n")), "semi");
        same(names(Lists.read("@a1, @b2, c3")), "a1|b2|c3");

        // A bio with a new line inside quotes stays one account.
        a = Lists.read("username,bio\nmulti,\"line one\nline two\"\nnext,x\n");
        same(names(a), "multi|next");
        same(a.get(0).bio, "line one\nline two");

        // Writing back.
        List<Lists.Account> back = Lists.read(Lists.toCsv(Lists.read("\"اليوزر\",\"الاسم\",\"النبذة\"\n\"w1\",\"=X\",\"b\"\n")));
        same(names(back) + "/" + back.get(0).name, "w1/'=X");

        if (failures > 0) {
            System.out.println(failures + " check(s) failed");
            System.exit(1);
        }
        System.out.println("ListsTest: all checks passed");
    }

    private static String names(List<Lists.Account> accounts) {
        StringBuilder s = new StringBuilder();
        for (Lists.Account a : accounts) {
            s.append(s.length() > 0 ? "|" : "").append(a.username);
        }
        return s.toString();
    }

    private static void same(String got, String wanted) {
        if (got == null ? wanted != null : !got.equals(wanted)) {
            failures++;
            System.out.println("FAIL: got [" + got + "], wanted [" + wanted + "]");
        }
    }
}
